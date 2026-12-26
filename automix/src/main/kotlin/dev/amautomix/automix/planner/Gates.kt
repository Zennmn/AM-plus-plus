package dev.amautomix.automix.planner

import dev.amautomix.automix.model.TransitionInfo

/** Tight vs expanded tempo-compatibility gate. */
enum class TempoGateMode {
    TIGHT,
    EXPANDED
}

/**
 * Tempo-compatibility gate — RESOLVED (see dig-tempo.md, iOS 27.2.1).
 *
 * Metric is the natural-log distance after octave folding:
 *   dist = |ln(outBpm) - ln(inBpm * 2^k)|, k in {0,1,2} (mult 0.5 / 1 / 2)
 * compatible  <=>  dist <= 0.16 (TIGHT) or dist <= 0.287 (EXPANDED).
 *
 * Not |ratio-1| and not |log2(ratio)|; the binary calls libm log() and folds
 * by an octave table {0,1,2}. Tag encoding: 0xFC = incompatible, otherwise
 * 0x80 | k (stretch needed) or bare k on exact match.
 */
fun interface TempoCompatibility {
    fun isCompatible(
        outgoingBpm: Double,
        incomingBpm: Double,
        rateMultiplier: Double,
        mode: TempoGateMode
    ): Boolean

    /**
     * 25G83/26B131 `am_apple_nearest_tempo_multiplier`: the nearest of follow * {0.5, 1, 2} to
     * lead in natural-log BPM space. 0/1/2 are the relationship tags, -1 means invalid input.
     * The native proximity is independent of the 0.16/0.287 gates; those are [relationshipTag].
     */
    fun nearestMultiplier(outgoingBpm: Double, incomingBpm: Double): Int {
        if (!(outgoingBpm > 0.0) || !(incomingBpm > 0.0) ||
            !outgoingBpm.isFinite() || !incomingBpm.isFinite()
        ) return -1
        var best = 0
        var bestDistance = Double.MAX_VALUE
        for (k in 0..2) {
            val ratio = when (k) { 0 -> 0.5; 1 -> 1.0; else -> 2.0 }
            val distance = kotlin.math.abs(kotlin.math.ln(outgoingBpm) - kotlin.math.ln(incomingBpm * ratio))
            if (k == 0 || distance < bestDistance) {
                best = k
                bestDistance = distance
            }
        }
        return best
    }

    /**
     * 25G83/26B131 `am_apple_pair_tempo_relationship`: nearest relationship tag when the
     * nearest log distance is within the gate threshold, else 0xFC. An exact match is the
     * bare tag; a stretched match sets 0x80. Callers treat tag values <= 0xFB as compatible.
     */
    fun relationshipTag(outgoingBpm: Double, incomingBpm: Double, mode: TempoGateMode): Int {
        val tag = nearestMultiplier(outgoingBpm, incomingBpm)
        if (tag < 0) return INCOMPATIBLE_TAG
        val ratio = when (tag) { 0 -> 0.5; 1 -> 1.0; else -> 2.0 }
        if (!isCompatible(outgoingBpm, incomingBpm, ratio, mode)) return INCOMPATIBLE_TAG
        val distance = kotlin.math.abs(kotlin.math.ln(outgoingBpm) - kotlin.math.ln(incomingBpm * ratio))
        return if (distance == 0.0) tag else 0x80 or tag
    }

    companion object {
        const val TIGHT_THRESHOLD: Double = 0.16
        const val EXPANDED_THRESHOLD: Double = 0.287
        const val INCOMPATIBLE_TAG: Int = 0xFC
        const val STRETCHED_BIT: Int = 0x80
    }
}

