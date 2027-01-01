package app.amethyst.engine

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import app.amethyst.core.audio.OggOpusWriter
import app.amethyst.core.audio.StreamingEncoder
import java.io.IOException
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Ogg Opus as the recording is made, for the live path ([app.amethyst.core.engine.LiveDictation]):
 * Android's own Opus encoder (MediaCodec, Android 10), mono, 24 kbit/s, the encoder's 20 ms
 * packets, ten to an Ogg page - each page handed to the sink as it is finished, so the
 * recording is on its way while the user speaks ([OggOpusWriter]).
 *
 * The frames come in on the capture thread - [feed] is an array handed over and a queue, nothing
 * else - and are encoded on a thread of this encoder's own. The identification header is
 * whatever the codec announces (csd-0); some devices wrap it, so the OpusHead signature is
 * looked for in the buffer. Whatever fails - no codec, a codec that fails, no header - fails the
 * stream quietly ([finish] false): the recording goes up whole instead.
 */
class LiveOpusEncoder(private val sink: (ByteArray) -> Unit) : StreamingEncoder {

    private object End
    private object Abort

    /** Chunks of 16-bit little-endian mono, then [End]; [Abort] drops whatever is still in it. */
    private val queue = LinkedBlockingQueue<Any>()

    @Volatile
    private var failed = false

    @Volatile
    private var ended = false

    private var worker: Thread? = null
    private val started = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    override fun start(sampleRate: Int): Boolean {
        if (!available() || sampleRate !in SAMPLE_RATES || !started.compareAndSet(false, true)) return false
        worker = thread(name = "opus-live") { encode(sampleRate) }
        return true
    }

    override fun feed(pcm: ShortArray, count: Int) {
        if (count <= 0 || closed.get() || failed) return
        if (queue.size >= MAX_QUEUED_CHUNKS) {
            failed = true
            queue.clear()
            return
        }
        queue.add(pcm.copyOf(count))
    }

    override fun finish(): Boolean {
        if (!started.get() || closed.get() || failed) return false
        queue.add(End)
        return awaitWorker() && !failed && !closed.get()
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            queue.clear()
            queue.add(Abort)
        }
    }

    /** Lets the worker end what it has in hand; false when it does not within [FINISH_TIMEOUT_MS]. */
    private fun awaitWorker(): Boolean {
        val thread = worker ?: return false
        thread.join(FINISH_TIMEOUT_MS)
        return !thread.isAlive
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun encode(sampleRate: Int) {
        if (closed.get() || failed) return
        var codec: MediaCodec? = null
        var writer: OggOpusWriter? = null
        try {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, sampleRate, 1).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
            }
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var fed = 0L
            var inputDone = false
            var outputDone = false
            // The chunk being fed to the codec: a buffer takes part of one.
            var pending: ShortArray? = null
            var pendingAt = 0
            while (!outputDone) {
                if (closed.get() || failed) return
                val nothingQueued = (pending == null || pendingAt >= pending.size) && queue.peek() == null
                // Input: the next free buffer filled from the queue, in whole samples; once the
                // end is in sight, the last data goes without a flag and an empty buffer ends it.
                if (!inputDone && (!nothingQueued || ended)) {
                    val index = codec.dequeueInputBuffer(WAIT_US)
                    if (index >= 0) {
                        val buffer = codec.getInputBuffer(index) ?: throw IOException("the Opus encoder has no input buffer")
                        buffer.clear()
                        val samples = buffer.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                        var count = 0
                        while (samples.remaining() > 0) {
                            val chunk = pending
                            if (chunk == null || pendingAt >= chunk.size) {
                                when (val item = queue.poll()) {
                                    End -> { ended = true; break }
                                    Abort -> return
                                    null -> break
                                    else -> { pending = item as ShortArray; pendingAt = 0 }
                                }
                            }
                            val take = minOf(samples.remaining(), pending!!.size - pendingAt)
                            samples.put(pending, pendingAt, take)
                            pendingAt += take
                            count += take
                        }
                        val timeUs = fed * 1_000_000L / sampleRate
                        fed += count
                        inputDone = ended && count == 0
                        codec.queueInputBuffer(index, 0, count * 2, timeUs, if (inputDone) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                    }
                }
                // Everything that is ready; with nothing to feed, a short wait for it.
                val wait = inputDone || (nothingQueued && !ended)
                while (!outputDone) {
                    if (closed.get() || failed) return
                    val index = codec.dequeueOutputBuffer(info, if (wait) WAIT_US else 0)
                    if (index == MediaCodec.INFO_TRY_AGAIN_LATER) break
                    if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        // The format carries the Opus header (csd-0) the stream starts with.
                        writer = OggOpusWriter(opusHead(codec.outputFormat), sink)
                        continue
                    }
                    if (index < 0) continue
                    val buffer = codec.getOutputBuffer(index) ?: throw IOException("the Opus encoder has no output buffer")
                    val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (!config && info.size > 0) {
                        val page = writer ?: throw IOException("the Opus encoder announced no identification header")
                        val packet = ByteArray(info.size)
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        buffer.get(packet)
                        page.packet(packet)
                    }
                    codec.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                }
            }
            if (closed.get() || failed) return
            writer?.finish()
        } catch (e: Exception) {
            failed = true
            queue.clear()
            Log.w(TAG, "live Opus encoding failed, the recording goes up whole", e)
        } finally {
            queue.clear()
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
        }
    }

    /**
     * The identification header the codec announced: csd-0, from the OpusHead signature on -
     * some devices wrap it. Never found: no stream.
     */
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun opusHead(format: MediaFormat): ByteArray {
        val csd = format.getByteBuffer("csd-0") ?: throw IOException("the Opus encoder announced no csd-0")
        val bytes = ByteArray(csd.remaining())
        csd.duplicate().get(bytes)
        val at = bytes.indexOf(OPUS_HEAD)
        if (at < 0 || at + OPUS_HEAD_BYTES > bytes.size) throw IOException("csd-0 is no Opus identification header")
        return bytes.copyOfRange(at, at + OPUS_HEAD_BYTES)
    }

    private fun ByteArray.indexOf(ascii: String): Int {
        for (at in 0..size - ascii.length) {
            if (ascii.indices.all { this[at + it] == ascii[it].code.toByte() }) return at
        }
        return -1
    }

    companion object {
        private const val TAG = "Embersay"

        /** As the whole recording's upload ([OpusEncoder]): under a tenth of the WAV, plenty for speech. */
        private const val BIT_RATE = 24_000

        /** The input rates Android's Opus encoder takes; capture records 16 kHz. */
        private val SAMPLE_RATES = setOf(8_000, 12_000, 16_000, 24_000, 48_000)

        private const val WAIT_US = 10_000L

        /** Chunks queued for the worker at most: ten seconds at 20 ms frames - past that a codec is hung. */
        private const val MAX_QUEUED_CHUNKS = 500

        /** The last packets and the codec's release: a moment; past this, the stream is given up. */
        private const val FINISH_TIMEOUT_MS = 5_000L

        private const val OPUS_HEAD = "OpusHead"

        /** An Opus identification header is exactly this long (RFC 7845); csd-0 may wrap more. */
        private const val OPUS_HEAD_BYTES = 19

        /** Android's Opus encoder, and so the live path: there from Android 10. */
        fun available(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
    }
}
