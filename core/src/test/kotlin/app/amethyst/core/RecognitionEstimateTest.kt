package app.amethyst.core

import app.amethyst.core.engine.RecognitionEstimate
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RecognitionEstimateTest {

    @Test
    fun `one short slow sample barely moves the long prediction`() {
        val estimate = RecognitionEstimate()
        val prior = estimate.expectedMs("own", audioMs = 200_000, typicalRate = 0.08, overheadMs = 900)
        assertEquals(16_900, prior)

        // A 2 s dictation on a slow link took 4 s: that says more about the fixed cost than
        // about the rate, so 200 s must not suddenly be expected to take minutes.
        estimate.learn("own", audioMs = 2_000, tookMs = 4_000, overheadMs = 900)
        val after = estimate.expectedMs("own", audioMs = 200_000, typicalRate = 0.08, overheadMs = 900)
        assertTrue(after <= prior * 3 / 2, "200 s prediction $after is not within 1.5x of $prior")
    }

    @Test
    fun `samples of varied length separate the fixed cost from the rate`() {
        val estimate = RecognitionEstimate()
        val lengths = listOf(2_000L, 5_000, 10_000, 30_000, 80_000, 200_000, 15_000, 60_000)
        for (x in lengths) {
            estimate.learn("own", audioMs = x, tookMs = 2_500 + x * 9 / 100, overheadMs = 900)
        }
        val short = estimate.expectedMs("own", audioMs = 5_000, typicalRate = 0.08, overheadMs = 900)
        val long = estimate.expectedMs("own", audioMs = 200_000, typicalRate = 0.08, overheadMs = 900)
        assertTrue(abs(short - 2_950).toDouble() <= 2_950 * 0.15, "5 s prediction $short is outside 15% of 2950")
        assertTrue(abs(long - 20_500).toDouble() <= 20_500 * 0.15, "200 s prediction $long is outside 15% of 20500")
    }

    @Test
    fun `after a change of speed the prediction follows within about five samples`() {
        val estimate = RecognitionEstimate()
        for (x in listOf(5_000L, 20_000, 60_000, 120_000)) {
            estimate.learn("own", audioMs = x, tookMs = 2_500 + x * 9 / 100, overheadMs = 900)
        }
        for (x in listOf(30_000L, 10_000, 150_000, 5_000, 60_000)) {
            estimate.learn("own", audioMs = x, tookMs = 2_500 + x * 18 / 100, overheadMs = 900)
        }
        val followed = estimate.expectedMs("own", audioMs = 100_000, typicalRate = 0.08, overheadMs = 900)
        val slower = 2_500L + 100_000 * 18 / 100
        assertTrue(abs(followed - slower).toDouble() <= slower * 0.2, "100 s prediction $followed did not follow $slower in five samples")
    }

    @Test
    fun `a wait that was given up is learned as a bound that successes relax`() {
        val estimate = RecognitionEstimate()
        estimate.learnAtLeast("own", audioMs = 20_000, tookMs = 12_000, overheadMs = 0)
        val bound = estimate.expectedMs("own", audioMs = 20_000, typicalRate = 0.08, overheadMs = 0)
        assertTrue(bound >= 12_000, "expectation $bound did not learn the bound")

        // A smaller bound does not pull it back down.
        estimate.learnAtLeast("own", audioMs = 20_000, tookMs = 4_000, overheadMs = 0)
        assertEquals(bound, estimate.expectedMs("own", audioMs = 20_000, typicalRate = 0.08, overheadMs = 0))

        repeat(5) { estimate.learn("own", audioMs = 20_000, tookMs = 4_000, overheadMs = 0) }
        val relaxed = estimate.expectedMs("own", audioMs = 20_000, typicalRate = 0.08, overheadMs = 0)
        assertTrue(relaxed < bound, "bound stayed at $relaxed after successful samples")

        // A rate already learned above the bound is left alone.
        estimate.learn("fast", audioMs = 10_000, tookMs = 9_000, overheadMs = 0)
        val before = estimate.expectedMs("fast", audioMs = 10_000, typicalRate = 0.08, overheadMs = 0)
        estimate.learnAtLeast("fast", audioMs = 10_000, tookMs = 3_000, overheadMs = 0)
        assertEquals(before, estimate.expectedMs("fast", audioMs = 10_000, typicalRate = 0.08, overheadMs = 0))
    }

    @Test
    fun `learned fits survive a restart and old plain numbers are dropped`() {
        val first = RecognitionEstimate()
        first.learn("tinfoil/voxtral", audioMs = 10_000, tookMs = 2_900, overheadMs = 900)
        first.learn("tinfoil/voxtral", audioMs = 60_000, tookMs = 7_500, overheadMs = 900)
        first.learnAtLeast("bounded", audioMs = 5_000, tookMs = 7_000, overheadMs = 900)
        val saved = first.snapshot()

        val again = RecognitionEstimate()
        again.restore(saved)
        for (x in listOf(5_000L, 200_000)) {
            assertEquals(
                first.expectedMs("tinfoil/voxtral", x, 0.08, 900),
                again.expectedMs("tinfoil/voxtral", x, 0.08, 900),
            )
        }
        assertEquals(
            first.expectedMs("bounded", 5_000, 0.08, 900),
            again.expectedMs("bounded", 5_000, 0.08, 900),
        )

        // What was learned since the snapshot stays.
        val kept = RecognitionEstimate()
        kept.learn("tinfoil/voxtral", audioMs = 5_000, tookMs = 1_000, overheadMs = 900)
        val before = kept.expectedMs("tinfoil/voxtral", 20_000, 0.08, 900)
        kept.restore(first.snapshot())
        assertEquals(before, kept.expectedMs("tinfoil/voxtral", 20_000, 0.08, 900))

        // Old plain-number entries, malformed strings and negative values are all dropped.
        again.restore(
            mapOf(
                "old" to "0.421875",
                "nan" to "NaN",
                "negative" to "-1.0",
                "short" to "fit1;1.0;0.0",
                "bad-number" to "fit1;1.0;oops;0.0;0.0;0.0;0.0",
                "negative-fit" to "fit1;-1.0;0.0;0.0;0.0;0.0;0.0",
                "too-heavy" to "fit1;99.0;1.0;1.0;1.0;1.0;0.0",
                "not-a-fit" to "fit1;1.0;1.0;0.0;1.0;0.0;0.0",
            ),
        )
        for (key in listOf("old", "nan", "negative", "short", "bad-number", "negative-fit", "too-heavy", "not-a-fit")) {
            assertEquals(1_500, again.expectedMs(key, 5_000, 0.1, 1_000), "$key was not dropped")
        }
    }

    @Test
    fun `zero work teaches only the fixed cost and negative work is ignored`() {
        val estimate = RecognitionEstimate()
        assertEquals(900, estimate.expectedMs("load", audioMs = 0, typicalRate = 0.08, overheadMs = 900))
        repeat(3) { estimate.learn("load", audioMs = 0, tookMs = 2_500, overheadMs = 900) }
        val atZero = estimate.expectedMs("load", audioMs = 0, typicalRate = 0.08, overheadMs = 900)
        val long = estimate.expectedMs("load", audioMs = 200_000, typicalRate = 0.08, overheadMs = 900)
        assertTrue(atZero > 2_000, "zero-work samples did not teach the fixed cost: $atZero")
        assertTrue(atZero <= 2_500, "fixed cost $atZero overshot 2500")
        assertTrue(abs((long - atZero) - 16_000) <= 1, "zero-work samples moved the rate: $long vs $atZero")

        val untouched = RecognitionEstimate()
        assertEquals(900, untouched.expectedMs("neg", audioMs = 0, typicalRate = 0.08, overheadMs = 900))
        untouched.learn("neg", audioMs = -1, tookMs = 9_999, overheadMs = 900)
        untouched.learnAtLeast("neg", audioMs = -1, tookMs = 9_999, overheadMs = 900)
        assertEquals(
            900 + (5_000 * 0.08).toLong(),
            untouched.expectedMs("neg", audioMs = 5_000, typicalRate = 0.08, overheadMs = 900),
        )
    }

    @Test
    fun `a wild sample is capped before it is stored`() {
        val estimate = RecognitionEstimate()
        for (x in listOf(5_000L, 20_000, 60_000, 120_000)) {
            estimate.learn("own", audioMs = x, tookMs = 2_500 + x * 9 / 100, overheadMs = 900)
        }
        val before = estimate.expectedMs("own", audioMs = 200_000, typicalRate = 0.08, overheadMs = 900)
        // A ten-minute stall on a 10 s recording must not teach the next 200 s wait minutes.
        estimate.learn("own", audioMs = 10_000, tookMs = 600_000, overheadMs = 900)
        val after = estimate.expectedMs("own", audioMs = 200_000, typicalRate = 0.08, overheadMs = 900)
        assertTrue(after in before / 2..before * 2, "outlier moved the prediction from $before to $after")
    }
}
