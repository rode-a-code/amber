package app.amethyst.core.engine

/**
 * How long recognizing a piece of audio will take, learned per engine and model from the
 * dictations so far, for the bubble's progress ring. The same rule serves the other steps of
 * the wait under their own keys: an upload per millisecond of audio, a cleanup per character.
 *
 * Recognition reports no progress of its own (whisper.cpp only per 30 s window), so the ring
 * shows an estimate. A wait is a fixed cost plus a rate times the size of the work, fitted to
 * the learned samples by least squares that forgets old ones and stays near the engine's
 * typical overhead and rate. That prior keeps one short, slow sample from teaching a wild
 * rate; samples of different lengths are what separate the fixed cost from the rate. A sample
 * far above the current expectation is capped before it is stored, so one stall does not spoil
 * the ring, and a wait given up on leaves a lower bound that later successful samples relax.
 *
 * The fit knows nothing about audio: the work is milliseconds of audio for recognition and
 * uploads, characters of text for cleanup. Thread-safe.
 */
class RecognitionEstimate {

    /**
     * Weighted sums of one key's samples. Each new sample weighs one; the samples before it
     * together weigh [DECAY] as much as they did before. [x] is the size of the work, [y] the
     * milliseconds it took.
     */
    private class Sums(
        val weight: Double,
        val x: Double,
        val x2: Double,
        val y: Double,
        val xy: Double,
    )

    private class Saved(val sums: Sums?, val bound: Double)

    private val learned = HashMap<String, Sums>()

    /**
     * Lower bounds from waits that were given up, in milliseconds. A successful sample relaxes
     * the bound by [DECAY]; a larger bound raises it and a smaller one leaves it.
     */
    private val bounds = HashMap<String, Double>()

    /**
     * The expected wait for [key] at [audioMs] - milliseconds of audio, or characters of text
     * for cleanup. A key with no samples yet gets [overheadMs] plus [audioMs] at [typicalRate],
     * exactly the engine's own estimate; [typicalRate] and [overheadMs] also pull a learned
     * fit towards them here, so the priors are never stored in the learned samples.
     */
    @Synchronized
    fun expectedMs(key: String, audioMs: Long, typicalRate: Double, overheadMs: Long): Long {
        val bound = bounds[key] ?: 0.0
        val sums = learned[key]
        if (sums == null || sums.weight <= 0.0) {
            val fresh = overheadMs + (audioMs * typicalRate).toLong()
            return if (bound > 0.0) maxOf(fresh, bound.toLong()) else fresh
        }
        val predicted = predict(sums, audioMs.toDouble(), typicalRate, overheadMs.toDouble())
        return maxOf(predicted, bound).toLong()
    }

    /**
     * Records that [audioMs] of work took [tookMs], of which [overheadMs] was the expected
     * fixed cost. Zero work is allowed and teaches only the fixed cost; negative work is
     * ignored. A sample far above what the key's samples so far expect is capped before it is
     * stored, roughly three times the prediction plus [OUTLIER_MS].
     */
    @Synchronized
    fun learn(key: String, audioMs: Long, tookMs: Long, overheadMs: Long) {
        if (audioMs < 0) return
        val x = audioMs.toDouble()
        var y = tookMs.coerceAtLeast(0L).toDouble()
        val previous = learned[key]
        if (previous != null && previous.weight > 0.0) {
            val expected = roughPrediction(previous, x, overheadMs.toDouble())
            y = minOf(y, OUTLIER_FACTOR * expected + OUTLIER_MS)
        }
        learned[key] = if (previous == null) {
            Sums(
                weight = 1.0,
                x = x,
                x2 = x * x,
                y = y,
                xy = x * y,
            )
        } else {
            Sums(
                weight = previous.weight * DECAY + 1.0,
                x = previous.x * DECAY + x,
                x2 = previous.x2 * DECAY + x * x,
                y = previous.y * DECAY + y,
                xy = previous.xy * DECAY + x * y,
            )
        }
        bounds[key]?.let { bounds[key] = it * DECAY }
    }

    /**
     * Records that waiting [tookMs] for [audioMs] of work was not enough - the answer was given
     * up on, so the true time is longer. The expectation is at least [tookMs] afterwards; a
     * smaller bound never lowers it, and a later successful sample relaxes it again. Negative
     * work is ignored.
     */
    @Synchronized
    fun learnAtLeast(key: String, audioMs: Long, tookMs: Long, overheadMs: Long) {
        if (audioMs < 0) return
        val bound = tookMs.coerceAtLeast(0L).toDouble()
        if (bound <= 0.0) return
        val current = bounds[key]
        if (current == null || bound > current) bounds[key] = bound
    }

    /** What was learned so far, as strings keyed by key, to keep across restarts. */
    @Synchronized
    fun snapshot(): Map<String, String> {
        val keys = HashSet<String>(learned.keys)
        keys.addAll(bounds.keys)
        val saved = HashMap<String, String>(keys.size)
        for (key in keys) {
            val sums = learned[key]
            saved[key] = buildString {
                append(FORMAT)
                append(';').append(sums?.weight ?: 0.0)
                append(';').append(sums?.x ?: 0.0)
                append(';').append(sums?.x2 ?: 0.0)
                append(';').append(sums?.y ?: 0.0)
                append(';').append(sums?.xy ?: 0.0)
                append(';').append(bounds[key] ?: 0.0)
            }
        }
        return saved
    }

