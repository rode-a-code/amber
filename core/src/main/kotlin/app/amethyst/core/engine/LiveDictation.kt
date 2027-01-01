package app.amethyst.core.engine

import app.amethyst.core.audio.StreamingEncoder
import app.amethyst.core.net.HttpBody
import app.amethyst.core.text.Transcript
import java.io.InterruptedIOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A dictation's recording on its way to the user's own server while it is still made
 * (`POST /v1/audio/live`): the encoder's Ogg pages go into a [HttpBody.Live] as the capture
 * keeps each frame ([feed]), the request is open from the first frame, and at the stop only
 * the last packets are left to send ([finish]) - then the server's answer.
 *
 * Nothing here can cost a dictation its text. The request runs in a child of the dictation's
 * job under its own [SupervisorJob]: it is cancelled with the dictation, but whatever happens
 * in it stays there. [finish] ends one of three ways:
 *
 * - the server's answer - its text, or that it recognized nothing ([Problem.NothingRecognized],
 *   which is the recording's answer too: a second upload would hear the same);
 * - null: the live path is given up and the caller sends the whole recording as every dictation
 *   does - the request failed for any other reason, the server did not answer a HEAD while
 *   the answer was awaited, or the last bytes stopped going out ([STALL_MS] without progress);
 * - [Problem.NoAnswerInTime]: the server is there, recognized for [answerDeadlineMs] and said
 *   nothing - the fallback ladder follows, with no second long wait.
 *
 * Whatever comes of it, the request is cancelled and finished. When it is given up - or the
 * server gave no answer in time - the transport's idle connections are evicted ([evict]): the
 * next request must not reuse a connection that died under this one. A success keeps them,
 * warm for the next request.
 */
