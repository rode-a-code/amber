package app.amethyst.core.net

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CertificatePinner
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import okio.BufferedSink
import okio.ForwardingSink
import okio.buffer
import java.io.IOException
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The real HTTP implementation of [HttpTransport].
 *
 * It lives in :core rather than in the Android module on purpose: OkHttp is an ordinary JVM
 * library, so keeping it here means the actual network path - multipart assembly, headers,
 * response handling - is covered by tests that run without a device. A transport that only
 * existed in :app would be the one piece nothing could verify.
 */
class OkHttpTransport(
    client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        // A 307/308 would replay the recording to wherever the server points, https to http
        // included. Speech and cleanup endpoints do not redirect; a wrong address should fail.
        .followRedirects(false)
        .followSslRedirects(false)
        .build(),
) : PinnableTransport {

    /** Whatever client is passed in: plain http to the internet stays refused. */
    internal val client: OkHttpClient =
        if (client.networkInterceptors.any { it is CleartextGuard }) client else client.newBuilder().guardCleartext().build()

    /**
     * A live body has no read timeout of its own: it can take a long recording while being made,
     * and its answer may come long after - [app.amethyst.core.engine.LiveDictation] waits for
     * the answer under its own deadline.
     */
    private val liveClient: OkHttpClient by lazy { client.newBuilder().readTimeout(0, TimeUnit.MILLISECONDS).build() }

    /**
     * A client for model downloads that shares this one's connection pool and threads. Its
     * own timeouts, and redirects followed: the model hosts hand a download on to their CDN -
     * which is no recording replayed elsewhere, only a GET. The cleartext guard comes along,
     * so plain http to the internet stays refused on every hop.
     */
    fun downloadClient(): OkHttpClient = client.newBuilder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    /** See [HttpTransport.evictIdleConnections]: this client's pool, its own when pinned ([pinnedTo]). */
    override fun evictIdleConnections() {
        client.connectionPool.evictAll()
    }

    /** One pinned copy per host, replaced when the pinned key changes. */
    private val pinned = ConcurrentHashMap<String, Pair<String, OkHttpTransport>>()

    /**
     * OkHttp pins by the base64 SHA-256 of the SubjectPublicKeyInfo - the same hash Tinfoil's
     * attestation endorses, only hex-encoded there. The copy gets its own connection pool, so
     * no connection opened without the pin can ever be reused for a pinned request.
     *
     * Copies are kept and reused: a chunked dictation sends several requests in a row, and a
     * fresh client each time would mean a fresh TLS handshake, pool and threads per chunk.
     */
    override fun pinnedTo(host: String, spkiSha256Hex: String): HttpTransport {
        val key = spkiSha256Hex.trim().lowercase()
        pinned[host]?.let { (pinnedKey, transport) -> if (pinnedKey == key) return transport }
        val pin = "sha256/" + Base64.getEncoder().encodeToString(hexToBytes(key))
        val transport = OkHttpTransport(
            client.newBuilder()
                .connectionPool(ConnectionPool())
                .certificatePinner(CertificatePinner.Builder().add(host, pin).build())
                // A redirect would replay the body to another address, outside the pin.
                .followRedirects(false)
                .followSslRedirects(false)
                .build(),
        )
        pinned[host] = key to transport
        return transport
    }

    /**
     * Runs the call asynchronously so a cancelled coroutine cancels it - a stopped dictation
     * stops uploading, and a caller's timeout really ends the request - and bounds the whole
     * call by [HttpRequest.timeoutMs].
     *
     * A [HttpBody.Live] is bounded by nothing here: the body ends when its owner closes it,
     * however long the recording runs, and the owner gives up on the answer itself. Its queue
     * is aborted on every end of the call - a writer blocked on it would else never return.
     */
    override suspend fun execute(request: HttpRequest): HttpResponse {
        val live = request.body as? HttpBody.Live
        val call = clientFor(request).newCall(toOkRequest(request))
        if (live == null) call.timeout().timeout(request.timeoutMs, TimeUnit.MILLISECONDS)
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation {
                call.cancel()
                live?.abort()
            }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        live?.abort()
                        continuation.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val result = runCatching {
                            response.use {
                                HttpResponse(
                                    code = it.code,
                                    // Only an answer's pieces are passed on as they come: an error's
                                    // body is no answer that has begun ([ChatCleanup]'s second try).
                                    body = it.body?.let { b -> boundedBytes(b, request.onReceive.takeIf { _ -> it.isSuccessful }) } ?: ByteArray(0),
                                    headers = it.headers.toMultimap().mapValues { h -> h.value.joinToString(", ") },
                                )
                            }
                        }
                        // The answer is in: a writer still at the body - the server refused before
                        // the recording ended - is woken and let go.
                        live?.abort()
                        result.fold(continuation::resume, continuation::resumeWithException)
                    }
                },
            )
        }
    }

    /**
     * A server answers a long recording only once it has recognized all of it, and sends no
     * byte meanwhile: the client's read timeout would end that wait long before the request's
     * own limit - five minutes of audio on a PC's CPU take longer than two. A request allowed
     * more than the read timeout may wait silently for as long as it is allowed; the call
     * timeout still bounds it. Same pool and threads, only the timeout differs. A live body has
     * no read timeout at all: the caller waits for the answer under its own deadline.
     */
    internal fun clientFor(request: HttpRequest): OkHttpClient = when {
        request.body is HttpBody.Live -> liveClient
        request.timeoutMs <= client.readTimeoutMillis -> client
        else -> client.newBuilder().readTimeout(request.timeoutMs, TimeUnit.MILLISECONDS).build()
    }

    /**
     * The body, refused beyond [MAX_RESPONSE_BYTES]: a transcript or a cleanup reply is a few
     * kilobytes, and an endless answer from a broken or hostile server must not run the
     * process - which also hosts the accessibility service - out of memory.
     */
    private fun boundedBytes(body: okhttp3.ResponseBody, onReceive: ((ByteArray) -> Unit)?): ByteArray {
        val source = body.source()
        if (onReceive == null) {
            if (source.request(MAX_RESPONSE_BYTES + 1)) throw tooLarge()
            return source.buffer.readByteArray()
        }
        // Piece by piece as it arrives, each passed on: a streamed reply.
        val whole = Buffer()
        val piece = Buffer()
        while (source.read(piece, PIECE_BYTES) != -1L) {
            if (whole.size + piece.size > MAX_RESPONSE_BYTES) throw tooLarge()
            val bytes = piece.readByteArray()
            onReceive(bytes)
            whole.write(bytes)
        }
        return whole.readByteArray()
    }

    private fun tooLarge() = IOException("response larger than ${MAX_RESPONSE_BYTES shr 20} MiB")

    private fun toOkRequest(request: HttpRequest): Request {
        val body = when (val b = request.body) {
            null -> null
            is HttpBody.Bytes -> b.bytes.toRequestBody(b.contentType.toMediaType())
            is HttpBody.Live -> liveBody(b)
            is HttpBody.Multipart -> MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .apply {
                    b.parts.forEach { part ->
                        when (part) {
                            is MultipartPart.Field -> addFormDataPart(part.name, part.value)
                            is MultipartPart.FilePart -> addFormDataPart(
                                part.name,
                                part.fileName,
                                part.bytes.toRequestBody(part.contentType.toMediaType()),
                            )
                            // An hour of recording is 115 MB: streamed from where it lies, never one array.
                            is MultipartPart.StreamPart -> addFormDataPart(
                                part.name,
                                part.fileName,
                                object : RequestBody() {
                                    override fun contentType() = part.contentType.toMediaType()

                                    override fun contentLength() = part.length

                                    override fun writeTo(sink: BufferedSink) {
                                        part.open().use { it.copyTo(sink.outputStream()) }
                                    }
                                },
                            )
                        }
                    }
                }
                .build()
        }

        // A live body reports its own progress; nothing counts it.
        val counted = body?.let { b -> request.onUpload?.takeIf { b !is LiveBody }?.let { CountingBody(b, it) } } ?: body
        return Request.Builder()
            .url(request.url)
            .method(request.method, counted)
            .apply { request.headers.forEach { (name, value) -> header(name, value) } }
            .build()
    }

    /**
     * [body] as [HttpBody.Live]'s writer: every chunk flushed as it comes, so the server has
     * it while the recording goes on, and [HttpBody.Live.progress] told of each. No length
     * (chunked, or HTTP/2 data frames); one shot - never retried on a fresh connection, where
     * a second write would begin the stream again - and a second [writeTo] anyway is refused.
     */
    private class LiveBody(private val body: HttpBody.Live) : RequestBody() {
        private val written = AtomicBoolean(false)

        override fun contentType() = body.contentType.toMediaType()

        override fun contentLength() = -1L

        override fun isOneShot() = true

        override fun writeTo(sink: BufferedSink) {
            if (!written.compareAndSet(false, true)) throw IOException("a live body is written once")
            var flushed = 0L
            while (true) {
                val chunk = body.take() ?: break
                sink.write(chunk)
                sink.flush()
                flushed += chunk.size
                body.flushed(flushed, done = false)
            }
            sink.flush()
            body.flushed(flushed, done = true)
        }
    }

    private fun liveBody(body: HttpBody.Live): RequestBody = LiveBody(body)

    /**
     * [body] as it is, telling [onUpload] the bytes written so far. A retried request writes
     * the body again, and the count starts again with it.
     */
    private class CountingBody(private val body: RequestBody, private val onUpload: (Long, Long) -> Unit) : RequestBody() {
        override fun contentType() = body.contentType()

        override fun contentLength() = body.contentLength()

        override fun writeTo(sink: BufferedSink) {
            val total = contentLength()
            var sent = 0L
            val counting = object : ForwardingSink(sink) {
                // Okio hands a large body over in one write; in steps, the ring moves with it.
                override fun write(source: Buffer, byteCount: Long) {
                    var left = byteCount
                    while (left > 0) {
                        val step = minOf(left, PIECE_BYTES)
                        super.write(source, step)
                        left -= step
                        sent += step
                        // The whole body is reported only once it left OkHttp's buffer (below):
                        // the wait for an answer starts there.
                        if (total <= 0 || sent < total) onUpload(sent, total)
                    }
                }
            }.buffer()
            body.writeTo(counting)
            counting.flush()
            sink.flush()
            if (total > 0) onUpload(sent, total)
        }
    }

    private companion object {
        /** Far beyond any transcript or cleanup reply; see [boundedBytes]. */
        const val MAX_RESPONSE_BYTES = 8L shl 20

        /** How much of a streamed reply is read at a time. */
        const val PIECE_BYTES = 8_192L

        fun hexToBytes(hex: String): ByteArray {
            val clean = hex.trim().lowercase()
            require(clean.length == 64 && clean.all { it in '0'..'9' || it in 'a'..'f' }) {
                "expected a SHA-256 as 64 hex characters, got \"$hex\""
            }
            return ByteArray(32) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        }
    }
}
