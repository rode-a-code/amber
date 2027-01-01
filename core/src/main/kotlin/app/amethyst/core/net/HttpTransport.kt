package app.amethyst.core.net

import java.io.InputStream
import java.io.InterruptedIOException
import java.util.concurrent.LinkedBlockingQueue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The minimum HTTP surface the engines need, as an interface.
 *
 * :core stays free of OkHttp (and of Android) so the whole engine layer can be built and
 * tested on a plain JVM. The app supplies an OkHttp-backed implementation; tests supply a fake.
 */
interface HttpTransport {
    suspend fun execute(request: HttpRequest): HttpResponse

    /**
     * Drops the connections kept idle for reuse, after the server did not answer
     * ([SecureChannel.answersWithin]): one pooled that died would else be tried first by the
     * next request. A transport that keeps none has nothing to do.
     */
    fun evictIdleConnections() {}
}

/**
 * A transport that can hand out a copy bound to one server key. Requests through the copy
 * fail - before any request byte is written - unless the TLS server presents exactly the key
 * whose SubjectPublicKeyInfo hashes to [spkiSha256Hex].
 */
interface PinnableTransport : HttpTransport {
    fun pinnedTo(host: String, spkiSha256Hex: String): HttpTransport
}

data class HttpRequest(
    val method: String,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val body: HttpBody? = null,
    val timeoutMs: Long = 60_000,
    /** Told how many bytes of the body have gone out, of how many - for the progress ring. */
    val onUpload: ((sent: Long, total: Long) -> Unit)? = null,
    /**
     * Told each piece of the answer as it arrives - a streamed reply, for the progress ring.
     * The whole body still comes back in the response.
     */
    val onReceive: ((ByteArray) -> Unit)? = null,
)

sealed interface HttpBody {
    class Bytes(val bytes: ByteArray, val contentType: String) : HttpBody
    class Multipart(val parts: List<MultipartPart>) : HttpBody

    /**
     * A body written as it is made - a recording on its way to the server while it is still
     * recorded - with no length known up front: chunked over HTTP/1.1, data frames over HTTP/2.
     * A thread-safe one-shot queue: [write] from whoever makes the chunks, [take] by the
     * transport's writer (blocking, until [close] or [abort]), [progress] telling how many
     * bytes left the transport so far and whether the last one did ([Progress.done]).
     *
     * [abort] wakes a writer waiting for a chunk that never comes: cancelling the call alone
     * does not, as the writer waits on this queue, not on a socket. So every end of the
     * request - its response, its failure, its cancellation - aborts the body; a writer that
     * already wrote the last chunk is done and notices nothing of it.
     */
    class Live(val contentType: String = "audio/ogg") : HttpBody {

        /** How far the body is out: [bytes] flushed by the transport, [done] once the last chunk was. */
        data class Progress(val bytes: Long, val done: Boolean)

        private object End
        private object Abort

        private val queue = LinkedBlockingQueue<Any>()

        @Volatile
        private var state = OPEN

        /** The writer took the end, or was aborted: nothing more will come out of [take]. */
        @Volatile
        private var ended = false

        private val out = MutableStateFlow(Progress(0, done = false))

        /** The last [Progress] the transport reported; the current one at once, the next as it comes. */
        val progress: StateFlow<Progress> get() = out

        val flushedBytes: Long get() = out.value.bytes

        /** The last chunk left the transport: the server has the whole body. */
        val flushed: Boolean get() = out.value.done

        val aborted: Boolean get() = state == ABORTED

        /**
         * [chunk] for the writer, handed over rather than copied. False - and the chunk dropped -
         * once the body is closed or aborted.
         */
        fun write(chunk: ByteArray): Boolean = synchronized(queue) {
            if (state != OPEN) {
                false
            } else {
                queue.add(chunk)
                true
            }
        }

        /** The last chunk was written: the writer sends what is queued and the body ends. Idempotent. */
        fun close() = synchronized(queue) {
            if (state == OPEN) {
                state = CLOSED
                queue.add(End)
            }
        }

        /**
         * The body is not to go on: what is still queued is dropped and the writer woken - it
         * throws from [take] - or, having taken the end already, left to finish. Idempotent; a
         * body that was closed may still be aborted while its writer is at work.
         */
        fun abort() = synchronized(queue) {
            if (state != ABORTED) {
                state = ABORTED
                queue.clear()
                queue.add(Abort)
            }
        }

        /**
         * The next chunk for the writer, blocking until there is one; null once the body was
         * closed and is empty - from then on [take] is not called again. Throws
         * [LiveBodyAbortedException] when the body was aborted.
         */
        internal fun take(): ByteArray? {
            if (ended) return null
            val item = try {
                queue.take()
            } catch (e: InterruptedException) {
                throw InterruptedIOException("interrupted while waiting for the body")
            }
            return when (item) {
                End -> {
                    ended = true
                    null
                }
                Abort -> {
                    ended = true
                    throw LiveBodyAbortedException()
                }
                else -> item as ByteArray
            }
        }

        /** The transport flushed [bytes] so far; [done] with the last chunk. */
        internal fun flushed(bytes: Long, done: Boolean) {
            out.value = Progress(bytes, done)
        }

        private companion object {
            const val OPEN = 0
            const val CLOSED = 1
            const val ABORTED = 2
        }
    }
}

/** A [HttpBody.Live] was aborted under its writer; the request fails with it. */
class LiveBodyAbortedException : java.io.IOException("the live body was aborted")

sealed interface MultipartPart {
    val name: String

    data class Field(override val name: String, val value: String) : MultipartPart

    class FilePart(
        override val name: String,
        val fileName: String,
        val contentType: String,
        val bytes: ByteArray,
    ) : MultipartPart

    /**
     * A file too large for one array - the WAV of a long recording, read through
     * [app.amethyst.core.audio.PcmAudio.wavStream]: [length] bytes, opened afresh each time the
     * body is written, as a transport does when it sends the request again on a fresh connection.
     */
    class StreamPart(
        override val name: String,
        val fileName: String,
        val contentType: String,
        val length: Long,
        val open: () -> InputStream,
    ) : MultipartPart
}

class HttpResponse(
    val code: Int,
    val body: ByteArray,
    val headers: Map<String, String> = emptyMap(),
) {
    val isSuccessful: Boolean get() = code in 200..299

    fun bodyAsText(): String = body.decodeToString()

    /** Header lookup ignoring case; OkHttp reports names in lowercase. */
    fun header(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
}
