package app.amethyst.core.engine

import app.amethyst.core.net.HttpRequest
import app.amethyst.core.net.HttpTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/**
 * What an Amber server says of its speech model when asked (`GET <apiRoot>`, its "model" field):
 * "unloaded", "loading" or "ready". Null for anything else - absent, unreadable, another
 * server - which means no more than that the server is working on the recording.
 */
enum class ServerModelState {
    UNLOADED,
    LOADING,
    READY;

    companion object {
        /** How often the server is asked while a recording waits for its answer. */
        const val POLL_MS = 700L

        /** One ask may take this long; the next one comes anyway. */
        const val TIMEOUT_MS = 1_500L

        private val json = Json { ignoreUnknownKeys = true }

        /** The state in the probe's [body], or null when it says nothing usable. */
        fun parse(body: String?): ServerModelState? = try {
            when ((json.parseToJsonElement(body.orEmpty()).jsonObject["model"] as? JsonPrimitive)?.contentOrNull) {
                "unloaded" -> UNLOADED
                "loading" -> LOADING
                "ready" -> READY
                else -> null
            }
        } catch (e: Exception) {
            null
        }

        /** The probe: no key, no audio - an Amber PC or Amber Server has its key in the address's path, which this goes to like every request; never logged. */
        fun request(apiRoot: String): HttpRequest = HttpRequest(method = "GET", url = apiRoot, timeoutMs = TIMEOUT_MS)
    }
}

/**
 * Asks an Amber server how its speech model is doing while a recording waits for its answer,
 * about every [ServerModelState.POLL_MS], until the caller is cancelled - with the request, so
 * the asking never outlives it. Each readable answer goes to [onState]; a failed one changes
 * nothing. Nothing here can fail the dictation: the asking is cancelled with the request and
 * swallows its own errors.
 */
class ServerModelWatch(private val transport: HttpTransport, private val pollMs: Long = ServerModelState.POLL_MS) {

    suspend fun watch(apiRoot: String, onState: (ServerModelState) -> Unit) {
        while (true) {
            delay(pollMs)
            val state = try {
                transport.execute(ServerModelState.request(apiRoot)).takeIf { it.isSuccessful }?.let { ServerModelState.parse(it.bodyAsText()) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            if (state != null) onState(state)
        }
    }
}
