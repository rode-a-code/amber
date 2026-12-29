package app.amethyst.engine

import android.content.Context
import android.util.Log
import app.amethyst.core.engine.FileProblem
import app.amethyst.core.engine.ModelLoadGuard
import app.amethyst.core.engine.ModelLoadMarks
import app.amethyst.core.engine.download.DownloadAnswer
import app.amethyst.core.engine.download.DownloadTransport
import app.amethyst.core.engine.sherpa.ParakeetModel
import app.amethyst.core.engine.sherpa.ParakeetModels
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Where one Parakeet model stands on this phone. */
sealed interface ParakeetState {
    data object Missing : ParakeetState
    data class Busy(val received: Long, val total: Long) : ParakeetState
    data class Ready(val sizeBytes: Long) : ParakeetState
    data class Failed(val problem: FileProblem) : ParakeetState
}

/**
 * Downloads the files of each Parakeet-family model ([ParakeetModels]), each checked against its
 * pinned size and hash before it takes its place. Nothing that arrived is fetched twice: complete
 * files are skipped, and a file cut off halfway is continued where it stopped
 * ([ParakeetModel.download]) - after a lost connection, a failure, or the end of the process.
 * Only a cancel lets go of the unfinished part. Every model has its own state, download and
 * folder (named by its id), so one can download while another dictates.
 *
 * A model under suspicion ([ModelLoadGuard]) is not ready: while its files are checked
 * ([recheck]), and once found damaged, which it shows as [FileProblem.Damaged] until a download
 * has brought the broken files anew.
 */