class LiveDictation(
    /** The service as the messages name it. */
    private val service: String,
    /** The request for a [HttpBody.Live] - [OpenAiCompatibleEngine.transcribeLive]. */
    private val request: suspend (HttpBody.Live) -> Result<Transcript>,
    /** Whether the server is there at all, as [SecureChannel.answersWithin] says it; a failure ends the wait. */
    private val probe: suspend () -> Result<Unit>,
    /** The encoder, made for this dictation's Ogg pages. */
    private val encoderFactory: ((ByteArray) -> Unit) -> StreamingEncoder,
    private val sampleRate: Int,
    /** The dictation's: the work is a supervised child of its job. */
    scope: CoroutineScope,
    private val evict: () -> Unit,
    /** The answer was given up on: [audioMs] of audio, [waitedMs] after the stop. */
    private val onNoAnswer: (audioMs: Long, waitedMs: Long) -> Unit = { _, _ -> },
    private val stallMs: Long = STALL_MS,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    /** The body the request writes; the encoder's pages go in here. */
    val body = HttpBody.Live()

    private val supervisor = SupervisorJob(scope.coroutineContext[Job])
    private val work = CoroutineScope(scope.coroutineContext + supervisor)
    private var encoder: StreamingEncoder? = null
    private var answer: Deferred<Result<Transcript>>? = null
    private val done = AtomicBoolean(false)
    private val cancelled = AtomicBoolean(false)

    /** Why the live path was given up, once [finish] returned null: the request's failure, or what else. */
    @Volatile
    var gaveUp: SttFailure? = null
        private set

    /** From the stop to the answer, once [finish] returned one: what the progress ring learns. */
    @Volatile
    var answerMs: Long = 0
        private set

    /** The last byte left the transport: the server has the whole recording. */
    val flushed: Boolean get() = body.flushed

    val flushedBytes: Long get() = body.flushedBytes

    /**
     * Opens the encoder and starts the request, which stays open until [finish]. False when
     * this phone cannot encode - nothing is sent, and [finish] gives nothing.
     */
    fun start(): Boolean {
        if (cancelled.get()) return false
        val encoder = encoderFactory { body.write(it) }
        this.encoder = encoder
        // The request goes out first: its connection opens while the encoder starts.
        answer = work.async {
            try {
                request(body)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                Result.failure(e)
            }
        }
        if (!encoder.start(sampleRate)) {
            this.encoder = null
            gaveUp = SttFailure(Problem.AudioFormatRefused, "the Opus encoder could not start")
            cancel()
            return false
        }
        return true
    }

    /**
     * A frame of the recording as it is kept: the first [count] samples of [frame], 16-bit
     * mono. Copied at once - the capture reuses the array - and never blocking: called on the
     * capture thread. Nothing once the encoder failed or this dictation was cancelled.
     */
    fun feed(frame: ShortArray, count: Int) {
        if (count <= 0 || done.get()) return
        encoder?.feed(frame.copyOf(count), count)
    }

    /**
     * The recording ended: the last packets out, the body closed, and the server's answer -
     * null, a failure, or the text, as the class says. Once; after [cancel] it gives nothing.
     */
    suspend fun finish(audioMs: Long, answerDeadlineMs: Long): Result<Transcript>? {
        if (!done.compareAndSet(false, true)) return null
        val answer = answer ?: return null
        val encoder = encoder
        // The HEAD asks whether the server is there from the stop on: a dead or refused server
        // is noticed while the last bytes go out, not only once they stalled.
        val unreachable = work.async { probe().exceptionOrNull()?.asSttFailure(service) }
        // Off the caller's thread, which may be the main one: the encoder's last packets and
        // its codec's release take a moment.
        val encoded = encoder != null && withContext(Dispatchers.IO) { runCatching { encoder.finish() }.getOrDefault(false) }
        body.close()

        // 1. The body on its way. What is left at the stop is a page or two; no progress for
        //    [stallMs] means the line is gone. A request or HEAD that ends meanwhile - the
        //    server refused before the recording did, a connection died - is not waited for.
        var seen = body.progress.value
        var probeDone = false
        while (!seen.done && !answer.isCompleted) {
            val last = seen
            var probeFailure: SttFailure? = null
            val finished = withTimeoutOrNull(stallMs) {
                var done = false
                while (!done) {
                    val progress = async { body.progress.first { it.done || it.bytes > last.bytes } }
                    val event = try {
                        select<FlushEvent> {
                            progress.onAwait { FlushEvent.Progressed(it) }
                            answer.onAwait { FlushEvent.Answered(it) }
                            if (!probeDone) unreachable.onAwait { FlushEvent.Probed(it) }
                        }
                    } finally {
                        progress.cancel()
                    }
                    when (event) {
                        is FlushEvent.Progressed -> {
                            seen = event.progress
                            done = true
                        }
                        is FlushEvent.Answered -> {
                            seen = body.progress.value
                            done = true
                        }
                        is FlushEvent.Probed -> {
                            probeDone = true
                            val failure = event.failure
                            if (failure != null && !answer.isCompleted) {
                                probeFailure = failure
                                done = true
                            }
                        }
                    }
                }
            }
            if (probeFailure != null && !answer.isCompleted) return giveUp(answer, probeFailure)
            if (finished == null) {
                return giveUp(answer, SttFailure(Problem.NoConnection(service), "the live audio stopped going out for $stallMs ms, ${body.flushedBytes} bytes flushed"))
            }
        }
        if (!encoded) return giveUp(answer, SttFailure(Problem.AudioFormatRefused, "the Opus encoder failed along the way"))
        if (!body.flushed) {
            // Ended before the body was out: whatever the server said stands, or nothing does.
            val result = answer.await()
            if (result.isFailure) return giveUp(answer, result.exceptionOrNull()!!.asSttFailure(service))
            // The request may have answered early: its supervisor is still open, and the
            // dictation's run must not wait on it.
            cancel()
            answer.join()
            return result
        }

        // 2. The answer, with a HEAD that fails ending the wait at once - the whole recording
        //    goes instead. An answer that is already there stands, whatever the HEAD says a
        //    moment later.
        val stoppedAt = clock()
        val outcome = if (answer.isCompleted) {
            answer.await().let { Outcome.Answered(it) }
        } else {
            withTimeoutOrNull(answerDeadlineMs) {
                when (val first = select<Event> {
                    answer.onAwait { Event.Answered(it) }
                    unreachable.onAwait { Event.Probed(it) }
                }) {
                    is Event.Answered -> Outcome.Answered(first.result)
                    is Event.Probed -> first.failure?.takeIf { !answer.isCompleted }?.let { Outcome.Unreachable(it) }
                        ?: answer.await().let { Outcome.Answered(it) }
                }
            } ?: Outcome.TimedOut
        }
        answerMs = (clock() - stoppedAt).coerceAtLeast(0)
        return when (outcome) {
            is Outcome.Answered -> {
                val failure = outcome.result.exceptionOrNull()
                when {
                    failure == null -> {
                        // However it went, the request is over before the caller's next one.
                        cancel()
                        answer.join()
                        Result.success(outcome.result.getOrThrow().copy(latencyMs = answerMs))
                    }
                    failure is SttFailure && failure.nothingRecognized -> {
                        cancel()
                        answer.join()
                        outcome.result
                    }
                    else -> giveUp(answer, failure.asSttFailure(service))
                }
            }
            is Outcome.Unreachable -> giveUp(answer, outcome.failure)
            Outcome.TimedOut -> {
                onNoAnswer(audioMs, answerDeadlineMs)
                // The request is over before the caller's next one, and the connections that
                // may have died under it are dropped for the fallback's upload.
                cancel()
                answer.join()
                withContext(Dispatchers.IO) { evict() }
                Result.failure(
                    SttFailure(
                        problem = Problem.NoAnswerInTime(service),
                        technical = "no answer $answerDeadlineMs ms after the live audio went out",
                        cause = InterruptedIOException("no answer $answerDeadlineMs ms after the live audio went out"),
                    ),
                )
            }
        }
    }

    /** The recording is not wanted: the encoder, the body and the request are let go of. Idempotent. */
    fun cancel() {
        if (cancelled.compareAndSet(false, true)) {
            done.set(true)
            runCatching { encoder?.close() }
            body.abort()
            supervisor.cancel()
        }
    }

    /** Null for the caller, the request ended; [failure] is what to show for it. */
    private suspend fun giveUp(answer: Deferred<Result<Transcript>>, failure: SttFailure): Result<Transcript>? {
        gaveUp = failure
        cancel()
        answer.join()
        withContext(Dispatchers.IO) { evict() }
        return null
    }

    private sealed interface Event {
        class Answered(val result: Result<Transcript>) : Event
        class Probed(val failure: SttFailure?) : Event
    }

    private sealed interface FlushEvent {
        class Progressed(val progress: HttpBody.Live.Progress) : FlushEvent
        class Answered(val result: Result<Transcript>) : FlushEvent
        class Probed(val failure: SttFailure?) : FlushEvent
    }

    private sealed interface Outcome {
        class Answered(val result: Result<Transcript>) : Outcome
        class Unreachable(val failure: SttFailure) : Outcome
        data object TimedOut : Outcome
    }

    companion object {
        /**
         * How long the last chunks may take without one more byte leaving: at the stop a page
         * or two are left, so a line that goes silent for this long is gone, and the recording
         * goes the usual way rather than waiting on it.
         */
        const val STALL_MS = 5_000L
    }
}

