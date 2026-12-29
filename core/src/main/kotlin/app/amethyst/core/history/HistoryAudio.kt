package app.amethyst.core.history

import app.amethyst.core.audio.PcmAudio
import app.amethyst.core.capture.PcmAccumulator
import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The file a recording sealed with [HistoryLock] has - the spool's while a dictation runs
 * ([app.amethyst.core.dictation.RecordingSpool]) and the history's for a kept entry: a header
 * with the sample rate, then chunks of 16-bit mono PCM, each sealed with the key of the day
 * the recording began and bound to its place in the file. A chunk moved elsewhere does not open.
 */
internal object SealedRecording {
    /** How much of a recording is sealed at a time: 2 s, 64 KB at 16 kHz. */
    const val CHUNK_MS = 2_000

    /** Far above a sealed chunk (64 KB at 16 kHz, plus nonce and tag): a length beyond it is no chunk of ours. */
    const val MAX_SEALED_BYTES = 1 shl 20

    const val HEADER_BYTES = 4 + 1 + 4
    const val SUFFIX = ".rec"
    const val VERSION: Byte = 1
    val MAGIC = "AMSP".toByteArray()

    fun header(sampleRate: Int): ByteArray =
        ByteBuffer.allocate(HEADER_BYTES).put(MAGIC).put(VERSION).putInt(sampleRate).array()

    fun associated(startedAt: Long, sampleRate: Int, index: Int): ByteArray =
        "amber-spool:$startedAt:$sampleRate:$index".toByteArray()

    fun pcmBytes(samples: ShortArray): ByteArray {
        val buffer = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        buffer.asShortBuffer().put(samples)
        return buffer.array()
    }

    fun samplesOf(plain: ByteArray): ShortArray {
        val samples = ShortArray(plain.size / 2)
        ByteBuffer.wrap(plain).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples)
        return samples
    }
}

/**
 * The recordings of the history entries, one sealed file per entry ([dictationId], the time
 * the recording began), in the same format the spool writes while a dictation records
 * ([SealedRecording]). Sealed with the history's keys ([HistoryLock]) and the day the recording
 * began: the same day a day past keeping takes, and "Delete all" or the history off takes with
 * it. Never in plaintext on disk.
 *
 * Reads and writes touch the file: not on the main thread.
 */
class HistoryAudio internal constructor(private val dir: File, private val lock: HistoryLock) {

    /**
     * A sealed recording read chunk by chunk, for playback without holding an hour of audio in
     * memory. [next] returns null at the end - or once a chunk cannot be opened (the phone
     * locked, its key gone), which ends the stream.
     */
    class Stream internal constructor(
        private val input: DataInputStream,
        private val id: Long,
        val sampleRate: Int,
        private val lock: HistoryLock,
    ) : Closeable {

        private var index = 0
        private var closed = false

        /** The next chunk's samples, or null at the end or when it cannot be opened. */
        fun next(): ShortArray? {
            if (closed) return null
            return try {
                val size = input.readInt()
                if (size <= 0 || size > SealedRecording.MAX_SEALED_BYTES) {
                    close()
                    return null
                }
                val sealed = ByteArray(size)
                input.readFully(sealed)
                val day = HistoryRetention.day(id)
                val plain = lock.open(day, sealed, SealedRecording.associated(id, sampleRate, index))
                if (plain == null) {
                    close()
                    return null
                }
                index++
                SealedRecording.samplesOf(plain)
            } catch (e: EOFException) {
                close()
                null
            } catch (e: IOException) {
                close()
                null
            }
        }

        override fun close() {
            if (closed) return
            closed = true
            runCatching { input.close() }
        }
    }

    /** Whether [id]'s recording is kept (any file with its header; whether it opens needs the key). */
    fun has(id: Long): Boolean = file(id).let { it.isFile && it.length() > SealedRecording.HEADER_BYTES }

