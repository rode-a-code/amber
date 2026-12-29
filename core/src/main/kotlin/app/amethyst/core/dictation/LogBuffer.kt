package app.amethyst.core.dictation

import app.amethyst.core.net.HttpBody
import app.amethyst.core.net.HttpRequest
import app.amethyst.core.net.HttpTransport
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

/**
 * Events for the log server the user switched on (Settings → About sayEmber → Send logs to a server),
 * one JSON line each, kept in a file until they can be sent - offline, or while the server is
 * down - and sent in batches ([LogUploader]) after a dictation.
 *
 * What goes into them is fields the app chooses: ids of the speech recognition and its model,
 * stages with their durations, HTTP status codes, types of failures, decisions of the fallback.
 * Never what was dictated, the audio, the own words, a field's text, an address or a key: an
 * event is built from values, never from a message that might quote any of them ([SttFailure.technical]
 * stays out). Fails open like the diagnostics: a file that cannot be written costs the log its
 * events, never the app anything - [trouble] hears the class of what went wrong.
 */
class LogBuffer(
    private val file: File,
    /** The file never holds more than this; the oldest lines go first. */
    private val capBytes: Long = CAP_BYTES,
    private val clock: () -> Long = System::currentTimeMillis,
    private val trouble: (String) -> Unit = {},
) {
    private val lock = Any()

    /** Counts the events of this process; with the time it names each line, so a sent one is found again. */
    private var sequence = 0L

    /** An event of [type] with its [fields]: a line in the file, the oldest gone when it is over its cap. */
    fun add(type: String, vararg fields: Pair<String, Any?>) = synchronized(lock) {
        val line = line(type, fields)
        try {
            file.parentFile?.mkdirs()
            if (file.exists() && file.length() + line.length + 1 > capBytes) trimLocked()
            file.appendText(line + "\n")
        } catch (e: Exception) {
            trouble("log event not written: ${e.javaClass.simpleName}")
        }
    }

    /** The oldest lines, as many as fit in [maxBytes] together; null when nothing is buffered. */
    fun pending(maxBytes: Int): List<String>? = synchronized(lock) {
        val lines = readLocked()
        if (lines.isEmpty()) return@synchronized null
        var bytes = 0
        val batch = ArrayList<String>()
        for (line in lines) {
            if (bytes + line.length + 1 > maxBytes && batch.isNotEmpty()) break
            batch += line
            bytes += line.length + 1
        }
        batch
    }

    /** [lines] leave the buffer: sent, or refused by the server as too large. Others, added since, stay. */
    fun remove(lines: Collection<String>) = synchronized(lock) {
        if (lines.isEmpty()) return@synchronized
        try {
            writeLocked(readLocked().filterNot { it in lines })
        } catch (e: Exception) {
            trouble("log buffer not rewritten: ${e.javaClass.simpleName}")
        }
    }

    fun clear() = synchronized(lock) {
        try {
            writeLocked(emptyList())
        } catch (e: Exception) {
            trouble("log buffer not cleared: ${e.javaClass.simpleName}")
        }
    }

    /** How many lines are buffered. */
    fun size(): Int = synchronized(lock) { readLocked().size }

    /** True when nothing is waiting to be sent. */
    fun isEmpty(): Boolean = synchronized(lock) { readLocked().isEmpty() }

    /** Over its cap: the newest lines that fit in half of it stay. */
    private fun trimLocked() {
        var bytes = 0L
        val kept = ArrayList<String>()
        for (line in readLocked().asReversed()) {
            if (bytes + line.length + 1 > capBytes / 2) break
            kept += line
            bytes += line.length + 1
        }
        writeLocked(kept.asReversed())
    }

    private fun readLocked(): List<String> =
        if (file.exists()) file.readLines().filter { it.isNotBlank() } else emptyList()

    private fun writeLocked(lines: List<String>) {
        if (lines.isEmpty()) {
            file.delete()
            return
        }
        val part = File(file.path + ".part")
        part.writeText(lines.joinToString("\n", postfix = "\n"))
        if (!part.renameTo(file)) {
            file.writeText(part.readText())
            part.delete()
        }
    }

    private fun line(type: String, fields: Array<out Pair<String, Any?>>): String {
        val at = clock()
        sequence++
        fun build(limit: Int?): String {
            fun trim(value: Any?): Any? = when (value) {
                null -> null
                is String -> if (limit == null) value else value.take(limit)
                is Iterable<*> -> value.map { trim(it) }
                else -> value
            }
            return JsonObject(
                linkedMapOf(
                    "id" to JsonPrimitive("$at-$sequence"),
                    "at" to JsonPrimitive(at),
                    "e" to JsonPrimitive(if (limit == null) type else type.take(limit)),
                    "f" to JsonObject(fields.associate { (key, value) -> key to field(trim(value)) }),
                ),
            ).toString()
        }
        val full = build(null)
        if (full.length <= MAX_LINE_CHARS) return full
        // The server cuts longer lines at 4 KB. A value that grew (a crash's frames) is cut here
        // instead, until the line fits as one whole JSON object.
        var limit = MAX_LINE_CHARS / 2
        while (limit >= 32) {
            val cut = build(limit)
            if (cut.length <= MAX_LINE_CHARS) return cut
            limit /= 2
        }
        return build(32)
    }

    private fun field(value: Any?): JsonElement = when (value) {
        null -> JsonNull
        is String -> JsonPrimitive(value)
        is Boolean -> JsonPrimitive(value)
        is Int -> JsonPrimitive(value)
        is Long -> JsonPrimitive(value)
        is Double -> JsonPrimitive(value)
        is Iterable<*> -> JsonArray(value.map { field(it) })
        else -> JsonPrimitive(value::class.java.name)
    }

    companion object {
        /** What the file holds at most: a megabyte, a few thousand events. */
        const val CAP_BYTES = 1_048_576L

        /** The server cuts a line at 4 KB; an event is a few hundred characters. */
        const val MAX_LINE_CHARS = 4_000
    }
}

