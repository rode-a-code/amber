package app.amethyst.core

import app.amethyst.core.audio.PcmAudio
import app.amethyst.core.engine.EngineCapabilities
import app.amethyst.core.engine.NotSentException
import app.amethyst.core.engine.OpenAiCompatibleEngine
import app.amethyst.core.engine.Problem
import app.amethyst.core.engine.SttFailure
import app.amethyst.core.engine.TranscribeOptions
import app.amethyst.core.net.HttpBody
import app.amethyst.core.net.HttpRequest
import app.amethyst.core.net.HttpResponse
import app.amethyst.core.net.CleartextRefusedException
import app.amethyst.core.net.HttpTransport
import app.amethyst.core.net.OkHttpTransport
import app.amethyst.core.net.SecureChannel
import app.amethyst.core.privacy.TrustLevel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.BufferedReader
import java.io.Closeable
import java.io.IOException
import java.io.InputStreamReader
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.UnknownHostException
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import kotlin.concurrent.thread
import okhttp3.Dns
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The user's own server is asked whether it is there before a recording goes to it: a HEAD to
 * the API root with two seconds for any answer, then the recording over that connection - or
 * the phone's model, with nothing sent. Through a fake with a virtual clock, and through real
 * OkHttp on this machine.
 */
class OwnServerProbeTest {

    private val own = "https://nas.ts.net/v1"

    private val audio = PcmAudio(ShortArray(1_600))

    private fun engine(transport: HttpTransport, baseUrl: String = own) = OpenAiCompatibleEngine(
        id = "own",
        displayName = "Own server",
        baseUrl = baseUrl,
        modelId = "whisper-large-v3-turbo",
        transport = transport,
        apiKeyProvider = { "secret" },
        capabilities = EngineCapabilities(TrustLevel.CLOUD, needsApiKey = true),
    )

    /** Answers the HEAD as [head] says; the recording with "ok", [postMs] later. */
    private class Server(private val head: suspend (HttpRequest) -> HttpResponse, private val postMs: Long = 0) : HttpTransport {
        val methods = mutableListOf<String>()
        val timeouts = mutableListOf<Long>()
        var evictions = 0

        override suspend fun execute(request: HttpRequest): HttpResponse {
            methods += request.method
            timeouts += request.timeoutMs
            if (request.method == "HEAD") return head(request)
            if (postMs > 0) delay(postMs)
            return HttpResponse(200, """{"text":"ok"}""".encodeToByteArray())
        }

        override fun evictIdleConnections() {
            evictions++
        }
    }

    private fun rootOf(failure: Throwable?): Throwable? = generateSequence(failure) { it.cause }.lastOrNull()

    /** The HEAD as a transport ends it at its limit: no answer in time. */
    private suspend fun timedOutHead(request: HttpRequest): HttpResponse = throw InterruptedIOException("timeout")

    @Test
    fun `no answer within the limit - nothing is sent, the phone takes the recording`() = runTest {
        val server = Server(head = ::timedOutHead)
        val failure = assertIs<SttFailure>(engine(server).transcribe(audio, TranscribeOptions()).exceptionOrNull())
        assertIs<Problem.NoConnection>(failure.problem)
        assertTrue(rootOf(failure) is NotSentException, "nothing of the recording went out")
        assertTrue(failure.worthAnotherEngine, "the fallback runs")
        assertFalse(failure.recordingMayHaveLeft, "the voice stayed on the phone")
        assertEquals(listOf("HEAD"), server.methods, "nothing but the HEAD")
        assertEquals(listOf(OpenAiCompatibleEngine.PRIVATE_CONNECT_LIMIT_MS), server.timeouts, "the HEAD carries the limit too")
        assertEquals(1, server.evictions, "the idle connections are dropped")
    }

    @Test
    fun `a HEAD that never answers is given up a little after its limit, on the clock, and the pool dropped`() = runTest {
        // The transport ends nothing itself: the channel's wait does, on the dispatcher it is
        // given - a little after the limit, so a client that ends the call at the limit goes first.
        val server = Server(head = { delay(Long.MAX_VALUE); HttpResponse(200, ByteArray(0)) })
        val channel = SecureChannel(own, "Own server", server, null, TrustLevel.CLOUD, realTime = coroutineContext[CoroutineDispatcher]!!)
        val asked = async { channel.answersWithin(own, 2_000) }
        runCurrent()
        assertEquals(listOf("HEAD"), server.methods)
        advanceTimeBy(2_249)
        runCurrent()
        assertTrue(asked.isActive, "not before the limit and the grace")
        advanceTimeBy(1)
        runCurrent()
        val failure = assertIs<SttFailure>(asked.await().exceptionOrNull())
        assertIs<Problem.NoConnection>(failure.problem)
        assertTrue(rootOf(failure) is NotSentException)
        assertEquals(2_250, currentTime, "two seconds and the grace")
        assertEquals(1, server.evictions, "the idle connections are dropped")
        assertTrue(server.methods.none { it == "POST" })
    }

