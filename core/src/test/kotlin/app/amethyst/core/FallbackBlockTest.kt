package app.amethyst.core

import app.amethyst.core.engine.EnginePresets
import app.amethyst.core.engine.EngineTrust
import app.amethyst.core.engine.FallbackBlock
import app.amethyst.core.engine.Problem
import app.amethyst.core.engine.SttFailure
import app.amethyst.core.privacy.TrustLevel
import app.amethyst.core.settings.AmethystSettings
import app.amethyst.core.settings.EngineConfig
import app.amethyst.core.settings.FallbackMode
import app.amethyst.core.settings.FallbackSettings
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FallbackBlockTest {

    private val trustOf: (EngineConfig) -> TrustLevel = { EngineTrust.forDisplay(it, onDeviceSpeech = true) }

    private val groq = EngineConfig.fromPreset(EnginePresets.GROQ)
    private val openai = EngineConfig.fromPreset(EnginePresets.OPENAI)
    private val tinfoil = EngineConfig.fromPreset(EnginePresets.TINFOIL)
    private val parakeet = EngineConfig.fromPreset(EnginePresets.LOCAL_PARAKEET)
    private val whisper = EngineConfig.fromPreset(EnginePresets.LOCAL_WHISPER)

    private val offline = SttFailure(Problem.NoConnection("test"), "unknown host", cause = IOException("unknown host"))

    private fun settings(
        vararg engines: EngineConfig,
        fallback: FallbackSettings = FallbackSettings(),
    ): AmethystSettings = AmethystSettings.defaults(TEST_PHONE).copy(
        engines = engines.toList(),
        activeEngineId = engines.first().id,
        fallback = fallback,
    )

    @Test
    fun `fallback off is the reason only when another engine could have stepped in`() {
        val block = FallbackBlock.noneLeft(
            settings(groq, parakeet, fallback = FallbackSettings(mode = FallbackMode.OFF)),
            groq, offline, trustOf,
        )
        assertEquals(FallbackBlock.Off, block)
        // No engine to step in at all: that is why, not the switch.
        assertEquals(FallbackBlock.NoPhoneModel, FallbackBlock.noneLeft(settings(groq, fallback = FallbackSettings(mode = FallbackMode.OFF)), groq, offline, trustOf))
    }

    @Test
    fun `no phone model is the reason when only Android's own or servers are added`() {
        assertEquals(FallbackBlock.NoPhoneModel, FallbackBlock.noneLeft(settings(groq), groq, offline, trustOf))
        assertEquals(FallbackBlock.NoPhoneModel, FallbackBlock.noneLeft(settings(groq, openai), groq, offline, trustOf))
    }

    @Test
    fun `nothing is reported when the failure needs the user, not another engine`() {
        val rejected = SttFailure(Problem.KeyRejected("Groq"), "HTTP 401", statusCode = 401)
        assertNull(FallbackBlock.noneLeft(settings(groq, parakeet), groq, rejected, trustOf))
    }

    @Test
    fun `a picked fallback that is gone or less private is named`() {
        val removed = FallbackBlock.noneLeft(
            settings(groq, parakeet, fallback = FallbackSettings(mode = FallbackMode.ENGINE, engineId = "gone")),
            groq, offline, trustOf,
        )
        assertEquals(FallbackBlock.PickedRemoved("gone"), removed)
        assertEquals(FallbackBlock.PickedRemoved(""), FallbackBlock.picked(settings(groq, parakeet, fallback = FallbackSettings(FallbackMode.ENGINE, null)), groq, trustOf))

        val lessPrivate = FallbackBlock.picked(
            settings(tinfoil, groq, fallback = FallbackSettings(FallbackMode.ENGINE, groq.id)),
            tinfoil, trustOf,
        )
        assertEquals(FallbackBlock.PickedLessPrivate(groq), lessPrivate)
        assertNull(FallbackBlock.picked(settings(groq, openai, fallback = FallbackSettings(FallbackMode.ENGINE, openai.id)), groq, trustOf))
        // A picked engine that can step in is no block at all.
        assertNull(FallbackBlock.noneLeft(settings(groq, parakeet, fallback = FallbackSettings(FallbackMode.ENGINE, parakeet.id)), groq, offline, trustOf))
    }

    @Test
    fun `on this phone only, a picked server or Android's own is named as not on the phone`() {
        val android = EngineConfig.fromPreset(EnginePresets.ANDROID_ON_DEVICE)
        val outOfMemory = SttFailure(Problem.OutOfMemory, "parakeet: out of memory")
        fun onPhoneOnly(picked: String) = settings(parakeet, whisper, groq, android, fallback = FallbackSettings(FallbackMode.ENGINE, picked)).copy(phoneOnly = true)
        assertEquals(FallbackBlock.NotOnPhone(groq), FallbackBlock.noneLeft(onPhoneOnly(groq.id), parakeet, outOfMemory, trustOf))
        assertEquals(FallbackBlock.NotOnPhone(android), FallbackBlock.noneLeft(onPhoneOnly(android.id), parakeet, outOfMemory, trustOf))
        assertEquals(FallbackBlock.NotOnPhone(groq), FallbackBlock.picked(onPhoneOnly(groq.id), parakeet, trustOf))
        // A model on the phone picked: no block, as before.
        assertNull(FallbackBlock.noneLeft(onPhoneOnly(whisper.id), parakeet, outOfMemory, trustOf))
        // With no other model on the phone, that is the reason - not Android's own, which is there.
        assertEquals(FallbackBlock.NoPhoneModel, FallbackBlock.noneLeft(settings(parakeet, android).copy(phoneOnly = true), parakeet, outOfMemory, trustOf))
        // Off, Android's own on the phone counts again.
        assertNull(FallbackBlock.noneLeft(settings(parakeet, android, fallback = FallbackSettings(FallbackMode.ENGINE, android.id)), parakeet, outOfMemory, trustOf))
    }

    @Test
    fun `a model not downloaded, too big for memory or prepared and failed is named before the try`() {
        val both = settings(groq, parakeet, whisper)
        assertEquals(
            FallbackBlock.NotDownloaded(parakeet),
            FallbackBlock.noneLeft(both, groq, offline, trustOf, notReady = listOf(parakeet)),
        )
        assertEquals(
            FallbackBlock.TooBigForMemory(parakeet),
            FallbackBlock.noneLeft(both, groq, offline, trustOf, tooBig = listOf(parakeet)),
        )
        assertEquals(
            FallbackBlock.PreparedFailed(parakeet, Problem.OutOfMemory),
            FallbackBlock.noneLeft(both, groq, offline, trustOf, prepared = parakeet to Problem.OutOfMemory),
        )
        // What could not be downloaded says more than what did not fit after memory ran out.
        assertEquals(
            FallbackBlock.NotDownloaded(parakeet),
            FallbackBlock.noneLeft(both, groq, offline, trustOf, notReady = listOf(parakeet), tooBig = listOf(whisper)),
        )
        assertNull(FallbackBlock.noneLeft(both, groq, offline, trustOf))
    }

    @Test
    fun `the deepest reason names a fallback that ran and failed before one that never started`() {
        val failed = FallbackBlock.Failed(parakeet, Problem.LocalModelFailed)
        val notDownloaded = FallbackBlock.NotDownloaded(parakeet)
        val tooBig = FallbackBlock.TooBigForMemory(parakeet)
        assertEquals(failed, FallbackBlock.deepest(listOf(tooBig, notDownloaded, failed)))
        assertEquals(notDownloaded, FallbackBlock.deepest(listOf(tooBig, notDownloaded)))
        assertEquals(FallbackBlock.PreparedFailed(whisper, Problem.LocalModelFailed), FallbackBlock.deepest(listOf(FallbackBlock.PreparedFailed(whisper, Problem.LocalModelFailed), tooBig)))
        assertNull(FallbackBlock.deepest(emptyList()))
    }

    @Test
    fun `every reason has a line with ids and problem types only`() {
        assertEquals("fallback off", FallbackBlock.Off.line())
        assertEquals("no speech model on the phone to step in", FallbackBlock.NoPhoneModel.line())
        assertEquals("picked fallback gone removed", FallbackBlock.PickedRemoved("gone").line())
        assertEquals("picked fallback (none) removed", FallbackBlock.PickedRemoved("").line())
        assertTrue(FallbackBlock.PickedLessPrivate(groq).line().contains("picked fallback ${groq.id} is less private"))
        assertTrue(FallbackBlock.NotOnPhone(groq).line().contains("picked fallback ${groq.id} is not on the phone"))
        assertTrue(FallbackBlock.NotDownloaded(parakeet).line().contains("fallback ${parakeet.id}: model not downloaded"))
        assertTrue(FallbackBlock.TooBigForMemory(parakeet).line().contains("fallback ${parakeet.id}: too big for the phone's memory"))
        assertTrue(FallbackBlock.PreparedFailed(parakeet, Problem.OutOfMemory).line().contains("fallback ${parakeet.id}, prepared on the phone, failed: OutOfMemory"))
        val failed = FallbackBlock.Failed(parakeet, Problem.LocalModelFailed)
        assertIs<FallbackBlock.Failed>(failed)
        assertTrue(failed.line().contains("fallback ${parakeet.id} failed: LocalModelFailed"))
    }
}
