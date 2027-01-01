package app.amethyst.core.engine

import app.amethyst.core.audio.StreamingEncoder
import app.amethyst.core.net.HttpBody
import app.amethyst.core.net.HttpRequest
import app.amethyst.core.net.HttpResponse
import app.amethyst.core.net.HttpTransport
import app.amethyst.core.net.LiveBodyAbortedException
import app.amethyst.core.privacy.TrustLevel
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * A recording on its way to the server while it is made: what comes of [LiveDictation.finish]
 * for each way the request can go, through a transport that behaves as OkHttp does with a live
 * body - a writer thread draining the queue as it fills, reporting every chunk. Real time with
 * short limits: the writer and the encoder run on threads of their own, which virtual time
 * would race.
 */
class LiveDictationTest {

    private val audioMs = 30_000L
    private val deadlineMs = 1_500L

    /** Each frame one "page" to the sink, the stream's end another; [fails] lets the encoder fail along the way. */
    private class FakeEncoder(
        private val sink: (ByteArray) -> Unit,
        private val fails: Boolean = false,
        private val starts: Boolean = true,
        private val finishDelayMs: Long = 0,
    ) : StreamingEncoder {
        var closed = false
        val frames = mutableListOf<ShortArray>()

        override fun start(sampleRate: Int): Boolean {
            sink("head".encodeToByteArray())
            return starts
        }

        override fun feed(pcm: ShortArray, count: Int) {
            frames += pcm
            sink(byteArrayOf(frames.size.toByte()))
        }

        override fun finish(): Boolean {
            if (finishDelayMs > 0) Thread.sleep(finishDelayMs)
            sink("end".encodeToByteArray())
            return !fails
        }

        override fun close() {
            closed = true
        }
    }

    /**
     * The transport with a live body: a writer thread takes the chunks as they come, flushes
     * and reports each, and ends the body at its close - then the server's [reply]. With
     * [stalls] the writer goes silent after the first chunk until the request is cancelled.
     */
    private class Wire(private val stalls: Boolean = false, private val early: Boolean = false, private val reply: suspend () -> HttpResponse) : HttpTransport {
        val chunks = CopyOnWriteArrayList<ByteArray>()
        val requests = CopyOnWriteArrayList<HttpRequest>()
        var evictions = 0

        override suspend fun execute(request: HttpRequest): HttpResponse {
            requests += request
            val body = request.body as HttpBody.Live
            // Refused before the recording ended, as over HTTP/2: the answer comes while the
            // body is still open and its writer waits.
            if (early) return reply()
            withContext(Dispatchers.Default) {
                var flushed = 0L
                while (true) {
                    val chunk = try {
                        body.take()
                    } catch (e: LiveBodyAbortedException) {
                        break
                    } ?: break
                    chunks += chunk
                    flushed += chunk.size
                    body.flushed(flushed, done = false)
                    if (stalls) awaitCancellation()
                }
                body.flushed(flushed, done = true)
            }
            return reply()
        }

        override fun evictIdleConnections() {
            evictions++
        }
    }

    /** The live path with its pieces wired to [wire] and an encoder made by [encoder]. */
    private fun CoroutineScope.livePath(
        wire: Wire,
        probe: suspend () -> Result<Unit> = { Result.success(Unit) },
        stallMs: Long = LiveDictation.STALL_MS,
        encoder: ((ByteArray) -> Unit) -> StreamingEncoder = { FakeEncoder(it) },
        onNoAnswer: (Long, Long) -> Unit = { _, _ -> },
        clock: () -> Long = { 0L },
    ): LiveDictation = LiveDictation(
        service = SERVICE,
        request = { body ->
            OpenAiCompatibleEngine("own", SERVICE, OWN, "parakeet", wire, apiKeyProvider = { "secret" }, capabilities = EngineCapabilities(TrustLevel.CLOUD, needsApiKey = true))
                .transcribeLive(body, parts = true)
        },
        probe = probe,
        encoderFactory = encoder,
        sampleRate = 16_000,
        scope = this,
        evict = wire::evictIdleConnections,
        onNoAnswer = onNoAnswer,
        stallMs = stallMs,
        clock = clock,
    )

