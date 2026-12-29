package app.amethyst.core

import app.amethyst.core.dictation.LogBuffer
import app.amethyst.core.dictation.LogUploader
import app.amethyst.core.net.HttpBody
import app.amethyst.core.net.HttpResponse
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LogBufferTest {

    private val dir = Files.createTempDirectory("logbuffer").toFile()
    private var now = 1_000L

    private fun buffer(capBytes: Long = LogBuffer.CAP_BYTES, trouble: (String) -> Unit = {}) =
        LogBuffer(File(dir, "events.jsonl"), capBytes = capBytes, clock = { now }, trouble = trouble)

    @Test
    fun `the file holds at most a megabyte and the oldest events go first`() {
        assertEquals(1_048_576L, LogBuffer.CAP_BYTES)
        val file = File(dir, "events.jsonl")
        val buf = buffer()
        val payload = "x".repeat(2_500)
        repeat(500) { i ->
            now += 1
            buf.add("event", "i" to i, "data" to payload)
        }
        assertTrue(file.length() <= LogBuffer.CAP_BYTES, "file is ${file.length()} bytes")
        val lines = assertNotNull(buf.pending(Int.MAX_VALUE))
        assertTrue(lines.size in 1 until 500)
        val events = lines.map { Json.parseToJsonElement(it).jsonObject }
        assertEquals(499, events.last().getValue("f").jsonObject.getValue("i").jsonPrimitive.int)
        assertTrue(events.none { it.getValue("f").jsonObject.getValue("i").jsonPrimitive.int == 0 })
    }

    @Test
    fun `an event is one json line with structured fields and null for absent values`() {
        val buf = buffer()
        buf.add("failure", "run" to 7, "problem" to "ServiceDown", "http" to 503, "block" to null, "ok" to true, "ms" to 1200L)
        val line = assertNotNull(buf.pending(MAX_TEST_BATCH)).single()
        assertFalse(line.contains('\n'))
        val json = Json.parseToJsonElement(line).jsonObject
        assertEquals("failure", json.getValue("e").jsonPrimitive.content)
        val fields = json.getValue("f").jsonObject
        assertEquals(7, fields.getValue("run").jsonPrimitive.int)
        assertEquals("ServiceDown", fields.getValue("problem").jsonPrimitive.content)
        assertEquals(503, fields.getValue("http").jsonPrimitive.int)
        assertEquals("true", fields.getValue("ok").jsonPrimitive.content)
        assertEquals(1200L, fields.getValue("ms").jsonPrimitive.content.toLong())
        assertEquals("null", fields.getValue("block").toString())
    }

    @Test
    fun `a long field is cut so its line stays one whole json event`() {
        val buf = buffer()
        buf.add("event", "text" to "y".repeat(10_000))
        val line = assertNotNull(buf.pending(MAX_TEST_BATCH)).single()
        assertTrue(line.length <= LogBuffer.MAX_LINE_CHARS)
        assertNotNull(Json.parseToJsonElement(line).jsonObject)
    }

    @Test
    fun `sending goes in batches under the server's 256 KB limit and empties the buffer`() = runTest {
        val buf = buffer()
        val payload = "z".repeat(3_000)
        repeat(120) { i ->
            now += 1
            buf.add("event", "i" to i, "data" to payload)
        }
        val transport = FakeHttpTransport { HttpResponse(204, byteArrayOf()) }
        val uploader = LogUploader(transport, buf)
        assertTrue(uploader.send("https://pc.example/v1", "secret-key"))
        assertTrue(transport.requests.size > 1, "120 events of ~3 KB do not fit in one 256 KB request")
        assertEquals(0, buf.size())
        var lines = 0
        for (request in transport.requests) {
            assertEquals("POST", request.method)
            assertEquals("https://pc.example/v1/logs", request.url)
            assertEquals("Bearer secret-key", request.headers["Authorization"])
            assertEquals("text/plain", request.headers["Content-Type"])
            val body = request.body as HttpBody.Bytes
            assertTrue(body.bytes.size <= LogUploader.MAX_BATCH_BYTES, "batch of ${body.bytes.size} bytes")
            assertTrue(body.bytes.size < 256 * 1024, "batch of ${body.bytes.size} bytes is under the server's 256 KB")
            val sent = body.bytes.decodeToString().trimEnd('\n').split('\n')
            assertTrue(sent.all { it.isNotBlank() })
            lines += sent.size
        }
        assertEquals(120, lines)
        assertEquals("https://pc.example/v1/logs", LogUploader.endpoint("https://pc.example/v1/"))
    }

    @Test
    fun `an empty buffer sends nothing and reports success`() = runTest {
        val buf = buffer()
        val transport = FakeHttpTransport { error("no request expected") }
        assertTrue(LogUploader(transport, buf).send("https://pc.example/v1", "key"))
        assertTrue(transport.requests.isEmpty())
        assertNull(buf.pending(MAX_TEST_BATCH))
    }

    @Test
    fun `lines stay buffered when the server refuses or the connection fails`() = runTest {
        val buf = buffer()
        buf.add("stage", "run" to 1, "stage" to "CONNECTING", "ms" to 300)
        buf.add("failure", "run" to 1, "problem" to "ServiceDown", "http" to 503)
        val before = assertNotNull(buf.pending(MAX_TEST_BATCH))

        val refused = FakeHttpTransport { HttpResponse(503, byteArrayOf()) }
        assertFalse(LogUploader(refused, buf).send("https://pc.example/v1", "key"))
        assertEquals(2, buf.size())
        assertEquals(before, buf.pending(MAX_TEST_BATCH))

        val offline = FakeHttpTransport { throw IOException("unreachable") }
        assertFalse(LogUploader(offline, buf).send("https://pc.example/v1", "key"))
        assertEquals(2, buf.size())
        assertEquals(before, buf.pending(MAX_TEST_BATCH))

        // The next try sends all of them and lets them go.
        val online = FakeHttpTransport { HttpResponse(204, byteArrayOf()) }
        assertTrue(LogUploader(online, buf).send("https://pc.example/v1", "key"))
        assertEquals(1, online.requests.size)
        val body = online.requests.single().body as HttpBody.Bytes
        assertEquals(2, body.bytes.decodeToString().trimEnd('\n').split('\n').size)
        assertEquals(0, buf.size())
        assertNull(buf.pending(MAX_TEST_BATCH))
    }

    @Test
    fun `a batch refused as too large is dropped but the rest still goes`() = runTest {
        val buf = buffer()
        repeat(70) { i ->
            now += 1
            buf.add("event", "i" to i, "data" to "q".repeat(3_000))
        }
        val bodies = mutableListOf<Int>()
        val transport = FakeHttpTransport { request ->
            val size = (request.body as HttpBody.Bytes).bytes.size
            bodies += size
            if (bodies.size == 1) HttpResponse(413, byteArrayOf()) else HttpResponse(204, byteArrayOf())
        }
        assertTrue(LogUploader(transport, buf).send("https://pc.example/v1", "key"))
        assertTrue(bodies.size > 1)
        assertEquals(0, buf.size())
    }

    @Test
    fun `the trouble callback hears a file that cannot be written without throwing`() {
        val file = File(dir, "not-a-directory")
        file.writeText("x")
        val problems = mutableListOf<String>()
        val buf = LogBuffer(File(file, "events.jsonl"), trouble = { problems += it })
        buf.add("event", "run" to 1)
        assertTrue(problems.single().startsWith("log event not written:"))
        assertEquals(0, buf.size())
    }

    @Test
    fun `a smaller cap keeps the newest half and stays under the cap`() {
        val file = File(dir, "small.jsonl")
        val buf = LogBuffer(file, capBytes = 1_000, clock = { now })
        repeat(40) { i ->
            now += 1
            buf.add("event", "i" to i, "data" to "x".repeat(60))
        }
        assertTrue(file.length() <= 1_000, "file is ${file.length()} bytes")
        val lines = assertNotNull(buf.pending(Int.MAX_VALUE))
        val first = Json.parseToJsonElement(lines.first()).jsonObject.getValue("f").jsonObject.getValue("i").jsonPrimitive.int
        val last = Json.parseToJsonElement(lines.last()).jsonObject.getValue("f").jsonObject.getValue("i").jsonPrimitive.int
        assertEquals(39, last)
        assertTrue(first > 0, "the oldest events were dropped")
    }

    private companion object {
        const val MAX_TEST_BATCH = 1024 * 1024
    }
}
