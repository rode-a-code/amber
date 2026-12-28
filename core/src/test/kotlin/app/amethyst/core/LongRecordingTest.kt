package app.amethyst.core

import app.amethyst.core.audio.BlockedAudio
import app.amethyst.core.audio.PartAudio
import app.amethyst.core.audio.PcmAudio
import app.amethyst.core.capture.PcmAccumulator
import app.amethyst.core.engine.OpenAiCompatibleEngine
import app.amethyst.core.engine.TranscribeOptions
import app.amethyst.core.net.HttpBody
import app.amethyst.core.net.MultipartPart
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A recording of an hour - 115 MB at 16 kHz, too much to hold twice on a phone with a small
 * heap - from the recorder's frames to the upload, never copied whole. At 1 kHz the hour is
 * 7 MB: the same code path, a sixteenth of the memory.
 */
class LongRecordingTest {

    private val rate = 1_000
    private val hour = 3_600_000

    /** Each sample tells where it is. */
    private fun sample(i: Int): Short = (i % 30_000 - 15_000).toShort()

    /** [ms] of audio as the recorder delivers them: 20 ms frames. */
    private fun record(ms: Int): PcmAccumulator = PcmAccumulator(rate).also { accumulator ->
        val frame = ShortArray(rate / 50)
        val total = (ms.toLong() * rate / 1000).toInt()
        var at = 0
        while (at < total) {
            for (k in frame.indices) frame[k] = sample(at + k)
            accumulator.append(frame, minOf(frame.size, total - at))
            at += frame.size
        }
    }

    private fun oneArray(frames: Int) = PcmAudio(ShortArray(frames) { sample(it) }, rate)

    @Test
    fun `an hour is kept in blocks and read a piece at a time`() {
        val blocked = assertIs<BlockedAudio>(record(hour).build())
        assertEquals(hour, blocked.frameCount)
        assertEquals(hour.toLong(), blocked.durationMs)
        assertEquals(PcmAudio.WAV_HEADER_SIZE + hour * 2L, blocked.wavSize())
        assertFalse(blocked.isEmpty())
        assertFailsWith<UnsupportedOperationException> { blocked.samples }

        // Pieces across block edges and off the end: a copy of exactly what was asked for.
        for ((from, to) in listOf(0 to 20, 63_990 to 64_010, 127_990 to 128_020, 3_599_990 to 3_600_000, 3_600_000 to 3_600_010, 7 to 3)) {
            val end = to.coerceIn(from, hour)
            val piece = blocked.piece(from, to)
            assertEquals(end - from, piece.size, "$from..$to")
            assertContentEquals(ShortArray(end - from) { sample(from + it) }, piece, "$from..$to")
        }

        // A chunk-sized part is a copy - nothing waiting to be recognized holds the hour's blocks -
        // and right where the whole is.
        val part = blocked.part(1_000_000, 1_000_320)
        assertFalse(part is PartAudio || part is BlockedAudio, "a copy")
        assertEquals(320, part.frameCount)
        assertContentEquals(ShortArray(320) { sample(1_000_000 + it) }, part.samples)
        assertEquals(PcmAudio.WAV_HEADER_SIZE + 640L, part.wavSize(), "a part's WAV is its own")
        assertContentEquals(PcmAudio(ShortArray(320) { sample(1_000_000 + it) }, rate).toWav(), part.toWav())
        // A long stretch is a view of the same blocks.
        val view = assertIs<PartAudio>(blocked.part(1_000_000, 1_200_000))
        assertEquals(200_000, view.frameCount)
        assertContentEquals(ShortArray(10) { sample(1_000_010 + it) }, view.piece(10, 20))
        assertContentEquals(ShortArray(10) { sample(1_100_020 + it) }, view.part(100_020, 100_030).samples)
        assertEquals(200_000, view.samples.size)
        assertTrue(blocked.part(hour, hour + 5).isEmpty())
        assertTrue(blocked.part(-5, 0).isEmpty())
    }

    @Test
    fun `the loudness over pieces is the loudness of the whole`() {
        val blocked = assertIs<BlockedAudio>(record(hour).build())
        assertEquals(oneArray(200_000).rms(), blocked.rms(0, 200_000), 1e-9)
        assertEquals(PcmAudio.rms(oneArray(250_000).samples, 50_000, 200_000), blocked.rms(50_000, 250_000), 1e-9)
        assertEquals(oneArray(hour).rms(), blocked.rms(), 1e-6)
        assertEquals(0.0, blocked.rms(hour, hour))
    }

    @Test
    fun `the wav of an hour streams in pieces as the wav of one array`() {
        val blocked = record(hour).build()
        val expected = oneArray(hour).toWav()
        val got = ByteArray(expected.size)
        blocked.wavStream().use { stream ->
            var at = 0
            while (at < got.size) {
                val n = stream.read(got, at, minOf(8_192, got.size - at))
                assertTrue(n > 0, "the stream ended at $at")
                at += n
            }
            assertEquals(-1, stream.read(), "nothing after the end")
        }
        assertContentEquals(expected, got)
        assertEquals(36 + hour * 2, readLe32(got, 4), "the RIFF size of an hour")
        assertEquals(rate, readLe32(got, 24), "the sample rate")
    }