    private suspend fun LiveDictation.speak(frames: Int) {
        repeat(frames) { feed(ShortArray(320) { it.toShort() }, 320) }
    }

    @Test
    fun `the server's answer is the dictation's text, timed from the stop, the request the live route`() = runBlocking<Unit> {
        val wire = Wire { delay(300); HttpResponse(200, """{"text":"live text","language":"de"}""".encodeToByteArray()) }
        var probes = 0
        val live = livePath(wire, probe = { probes++; Result.success(Unit) }, clock = System::currentTimeMillis)
        assertTrue(live.start())
        delay(100)
        live.speak(30)
        val transcript = assertNotNull(live.finish(audioMs, deadlineMs)?.getOrNull())

        assertEquals("live text", transcript.text)
        assertEquals("de", transcript.detectedLanguage)
        assertTrue(transcript.latencyMs in 200L..1_400L, "from the stop to the answer, not from the dictation's start: ${transcript.latencyMs}")
        assertEquals(transcript.latencyMs, live.answerMs)
        assertTrue(transcript.upload!!.oggOpus, "Diagnostics show the format")
        assertEquals(2 + 30, wire.chunks.size, "the head, every page, the end: the server has all of it")
        assertEquals(transcript.upload!!.bytes, wire.chunks.sumOf { it.size })
        assertTrue(live.flushed)
        assertEquals(37L, live.flushedBytes, "one byte a page, four for the head, three for the end")
        assertEquals(0, wire.evictions, "a success keeps the idle connection warm for the next request")
        assertNull(live.gaveUp)

        val post = wire.requests.single { it.method == "POST" }
        assertEquals("$OWN/audio/live?parts=1", post.url)
        assertEquals("Bearer secret", post.headers["Authorization"])
        assertEquals("audio/ogg", (post.body as HttpBody.Live).contentType)
        assertEquals(1, probes, "the server was asked whether it is there once, from the stop on")
    }

    @Test
    fun `nothing recognized is the answer, as it would be for the whole recording`() = runBlocking<Unit> {
        val wire = Wire { HttpResponse(200, """{"text":"  "}""".encodeToByteArray()) }
        val live = livePath(wire)
        live.start()
        delay(100)
        live.speak(3)
        val failure = assertIs<SttFailure>(assertNotNull(live.finish(audioMs, deadlineMs)).exceptionOrNull())
        assertIs<Problem.NothingRecognized>(failure.problem)
        assertNull(live.gaveUp, "no second upload: the recording's answer would be the same")
        assertEquals(0, wire.evictions, "the recognized-nothing answer is a working round trip")
    }

    @Test
    fun `a request that failed otherwise gives the whole recording the normal way`() = runBlocking<Unit> {
        val wire = Wire { HttpResponse(401, """{"error":"no"}""".encodeToByteArray()) }
        val live = livePath(wire)
        live.start()
        delay(100)
        live.speak(3)
        assertNull(live.finish(audioMs, deadlineMs))
        assertEquals(401, live.gaveUp?.statusCode)
        assertTrue(live.body.aborted, "the writer is not left waiting")
        assertEquals(1, wire.evictions)
    }

    @Test
    fun `the server refused while the user still spoke - the answer stands before the body was out`() = runBlocking<Unit> {
        val wire = Wire(early = true) { HttpResponse(404, "not found".encodeToByteArray()) }
        val live = livePath(wire)
        live.start()
        delay(100)
        live.speak(3)
        assertNull(live.finish(audioMs, deadlineMs))
        assertFalse(live.flushed, "the body never went out whole")
        assertEquals(404, live.gaveUp?.statusCode, "the caller clears the catalog's live flag by this")
        assertEquals(1, wire.evictions)
    }

