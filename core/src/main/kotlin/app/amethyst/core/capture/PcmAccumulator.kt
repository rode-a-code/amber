package app.amethyst.core.capture

import app.amethyst.core.audio.BlockedAudio
import app.amethyst.core.audio.PartAudio
import app.amethyst.core.audio.PcmAudio
import app.amethyst.core.audio.PcmBlocks
import kotlin.math.log10

/**
 * Collects recorded frames into one recording.
 *
 * Separate from the recorder because the two things that can go wrong here are arithmetic,
 * not Android: frames arriving shorter than requested (the last read of a stream almost
 * always is), and an amplitude scale that makes the bubble's ring look dead. Both are
 * testable without a microphone.
 *
 * The frames go into blocks as they come. Up to [ONE_ARRAY_MAX_MS] the recording is handed
 * over as one array, as ever; a longer one - an hour at 16 kHz is about 115 MB, too much to
 * hold twice on a phone with a small heap - as it lies, in blocks ([BlockedAudio]), read a
 * piece at a time by whatever needs it. A part cut out while recording ([slice]) is a copy of
 * a short recording and a view of a long one: nothing waits to be recognized holds a second
 * copy of the hour.
 */
class PcmAccumulator(private val sampleRate: Int = PcmAudio.DEFAULT_SAMPLE_RATE) {

    private var blocks = PcmBlocks(sampleRate)

    val sampleCount: Int get() = blocks.frames

    val durationMs: Long get() = sampleCount * 1000L / sampleRate

    /** Appends the first [length] samples of [frame]; reads are often shorter than the buffer. */
    fun append(frame: ShortArray, length: Int = frame.size) {
        if (length <= 0) return
        blocks.append(frame, length)
    }

    /**
     * The whole recording: one array up to [ONE_ARRAY_MAX_MS], in blocks beyond - which asks
     * for its samples refuses, and is read through [PcmAudio.piece] and [PcmAudio.wavStream].
     * It changes nothing: [slice] before or after it, in any order, reads the same recording
     * (the last part of a dictation cut in chunks comes after it, [PcmAccumulator.slice]);
     * [reset] starts over.
     */
    fun build(): PcmAudio {
        val store = blocks
        if (store.frames <= oneArrayMaxSamples()) return PcmAudio(store.piece(0, store.frames), sampleRate)
        return BlockedAudio(store, store.frames)
    }

    /**
     * Samples [from] until [to] (exclusive) as audio, without building the whole buffer: of a
     * long recording a chunk-sized stretch is a copy, a longer one a view ([PartAudio]).
     */
    fun slice(from: Int, to: Int = sampleCount): PcmAudio {
        val store = blocks
        if (store.frames <= oneArrayMaxSamples()) return PcmAudio(store.piece(from, to), sampleRate)
        val start = from.coerceIn(0, store.frames)
        val end = to.coerceIn(start, store.frames)
        return if (end - start <= COPIED_PART_SECONDS * sampleRate) PcmAudio(store.piece(start, end), sampleRate) else PartAudio(store, start, end)
    }

    fun reset() {
        blocks.clear()
    }

    private fun oneArrayMaxSamples(): Int = sampleRate * ONE_ARRAY_MAX_MS / 1000

    companion object {
        private const val MAX_PCM_VALUE = 32_768.0

        /**
         * How long a recording is kept as one array (about 3.8 MB at 16 kHz): a longer one
         * stays in blocks. Every dictation of ordinary length is one array, as before.
         */
        const val ONE_ARRAY_MAX_MS = 120_000

        /** Longer than a chunk ever is: such a stretch of a long recording is copied, not viewed. */
        private const val COPIED_PART_SECONDS = 30

        /**
         * Maps a frame's RMS onto 0f..1f for the bubble's level, in decibels between
         * [FLOOR_DBFS] and [FULL_DBFS].
         *
         * Logarithmic, since normal speech sits near the bottom of the linear range. The window
         * starts above a quiet room: measured on a Pixel 9a, the room sat near -58 dBFS and
         * speech between -35 and -22 - spread over the whole range, the room alone showed a
         * third of the level and soft speech moved it as much as loud.
         */
        fun normalizeLoudness(rms: Double): Float {
            if (rms <= 1.0) return 0f
            val dbfs = 20 * log10(rms / MAX_PCM_VALUE)
            return ((dbfs - FLOOR_DBFS) / (FULL_DBFS - FLOOR_DBFS)).toFloat().coerceIn(0f, 1f)
        }

        /** Quieter than this shows as nothing: a quiet room, breath, the phone's own hiss. */
        const val FLOOR_DBFS = -55.0

        /** Loud speech close to the phone: the full level. */
        const val FULL_DBFS = -20.0
    }
}
