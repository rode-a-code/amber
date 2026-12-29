package app.amethyst.core

import app.amethyst.core.engine.ServerModelState
import app.amethyst.core.engine.TranscribeStage
import app.amethyst.core.engine.TranscribeStages
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TranscribeStageTest {

    @Test
    fun `upload progress is connecting before the first byte, sending while bytes go out, then server transcribing`() {
        assertNull(TranscribeStages.afterUpload(sent = 0, total = 1_000))
        assertNull(TranscribeStages.afterUpload(sent = -1, total = 1_000))
        assertEquals(TranscribeStage.SENDING, TranscribeStages.afterUpload(sent = 1, total = 1_000))
        assertEquals(TranscribeStage.SENDING, TranscribeStages.afterUpload(sent = 999, total = 1_000))
        assertEquals(TranscribeStage.SERVER_TRANSCRIBING, TranscribeStages.afterUpload(sent = 1_000, total = 1_000))
        assertEquals(TranscribeStage.SERVER_TRANSCRIBING, TranscribeStages.afterUpload(sent = 1_001, total = 1_000))
    }

    @Test
    fun `only a loading server model has its own stage while the answer is awaited`() {
        assertEquals(TranscribeStage.SERVER_LOADING_MODEL, TranscribeStages.whileWaiting(ServerModelState.LOADING))
        assertEquals(TranscribeStage.SERVER_TRANSCRIBING, TranscribeStages.whileWaiting(ServerModelState.READY))
        assertEquals(TranscribeStage.SERVER_TRANSCRIBING, TranscribeStages.whileWaiting(ServerModelState.UNLOADED))
        assertEquals(TranscribeStage.SERVER_TRANSCRIBING, TranscribeStages.whileWaiting(null))
    }

    @Test
    fun `entering stages times the one before and lists the ended ones for the log`() {
        var now = 1_000L
        val stages = TranscribeStages { now }
        assertNull(stages.stage)
        assertNull(stages.onPhone)
        assertNull(stages.line())
        assertNull(stages.end())

        assertNull(stages.enter(TranscribeStage.CONNECTING, onPhone = false))
        assertEquals(TranscribeStage.CONNECTING, stages.stage)
        assertEquals(false, stages.onPhone)

        now += 300
        val connecting = stages.enter(TranscribeStage.SENDING, onPhone = false)!!
        assertEquals(TranscribeStage.CONNECTING, connecting.stage)
        assertEquals(false, connecting.onPhone)
        assertEquals(300, connecting.ms)

        now += 2_100
        val sending = stages.enter(TranscribeStage.SERVER_TRANSCRIBING, onPhone = false)!!
        assertEquals(TranscribeStage.SENDING, sending.stage)
        assertEquals(2_100, sending.ms)
        assertEquals("connecting 300, sending 2100", stages.line())

        now += 500
        val transcribing = stages.end()!!
        assertEquals(TranscribeStage.SERVER_TRANSCRIBING, transcribing.stage)
        assertEquals(false, transcribing.onPhone)
        assertEquals(500, transcribing.ms)
        assertNull(stages.stage)
        assertNull(stages.onPhone)
        assertEquals("connecting 300, sending 2100, server_transcribing 500", stages.line())
        assertNull(stages.end())
    }

    @Test
    fun `a stage that changes where the work runs keeps the new place`() {
        var now = 10L
        val stages = TranscribeStages { now }
        stages.enter(TranscribeStage.SERVER_TRANSCRIBING, onPhone = false)
        now += 40
        val fallback = stages.enter(TranscribeStage.FALLING_BACK, onPhone = null)!!
        assertEquals(false, fallback.onPhone)
        assertEquals(null, stages.onPhone)

        now += 60
        val phone = stages.enter(TranscribeStage.PHONE_LOADING_MODEL, onPhone = true)!!
        assertEquals(TranscribeStage.FALLING_BACK, phone.stage)
        assertEquals(null, phone.onPhone)
        assertEquals(60, phone.ms)
        assertEquals(TranscribeStage.PHONE_LOADING_MODEL, stages.stage)
        assertEquals(true, stages.onPhone)
    }

    @Test
    fun `a clock that goes backwards never reports a negative duration`() {
        var now = 1_000L
        val stages = TranscribeStages { now }
        stages.enter(TranscribeStage.PHONE_TRANSCRIBING, onPhone = true)
        now = 900L
        val ended = stages.end()!!
        assertEquals(0, ended.ms)
    }
}
