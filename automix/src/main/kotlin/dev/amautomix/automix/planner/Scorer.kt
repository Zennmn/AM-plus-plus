package dev.amautomix.automix.planner

/**
 * Candidate scoring, re-derived from the iOS 27.2.1 binary (dig-scoring.md), with two cores:
 *
 * [PlannerCore.CORE26] (default here, to keep the 25G83 tests intact):
 *   Binary shape (0x2c0b65adc, shared by 14 call sites):
 *     score = base(styleId) * prod(factors) ; if score > 0 then score += 0.001 * overlap
 *
 *   base table (instruction-level evidence; per strategy family):
 *     BM: 8 -> 10.0, 9 -> 15.0, 12 -> 10.0  (am_apple_style8/9/12_score)
 *     Hiphop: 15, 18 -> 100.0      Pop: 16, 20 -> 50.0
 *     Dance: 17 -> 75.0, 19 -> 17.0
 *     else -> 0.0  (dig-scoring.md §7: styles 0-7,10,11,13,14,21+ are not scored
 *                   by this beat-matched scorer; 10.0/1.0 are strategy-level
 *                   bases of other strategies, not per-style fallbacks)
 *
 *   Factor lists (counts confirmed by __const 0x2c0bed580 = 6 and 0x2c0bebf70 = 4):
 *     style 8  (4): tempo, vocals, barRatio, loudness
 *     style 9  (6): tempo, tonalityCompat, matched_bars>7, vocalCrossing(0 if true),
 *                    vocals, loudness  (dig-scoring.md §8/§10)
 *     style 12 (4): dual-tempo, _, vocals, loudness
 *     style 17 (4): tempo, tonality(0/1), vocals, loudness   <- env-gated set
 *     style 19 (4): tempo, _, vocals, loudness(ignored in this model)
 *     Other styles fall back to the legacy [vocals, loudness] shape.
 *
 * [PlannerCore.CORE27] (macOS 26B131 / TahoePlanner27.scoreStyle27):
 *   base: 8/12 -> 20.0, 9 -> 50.0, and 100.0 for the remaining 26B131 families (15/16/18/20);
 *   styles 17/19 branch.
 *   score = base * (leadingVocals ? 0.75 : 1.0) * (finite loudnessRatio ? ratio : 1.0)
 *           + 0.001 * endpointDifference  when the product is positive.
 *   Style 17 = 75.0 * loudness (leading vocals ignored) + endpoint difference.
 *   Style 19 = 17.0 * (leadingVocals ? 0.75 : 1.0) (loudness ignored) + endpoint difference.
 *   Tonality gates styles 9 and 17 (incompatible -> 0.0).
 *   Matched-bar, vocal-crossing, bar-count and tempo factors are NOT part of this
 *   score; the planner enforces them as gates before scoring.
 */