    @Test
    fun `any answer lets the recording go, under the limits a public provider has`() = runTest {
        // A 500 to the HEAD is an answer too: the server is there; what it makes of the
        // recording is the request's business, in its own time.
        val server = Server(head = { HttpResponse(500, ByteArray(0)) }, postMs = 5_000)
        val started = currentTime
        assertEquals("ok", engine(server).transcribe(audio, TranscribeOptions()).getOrThrow().text)
        assertEquals(listOf("HEAD", "POST"), server.methods)
        assertEquals(
            listOf(OpenAiCompatibleEngine.PRIVATE_CONNECT_LIMIT_MS, OpenAiCompatibleEngine.requestTimeoutMs(audio.durationMs)),
            server.timeouts,
        )
        assertEquals(started + 5_000, currentTime, "the slow transcription was waited for")
        assertEquals(0, server.evictions)
    }

    @Test
    fun `a public provider is asked for no sign first`() = runTest {
        val server = Server(head = { delay(Long.MAX_VALUE); HttpResponse(200, ByteArray(0)) })
        assertEquals("ok", engine(server, "https://api.groq.com/openai/v1").transcribe(audio, TranscribeOptions()).getOrThrow().text)
        assertEquals(listOf("POST"), server.methods)
        assertEquals(listOf(OpenAiCompatibleEngine.requestTimeoutMs(audio.durationMs)), server.timeouts, "the client's own limits, as before")
        assertEquals(0, currentTime)
    }

    @Test
    fun `a server that cannot be connected to fails as not sent, its pool dropped`() = runTest {
        val server = Server(head = { throw java.net.ConnectException("connection refused") })
        val failure = assertIs<SttFailure>(engine(server).transcribe(audio, TranscribeOptions()).exceptionOrNull())
        assertIs<Problem.NoConnection>(failure.problem)
        assertTrue(rootOf(failure) is NotSentException, "why, for the log: ${failure.technical}")
        assertTrue(failure.technical.contains("ConnectException"), failure.technical)
        assertTrue(failure.worthAnotherEngine)
        assertEquals(listOf("HEAD"), server.methods)
        assertEquals(1, server.evictions)
    }

    @Test
    fun `plain http refused stays a setting to fix, not an outage`() = runTest {
        val server = Server(head = { throw CleartextRefusedException("http://example.com/v1") })
        val failure = assertIs<SttFailure>(engine(server).transcribe(audio, TranscribeOptions()).exceptionOrNull())
        assertEquals(Problem.UnencryptedRefused, failure.problem)
        assertFalse(failure.worthAnotherEngine, "the phone's model would hide a setting the user has to fix")
        assertEquals(0, server.evictions)
    }

    @Test
    fun `a cancel during the HEAD stays a cancel`() = runTest {
        // The HEAD is in flight - it went out on the real-time dispatcher - when the user cancels.
        val arrived = CompletableDeferred<Unit>()
        val server = Server(head = { arrived.complete(Unit); delay(Long.MAX_VALUE); HttpResponse(200, ByteArray(0)) })
        val sent = async { engine(server).transcribe(audio, TranscribeOptions()) }
        arrived.await()
        assertEquals(listOf("HEAD"), server.methods)
        sent.cancel()
        assertFailsWith<CancellationException> { sent.await() }
        assertEquals(0, server.evictions, "a cancel is no outage: the pool is left alone")
        assertEquals(0, currentTime, "no two seconds were waited")
    }

    /** Connects only once closed, as a socket to a host that is down; a timeout of its own, as a client's. */
    private class HangingSocket : Socket() {
        private val closed = CountDownLatch(1)

        override fun connect(endpoint: SocketAddress?, timeout: Int) {
            if (!closed.await(timeout.toLong(), TimeUnit.MILLISECONDS)) throw SocketTimeoutException("connect timed out")
        }

        override fun close() {
            closed.countDown()
        }
    }

    private fun hangingClient() = okhttp3.OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .socketFactory(object : SocketFactory() {
            override fun createSocket() = HangingSocket()
            override fun createSocket(host: String, port: Int): Socket = HangingSocket()
            override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket = HangingSocket()
            override fun createSocket(host: InetAddress, port: Int): Socket = HangingSocket()
            override fun createSocket(address: InetAddress, port: Int, localHost: InetAddress, localPort: Int): Socket = HangingSocket()
        })
        .build()

    private fun elapsedSince(nanos: Long) = (System.nanoTime() - nanos) / 1_000_000

