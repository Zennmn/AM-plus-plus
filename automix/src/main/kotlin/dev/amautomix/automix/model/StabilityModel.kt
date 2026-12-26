package dev.amautomix.automix.model

/**
 * Beat-stability thresholds — dig-stability.md §5–§6 (iOS 27.2.1).
 *
 *  - requireBeatStability: a per-strategy compile-time constant. The five call
 *    sites of the bar/region family pass constants 1,1,0,0,1; mapping the four
 *    structurally identical specializations to strategy names is blocked by
 *    redacted symbols / missing witness tables, so expose it per style.
 *  - minimum compatible matching bar count = 8 (immediate 8 at 0x2c0b6b454).
 *  - the "reduced to minimum bar count" floor is also 8 (0x2c0b81864).
 *  - maximum insignificant outgoing skipped beat count = 2: immediate 2 at
 *    0x2c0b81b6c plus the direct comparison "cmp x27,#0x2; b.gt" at
 *    0x2c0b817cc (skipped > 2 is significant) → high confidence.
 */
object StabilityModel {
    const val MIN_COMPATIBLE_MATCHING_BARS: Int = 8
    const val MIN_BAR_COUNT_FLOOR: Int = 8
    const val MAX_INSIGNIFICANT_SKIPPED_BEATS: Int = 2

    fun isMatchingBarCountCompatible(matchedBars: Int): Boolean =
        matchedBars >= MIN_COMPATIBLE_MATCHING_BARS

    fun isSkippedBeatCountSignificant(skippedBeats: Int): Boolean =
        skippedBeats > MAX_INSIGNIFICANT_SKIPPED_BEATS

    /**
     * Per-strategy table resolved via __swift5_proto witness tables
     * (dig-stability.md §8.3):
     *   Dance (17,19)            -> true
     *   FilteredCrossFade (8,9,12) -> true
     *   SoftSkip                 -> true  (not a style family)
     *   HipHop (15,18)           -> false
     *   Pop (16,20)              -> false
     * SmartCrossFade / DeadAir / Fallback do not go through this check at all.
     */
    val STYLES_REQUIRING_STABILITY: Set<Int> = setOf(8, 9, 12, 17, 19)
    val STYLES_WITHOUT_STABILITY_CHECK: Set<Int> = setOf(15, 16, 18, 20)

    fun requiresBeatStability(styleId: Int): Boolean = styleId in STYLES_REQUIRING_STABILITY
}
