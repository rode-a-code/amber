package app.amethyst.data

import android.content.Context
import app.amethyst.core.dictation.LogBuffer
import app.amethyst.core.dictation.LogUploader
import app.amethyst.core.net.HttpTransport
import app.amethyst.core.settings.AmethystSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The app's event log on its way to a server of the user's ([AmethystSettings.logs]): events
 * go to a file capped at 1 MB ([LogBuffer]) and leave in the background - never on a
 * dictation's way - after a dictation, after a failure, at app start and on "Send now". Off by
 * default. The events carry ids, durations and failure types only: never a dictated word, an
 * address or a key ([DictationController] decides what an event says).
 */
class LogUpload(
    context: Context,
    private val settings: StateFlow<AmethystSettings>,
    private val transport: HttpTransport,
    private val key: () -> String?,
    private val scope: CoroutineScope,
    private val versionName: String,
) {
    /** The outcome of the last sending, for the settings page; null until one happened. */
    sealed interface SendResult {
        data object Ok : SendResult
        data object Error : SendResult
    }

    private val buffer = LogBuffer(File(context.filesDir, "logs/events.jsonl"))
    /** One sending at a time; a flush asked for meanwhile waits its turn. */
    private val sendLock = Mutex()
    private val _lastResult = MutableStateFlow<SendResult?>(null)
    val lastResult: StateFlow<SendResult?> = _lastResult.asStateFlow()

    /** Adds an event with [fields] - structured values only; nothing while the log is off. */
    fun log(type: String, vararg fields: Pair<String, Any?>) {
        if (!settings.value.logs.enabled) return
        buffer.add(type, "app" to versionName, *fields)
    }

    /**
     * Sends what is waiting, in the background, when the log is on and the server has an
     * address and a key; one sending at a time. Nothing waits for it.
     */
    fun flush() {
        val logs = settings.value.logs
        if (!logs.enabled) return
        val apiRoot = logs.apiRoot() ?: return
        send(apiRoot, { key() }, requireEnabled = true)
    }

    /**
     * "Send now" from the settings page: sends what is waiting with the address and key entered
     * there, even before the settings flow caught up with them. Nothing is sent while the log
     * is off; the page keeps the button disabled then.
     */
    fun sendNow(apiRoot: String?, apiKey: String?) {
        if (apiRoot == null || apiKey == null) {
            _lastResult.value = SendResult.Error
            return
        }
        send(apiRoot, { apiKey }, requireEnabled = true, reportEmpty = true)
    }

    private fun send(apiRoot: String, apiKey: () -> String?, requireEnabled: Boolean, reportEmpty: Boolean = false) {
        scope.launch {
            sendLock.withLock {
                if (requireEnabled && !settings.value.logs.enabled) return@withLock
                if (buffer.isEmpty()) {
                    if (reportEmpty) _lastResult.value = SendResult.Ok
                    return@withLock
                }
                val ok = try {
                    // Read inside the guard: the encrypted store can refuse and throw.
                    withContext(Dispatchers.IO) {
                        val key = apiKey() ?: return@withContext false
                        LogUploader(transport, buffer).send(apiRoot, key)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    false
                }
                _lastResult.value = if (ok) SendResult.Ok else SendResult.Error
            }
        }
    }

    /** What was collected while the log was on goes when it is switched off: none of it is sent later. */
    fun forget() {
        buffer.clear()
        _lastResult.value = null
    }
}
