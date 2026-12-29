package app.amethyst.core

import app.amethyst.core.audio.PcmAudio
import app.amethyst.core.history.AesGcmLock
import app.amethyst.core.history.DictationHistory
import app.amethyst.core.history.HeldHistory
import app.amethyst.core.history.HistoryKeep
import app.amethyst.core.history.HistoryLimit
import app.amethyst.core.history.HistoryRetention
import java.io.File
import java.nio.file.Files
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HeldHistoryTest {

    private val hour = 3_600_000L
    private val now = 20_800 * HistoryRetention.DAY_MS + 12 * hour
    private val dir = Files.createTempDirectory("held-history").toFile()

    /** Stand in for the keystore keys: [unlocked] false is a locked phone, which cannot use them. */
    private var unlocked = true

    /** How many more key uses succeed before the phone locks itself, 0: never. */
    private var lockAfterKeyCalls = 0

    /** How many more key uses are refused (the phone locks itself in the middle), 0: never. */
    private var refuseKeyCall = 0

    private val keys = mutableMapOf<Long, SecretKey>()
    private val lock = AesGcmLock(
        key = { d, create ->
            if (!unlocked) {
                null
            } else {
                val key = keys[d] ?: if (create) newKey().also { keys[d] = it } else null
                if (key != null && refuseKeyCall > 0 && --refuseKeyCall == 0) {
                    unlocked = false
                    null
                } else {
                    if (key != null && lockAfterKeyCalls > 0 && --lockAfterKeyCalls == 0) unlocked = false
                    key
                }
            }
        },
        days = { keys.keys.toSet() },
        destroyKey = { d -> keys.remove(d) },
    )
    private val history = DictationHistory(File(dir, "entries"), lock) { now }
    private val held = HeldHistory(history, { !unlocked })

    private val day = { HistoryKeep.DAY }
    private val five = { HistoryLimit.FIVE }

    private fun newKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private fun audio() = PcmAudio(ShortArray(1_600) { (it % 97).toShort() })

    /** More than the header: a finished spool file the history takes as the entry's audio. */
    private fun spoolFile(name: String): File =
        File(dir, name).apply { writeBytes(ByteArray(64)) }

    @Test
    fun `a flush that locks again holds the update and everything after it, in order`() {
        val id = now - 10_000
        unlocked = false
        // A recording ended while locked: its entry, its recording and its words are held.
        assertTrue(held.beginEntry(id, null, history.ticket(), audio(), null, day, five))
        assertTrue(held.finishEntry(id, "Hallo", ticket = history.ticket()))
        assertTrue(held.add("danach", null, history.ticket(), keep = day, limit = five))

        // Unlocked, the entry's line and recording go in; then the phone locks again before the
        // update and the text-only entry after it.
        unlocked = true
        lockAfterKeyCalls = 2
        held.flush()
        assertFalse(unlocked)

        unlocked = true
        held.flush()
        val entries = history.entries(HistoryKeep.DAY)
        assertEquals(listOf("danach", "Hallo"), entries.map { it.text })
        val updated = entries.single { it.atMillis == id }
        assertTrue(updated.hasAudio)
        assertFalse(updated.failed)
    }

    @Test
    fun `a create that fails while locked keeps its spool file for the next unlock`() {
        val id = now
        val spool = spoolFile("create.rec")
        unlocked = false
        assertTrue(held.beginEntry(id, null, history.ticket(), null, spool, day, five))

        // The phone unlocks, then locks again just as the entry's line is being sealed.
        unlocked = true
        refuseKeyCall = 1
        held.flush()
        assertTrue(spool.isFile)
        assertFalse(File(dir, "entries").exists())

        unlocked = true
        held.flush()
        assertFalse(spool.exists())
        val entry = history.entries(HistoryKeep.DAY).single()
        assertEquals(id, entry.atMillis)
        assertTrue(entry.hasAudio)
    }

    @Test
    fun `a spool file is deleted only when the history refuses the entry for good`() {
        // A delete all after the entry was decided on refuses it, and its recording goes.
        val gone = spoolFile("gone.rec")
        unlocked = false
        assertTrue(held.beginEntry(now, null, history.ticket(), null, gone, day, five))
        history.deleteAll()
        unlocked = true
        held.flush()
        assertFalse(gone.exists())
        assertEquals(0, history.count(HistoryKeep.DAY, HistoryLimit.FIVE))

        // Switched off before unlock: nothing is kept, and the recording goes too.
        val off = spoolFile("off.rec")
        unlocked = false
        assertTrue(held.beginEntry(now + 1_000, null, history.ticket(), null, off, { HistoryKeep.OFF }, five))
        unlocked = true
        held.flush()
        assertFalse(off.exists())
        assertEquals(0, history.count(HistoryKeep.DAY, HistoryLimit.FIVE))
    }
}
