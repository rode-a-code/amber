package app.amethyst.dictation

import android.util.Log
import app.amethyst.core.audio.PcmAudio
import app.amethyst.core.dictation.RecordingSpool
import app.amethyst.core.history.HistoryKeep
import java.io.File
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Writes a running dictation's recording to [spool] - sealed with the history's keys of the day
 * ([app.amethyst.data.HistoryStore.lock]) - off the recorder's thread: the recorder only copies
 * its frames ([Run.frame]); sealing, which asks the keystore, and the file are on one thread of
 * their own, in order, and the run's end ([ended]) comes after its last chunk there.
 */
class SpoolWriter(private val spool: RecordingSpool) {

    private val worker = Executors.newSingleThreadExecutor { task -> Thread(task, "amber-spool").apply { isDaemon = true } }

    /** One run's recording on its way to the disk. */
    inner class Run internal constructor(internal val writer: RecordingSpool.Writer) {

        /** When the recording began: its id in the history, its key day and its expiry. */
        val startedAt: Long get() = writer.startedAt

        @Volatile
        private var refused = false

        /** A frame the recorder kept, [count] samples of [frame]; on the recorder's thread, which reuses [frame]. */
        fun frame(frame: ShortArray, count: Int) = writer.add(frame, count, ::submit)

        /** The recording ended as [audio] (null: nothing worth keeping), its last chunk on its way. */
        fun recorded(audio: PcmAudio?) {
            writer.finish(audio)?.let(::submit)
        }

        private fun submit(chunk: ShortArray) = worker.execute {
            if (!writer.write(chunk) && !refused) {
                refused = true
                // Lengths only, never what was said.
                Log.i(TAG, "the recording is not kept on disk: it could not be sealed now (the phone locked, or no key)")
            }
        }
    }

    /** A run's recording begins: null while the history is [keep] off - then nothing is written. */
    fun begin(keep: HistoryKeep): Run? = runCatching { spool.begin(keep)?.let { Run(it) } }
        .onFailure { Log.w(TAG, "the recording is not kept on disk: ${it.javaClass.simpleName}") }
        .getOrNull()

    /**
     * Hands [run]'s finished sealed file to the history, after its last chunk: the file leaves
     * the spool's folder, so the spool neither offers nor prunes it any more. Null when there
     * is nothing in it or it was already taken.
     */
    suspend fun handOff(run: Run): File? = suspendCancellableCoroutine { cont ->
        // Cancelled before the hand-over reached the history: the detached file goes.
        cont.invokeOnCancellation {
            worker.execute { runCatching { spool.discard(run.writer) } }
        }
        try {
            worker.execute {
                val file = try {
                    spool.detach(run.writer)
                } catch (e: Exception) {
                    Log.w(TAG, "the recording on disk was not handed over: ${e.javaClass.simpleName}")
                    null
                }
                if (cont.isActive) cont.resume(file)
            }
        } catch (e: Exception) {
            Log.w(TAG, "the recording on disk was not handed over: ${e.javaClass.simpleName}")
            if (cont.isActive) cont.resume(null)
        }
    }

    /** [run]'s dictation ended: its recording stays on disk only while it is kept for "Try again" ([RecordingSpool.ended]). */
    fun ended(run: Run?) {
        if (run == null) return
        worker.execute {
            try {
                spool.ended(run.writer)
            } catch (e: Exception) {
                Log.w(TAG, "the recording on disk was not tidied: ${e.javaClass.simpleName}")
            }
        }
    }

    /** A run set about [audio], a kept recording recognized again: its file stays while the run uses it ([RecordingSpool.using]). */
    fun using(audio: PcmAudio) = worker.execute { runCatching { spool.using(audio) } }

    /** The run with [audio] is over ([RecordingSpool.released]). */
    fun released(audio: PcmAudio) = worker.execute { runCatching { spool.released(audio) } }

    private companion object {
        const val TAG = "Embersay"
    }
}