    /**
     * Keeps [source], the finished sealed spool file of the recording begun [id], as that
     * entry's audio: moved into the history's folder, so the spool no longer sees it. False
     * when there is no audio in it (nothing written, or only the header).
     */
    fun adopt(id: Long, source: File): Boolean {
        if (!source.isFile || source.length() <= SealedRecording.HEADER_BYTES) {
            source.delete()
            return false
        }
        dir.mkdirs()
        val target = file(id)
        target.delete()
        if (source.renameTo(target)) return true
        return try {
            source.copyTo(target, overwrite = true)
            source.delete()
            true
        } catch (e: IOException) {
            target.delete()
            false
        }
    }

    /**
     * Seals [audio] as [id]'s recording: the header, then [SealedRecording.CHUNK_MS] chunks.
     * False when there is nothing to keep or the key cannot be used now (the phone locked);
     * then nothing is left on the disk.
     */
    fun write(id: Long, audio: PcmAudio): Boolean {
        if (audio.isEmpty()) return false
        dir.mkdirs()
        val temp = File(dir, "$id${SealedRecording.SUFFIX}.new")
        temp.delete()
        val sampleRate = audio.sampleRate
        val chunkSamples = SealedRecording.CHUNK_MS * sampleRate / 1000
        val frames = audio.frameCount
        try {
            FileOutputStream(temp).use { out ->
                out.write(SealedRecording.header(sampleRate))
                var index = 0
                var from = 0
                while (from < frames) {
                    val to = minOf(frames, from + chunkSamples)
                    val samples = audio.piece(from, to)
                    val sealed = lock.seal(
                        HistoryRetention.day(id),
                        SealedRecording.pcmBytes(samples),
                        SealedRecording.associated(id, sampleRate, index),
                    ) ?: run {
                        temp.delete()
                        return false
                    }
                    val record = ByteBuffer.allocate(4 + sealed.size).putInt(sealed.size).put(sealed).array()
                    out.write(record)
                    index++
                    from = to
                }
            }
        } catch (e: IOException) {
            temp.delete()
            return false
        }
        val target = file(id)
        target.delete()
        if (!temp.renameTo(target)) {
            temp.delete()
            return false
        }
        return true
    }

    /** The recorded samples of [id], in blocks for a long one ([PcmAudio]); null when there is none or it cannot be opened now. */
    fun open(id: Long): PcmAudio? {
        val reader = stream(id) ?: return null
        return try {
            val out = PcmAccumulator(reader.sampleRate)
            while (true) {
                val chunk = reader.next() ?: break
                out.append(chunk)
            }
            out.build().takeUnless { it.isEmpty() }
        } finally {
            reader.close()
        }
    }

    /** [id]'s recording chunk by chunk, for playback; null when there is none. */
    fun stream(id: Long): Stream? {
        val source = file(id)
        if (!source.isFile) return null
        return try {
            val input = DataInputStream(source.inputStream().buffered())
            val magic = ByteArray(SealedRecording.MAGIC.size).also(input::readFully)
            if (!magic.contentEquals(SealedRecording.MAGIC) || input.readByte() != SealedRecording.VERSION) {
                input.close()
                return null
            }
            val sampleRate = input.readInt()
            if (sampleRate <= 0) {
                input.close()
                return null
            }
            Stream(input, id, sampleRate, lock)
        } catch (e: IOException) {
            null
        }
    }

    /** Deletes [id]'s recording. */
    fun delete(id: Long) {
        val target = file(id)
        target.delete()
        File(dir, target.name + ".new").delete()
    }

    /** Deletes every recording. */
    fun deleteAll() {
        dir.listFiles().orEmpty().filter { it.isFile }.forEach { it.delete() }
    }

    /** Deletes every recording whose entry is not in [ids] - pruned with its entry, or left by a kill. */
    fun keepOnly(ids: Set<Long>) {
        dir.listFiles().orEmpty().filter { it.isFile }.forEach { file ->
            val id = file.name.takeIf { it.endsWith(SealedRecording.SUFFIX) }?.removeSuffix(SealedRecording.SUFFIX)?.toLongOrNull()
            if (id == null || id !in ids) file.delete()
        }
    }

    private fun file(id: Long): File = File(dir, "$id${SealedRecording.SUFFIX}")
}
