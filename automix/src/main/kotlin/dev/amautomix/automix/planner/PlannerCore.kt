package dev.amautomix.automix.planner

/**
 * The caller selects one planner core for the whole transition.
 *
 * [CORE26] — 25G83: beat-matched planning only runs the
 * BeatMatchedFilteredCrossFade family (styles 8/9/12) with the 25G83 recipe
 * bars and the 25G83 scorer (am_apple_style8/9/12_score).
 *
 * [CORE27] — 26B131: all four beat-matched strategy families are eligible and
 * the scorer applies per-style coverage, tonality, vocal and loudness rules.
 */
enum class PlannerCore {
    CORE26,
    CORE27;

    /** Beat-matched strategy families enabled for this core. */
    val families: List<StrategyFamily>
        get() = when (this) {
            CORE26 -> listOf(StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE)
            CORE27 -> StrategyFamily.values().toList()
        }
}