    @Test
    fun `a DNS lookup that blocks is not waited out beyond the limit`() = runBlocking {
        // OkHttp's call timeout ends no lookup that blocks: six seconds here. The HEAD's
        // wait is kept on real time all the same.
        val slowDns = okhttp3.OkHttpClient.Builder()
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    Thread.sleep(6_000)
                    throw UnknownHostException(hostname)
                }
            })
            .build()
        val transport = OkHttpTransport(slowDns)
        val sleeping = "http://nas.ts.net:8790/v1"
        val channel = SecureChannel(sleeping, "Own server", transport, null, TrustLevel.CLOUD)
        val started = System.nanoTime()
        val failure = channel.answersWithin(sleeping, 2_000).exceptionOrNull()
        assertIs<SttFailure>(failure)
        assertTrue(rootOf(failure) is NotSentException)
        val elapsed = elapsedSince(started)
        assertTrue(elapsed in 1_900..4_500, "at the limit, not after the lookup: $elapsed ms")
        assertEquals(0, transport.client.connectionPool.connectionCount(), "nothing is kept for reuse")
    }

    @Test
    fun `a connect that hangs through real OkHttp is given up at the limit`() = runBlocking {
        val transport = OkHttpTransport(hangingClient())
        val unreachable = "https://192.168.1.1/v1"
        val channel = SecureChannel(unreachable, "Own server", transport, null, TrustLevel.CLOUD)
        val started = System.nanoTime()
        val failure = channel.answersWithin(unreachable, 300).exceptionOrNull()
        assertIs<SttFailure>(failure)
        assertTrue(rootOf(failure) is NotSentException)
        val elapsed = elapsedSince(started)
        assertTrue(elapsed >= 250, "not before the limit: $elapsed ms")
        assertTrue(elapsed < 3_000, "far before the client's own connect timeout: $elapsed ms")
        assertEquals(0, transport.client.connectionPool.connectionCount(), "nothing is kept for reuse")
    }

    /**
     * Answers each connection as [replies] says in order: the text written back, then the
     * socket closed - a keep-alive the client may still hold for reuse; or null for a socket
     * that is held open without an answer until the client lets go. Records the request lines.
     */
    private class RawServer(private val replies: List<String?>) : Closeable {
        private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val requests = CopyOnWriteArrayList<String>()

        init {
            thread(isDaemon = true, name = "raw-server") {
                while (true) {
                    val socket = try { server.accept() } catch (e: IOException) { break }
                    socket.use { served ->
                        served.soTimeout = 15_000
                        val input = BufferedReader(InputStreamReader(served.getInputStream(), Charsets.ISO_8859_1))
                        val line = input.readLine() ?: return@use
                        requests += line
                        var header = input.readLine() ?: return@use
                        while (header.isNotEmpty()) header = input.readLine() ?: return@use
                        val reply = replies.getOrNull(requests.size - 1)
                        if (reply == null) {
                            // No answer: held until the client gives up and closes it.
                            while (input.read() != -1) Unit
                        } else {
                            served.getOutputStream().apply { write(reply.toByteArray()); flush() }
                            // Closed at once: a keep-alive the client may still hold for reuse.
                        }
                    }
                }
            }
        }

        val port: Int get() = server.localPort

        override fun close() = server.close()
    }

    private val okHead = "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n"
    private val okPost = "HTTP/1.1 200 OK\r\nContent-Length: 13\r\n\r\n{\"text\":\"ok\"}"

    private fun postTo(root: String) = HttpRequest(
        method = "POST",
        url = "$root/audio/transcriptions",
        body = HttpBody.Bytes(ByteArray(0), "application/octet-stream"),
    )

    @Test
    fun `a pooled connection that died after the warm-up is replaced before the recording`() = runBlocking {
        // The warm-up's connection is closed by the server while the client holds it for
        // reuse: the HEAD over it fails quietly, goes again on a fresh one, and the recording
        // follows.
        RawServer(replies = listOf(okHead, okHead, okPost)).use { server ->
            val root = "http://127.0.0.1:${server.port}/v1"
            val transport = OkHttpTransport()
            val channel = SecureChannel(root, "Own server", transport, null, TrustLevel.CLOUD)
            assertTrue(channel.warmUp(root))
            assertEquals(1, transport.client.connectionPool.connectionCount(), "kept for reuse")
            Thread.sleep(100)
            assertTrue(channel.answersWithin(root, 2_000).isSuccess, "the dead pooled connection was replaced")
            assertEquals(200, channel.send(postTo(root)).getOrThrow().response.code)
            assertEquals(3, server.requests.size)
        }
    }

    @Test
    fun `a server that stops answering after the warm-up fails as not sent, its pool dropped`() = runBlocking {
        RawServer(replies = listOf(okHead, null)).use { server ->
            val root = "http://127.0.0.1:${server.port}/v1"
            val transport = OkHttpTransport()
            val channel = SecureChannel(root, "Own server", transport, null, TrustLevel.CLOUD)
            assertTrue(channel.warmUp(root))
            Thread.sleep(100)
            val started = System.nanoTime()
            val failure = channel.answersWithin(root, 2_000).exceptionOrNull()
            assertIs<SttFailure>(failure)
            assertTrue(rootOf(failure) is NotSentException)
            assertTrue(elapsedSince(started) in 1_900..5_000, "at the limit: ${elapsedSince(started)} ms")
            assertEquals(0, transport.client.connectionPool.connectionCount(), "nothing is kept for reuse")
            assertEquals(2, server.requests.size)
        }
    }
}
