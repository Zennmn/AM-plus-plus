package dev.amautomix.automix.model

/**
 * Loudness / vocal model — reconstructed from iOS 27.2.1 (see dig-loudness.md).
 *
 * Evidenced facts:
 *  - loudness values are negative dB scalars; the mean is the arithmetic mean
 *    of the samples' values (not power mean).
 *  - trailingLoudnessRatio = mean(region) / mean(trailing); both means must be
 *    < 0, otherwise the ratio is unavailable (null).
 *  - significance thresholds: average loudness > -30.0 dB is "significant";
 *    |fade rate| >= 1.0 (dB/s) means "Fade rate is significant".
 *  - vocal activity: significance = strength >= 3 && strength != 5 (strength
 *    is a 5-level enum; raw 5 is the unknown/alternate bucket and excluded).
 *  - window mapping: region = [a, a+b], trailing = [a+b, a+b+c] in fractions of
 *    the base window, then t = start + f * (end - start); default (0, 1, 1).
 */
data class LoudnessSample(val value: Double, val songTime: Double)

/** A loudness curve whose sample times are i / samplingFrequency. */
data class LoudnessCurve(val values: List<Double>, val samplingFrequency: Double) {
    fun samples(): List<LoudnessSample> =
        values.mapIndexed { i, v -> LoudnessSample(v, if (samplingFrequency > 0) i / samplingFrequency else i.toDouble()) }
}

/** Vocal activity kind; declared order singing / speech / rapping = raw 0/1/2. */
enum class VocalActivityKind(val raw: Int) {
    SINGING(0), SPEECH(1), RAPPING(2)
}

/**
 * Vocal activity region: [start, end] with a strength level.
 *
 * dig-stability.md §7: kind is carried for display/diagnostics only — the gate
 * and scorer never branch on it (no cmp against 0/1/2 in the vocal functions);
 * only strength >= 3 && strength != 5 matters.
 */
data class VocalActivityRegion(
    val start: Double,
    val end: Double,
    val strength: Int,
    val kind: VocalActivityKind = VocalActivityKind.SINGING
) {
    val isSignificant: Boolean get() = strength >= 3 && strength != 5
}

object LoudnessModel {
    const val MIN_AVG_LOUDNESS: Double = -30.0
    const val MAX_FADE_RATE: Double = 1.0

    /** Closed-interval arithmetic mean of the sample values; null when empty. */
    fun mean(samples: List<LoudnessSample>, start: Double, end: Double): Double? {
        var sum = 0.0
        var count = 0
        for (s in samples) {
            if (s.songTime >= start && s.songTime <= end) {
                sum += s.value
                count++
            }
        }
        return if (count == 0) null else sum / count
    }

    /**
     * trailingLoudnessRatio = mean(region) / mean(trailing).
     * Returns null unless both means exist and are < 0.
     */
    fun trailingLoudnessRatio(
        samples: List<LoudnessSample>,
        regionStart: Double,
        regionEnd: Double,
        trailingStart: Double,
        trailingEnd: Double
    ): Double? {
        val region = mean(samples, regionStart, regionEnd) ?: return null
        val trailing = mean(samples, trailingStart, trailingEnd) ?: return null
        if (!(region < 0.0) || !(trailing < 0.0)) return null
        return region / trailing
    }

    /** Window mapping used by the scorer: region=[a,a+b], trailing=[a+b,a+b+c]. */
    fun windowTimes(
        windowStart: Double,
        windowEnd: Double,
        a: Double = 0.0,
        b: Double = 1.0,
        c: Double = 1.0
    ): DoubleArray {
        val span = windowEnd - windowStart
        fun at(f: Double) = windowStart + f * span
        return doubleArrayOf(at(a), at(a + b), at(a + b + c))
    }

    fun isAverageLoudnessSignificant(meanLoudness: Double): Boolean = meanLoudness > MIN_AVG_LOUDNESS

    fun isFadeRateSignificant(slope: Double): Boolean = kotlin.math.abs(slope) >= MAX_FADE_RATE

    /** leadingVocals: some significant region starts at or before [referenceTime]. */
    /**
     * am_apple_significant_leading_vocals: strongest strength among intervals starting at or
     * before the reference time; true iff strongest >= 3 and != 5. Strength 5 is a veto, not a
     * significant vocal (the old any-significant predicate got both wrong).
     */
    fun leadingVocals(regions: List<VocalActivityRegion>, referenceTime: Double): Boolean {
        var strongest = 0
        for (region in regions) {
            if (referenceTime < region.start || region.end < 0.0) continue
            if (region.strength > strongest) strongest = region.strength
        }
        return strongest >= 3 && strongest != 5
    }

    // ---- round-3 additions (dig-loudness.md §12) ----

    /** Target loudness ceiling for the outgoing start sample (-30 dB). */
    const val TARGET_LOUDNESS_CEILING: Double = -30.0

    /** Outgoing look-back window before the song end (seconds). */
    const val CEILING_LOOKBACK_SECONDS: Double = 10.0

    /** Minimum outgoing/transition window (seconds). */
    const val MIN_WINDOW_SECONDS: Double = 2.0

    /** Default for the duration-delta slot (values at 0x2c0bec398 unreadable; And-Mix default). */
    const val MIN_SIGNIFICANT_DURATION_DELTA: Double = 2.0

    /** (a,b,c) window variants observed at the scorer call sites. */
    val WINDOW_DEFAULT: DoubleArray = doubleArrayOf(0.0, 1.0, 1.0)
    val WINDOW_LEAD_25: DoubleArray = doubleArrayOf(-0.25, 1.0, 1.0)
    val WINDOW_LEAD_50: DoubleArray = doubleArrayOf(-0.5, 1.0, 1.0)