class Scorer(
    private val tonality: TonalityGate = TonalityGate.REQUIRE_POSITIVE,
    // dig-scoring.md §8.2 (task-17): style 9's first factor is F2 tonality
    // compatibility (0/1, multiplicative); style 17 early-returns 0. Style 8/12
    // have no tonality constraint. CORE26 applies these as multiplicative factors;
    // CORE27 applies the same 9/17 tonality gate before the 26B131 formula.
    private val tonalityGatedStyles: Set<Int> = setOf(9, 17),
    val core: PlannerCore = PlannerCore.CORE26
) {
    fun baseOf(styleId: Int): Double = when (styleId) {
        // And-Mix apple-schedule/tempo_relationship.c (25G83): 10.0 / 15.0 / 10.0.
        // 26B131 TahoePlanner27.scoreStyle27: 8/12 -> 20.0, 9 -> 50.0.
        8, 12 -> if (core == PlannerCore.CORE27) 20.0 else 10.0
        9 -> if (core == PlannerCore.CORE27) 50.0 else 15.0
        17 -> 75.0
        19 -> 17.0
        // 25G83: Hiphop 15/18 -> 100.0, Pop 16/20 -> 50.0; 26B131 uses 100.0 for Pop too.
        15, 18 -> 100.0
        // 26B131 scoreStyle27 uses the else base 100.0 for Pop (16/20) too; the
        // 25G83 table kept Pop at 50.0.
        16, 20 -> if (core == PlannerCore.CORE27) 100.0 else 50.0
        else -> 0.0
    }

    /**
     * Style 8/12 bar-ratio factor: (adjustedBeats / 4) / targetBars where
     * adjustedBeats = beats * k, k = {0: 0.5, 1: 1.0, 2: 2.0} from the
     * three-state relationship; targetBars defaults to 8 when unspecified.
     */
    fun barFactor(beats: Int, targetBars: Int = 8, relationship: Int = 1): Double {
        val k = when (relationship) {
            0 -> 0.5
            1 -> 1.0
            2 -> 2.0
            else -> 1.0
        }
        return (beats * k / 4.0) / targetBars
    }

    /**
     * am_apple_candidate_bars: incoming bars scaled by the three-state relationship
     * (0 = half, 1 = same, 2 = double), bar_count = scaled incoming bars, and
     * matchingEightBars = min(outgoing, scaled incoming) >= 8.
     */
    fun candidateBars(outgoingBars: Int, incomingBars: Int, relationship: Int): BarCompatibility {
        val adjusted = when (relationship) {
            0 -> incomingBars / 2
            2 -> incomingBars * 2
            else -> incomingBars
        }
        val matching = minOf(outgoingBars, adjusted)
        val ratio = if (outgoingBars > 0 && adjusted > 0) adjusted.toDouble() / outgoingBars else 0.0
        return BarCompatibility(
            matchingEightBars = matching >= 8,
            scaledRatio = ratio,
            barCount = adjusted,
        )
    }

    /** Mirrors 0x2c0b65adc: base * prod(factors); +0.001*overlap only when positive. */
    fun combine(styleId: Int, factors: DoubleArray, endpointDifference: Double): Double {
        var value = baseOf(styleId)
        for (factor in factors) value *= factor
        return if (value > 0.0) value + 0.001 * endpointDifference else value
    }

    fun score(
        styleId: Int,
        leadingVocals: Boolean,
        trailingLoudnessRatio: Double?,
        endpointDifference: Double,
        tonalityTag: Int,
        // 25G83 style 9 uses the broader TahoeMusicalInput.eligibleWith predicate; other
        // tonality-gated styles still use the key compatibility gate.
        musicEligible: Boolean = tonality.isCompatible(tonalityTag),
        tempoCompatible: Boolean = true,
        matchedBars: Int? = null,
        // 0x2c0b71200: vocal activity crossing (both songs vocal at an aligned beat)
        // -> factor 0.0 when true; missing structure/vocal map counts as true.
        crossing: Boolean = false,
        barRatio: Double = 1.0,
        // am_apple_candidate_bars bar_count: style 8's third factor is bar_count / 8.0
        barCount: Int? = null
    ): Double {
        if (core == PlannerCore.CORE27) {
            return score27(styleId, leadingVocals, trailingLoudnessRatio, endpointDifference, tonalityTag)
        }
        val loudness = if (trailingLoudnessRatio != null && trailingLoudnessRatio.isFinite()) {
            trailingLoudnessRatio
        } else {
            1.0
        }
        val vocals = if (leadingVocals) 0.75 else 1.0
        if (styleId == 9) {
            if (!musicEligible) return 0.0
        } else if (styleId in tonalityGatedStyles && !tonality.isCompatible(tonalityTag)) {
            return 0.0 // tonality factor 0/1 (style 17 branch in 0x2c0b69f1c)
        }
        val tempo = if (tempoCompatible) 1.0 else 0.0
        // am_apple_style8_score: bar_factor = bar_count / 8.0, falling back to the ratio.
        val bars = if (barCount != null) barCount / 8.0 else barRatio
        val factors: DoubleArray = when (styleId) {
            8 -> doubleArrayOf(tempo, vocals, bars, loudness)
            9 -> doubleArrayOf(
                tempo,
                1.0, // tonality-compatibility factor (0/1) is enforced by the gate above
                if ((matchedBars ?: 8) > 7) 1.0 else 0.0,   // 0x2c0b70ef8: matched_bars > 7
                if (crossing) 0.0 else 1.0,                  // vocal crossing (0x2c0b71200)
                vocals,
                loudness
            )
            // am_apple_style12_score: dual-tempo predicate, matched_bars > 7, vocals, loudness
            12 -> doubleArrayOf(tempo, if ((matchedBars ?: 8) > 7) 1.0 else 0.0, vocals, loudness)
            17 -> doubleArrayOf(tempo, 1.0, vocals, loudness)
            19 -> doubleArrayOf(tempo, 1.0, vocals, 1.0)
            else -> doubleArrayOf(vocals, loudness)
        }
        return combine(styleId, factors, endpointDifference)
    }

    /**
     * 26B131 TahoePlanner27.scoreStyle27: the style-specific 26B131 score.
     * No matched-bar, crossing, bar-count or tempo multiplier is applied here;
     * those are planner gates (or gone in 26B131).
     */
    private fun score27(
        styleId: Int,
        leadingVocals: Boolean,
        trailingLoudnessRatio: Double?,
        endpointDifference: Double,
        tonalityTag: Int
    ): Double {
        // 26B131 smart_40m.log: style 9 (BM - Filter expansion) and style 17
        // (Dance - Repeater) require compatible tonalities; incompatible or
        // unavailable tonality scores 0.0.
        // TahoePlanner27.scoreStyle27 uses the raw tag comparison (tag <= 0), not the
        // injectable TonalityGate used by the 25G83 path.
        if (styleId in CORE27_TONALITY_GATED_STYLES && tonalityTag <= 0) {
            return 0.0
        }
        val loudness = if (trailingLoudnessRatio != null && trailingLoudnessRatio.isFinite()) {
            trailingLoudnessRatio
        } else {
            Double.NaN
        }
        return when (styleId) {
            // 26B131 0x2b5eac7a8: Style 17 = 75.0 * trailingLoudnessRatio
            // + 0.001 * endpointDiff (leading vocals are not a factor).
            17 -> combine27(75.0, leadingVocals = false, loudness, endpointDifference)
            // 26B131 0x2b5eac690: Style 19 = 17.0 * (leadingVocals ? 0.75 : 1.0)
            // + 0.001 * endpointDiff (loudness is not a factor).
            19 -> combine27(17.0, leadingVocals, Double.NaN, endpointDifference)
            else -> {
                val base = baseOf(styleId)
                if (base > 0.0) combine27(base, leadingVocals, loudness, endpointDifference) else 0.0
            }
        }
    }

    /**
     * 26B131 sub_2b5ea7ec0: base * (leadingVocals ? 0.75 : 1.0) *
     * (finite loudnessRatio ? ratio : 1.0); the endpoint term is added only when
     * the product is positive.
     */
    private fun combine27(
        base: Double,
        leadingVocals: Boolean,
        loudnessRatio: Double,
        endpointDifference: Double
    ): Double {
        val product = base *
            (if (leadingVocals) 0.75 else 1.0) *
            (if (loudnessRatio.isFinite()) loudnessRatio else 1.0)
        return if (product > 0.0) product + 0.001 * endpointDifference else product
    }

    private companion object {
        /** 26B131 scoreStyle27 gates style 9 and style 17 on compatible tonality. */
        val CORE27_TONALITY_GATED_STYLES: Set<Int> = setOf(9, 17)
    }
}

/** am_apple_candidate_bars result: scaled incoming bar count and the 8-bar match flag. */
data class BarCompatibility(
    val matchingEightBars: Boolean,
    val scaledRatio: Double,
    val barCount: Int
)
