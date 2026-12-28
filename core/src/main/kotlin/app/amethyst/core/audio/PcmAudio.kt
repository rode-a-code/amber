package app.amethyst.core.audio

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.SequenceInputStream
import java.util.Enumeration
import kotlin.math.sqrt

/**
 * A chunk of signed 16-bit PCM audio. The capture layer produces these; engines consume these.
 *
 * A short recording is one array ([samples]). A long one - an hour at 16 kHz is about 115 MB,
 * too much to hold twice on a phone with a small heap - keeps its frames in blocks
 * ([BlockedAudio]) and is read a piece at a time ([piece]): nothing copies all of it. What needs
 * the whole reads it in pieces: the WAV of an upload ([wavStream]), a model on the phone
 * ([LongAudio]). A stretch of a recording is audio of its own ([part]): a copy of a short one, a
 * view of a long one that is materialized only when an engine asks for its [samples].
 */
open class PcmAudio(
    /** The samples, interleaved; of a long recording only through [part] and [piece]. */
    open val samples: ShortArray,
    val sampleRate: Int = DEFAULT_SAMPLE_RATE,
    val channels: Int = 1,
) {
    init {
        require(sampleRate > 0) { "sampleRate must be positive, was $sampleRate" }
        require(channels == 1 || channels == 2) { "only mono or stereo supported, was $channels" }
    }

    /** Frames: a mono frame is one sample, a stereo one two. */
    open val frameCount: Int get() = samples.size / channels

    val durationMs: Long get() = frameCount * 1000L / sampleRate

    open fun isEmpty(): Boolean = samples.isEmpty()

    /** Loudness of the whole recording, in the same units as [rms]. */
    open fun rms(): Double = rms(samples, 0, samples.size)

    /**
     * Frames [from] until [to] (exclusive), interleaved as [samples] are: a copy, however the
     * recording is kept - the way to read a long one.
     */
    open fun piece(from: Int, to: Int): ShortArray {
        val start = from.coerceIn(0, frameCount)
        val end = to.coerceIn(start, frameCount)
        return samples.copyOfRange(start * channels, end * channels)
    }

    /** Frames [from] until [to] as audio of their own: a copy, or a view of a long recording. */
    open fun part(from: Int, to: Int): PcmAudio = PcmAudio(piece(from, to), sampleRate, channels)

    /** What the WAV of this recording comes to, in bytes - also for one too long for a single array. */
    fun wavSize(): Long = WAV_HEADER_SIZE.toLong() + frameCount.toLong() * channels * 2

    /**
     * Wraps the samples in a RIFF/WAVE container. STT HTTP endpoints want a real audio
     * file, not raw PCM, and a 44-byte header is cheaper than pulling in an encoder. The
     * whole recording as one array: for a long one, [wavStream].
     */
    fun toWav(): ByteArray {
        val dataBytes = samples.size * 2
        val out = wavHeader(dataBytes, sampleRate, channels).copyOf(WAV_HEADER_SIZE + dataBytes)
        var p = WAV_HEADER_SIZE
        for (s in samples) {
            val v = s.toInt()
            out[p++] = (v and 0xFF).toByte()
            out[p++] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }

    /** The WAV of the whole recording as a stream, read a piece at a time: an upload of any length. */
    open fun wavStream(): InputStream = ByteArrayInputStream(toWav())

    companion object {
        /** What every supported STT model expects, so capture never has to resample. */
        const val DEFAULT_SAMPLE_RATE = 16_000
        const val WAV_HEADER_SIZE = 44

        private val NO_SAMPLES = ShortArray(0)

        internal fun noSamples(): ShortArray = NO_SAMPLES

        /** The RIFF/WAVE header for [dataBytes] of 16-bit PCM, [channels] at [sampleRate]. */
        internal fun wavHeader(dataBytes: Int, sampleRate: Int, channels: Int): ByteArray {
            val out = ByteArray(WAV_HEADER_SIZE)
            var p = 0

            fun ascii(s: String) {
                for (c in s) out[p++] = c.code.toByte()
            }

            fun le32(v: Int) {
                out[p++] = (v and 0xFF).toByte()
                out[p++] = ((v ushr 8) and 0xFF).toByte()
                out[p++] = ((v ushr 16) and 0xFF).toByte()
                out[p++] = ((v ushr 24) and 0xFF).toByte()
            }

            fun le16(v: Int) {
                out[p++] = (v and 0xFF).toByte()
                out[p++] = ((v ushr 8) and 0xFF).toByte()
            }

            val byteRate = sampleRate * channels * 2

            ascii("RIFF")
            le32(36 + dataBytes)
            ascii("WAVE")
            ascii("fmt ")
            le32(16)                 // PCM fmt chunk size
            le16(1)                  // audio format: PCM
            le16(channels)
            le32(sampleRate)
            le32(byteRate)
            le16(channels * 2)       // block align
            le16(16)                 // bits per sample
            ascii("data")
            le32(dataBytes)

            return out
        }

        /** [samples] as the bytes of a WAV's data chunk: little-endian, 16-bit. */
        internal fun littleEndian(samples: ShortArray): ByteArray {
            val out = ByteArray(samples.size * 2)
            for (i in samples.indices) {
                val v = samples[i].toInt()
                out[2 * i] = (v and 0xFF).toByte()
                out[2 * i + 1] = ((v shr 8) and 0xFF).toByte()
            }
            return out
        }

        fun rms(buffer: ShortArray, offset: Int = 0, length: Int = buffer.size - offset): Double {
            if (length <= 0) return 0.0
            var sum = 0.0
            for (i in offset until offset + length) {
                val v = buffer[i].toDouble()
                sum += v * v
            }
            return sqrt(sum / length)
        }
    }
}

/**
 * A long recording: its frames in blocks, never one array - too much memory to hold twice on a
 * phone with a small heap. Read a piece at a time ([piece], [part]); [samples] is not there, and
 * what needs all of it takes a stream ([wavStream]). Mono, as captured. The first [upto]
 * frames of [blocks] - what was recorded when it was built
 * ([app.amethyst.core.capture.PcmAccumulator.build]); frames appended since are not its own.
 */
class BlockedAudio internal constructor(private val blocks: PcmBlocks, private val upto: Int) : PcmAudio(PcmAudio.noSamples(), blocks.sampleRate) {

    override val samples: ShortArray
        get() = throw UnsupportedOperationException("a long recording is read a piece at a time: piece(), part() or wavStream()")

    override val frameCount: Int get() = upto

    override fun isEmpty(): Boolean = upto == 0

    override fun rms(): Double = blocks.rms(0, upto)

    /** The loudness of frames [from] until [to], over pieces. */
    fun rms(from: Int, to: Int): Double = blocks.rms(from, minOf(to, upto))

    override fun piece(from: Int, to: Int): ShortArray = blocks.piece(from.coerceIn(0, upto), minOf(to, upto))

    /**
     * A chunk-sized stretch is a copy, so nothing waiting to be recognized holds on to the
     * whole hour's blocks; a longer one is a view ([PartAudio]).
     */
    override fun part(from: Int, to: Int): PcmAudio {
        val start = from.coerceIn(0, frameCount)
        val end = to.coerceIn(start, frameCount)
        return if (end - start <= COPIED_PART_SECONDS * sampleRate) PcmAudio(piece(start, end), sampleRate) else PartAudio(blocks, start, end)
    }

    override fun wavStream(): InputStream = blocks.wavStream(upto)

    private companion object {
        /** Longer than a chunk ever is ([LongAudio.PIECE_MS]), with room: such a part is copied. */
        const val COPIED_PART_SECONDS = 30
    }
}

/**
 * Frames [from] until [to] of a long recording as audio of their own: copied only when an engine
 * asks for [samples] - and read piecewise ([piece]) otherwise.
 */
class PartAudio internal constructor(
    private val blocks: PcmBlocks,
    private val from: Int,
    private val to: Int,
) : PcmAudio(PcmAudio.noSamples(), blocks.sampleRate) {

    override val samples: ShortArray by lazy { blocks.piece(from, to) }

    override val frameCount: Int get() = to - from

    override fun isEmpty(): Boolean = to == from

    override fun rms(): Double = blocks.rms(from, to)

    override fun piece(a: Int, b: Int): ShortArray {
        val start = a.coerceIn(0, frameCount)
        return blocks.piece(from + start, from + b.coerceIn(start, frameCount))
    }

    override fun part(a: Int, b: Int): PcmAudio {
        val start = a.coerceIn(0, frameCount)
        return PartAudio(blocks, from + start, from + b.coerceIn(start, frameCount))
    }
}

/**
 * The frames of a recording in blocks of [BLOCK_SAMPLES], filled as they come: what
 * [PcmAccumulator] records into, what a [BlockedAudio] reads from and a [PartAudio] looks into.
 * Only the last block may be partly filled. Mono.
 */
internal class PcmBlocks(val sampleRate: Int) {

    private val blocks = ArrayList<ShortArray>()

    /** Samples the last block holds so far. */
    private var filled = 0

    /** Samples kept so far. */
    var frames = 0
        private set

    /** Appends the first [length] samples of [frame]; a read is often shorter than the buffer. */
    fun append(frame: ShortArray, length: Int = frame.size) {
        val count = length.coerceIn(0, frame.size)
        var from = 0
        var left = count
        while (left > 0) {
            if (filled == 0 || filled == BLOCK_SAMPLES) {
                blocks.add(ShortArray(BLOCK_SAMPLES))
                filled = 0
            }
            val block = blocks.last()
            val n = minOf(left, BLOCK_SAMPLES - filled)
            frame.copyInto(block, filled, from, from + n)
            filled += n
            from += n
            left -= n
        }
        frames += count
    }

    /** Frames [from] until [to] (exclusive), clipped to what is kept: a copy. */
    fun piece(from: Int, to: Int): ShortArray {
        val start = from.coerceIn(0, frames)
        val end = to.coerceIn(start, frames)
        val out = ShortArray(end - start)
        var copied = 0
        var blockStart = start / BLOCK_SAMPLES * BLOCK_SAMPLES
        while (blockStart < end) {
            val block = blocks[blockStart / BLOCK_SAMPLES]
            val valid = minOf(BLOCK_SAMPLES.toLong(), (frames - blockStart).toLong()).toInt()
            val a = maxOf(start, blockStart)
            val b = minOf(end, blockStart + valid)
            if (b > a) {
                block.copyInto(out, copied, a - blockStart, b - blockStart)
                copied += b - a
            }
            blockStart += BLOCK_SAMPLES
        }
        return out
    }

    /** The loudness of frames [from] until [to], over pieces. */
    fun rms(from: Int = 0, to: Int = frames): Double {
        val first = from.coerceIn(0, frames)
        val last = to.coerceIn(first, frames)
        var sum = 0.0
        var at = first
        while (at < last) {
            val piece = piece(at, minOf(last, at + RMS_FRAMES))
            for (s in piece) sum += s.toDouble() * s
            at += piece.size
        }
        return if (last > first) sqrt(sum / (last - first)) else 0.0
    }

    /** The WAV of the first [upto] frames kept, as a stream: the header, then the samples in pieces. */
    fun wavStream(upto: Int = frames): InputStream {
        val header = PcmAudio.wavHeader(upto * 2, sampleRate, 1)
        val reads: Sequence<InputStream> = sequence {
            yield(ByteArrayInputStream(header))
            var from = 0
            while (from < upto) {
                val to = minOf(upto, from + STREAM_FRAMES)
                yield(ByteArrayInputStream(PcmAudio.littleEndian(piece(from, to))))
                from = to
            }
        }
        return SequenceInputStream(reads.asEnumeration())
    }

    fun clear() {
        blocks.clear()
        filled = 0
        frames = 0
    }

    private companion object {
        /** Four seconds: 128 KB at 16 kHz; an hour is 900 of them. */
        const val BLOCK_SAMPLES = 64_000

        /** A sequence as the enumeration a SequenceInputStream pulls from, one piece at a time. */
        fun <T> Sequence<T>.asEnumeration(): Enumeration<T> {
            val iterator = iterator()
            return object : Enumeration<T> {
                override fun hasMoreElements() = iterator.hasNext()
                override fun nextElement() = iterator.next()
            }
        }

        /** Frames of a WAV stream's piece: a fifth of a second at 16 kHz. */
        const val STREAM_FRAMES = 3_200

        /** Frames the loudness is summed over at a time. */
        const val RMS_FRAMES = 160_000
    }
}