    @Test
    fun `a dictation of ordinary length is one array, as ever`() {
        val twoMinutes = record(120_000).build()
        assertFalse(twoMinutes is BlockedAudio, "two minutes are one array")
        assertEquals(120_000, twoMinutes.samples.size)
        assertContentEquals(oneArray(120_000).toWav(), twoMinutes.toWav())
        assertEquals(PcmAudio.WAV_HEADER_SIZE + 240_000, twoMinutes.wavStream().use { it.readBytes() }.size)
        // Beyond, in blocks - also just beyond.
        assertIs<BlockedAudio>(record(120_001).build())
        assertIs<BlockedAudio>(record(hour).build())
        assertIs<BlockedAudio>(record(3_600_001).build())
    }

    @Test
    fun `building changes nothing - the tail of a chunked dictation is right before it and after`() {
        // The recorder builds the whole recording, then slices the last part of a chunked
        // dictation off the same accumulator (AudioCapture); the other order just the same.
        for (buildFirst in listOf(true, false)) {
            val accumulator = record(hour)
            val cut = hour - 25_000
            var whole: PcmAudio? = null
            var tail: PcmAudio? = null
            if (buildFirst) {
                whole = accumulator.build()
                tail = accumulator.slice(cut)
            } else {
                tail = accumulator.slice(cut)
                whole = accumulator.build()
            }
            assertEquals(hour, whole!!.frameCount)
            assertEquals(25_000, tail!!.frameCount, "the tail is what came after the last cut")
            assertContentEquals(ShortArray(25_000) { sample(cut + it) }, tail.piece(0, 25_000))
            assertEquals(hour, accumulator.sampleCount, "nothing was taken out")
        }
        // What is appended after a built recording goes on where it was; the built one keeps
        // the frames it had.
        val accumulator = record(1_000)
        val first = accumulator.build()
        accumulator.append(shortArrayOf(7, 7, 7))
        assertEquals(1_000, first.frameCount)
        assertEquals(1_003, accumulator.build().frameCount)
        assertContentEquals(shortArrayOf(7, 7, 7), accumulator.build().piece(1_000, 1_003))
        accumulator.reset()
        assertEquals(0, accumulator.sampleCount)
        // A short recording's array is a copy: the accumulator stays as it was.
        val short = record(1_000)
        val one = short.build()
        assertEquals(1_000, short.sampleCount)
        assertFalse(one.samples === short.build().samples, "a copy each time")
        assertContentEquals(one.samples, short.build().samples)
    }

    @Test
    fun `a slice while recording is a view of a long recording and a copy of a short one`() {
        val long = record(hour)
        val view = assertIs<PartAudio>(long.slice(1_000_000, 1_200_000))
        assertContentEquals(ShortArray(400) { sample(1_000_000 + it) }, view.piece(0, 400))
        assertContentEquals(ShortArray(100) { sample(1_100_000 + it) }, view.piece(100_000, 100_100))
        assertEquals(200_000, view.samples.size)
        assertEquals(hour, long.sampleCount, "nothing was taken out")
        // A chunk is a copy, of a long recording as of a short one.
        val chunk = long.slice(1_000_000, 1_025_000)
        assertFalse(chunk is PartAudio || chunk is BlockedAudio, "a copy")
        assertContentEquals(ShortArray(25_000) { sample(1_000_000 + it) }, chunk.samples)
        val short = record(500).slice(100, 200)
        assertFalse(short is PartAudio || short is BlockedAudio, "a copy")
        assertContentEquals(ShortArray(100) { sample(100 + it) }, short.samples)
    }

    @Test
    fun `a long recording goes up as a stream from where it lies`() = runTest {
        val transport = FakeHttpTransport.json("""{"text":"ok"}""")
        val audio = record(hour).build()
        val transcript = OpenAiCompatibleEngine(
            id = "own",
            displayName = "Own server",
            baseUrl = "https://server.example/v1",
            modelId = "whisper",
            transport = transport,
            apiKeyProvider = { "key" },
        ).transcribe(audio, TranscribeOptions()).getOrThrow()

        val part = assertIs<MultipartPart.StreamPart>(assertIs<HttpBody.Multipart>(transport.requests.single().body).parts.single { it.name == "file" })
        assertEquals("dictation.wav", part.fileName)
        assertEquals("audio/wav", part.contentType)
        assertEquals(audio.wavSize(), part.length)
        val bytes = part.open().use { it.readBytes() }
        assertEquals(part.length.toInt(), bytes.size)
        assertContentEquals(oneArray(hour).toWav(), bytes)
        // Opened afresh each time: a body sent again on a fresh connection is whole again.
        assertEquals(part.length.toInt(), part.open().use { it.readBytes() }.size)
        assertEquals(part.length.toInt(), transcript.upload?.bytes)
    }

    private fun readLe32(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xFF) or
            ((b[at + 1].toInt() and 0xFF) shl 8) or
            ((b[at + 2].toInt() and 0xFF) shl 16) or
            ((b[at + 3].toInt() and 0xFF) shl 24)
}