    @Test
    fun `an answer before the body was out is returned, and the early answer lets go of the request's work`() = runBlocking<Unit> {
        val wire = Wire(early = true) { HttpResponse(200, """{"text":"early"}""".encodeToByteArray()) }
        val probeEnded = CompletableDeferred<Unit>()
        val live = livePath(
            wire,
            probe = {
                try {
                    awaitCancellation()
                } finally {
                    probeEnded.complete(Unit)
                }
            },
            encoder = { sink -> FakeEncoder(sink, finishDelayMs = 100) },
        )
        live.start()
        delay(100)
        live.speak(3)
        val transcript = assertNotNull(live.finish(audioMs, deadlineMs)?.getOrNull())
        assertEquals("early", transcript.text)
        assertFalse(live.flushed, "the body never went out whole")
        assertEquals(0, wire.evictions, "a success keeps the idle connection warm")
        assertNotNull(withTimeoutOrNull(1_000) { probeEnded.await() }, "the early answer cancels the request's supervisor")
    }

    @Test
    fun `a failed HEAD while the last bytes stall gives up at once, not at the stall`() = runBlocking<Unit> {
        val wire = Wire(stalls = true) { delay(Long.MAX_VALUE); HttpResponse(200, ByteArray(0)) }
        val live = livePath(
            wire,
            stallMs = 5_000,
            probe = { delay(150); Result.failure(SttFailure(Problem.NoConnection(SERVICE), "HEAD: nothing")) },
        )
        live.start()
        delay(100)
        live.speak(5)
        val stopped = System.currentTimeMillis()
        assertNull(live.finish(audioMs, deadlineMs))
        val took = System.currentTimeMillis() - stopped
        assertTrue(took < 2_000L, "the failed HEAD ends the wait at once, not at the 5000 ms stall: $took ms")
        assertEquals("HEAD: nothing", live.gaveUp?.technical)
        assertEquals(1, wire.evictions)
    }

    @Test
    fun `a request that fails while the last bytes stall gives up at once`() = runBlocking<Unit> {
        val wire = Wire(early = true) { delay(150); HttpResponse(500, "down".encodeToByteArray()) }
        val live = livePath(wire, stallMs = 5_000)
        live.start()
        delay(20)
        live.speak(3)
        val stopped = System.currentTimeMillis()
        assertNull(live.finish(audioMs, deadlineMs))
        val took = System.currentTimeMillis() - stopped
        assertTrue(took < 2_000L, "the failed request ends the wait at once, not at the 5000 ms stall: $took ms")
        assertEquals(500, live.gaveUp?.statusCode)
        assertFalse(live.flushed)
        assertEquals(1, wire.evictions)
    }

    @Test
    fun `a throw in the request is a given-up live path, never a failed dictation`() = runBlocking<Unit> {
        val parent = coroutineContext[Job]!!
        var evictions = 0
        val live = LiveDictation(
            service = SERVICE,
            request = { throw IllegalStateException("boom") },
            probe = { Result.success(Unit) },
            encoderFactory = { FakeEncoder(it) },
            sampleRate = 16_000,
            scope = this,
            evict = { evictions++ },
        )
        live.start()
        delay(100)
        live.speak(1)
        assertNull(live.finish(audioMs, deadlineMs))
        assertEquals("the live request threw: IllegalStateException", live.gaveUp?.technical)
        assertTrue(parent.isActive, "the dictation's job is not cancelled by it")
        assertEquals(1, evictions)
    }

    @Test
    fun `no progress at the stop - given up, the recording goes the usual way`() = runBlocking<Unit> {
        val wire = Wire(stalls = true) { HttpResponse(200, """{"text":"late"}""".encodeToByteArray()) }
        val live = livePath(wire, stallMs = 800)
        live.start()
        delay(100)
        live.speak(5)
        // The head went out before the stall; the pages wait on the silent line.
        val asked = async { live.finish(audioMs, deadlineMs) }
        delay(300)
        assertTrue(asked.isActive, "not before the stall time")
        assertNull(asked.await())
        assertTrue(live.gaveUp!!.problem is Problem.NoConnection)
        assertEquals(1, wire.evictions)
    }