/**
 * Sends what the [buffer] holds to a log server ([send]): batch by batch, oldest first, each
 * under [MAX_BATCH_BYTES] - the server takes 256 KB and answers 204. A batch it will not take
 * (413) is dropped rather than sent again for good; any other failure stops the sending, and
 * what is left waits for the next time. Never throws.
 */
class LogUploader(private val transport: HttpTransport, private val buffer: LogBuffer) {

    /** True when the buffer is empty now; false when a send failed and lines are left. */
    suspend fun send(apiRoot: String, key: String): Boolean {
        while (true) {
            val batch = buffer.pending(MAX_BATCH_BYTES) ?: return true
            val response = try {
                transport.execute(request(apiRoot, key, batch))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return false
            }
            when {
                response.isSuccessful || response.code == 413 -> buffer.remove(batch)
                else -> return false
            }
        }
    }

    companion object {
        /** Under the server's limit of 256 KB, with room for the line ends. */
        const val MAX_BATCH_BYTES = 200 * 1024

        /** Where a log server takes its lines: under the same /v1 root as its speech recognition. */
        fun endpoint(apiRoot: String): String = apiRoot.trim().trimEnd('/') + "/logs"

        /** The lines as one text body, with the key as a bearer token; the key is never logged. */
        fun request(apiRoot: String, key: String, lines: List<String>): HttpRequest = HttpRequest(
            method = "POST",
            url = endpoint(apiRoot),
            headers = mapOf("Authorization" to "Bearer $key", "Content-Type" to "text/plain"),
            body = HttpBody.Bytes(lines.joinToString("\n", postfix = "\n").encodeToByteArray(), "text/plain"),
            timeoutMs = 15_000,
        )
    }
}
