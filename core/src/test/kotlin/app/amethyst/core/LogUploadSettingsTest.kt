package app.amethyst.core

import app.amethyst.core.engine.EnginePresets
import app.amethyst.core.engine.Servers
import app.amethyst.core.settings.AmethystSettings
import app.amethyst.core.settings.EngineConfig
import app.amethyst.core.settings.LogUploadSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LogUploadSettingsTest {

    private val own = EngineConfig.fromPreset(EnginePresets.SELF_HOSTED).copy(
        id = "self-hosted",
        baseUrl = "http://192.168.1.20:8765/v1",
        apiKeyAlias = "key.self-hosted",
    )
    private val pc = Servers.newServer("server-abc123", null).copy(baseUrl = "http://amber.lan:8765", modelId = "large")
    private val groq = EngineConfig.fromPreset(EnginePresets.GROQ)
    private val openai = EngineConfig.fromPreset(EnginePresets.OPENAI)
    private val tinfoil = EngineConfig.fromPreset(EnginePresets.TINFOIL)

    private fun settings(vararg engines: EngineConfig, active: String = engines.first().id) =
        AmethystSettings.defaults(TEST_PHONE).copy(engines = engines.toList(), activeEngineId = active)

    @Test
    fun `the active own server is the prefill, else the first own server with an address`() {
        assertEquals(own.id, LogUploadSettings.ownServer(settings(groq, own, pc, active = own.id))?.id)
        assertEquals(own.id, LogUploadSettings.ownServer(settings(groq, own, pc, active = groq.id))?.id)
        assertEquals(pc.id, LogUploadSettings.ownServer(settings(groq, pc, active = pc.id))?.id)
    }

    @Test
    fun `known services and own servers without an address are no prefill`() {
        val unconfigured = EngineConfig.fromPreset(EnginePresets.SELF_HOSTED).copy(baseUrl = null)
        val noAddress = EngineConfig.fromPreset(EnginePresets.SELF_HOSTED).copy(baseUrl = "  ")
        assertNull(LogUploadSettings.ownServer(settings(groq)))
        assertNull(LogUploadSettings.ownServer(settings(groq, openai)))
        assertNull(LogUploadSettings.ownServer(settings(tinfoil, groq, unconfigured, noAddress)))
    }

    @Test
    fun `the log api root is v1 whatever the address spelling, and null when empty`() {
        assertEquals("https://speech.example.com/v1", LogUploadSettings(baseUrl = "https://speech.example.com").apiRoot())
        assertEquals("https://speech.example.com/v1", LogUploadSettings(baseUrl = " https://speech.example.com/v1/ ").apiRoot())
        assertNull(LogUploadSettings(baseUrl = null).apiRoot())
        assertNull(LogUploadSettings(baseUrl = "   ").apiRoot())
    }
}
