package dev.amautomix.automix.planner

import dev.amautomix.automix.catalog.StyleCatalog

/**
 * Bars per transition style.
 *
 * Priority (automix-impl.md Stage 2):
 *   1. the style's JSON duration field,
 *   2. the And-Mix fallback table.
 *
 * [PlannerCore.CORE26] keeps the 25G83 beat-matched recipe semantics (styles
 * 8/9 -> 8 bars, style 12 -> 16 bars) regardless of the catalog; [PlannerCore.CORE27]
 * uses the catalog/recipe table above.
 */
object RecipeBars {
    fun fallback(styleId: Int): Int = when (styleId) {
        5 -> 2
        15, 16, 18, 20 -> 4
        13, 14 -> 10
        12, 17 -> 16
        else -> 8
    }

    fun forStyle(
        styleId: Int,
        catalog: StyleCatalog?,
        core: PlannerCore = PlannerCore.CORE27
    ): Int {
        // 25G83 (CORE26): 8/9 recipe 8 bars, 12 recipe 16 bars.
        if (core == PlannerCore.CORE26) return core26Bars(styleId)
        val fromCatalog = catalog?.byId(styleId)?.durationBars
        return if (fromCatalog != null && fromCatalog > 0) fromCatalog else fallback(styleId)
    }

    private fun core26Bars(styleId: Int): Int = when (styleId) {
        8, 9 -> 8
        12 -> 16
        else -> fallback(styleId)
    }
}