/** [this] as a [SttFailure]: itself, or the unexpected throw put in its words. */
private fun Throwable.asSttFailure(service: String): SttFailure =
    this as? SttFailure ?: SttFailure(Problem.AnswerUnreadable(service), "the live request threw: ${javaClass.simpleName}")

/**
 * [this] failure as it stands once the recording already went out live: a "no connection" whose
 * cause is a failure to connect would claim the audio stayed on the phone ([SttFailure.recordingMayHaveLeft])
 * - and the label and the fallback's notice would say so ([Fallback.trustAfter], [FallbackNotice]) -
 * but the server may have it. The connect failure is cut out of its causes for that one case.
 */
fun Result<Transcript>.afterLiveAudio(flushedBytes: Long): Result<Transcript> {
    val failure = exceptionOrNull() as? SttFailure ?: return this
    if (flushedBytes <= 0 || failure.problem !is Problem.NoConnection || failure.recordingMayHaveLeft) return this
    return Result.failure(
        SttFailure(
            problem = failure.problem,
            technical = "${failure.technical} - after $flushedBytes bytes of the recording went out live",
            statusCode = failure.statusCode,
            cause = InterruptedIOException("the connection failed after the recording went out live: ${failure.cause?.javaClass?.simpleName}"),
            remedy = failure.remedy,
        ),
    )
}