    /**
     * sampling frequency = sampleCount / durationSeconds; native forces 2.0 when
     * rint(value) == 2.0. Returns null when count < 1 or duration <= 0.
     * (LoudnessCurve carries samplingFrequency in the payload; there is no
     * hard-coded interval in the binary.)
     */
    fun samplingFrequency(sampleCount: Int, durationSeconds: Double): Double? {
        if (sampleCount < 1 || !(durationSeconds > 0.0)) return null
        val value = sampleCount.toDouble() / durationSeconds
        return if (Math.rint(value) == 2.0) 2.0 else value
    }

    /**
     * Vocal-activity crossing (0x2c0b71200 / 0x2c0b516c8, dig-scoring.md §10):
     * per-beat vocal strength sequences are aligned; positions where either
     * side is the "no region" sentinel 5 are skipped; the maximum of min(a,b)
     * decides — crossing when it is neither 0 nor 5.
     */
    fun vocalCrossing(leadStrengths: IntArray, followStrengths: IntArray): Boolean {
        val n = minOf(leadStrengths.size, followStrengths.size)
        var maxMin = 0
        for (i in 0 until n) {
            val a = leadStrengths[i]
            val b = followStrengths[i]
            if (a == 5 || b == 5) continue
            val m = minOf(a, b)
            if (m > maxMin) maxMin = m
        }
        return maxMin != 0 && maxMin != 5
    }

    /*
     * Whole-window vocal coverage (TahoeVocalActivity.coverage / significantForCandidate) is NOT a
     * scoring factor in the 27.2.1 planner and deliberately has no implementation here:
     *  - TahoePlanner27.scoreStyle27 only reads TahoeDuration.leadingVocals (TahoePlanner27.java:470-477);
     *  - the only Java callers of coverage are diagnostics (TransitionDiagnostics.java:4589-4595 and
     *    4820-4832), where the comment says "whole-window coverage is diagnostic only and must not
     *    force vocals=true on every pair"; significantForCandidate has no Java caller (25G83 only);
     *  - dig-loudness.md:264-269: 27.x trailingLoudnessRatio dropped the hasVocals parameter.
     * Task-34 verified this; see automix-gap-audit.md A9 (27.2.1 not applicable).
     */

    /**
     * 0x2c0b71200 (TahoeClassificationOverlap.sequence): per-beat vocal strengths over a candidate
     * window. [times] are the candidate's downbeat times; with [everyOther] set only every second
     * downbeat is retained (lead under a double relationship, follow under a half one). For each
     * adjacent retained pair the strongest intersecting vocal region is emitted (5 = none).
     */
    fun vocalActivitySequence(
        times: List<Double>,
        everyOther: Boolean,
        regions: List<VocalActivityRegion>
    ): IntArray {
        val result = ArrayList<Int>(times.size)
        var previous: Double? = null
        var index = 0
        for (time in times) {
            val keep = !everyOther || (index and 1) == 0
            index++
            if (!keep) continue
            val last = previous
            if (last != null) result.add(vocalStrengthBetween(last, time, regions))
            previous = time
        }
        return result.toIntArray()
    }

    /** a4310: inclusive intersection, maximum strength; 5 when no region intersects. */
    fun vocalStrengthBetween(start: Double, end: Double, regions: List<VocalActivityRegion>): Int {
        var maximum = 5
        var found = false
        for (region in regions) {
            if (end < region.start || region.end < start) continue
            maximum = if (found) maxOf(maximum, region.strength) else region.strength
            found = true
        }
        return maximum
    }

    /**
     * Outgoing start sample: scan [max(end - 10s, 0), end] for the first sample
     * with level > -30 dB; fall back to the last sample in that range.
     */
    fun outgoingStartSample(
        samples: List<LoudnessSample>,
        endTime: Double,
        ceiling: Double = TARGET_LOUDNESS_CEILING
    ): LoudnessSample? {
        val start = maxOf(0.0, endTime - CEILING_LOOKBACK_SECONDS)
        val inRange = samples.filter { it.songTime >= start && it.songTime <= endTime }
        return inRange.firstOrNull { it.value > ceiling } ?: inRange.lastOrNull()
    }

    /**
     * Outgoing candidate loudness gate (25G83 0x27ecc9568 / TahoeSmartCrossFade
     * evaluateOutgoingLoudnessGate): the samples whose songTime lies in [start, end] must exist
     * (no samples fails), have an arithmetic mean above -30 dB and a least-squares fade rate
     * with |slope| < 1.0 dB/s. An empty or reversed range passes (native: non-finite start/end).
     */
    fun outgoingLoudnessGate(samples: List<LoudnessSample>, start: Double, end: Double): Boolean {
        if (!(end > start)) return true
        val region = samples.filter { it.songTime >= start && it.songTime <= end }
        if (region.isEmpty()) return false
        val average = region.sumOf { it.value } / region.size
        if (!isAverageLoudnessSignificant(average)) return false
        val slope = fadeRate(region)
        return !(slope.isFinite() && isFadeRateSignificant(slope))
    }

    /** Least-squares slope in dB/s; NaN when the time variance is zero (TahoeSmartCrossFade). */
    fun fadeRate(samples: List<LoudnessSample>): Double {
        var sumTime = 0.0
        var sumLevel = 0.0
        var sumTimeSquared = 0.0
        var sumTimeLevel = 0.0
        var count = 0
        for (sample in samples) {
            val time = sample.songTime
            val level = sample.value
            sumTime += time
            sumLevel += level
            sumTimeSquared += time * time
            sumTimeLevel += time * level
            count++
        }
        val denominator = count * sumTimeSquared - sumTime * sumTime
        return if (denominator == 0.0) Double.NaN else (count * sumTimeLevel - sumTime * sumLevel) / denominator
    }
}