class ParakeetModelStore(
    context: Context,
    private val scope: CoroutineScope,
    private val runtime: SherpaRuntime,
    private val marks: ModelLoadMarks,
    /** The app's HTTP client made for downloads ([app.amethyst.core.net.OkHttpTransport.downloadClient]); asked on the first download. */
    newHttp: () -> OkHttpClient,
) {

    /** noBackupFilesDir: hundreds of MB of model have no business in a cloud backup. */
    private val modelsDir = File(context.noBackupFilesDir, "models")

    private val room = ModelRoom(context, modelsDir)

    private val _states = MutableStateFlow(ParakeetModels.all.associate { it.id to currentState(it) })
    val states: StateFlow<Map<String, ParakeetState>> = _states

    private val jobs = ConcurrentHashMap<String, Job>()

    /** Counts downloads and cancels per model, so one that was cancelled reports nothing any more. */
    private val turns = ConcurrentHashMap<String, AtomicInteger>()

    /** Downloads and deletions of one model take turns, so a delete never wipes a download started after it. */
    private val files: Map<String, Mutex> = ParakeetModels.all.associate { it.id to Mutex() }

    private val calls = ConcurrentHashMap<String, Call>()

    private val http by lazy(newHttp)

    /** The server as a download sees it; "identity" so a byte position means the same on both sides. */
    private fun server(model: ParakeetModel) = DownloadTransport { url, from ->
        val request = Request.Builder().url(url).header("Accept-Encoding", "identity")
            .apply { if (from > 0) header("Range", "bytes=$from-") }
            .build()
        val current = http.newCall(request).also { calls[model.id] = it }
        val response = current.execute()
        DownloadAnswer(
            code = response.code,
            etag = response.header("ETag"),
            lastModified = response.header("Last-Modified"),
            contentRange = response.header("Content-Range"),
            body = response.body?.byteStream(),
            onClose = { response.close() },
        )
    }

    /** The folder the files of [model] live in; its name is the model's id. */
    fun dirOf(model: ParakeetModel): File = File(modelsDir, model.id)

    fun stateOf(model: ParakeetModel): ParakeetState = _states.value[model.id] ?: ParakeetState.Missing

    private fun setState(model: ParakeetModel, value: ParakeetState) {
        _states.update { it + (model.id to value) }
    }

    fun isReady(model: ParakeetModel): Boolean = health(model) == null && model.isComplete(dirOf(model))

    /** Null while nothing points at its files; else checking or damaged ([ModelLoadGuard]). */
    fun health(model: ParakeetModel): ModelLoadGuard.Health? = marks.health(model.id)

    /** The model's bytes on the phone, unfinished files included - for whether a failed try got anywhere. */
    fun bytesOnPhone(model: ParakeetModel): Long = model.totalBytes - model.missingBytes(dirOf(model))

    /** Busy from this call on, so whoever started it can wait for the state after it. */
    fun download(model: ParakeetModel) {
        if (jobs[model.id]?.isActive == true) return
        val mine = turns.getOrPut(model.id) { AtomicInteger() }.incrementAndGet()
        setState(model, ParakeetState.Busy(bytesOnPhone(model), model.totalBytes))
        jobs[model.id] = scope.launch(Dispatchers.IO) { files.getValue(model.id).withLock { install(model, mine) } }
    }

    private fun install(model: ParakeetModel, mine: Int) {
        val dir = dirOf(model)
        val turn = turns.getValue(model.id)
        fun report(state: ParakeetState) {
            if (turn.get() == mine) setState(model, state)
        }
        val free = room.available()
        val needed = model.missingBytes(dir)
        if (free < needed + SPACE_MARGIN_BYTES || !room.claim(needed + SPACE_MARGIN_BYTES)) {
            report(ParakeetState.Failed(FileProblem.NotEnoughStorage(needed / 1_000_000, free / 1_000_000)))
            return
        }
        val missing = model.missing(dir)
        var done = model.totalBytes - missing.sumOf { it.sizeBytes }
        for (file in missing) {
            val result = model.download(file, dir, server(model)).run(
                onProgress = { received -> report(ParakeetState.Busy(done + received, model.totalBytes)) },
                isCancelled = { turn.get() != mine },
            )
            calls.remove(model.id)
            if (result.isFailure) {
                val error = result.exceptionOrNull()
                if (error !is InterruptedException) {
                    Log.w(TAG, "parakeet ${model.id} download failed: ${error?.message}")
                    report(ParakeetState.Failed(FileProblem.of(error)))
                }
                return
            }
            done += file.sizeBytes
        }
        Log.i(TAG, "parakeet model ${model.id} installed")
        // Every file is whole and checked now: a damaged model is fine again. One still being
        // checked is left to its check, which may find a file this run did not fetch.
        if (health(model) == ModelLoadGuard.Health.DAMAGED) marks.clear(model.id)
        report(currentState(model))
    }

    /** Stops a download and lets go of its unfinished files; complete ones stay for another start. */
    fun cancel(model: ParakeetModel) {
        turns.getOrPut(model.id) { AtomicInteger() }.incrementAndGet()
        calls.remove(model.id)?.cancel()
        jobs[model.id]?.cancel()
        setState(model, currentState(model))
        // After the download that was cut has ended, before one started afterwards begins.
        scope.launch(Dispatchers.IO) { files.getValue(model.id).withLock { model.discardKept(dirOf(model)) } }
    }

    /**
     * Off the main thread (the model's files take a moment to free), after a load or
     * transcription that runs has ended, and before a download started afterwards begins.
     */
    fun delete(model: ParakeetModel) {
        cancel(model)
        setState(model, ParakeetState.Missing)
        scope.launch(Dispatchers.IO) {
            files.getValue(model.id).withLock {
                runtime.whileUnloaded { dirOf(model).deleteRecursively() }
                marks.clear(model.id)
                // A cancelled download that only just ended may have shown its files again.
                if (jobs[model.id]?.isActive != true) setState(model, ParakeetState.Missing)
            }
        }
    }

    /**
     * Checks the files of a suspect model against their pinned hashes ([ModelLoadGuard]) - off
     * the main thread, after a download or delete that runs. Broken files are deleted, so the
     * next download fetches only them; all whole, the model is used again. The health it ends
     * in, or the one it had when it was not being checked.
     */
    suspend fun recheck(model: ParakeetModel): ModelLoadGuard.Health? = withContext(Dispatchers.IO) {
        files.getValue(model.id).withLock {
            val before = health(model)
            if (before != ModelLoadGuard.Health.CHECKING) return@withLock before
            val dir = dirOf(model)
            val broken = model.brokenFiles(dir)
            // Nothing of it left on the phone: nothing to be damaged either.
            val gone = model.files.none { File(dir, it.name).exists() }
            val health = if (gone) null else ModelLoadGuard.afterCheck(hashMatches = broken.isEmpty())
            if (health != null) {
                Log.w(TAG, "parakeet files damaged (${model.id}): ${broken.joinToString { it.name }}")
                runtime.whileUnloaded { broken.forEach { File(dir, it.name).delete() } }
            }
            marks.checked(model.id, health)
            if (jobs[model.id]?.isActive != true) setState(model, currentState(model))
            health
        }
    }

    private fun currentState(model: ParakeetModel): ParakeetState = when {
        health(model) == ModelLoadGuard.Health.DAMAGED -> ParakeetState.Failed(FileProblem.Damaged)
        model.isComplete(dirOf(model)) -> ParakeetState.Ready(model.totalBytes)
        else -> ParakeetState.Missing
    }

    private companion object {
        const val TAG = "Embersay"
        const val SPACE_MARGIN_BYTES = 64L * 1024 * 1024
    }
}
