package app.amethyst.core

import app.amethyst.core.insert.InputProbe
import app.amethyst.core.insert.InputProbe.Outcome
import app.amethyst.core.insert.ProbeBackoff
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The input-connection probe of a dictation, on a fake clock: when it reads, and when not. */
class InputProbeTest {

    private fun TestScope.probe(read: suspend () -> Outcome) =
        InputProbe(this, coroutineContext[CoroutineDispatcher]!!, { testScheduler.currentTime }, read)

    @Test
    fun `a probe every ten seconds while the dictation runs, none after it`() = runTest {
        val at = mutableListOf<Long>()
        val probe = probe { at += currentTime; Outcome.OK }
        probe.start()
        advanceTimeBy(9_999)
        assertEquals(0, at.size, "nothing in the first ten seconds")
        assertTrue(probe.isRunning)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(10_000L), at)
        advanceTimeBy(30_001)
        assertEquals(listOf(10_000L, 20_000L, 30_000L, 40_000L), at)
        assertEquals("input connection: 4 ok, 0 null, 0 failed", probe.stop())
        assertFalse(probe.isRunning)
        advanceTimeBy(120_000)
        assertEquals(4, at.size, "stopped with the dictation")
    }

    @Test
    fun `nothing is read while paused, and a whole interval after the resume`() = runTest {
        val at = mutableListOf<Long>()
        val probe = probe { at += currentTime; Outcome.OK }
        probe.start()
        advanceTimeBy(15_000)
        assertEquals(listOf(10_000L), at)
        probe.pause()
        advanceTimeBy(120_000)
        assertEquals(listOf(10_000L), at, "nothing while the dictation is paused")
        assertTrue(probe.isRunning)
        probe.resume()
        advanceTimeBy(9_999)
        assertEquals(listOf(10_000L), at, "a whole interval after the resume")
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(10_000L, 145_000L), at)
        probe.stop()
    }

    @Test
    fun `a slow probe doubles the wait up to a minute, a quick one brings the interval back`() = runTest {
        var slow = true
        val at = mutableListOf<Long>()
        val probe = probe {
            at += currentTime
            delay(if (slow) 700 else 20)
            Outcome.OK
        }
        probe.start()
        // 10 000 (700 ms): slow, so 20 000 later - 30 700 (700): 40 000 later - 71 400 (700):
        // 80 000 would be next, a minute at most - 132 100.
        advanceTimeBy(132_100)
        assertEquals(listOf(10_000L, 30_700L, 71_400L), at)
        slow = false
        // Quick (20 ms): the interval is ten seconds again - 142 120.
        advanceTimeBy(10_021)
        assertEquals(listOf(10_000L, 30_700L, 71_400L, 132_100L, 142_120L), at)
        advanceTimeBy(21)
        assertEquals("input connection: 5 ok, 0 null, 0 failed", probe.stop())
    }

    @Test
    fun `a probe right at the limit is quick, one over is slow`() = runTest {
        for ((took, waitAfter) in listOf(500L to 10_000L, 501L to 20_000L)) {
            val at = mutableListOf<Long>()
            val probe = probe { at += currentTime; delay(took); Outcome.OK }
            val started = currentTime
            probe.start()
            advanceTimeBy(10_001 + took + waitAfter + 1)
            assertEquals(started + 10_000, at[0])
            assertEquals(waitAfter, at[1] - at[0] - took, "after a probe of $took ms")
            probe.stop()
        }
    }

    @Test
    fun `outcomes are counted as they came, a throwing read is a failure`() = runTest {
        var n = 0
        val probe = probe {
            n++
            when (n) {
                1 -> Outcome.OK
                2 -> Outcome.NULL
                3 -> error("the binder died")
                else -> Outcome.FAILED
            }
        }
        probe.start()
        advanceTimeBy(40_001)
        assertEquals("input connection: 1 ok, 1 null, 2 failed", probe.stop())
        // Stopped again: the same account, nothing more.
        assertEquals("input connection: 1 ok, 1 null, 2 failed", probe.stop())
    }

    @Test
    fun `nothing probed, nothing said`() = runTest {
        val probe = probe { Outcome.OK }
        probe.start()
        advanceTimeBy(9_000)
        assertNull(probe.stop())
    }

    @Test
    fun `the wait rule`() {
        assertEquals(10_000, ProbeBackoff.after(tookMs = 500, lastWaitMs = 40_000))
        assertEquals(20_000, ProbeBackoff.after(tookMs = 501, lastWaitMs = 10_000))
        assertEquals(60_000, ProbeBackoff.after(tookMs = 900, lastWaitMs = 40_000), "a minute at most")
        assertEquals(60_000, ProbeBackoff.after(tookMs = 900, lastWaitMs = 60_000))
        assertEquals(10_000, ProbeBackoff.after(tookMs = 0, lastWaitMs = 60_000), "quick again: the interval")
    }
}
