package app.amethyst.core.insert

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger

/**
 * Reads the field's input connection every [ProbeBackoff.INTERVAL_MS] while a dictation records
 * or is being transcribed, so that an insertion that fails later, or has to find the field
 * again, can be explained: a connection that answered all through the run points at the
 * insertion, one that went null or stopped answering some seconds before the words came
 * points at the app's field. One cheap read at a time ([read], off the main thread on
 * [background]): nothing is typed, nothing read is kept, nothing logged. A read slower than
 * [ProbeBackoff.SLOW_MS] doubles the wait before the next one - an app that busy must not be
 * asked every ten seconds - until one is quick again. Nothing is read while the dictation is
 * paused ([pause]): a field the user is not dictating into is left alone, and the first read
 * after [resume] follows a whole interval. [stop] ends it with the dictation.
 */
class InputProbe(
    private val scope: CoroutineScope,
    private val background: CoroutineDispatcher,
    private val clock: () -> Long,
    private val read: suspend () -> Outcome,
) {
    enum class Outcome {
        /** The connection answered. */
        OK,

        /** No connection, or none for the field the dictation started in: nothing was read. */
        NULL,

        /** The read threw. */
        FAILED,
    }

    private val ok = AtomicInteger()
    private val gone = AtomicInteger()
    private val failed = AtomicInteger()
    private var job: Job? = null

    /** False while paused: the loop waits for true before it reads again. */
    private val recording = MutableStateFlow(true)

    val isRunning: Boolean get() = job?.isActive == true

    /** The first read follows one interval after now. */
    fun start() {
        check(job == null) { "the probe already runs" }
        job = scope.launch {
            var waitMs = ProbeBackoff.INTERVAL_MS
            while (isActive) {
                delay(waitMs)
                // Paused meanwhile: nothing is read until the dictation goes on, then after a whole interval.
                if (!recording.value) {
                    recording.first { it }
                    continue
                }
                val before = clock()
                val outcome = withContext(background) { runCatching { read() }.getOrElse { Outcome.FAILED } }
                when (outcome) {
                    Outcome.OK -> ok.incrementAndGet()
                    Outcome.NULL -> gone.incrementAndGet()
                    Outcome.FAILED -> failed.incrementAndGet()
                }
                waitMs = ProbeBackoff.after(tookMs = clock() - before, lastWaitMs = waitMs)
            }
        }
    }

    /** The dictation is paused: no read until [resume]. A read in flight ends counted. */
    fun pause() {
        recording.value = false
    }

    /** The dictation goes on: the next read follows a whole interval after this. */
    fun resume() {
        recording.value = true
    }

    /**
     * Ends the probes. What they came to, for the diagnostics ("input connection: 3 ok, 1
     * null, 0 failed"); null when none ran. A read in flight ends uncounted.
     */
    fun stop(): String? {
        job?.cancel()
        job = null
        return describe()
    }

    private fun describe(): String? {
        val ok = ok.get()
        val gone = gone.get()
        val failed = failed.get()
        if (ok + gone + failed == 0) return null
        return "input connection: $ok ok, $gone null, $failed failed"
    }
}

/** When the next probe of an [InputProbe] is due. */
object ProbeBackoff {
    const val INTERVAL_MS = 10_000L

    /** A read slower than this is the app's to blame, not the connection's: asked less often. */
    const val SLOW_MS = 500L

    /** The longest wait between two probes. */
    const val MAX_INTERVAL_MS = 60_000L

    /**
     * The wait after a probe that took [tookMs], when the one before waited [lastWaitMs]: the
     * interval again when it was quick, else twice the last wait, at most [MAX_INTERVAL_MS].
     */
    fun after(tookMs: Long, lastWaitMs: Long): Long =
        if (tookMs > SLOW_MS) (lastWaitMs * 2).coerceAtMost(MAX_INTERVAL_MS) else INTERVAL_MS
}