/** Default (confirmed) natural-log implementation. */
class NaturalLogTempoCompatibility(
    private val tightThreshold: Double = TempoCompatibility.TIGHT_THRESHOLD,
    private val expandedThreshold: Double = TempoCompatibility.EXPANDED_THRESHOLD
) : TempoCompatibility {
    override fun isCompatible(
        outgoingBpm: Double,
        incomingBpm: Double,
        rateMultiplier: Double,
        mode: TempoGateMode
    ): Boolean {
        if (!(outgoingBpm > 0.0) || !(incomingBpm > 0.0) || !(rateMultiplier > 0.0)) return false
        if (!outgoingBpm.isFinite() || !incomingBpm.isFinite()) return false
        val dist = kotlin.math.abs(
            kotlin.math.ln(outgoingBpm) - kotlin.math.ln(incomingBpm * rateMultiplier)
        )
        val threshold = when (mode) {
            TempoGateMode.TIGHT -> tightThreshold
            TempoGateMode.EXPANDED -> expandedThreshold
        }
        return dist <= threshold
    }

    /**
     * iOS relationship tag (dig-tempo.md): picks the best octave k in {0,1,2}
     * (multiplier 2^(k-1) = 0.5 / 1 / 2), returns 0xFC when incompatible,
     * otherwise 0x80|k (stretch needed) or bare k on an exact tempo match.
     */
    override fun relationshipTag(outgoingBpm: Double, incomingBpm: Double, mode: TempoGateMode): Int {
        if (!(outgoingBpm > 0.0) || !(incomingBpm > 0.0)) return INCOMPATIBLE_TAG
        var bestK = 1
        var bestDist = Double.MAX_VALUE
        for (k in 0..2) {
            val mult = Math.pow(2.0, (k - 1).toDouble())
            val dist = kotlin.math.abs(kotlin.math.ln(outgoingBpm) - kotlin.math.ln(incomingBpm * mult))
            if (dist < bestDist) { bestDist = dist; bestK = k }
        }
        val threshold = when (mode) {
            TempoGateMode.TIGHT -> tightThreshold
            TempoGateMode.EXPANDED -> expandedThreshold
        }
        if (bestDist > threshold) return INCOMPATIBLE_TAG
        return if (bestDist == 0.0) bestK else 0x80 or bestK
    }

    companion object {
        const val INCOMPATIBLE_TAG: Int = 0xFC
    }
}

/**
 * Injectable unresolved item #2: tonalityTag encoding.
 *
 * Evidenced rule: styles 9 and 17 score 0 unless tonalityTag > 0. The exact
 * encoding is unknown, so this is isolated behind a SAM interface.
 */
fun interface TonalityGate {
    fun isCompatible(tonalityTag: Int): Boolean

    companion object {
        val REQUIRE_POSITIVE: TonalityGate = TonalityGate { tag -> tag > 0 }
    }
}

/**
 * Injectable unresolved item #3: trailing loudness ratio sampling window and
 * normalization (native trailingLoudnessRatio).
 *
 * Returning null means "unavailable"; the scorer then uses 1.0 (matching
 * And-Mix combineScore when the ratio is NaN).
 */
interface LoudnessProvider {
    fun outgoingPopPasses(startSec: Double, endSec: Double): Boolean = true

    fun trailingLoudnessRatio(
        incoming: TransitionInfo,
        startSec: Double,
        endSec: Double,
        leadingVocals: Boolean
    ): Double?

    /**
     * Outgoing loudness gate (TahoeSmartCrossFade.evaluateOutgoingLoudnessGate, 25G83
     * 0x27ecc9568). Default true: without a loudness map the native gate passes.
     */
    fun outgoingLoudnessPasses(info: TransitionInfo, startSec: Double, endSec: Double): Boolean = true

    companion object {
        val NONE: LoudnessProvider = object : LoudnessProvider {
            override fun trailingLoudnessRatio(
                incoming: TransitionInfo,
                startSec: Double,
                endSec: Double,
                leadingVocals: Boolean
            ): Double? = null
        }
    }
}

/**
 * Injectable unresolved item #4: how beatStabilityMap filters candidates.
 *
 * Default is an empty implementation that accepts every region.
 */
fun interface StabilityFilter {
    fun isUsable(info: TransitionInfo, startSec: Double, endSec: Double): Boolean

    companion object {
        val ALLOW_ALL: StabilityFilter = StabilityFilter { _, _, _ -> true }
    }
}