    @Test
    fun `the server not answering a HEAD once the audio is out - given up at once, no long wait`() = runBlocking<Unit> {
        val wire = Wire { delay(Long.MAX_VALUE); HttpResponse(200, ByteArray(0)) }
        var noAnswers = 0
        val live = livePath(wire, probe = { delay(200); Result.failure(SttFailure(Problem.NoConnection(SERVICE), "HEAD: nothing")) }, onNoAnswer = { _, _ -> noAnswers++ })
        live.start()
        delay(100)
        live.speak(2)
        val stopped = System.currentTimeMillis()
        assertNull(live.finish(audioMs, deadlineMs))
        assertTrue(System.currentTimeMillis() - stopped < deadlineMs, "back before the deadline")
        assertEquals("HEAD: nothing", live.gaveUp?.technical)
        assertEquals(0, noAnswers, "not a slow server: nothing to learn")
    }

    @Test
    fun `the server is there but says nothing - no answer in time at the deadline, learned as too short a wait`() = runBlocking<Unit> {
        val wire = Wire { delay(Long.MAX_VALUE); HttpResponse(200, ByteArray(0)) }
        val learned = mutableListOf<Pair<Long, Long>>()
        val live = livePath(wire, onNoAnswer = { audio, waited -> learned += audio to waited })
        live.start()
        delay(100)
        live.speak(2)
        val asked = async { live.finish(audioMs, deadlineMs) }
        // The probe is fine; the wait goes on to the deadline.
        delay(deadlineMs / 2)
        assertTrue(asked.isActive)
        val failure = assertIs<SttFailure>(assertNotNull(asked.await()).exceptionOrNull())
        assertIs<Problem.NoAnswerInTime>(failure.problem)
        assertTrue(failure.worthAnotherEngine, "the fallback ladder follows")
        assertTrue(failure.recordingMayHaveLeft, "the server has the recording")
        assertEquals(listOf(audioMs to deadlineMs), learned)
        assertEquals(1, wire.evictions)
        assertTrue(wire.requests.filter { it.method == "POST" }.all { (it.body as HttpBody.Live).aborted }, "the request is over")
    }

    @Test
    fun `the encoder failed - nothing is made of what the server answered`() = runBlocking<Unit> {
        val wire = Wire { HttpResponse(200, """{"text":"half"}""".encodeToByteArray()) }
        var fails: FakeEncoder? = null
        val live = livePath(wire, encoder = { sink -> FakeEncoder(sink, fails = true).also { fails = it } })
        live.start()
        delay(100)
        live.speak(2)
        assertNull(live.finish(audioMs, deadlineMs))
        assertTrue(live.gaveUp!!.problem == Problem.AudioFormatRefused)
        assertTrue(fails!!.closed)
    }

    @Test
    fun `a phone that cannot encode starts nothing`() = runBlocking<Unit> {
        val wire = Wire { HttpResponse(200, """{"text":"x"}""".encodeToByteArray()) }
        val live = livePath(wire, encoder = { FakeEncoder(it, starts = false) })
        assertFalse(live.start())
        assertTrue(wire.requests.isEmpty(), "no request without an encoder")
        assertNull(live.finish(audioMs, deadlineMs))
    }

    @Test
    fun `cancel lets go of everything, once, and nothing more is fed or finished`() = runBlocking<Unit> {
        val wire = Wire { delay(Long.MAX_VALUE); HttpResponse(200, ByteArray(0)) }
        var encoder: FakeEncoder? = null
        val live = livePath(wire, encoder = { sink -> FakeEncoder(sink).also { encoder = it } })
        live.start()
        delay(100)
        live.speak(2)
        live.cancel()
        live.cancel()
        live.feed(ShortArray(320), 320)
        assertNull(live.finish(audioMs, deadlineMs))
        assertTrue(encoder!!.closed)
        assertTrue(live.body.aborted)
        assertEquals(0, wire.evictions, "cancelling does not touch the transport's pool")
        assertTrue(wire.chunks.size in 1..3, "the head and at most the two pages: nothing more after the cancel")
    }