    /**
     * Takes back what [snapshot] kept; what was learned since stays. Entries that are not one
     * of our fits - including plain numbers from the old rule - or that hold nonsense are
     * dropped.
     */
    @Synchronized
    fun restore(saved: Map<String, String>) {
        for ((key, raw) in saved) {
            if (key in learned) continue
            val entry = parse(raw) ?: continue
            entry.sums?.let { learned[key] = it }
            val bound = entry.bound
            if (bound > 0.0) {
                val current = bounds[key] ?: 0.0
                if (bound > current) bounds[key] = bound
            }
        }
    }

    /**
     * Fits [a] + [b]*x to [sums] by least squares, with a ridge prior pulling [a] towards
     * [overheadMs] and [b] towards [typicalRate] at half the weight of one sample. The rate's
     * deviation is scaled by the work that would take [PRIOR_MS] at the typical rate, so the
     * prior is the same for audio and characters and treats one second of slack as one unit of
     * fixed-cost uncertainty. Both coefficients stay non-negative.
     */
    private fun predict(sums: Sums, x: Double, typicalRate: Double, overheadMs: Double): Double {
        val ratePrior = if (typicalRate.isFinite() && typicalRate > 0.0) typicalRate else 0.0
        val rateSpan = if (ratePrior > 0.0) PRIOR_MS / ratePrior else 0.0
        val rateWeight = PRIOR_WEIGHT * rateSpan * rateSpan
        val a11 = sums.weight + PRIOR_WEIGHT
        val a12 = sums.x
        val a22 = sums.x2 + rateWeight
        val r1 = sums.y + PRIOR_WEIGHT * overheadMs
        val r2 = sums.xy + rateWeight * ratePrior
        val det = a11 * a22 - a12 * a12

        var bestA = 0.0
        var bestB = 0.0
        var bestLoss = loss(sums, 0.0, 0.0, overheadMs, ratePrior, rateWeight)
        fun consider(a: Double, b: Double) {
            val candidate = loss(sums, a, b, overheadMs, ratePrior, rateWeight)
            if (candidate < bestLoss) {
                bestLoss = candidate
                bestA = a
                bestB = b
            }
        }
        if (det > 0.0) {
            val a = (r1 * a22 - a12 * r2) / det
            val b = (a11 * r2 - a12 * r1) / det
            if (a.isFinite() && b.isFinite()) consider(a.coerceAtLeast(0.0), b.coerceAtLeast(0.0))
        }
        if (a11 > 0.0) consider((r1 / a11).coerceAtLeast(0.0), 0.0)
        if (a22 > 0.0) consider(0.0, (r2 / a22).coerceAtLeast(0.0))
        return bestA + bestB * x
    }

    private fun loss(sums: Sums, a: Double, b: Double, overheadMs: Double, ratePrior: Double, rateWeight: Double): Double =
        sums.weight * a * a + 2.0 * sums.x * a * b + sums.x2 * b * b - 2.0 * sums.y * a - 2.0 * sums.xy * b +
            PRIOR_WEIGHT * (a - overheadMs) * (a - overheadMs) + rateWeight * (b - ratePrior) * (b - ratePrior)

    /** Before capping an outlier, a fit from the stored samples alone (no priors are known here). */
    private fun roughPrediction(sums: Sums, x: Double, overheadMs: Double): Double {
        if (x <= 0.0) return maxOf(overheadMs, sums.y / sums.weight)
        val det = sums.weight * sums.x2 - sums.x * sums.x
        if (sums.x2 > 0.0 && det > 1e-9 * maxOf(sums.weight * sums.x2, 1.0)) {
            val a = (sums.y * sums.x2 - sums.x * sums.xy) / det
            val b = (sums.weight * sums.xy - sums.x * sums.y) / det
            if (a.isFinite() && b.isFinite() && a >= 0.0 && b >= 0.0) return a + b * x
        }
        if (sums.x > 0.0) return overheadMs + x * (sums.y / sums.x).coerceAtLeast(0.0)
        return maxOf(overheadMs, sums.y / sums.weight)
    }

    private fun parse(raw: String): Saved? {
        val parts = raw.split(';')
        if (parts.size != 7 || parts[0] != FORMAT) return null
        val numbers = DoubleArray(6)
        for (i in 0 until 6) {
            val value = parts[i + 1].toDoubleOrNull() ?: return null
            if (!value.isFinite() || value < 0.0) return null
            numbers[i] = value
        }
        val weight = numbers[0]
        val x = numbers[1]
        val x2 = numbers[2]
        val y = numbers[3]
        val xy = numbers[4]
        val bound = numbers[5]
        if (weight == 0.0) {
            if (x != 0.0 || x2 != 0.0 || y != 0.0 || xy != 0.0 || bound <= 0.0) return null
            return Saved(null, bound)
        }
        if (weight > MAX_WEIGHT + 1e-3) return null
        val spread = weight * x2 - x * x
        if (!spread.isFinite() || spread < -1e-6 * maxOf(weight * x2, 1.0)) return null
        return Saved(Sums(weight, x, x2, y, xy), bound)
    }

    private companion object {
        /** Each new sample weighs one; the samples before it together weigh 0.8 as much as before. */
        const val DECAY = 0.8

        /** The ridge prior counts half a sample. */
        const val PRIOR_WEIGHT = 0.5

        /** The fixed-cost slack in milliseconds that scales the rate prior and gives y its unit. */
        const val PRIOR_MS = 1_000.0

        /** A sample above [OUTLIER_FACTOR] times the current prediction plus [OUTLIER_MS] is capped. */
        const val OUTLIER_FACTOR = 3.0
        const val OUTLIER_MS = 3_000.0

        /** The weight exponential forgetting approaches, 1 / (1 - [DECAY]). */
        const val MAX_WEIGHT = 5.0

        /** Prefix of a [snapshot] entry; plain numbers of the old rule never match it. */
        const val FORMAT = "fit1"
    }
}
