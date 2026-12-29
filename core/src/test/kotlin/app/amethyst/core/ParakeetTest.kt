package app.amethyst.core

import app.amethyst.core.engine.Problem
import app.amethyst.core.audio.PcmAudio
import app.amethyst.core.engine.SttFailure
import app.amethyst.core.engine.TranscribeOptions
import app.amethyst.core.engine.download.DownloadAnswer
import app.amethyst.core.engine.download.DownloadTransport
import app.amethyst.core.engine.sherpa.ParakeetEngine
import app.amethyst.core.engine.sherpa.ParakeetModel
import app.amethyst.core.engine.sherpa.ParakeetModels
import app.amethyst.core.engine.sherpa.TransducerRuntime
import app.amethyst.core.privacy.TrustLevel
import kotlinx.coroutines.test.runTest
import java.io.File
import java.security.MessageDigest
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ParakeetTest {

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun `a file lands only when size and hash match`() {
        val dir = createTempDirectory().toFile()
        val bytes = "tokens".encodeToByteArray()
        val server = DownloadTransport { _, _ -> DownloadAnswer(200, null, null, null, bytes.inputStream()) }
        val good = ParakeetModel.FileSpec("tokens.txt", bytes.size.toLong(), sha(bytes))

        assertTrue(ParakeetModels.V3.download(good, dir, server).run().isSuccess)
        assertTrue(File(dir, "tokens.txt").isFile)

        val tampered = good.copy(name = "joiner.int8.onnx", sha256 = "0".repeat(64))
        assertTrue(ParakeetModels.V3.download(tampered, dir, server).run().isFailure)
        assertFalse(File(dir, "joiner.int8.onnx").exists(), "a bad file never takes the target's place")
        assertFalse(File(dir, "joiner.int8.onnx.part").exists())
    }

    @Test
    fun `what still has to come leaves out complete files and kept bytes`() {
        val dir = createTempDirectory().toFile()
        val model = ParakeetModels.V3
        assertEquals(model.totalBytes, model.missingBytes(dir))
        assertEquals(model.files, model.missing(dir))
        val tokens = model.files.last()
        File(dir, tokens.name + ".part").writeBytes(ByteArray(1_000))
        assertEquals(model.totalBytes - 1_000, model.missingBytes(dir))
        model.discardKept(dir)
        assertEquals(model.totalBytes, model.missingBytes(dir))
        File(dir, tokens.name).writeBytes(ByteArray(tokens.sizeBytes.toInt()))
        assertEquals(model.totalBytes - tokens.sizeBytes, model.missingBytes(dir))
        assertEquals(model.files.dropLast(1), model.missing(dir))
    }

    @Test
    fun `the model is complete only with every file at its pinned size`() {
        val dir = createTempDirectory().toFile()
        val model = ParakeetModels.V3
        assertFalse(model.isComplete(dir))
        assertEquals(4, model.files.size)
        assertTrue(model.totalBytes > 600_000_000)
        val unified = ParakeetModels.UNIFIED_EN
        assertEquals(5, unified.files.size)
        assertFalse(unified.isComplete(dir))
        val psy2 = ParakeetModels.TRANSCRIBE_PSY2
        assertEquals(4, psy2.files.size)
        assertFalse(psy2.isComplete(dir))
    }

    @Test
    fun `variants are found by model id, null is the default v3`() {
        assertEquals(ParakeetModels.V3, ParakeetModels.byId(null))
        assertEquals(ParakeetModels.V3, ParakeetModels.byId("parakeet-tdt-0.6b-v3-int8"))
        assertEquals(ParakeetModels.UNIFIED_EN, ParakeetModels.byId("parakeet-unified-en-0.6b-int8"))
        assertEquals(ParakeetModels.TRANSCRIBE_PSY2, ParakeetModels.byId("transcribepsy2-250m-eu-sub-int8"))
        assertNull(ParakeetModels.byId("parakeet-unknown"))
        assertEquals(listOf(ParakeetModels.V3, ParakeetModels.UNIFIED_EN, ParakeetModels.TRANSCRIBE_PSY2), ParakeetModels.all)
        assertEquals(ParakeetModels.V3, ParakeetModels.default)
    }

    @Test
    fun `v3 keeps its id and files, the new variants pin their sizes and joiners`() {
        // An existing v3 download lives in models/parakeet-tdt-0.6b-v3-int8 and must stay usable.
        assertEquals("parakeet-tdt-0.6b-v3-int8", ParakeetModels.V3.id)
        assertEquals("joiner.int8.onnx", ParakeetModels.V3.joiner)
        assertEquals(ParakeetModel.FileSpec("encoder.int8.onnx", 652_184_281, "acfc2b4456377e15d04f0243af540b7fe7c992f8d898d751cf134c3a55fd2247"), ParakeetModels.V3.files.first())

        val unified = ParakeetModels.UNIFIED_EN
        assertEquals("joiner.int8.onnx", unified.joiner)
        assertEquals(663_067_798L, unified.totalBytes)
        assertTrue(unified.files.any { it.name == "encoder.int8.weights" && it.sizeBytes == 611_491_584L })
        assertTrue(unified.url(unified.files.first()).startsWith("https://huggingface.co/csukuangfj2/"))

        val psy2 = ParakeetModels.TRANSCRIBE_PSY2
        assertEquals("joiner.onnx", psy2.joiner)
        assertEquals(301_549_415L, psy2.totalBytes)
        assertTrue(psy2.url(psy2.files.first()).startsWith("https://github.com/rode-a-code/amber/releases/download/models-transcribepsy2-1/"))
    }

    private class FakeRuntime(private val answer: String = " Hallo Welt. ", private val fail: Exception? = null) : TransducerRuntime {
        var loaded: String? = null
        var samples = 0
        override fun ensureLoaded(modelDir: String) { loaded = modelDir }
        override fun transcribe(samples: FloatArray): String {
            fail?.let { throw it }
            this.samples = samples.size
            return answer
        }
    }

    private fun engine(runtime: TransducerRuntime) =
        ParakeetEngine("local-parakeet", "Parakeet", "/models/parakeet", runtime, clock = { 0L })

    @Test
    fun `recognizes on the device and trims the text`() = runTest {
        val runtime = FakeRuntime()
        val transcript = engine(runtime).transcribe(PcmAudio(ShortArray(32_000)), TranscribeOptions(languageTag = "de,en")).getOrThrow()
        assertEquals("Hallo Welt.", transcript.text)
        assertEquals(TrustLevel.ON_DEVICE, transcript.trustLevel)
        assertEquals("/models/parakeet", runtime.loaded)
        assertEquals(32_000, runtime.samples)
    }

    @Test
    fun `empty output is nothing recognized, a crash is a readable failure`() = runTest {
        val empty = engine(FakeRuntime(answer = "  ")).transcribe(PcmAudio(ShortArray(16_000)), TranscribeOptions())
        assertTrue(assertIs<SttFailure>(empty.exceptionOrNull()).nothingRecognized)

        val crash = engine(FakeRuntime(fail = IllegalStateException("onnx"))).transcribe(PcmAudio(ShortArray(16_000)), TranscribeOptions())
        assertEquals(Problem.LocalModelFailed, assertIs<SttFailure>(crash.exceptionOrNull()).problem)
    }
}