    @Test
    fun `the body hands its chunks over in order, and an abort wakes a writer waiting for the next`() {
        val body = HttpBody.Live()
        val taken = CopyOnWriteArrayList<ByteArray>()
        val stuck = CountDownLatch(1)
        val thread = Thread {
            while (true) {
                val chunk = try {
                    body.take()
                } catch (e: LiveBodyAbortedException) {
                    taken += "aborted".encodeToByteArray()
                    break
                } ?: break
                taken += chunk
                if (taken.size == 2) {
                    stuck.countDown()
                }
            }
        }
        thread.start()
        assertTrue(body.write("one".encodeToByteArray()))
        assertTrue(body.write("two".encodeToByteArray()))
        assertTrue(stuck.await(5, java.util.concurrent.TimeUnit.SECONDS))
        // The writer now waits for a third chunk: nothing wakes it but the abort.
        body.abort()
        thread.join(5_000)
        assertFalse(thread.isAlive, "the writer returned")
        assertEquals(listOf("one", "two", "aborted"), taken.map { it.decodeToString() })
        assertTrue(body.aborted)
        assertFalse(body.write("three".encodeToByteArray()), "closed for good")
        assertTrue(body.progress.value.bytes == 0L && !body.progress.value.done, "nothing was flushed")
        body.close()
        assertFalse(body.flushed)
    }

    @Test
    fun `a close ends the writer's take with null, and every further take too`() {
        val body = HttpBody.Live()
        body.write("one".encodeToByteArray())
        body.close()
        body.close()
        assertEquals("one", body.take()!!.decodeToString())
        assertNull(body.take())
        assertNull(body.take())
        assertFalse(body.write("late".encodeToByteArray()))
        assertFalse(body.aborted)
        body.flushed(3, done = true)
        assertTrue(body.flushed)
        assertEquals(3L, body.flushedBytes)
    }

    @Test
    fun `a no-connection after the audio went out no longer claims the recording stayed on the phone`() {
        val offline = SttFailure(Problem.NoConnection(SERVICE), "HEAD: nothing", cause = NotSentException("nothing was sent"))
        assertFalse(offline.recordingMayHaveLeft)
        val failure = assertIs<SttFailure>(Result.failure<app.amethyst.core.text.Transcript>(offline).afterLiveAudio(flushedBytes = 12_000).exceptionOrNull())
        assertTrue(failure.recordingMayHaveLeft, "the server may have the audio: the label and the notice count it")
        assertIs<Problem.NoConnection>(failure.problem)
        assertTrue(failure.worthAnotherEngine, "still worth a fallback")
        assertTrue(failure.cause is java.io.IOException)
        assertEquals("HEAD: nothing - after 12000 bytes of the recording went out live", failure.technical)
        // Nothing flushed, another problem, or a failure that never claimed it: the same failure.
        assertSame(offline, Result.failure<app.amethyst.core.text.Transcript>(offline).afterLiveAudio(flushedBytes = 0).exceptionOrNull())
        val slow = SttFailure(Problem.NoAnswerInTime(SERVICE), "slow", cause = java.io.InterruptedIOException())
        assertSame(slow, Result.failure<app.amethyst.core.text.Transcript>(slow).afterLiveAudio(flushedBytes = 12_000).exceptionOrNull())
        val refused = SttFailure(Problem.KeyRejected(SERVICE), "401", statusCode = 401)
        assertSame(refused, Result.failure<app.amethyst.core.text.Transcript>(refused).afterLiveAudio(flushedBytes = 12_000).exceptionOrNull())
    }

    private companion object {
        const val SERVICE = "Own server"
        const val OWN = "https://nas.ts.net/v1"
    }
}
