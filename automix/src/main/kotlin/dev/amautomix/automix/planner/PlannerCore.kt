package dev.amautomix.automix.planner

/**
 * AutoMix planner core selected by the user: the frozen macOS 26 (25G83)
 * behaviour or the macOS 27.2.1 (26B131) target.
 *
 * [CORE26] — 25G83: beat-matched planning only runs the
 * BeatMatchedFilteredCrossFade family (styles 8/9/12) with the 25G83 recipe
 * bars and the 25G83 scorer (am_apple_style8/9/12_score).
 *
 * [CORE27] — 26B131: all four beat-matched strategy families are eligible and
 * the scorer applies the 26B131 table (TahoePlanner27.scoreStyle27);
 * matched-bar/bar-count/crossing/tempo factors are gates, not score factors.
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
