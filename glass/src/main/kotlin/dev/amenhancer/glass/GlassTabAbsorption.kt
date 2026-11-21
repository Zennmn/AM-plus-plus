package dev.amenhancer.glass

internal data class GlassTabMotion(
    val centerX: Float,
)

/** Ordinary tabs follow their own cells. Selection only controls the covering face's trajectory. */
internal object GlassTabAbsorption {
    fun motions(
        controls: GlassBarControls,
        density: Float,
        tabsCount: Int,
        activeIndex: Int,
        progress: Float,
    ): List<GlassTabMotion> {
        val count = (tabsCount - 1).coerceAtLeast(1)
        val active = activeIndex.coerceIn(0, count - 1)
        val p = GlassBarCollapsePolicy.progress(progress)
        val inset = 4f * density
        val cells = GlassTabGeometry(controls.restingTabsWidth, inset, 0f, tabsCount)
        val gather = smoothStep(p, 0.18f, 0.96f)
        // The bar's cell layout supplies the contraction; this independent endward offset pairs
        // with the search face's downward icon/label motion. Never pull a tab towards selection.
        val lead = 10f * density * (1f - GlassBarCollapsePolicy.tabLabelAlpha(p))
        val halfGlyph = minOf(12f * density, controls.height / 2f, controls.capsuleWidth / 2f)
        fun bounded(x: Float): Float = x.coerceIn(halfGlyph,
            (controls.capsuleWidth - halfGlyph).coerceAtLeast(halfGlyph))
        fun cellCenter(index: Int): Float = inset + (index + 0.5f) * cells.tabWidth
        val collector = bounded(GlassBarCollapsePolicy.lerp(cellCenter(active) + lead,
            controls.capsuleWidth / 2f, gather))
        return List(count) { index ->
            // Ordinary faces keep their full size/opacity. The selected face sweeps over them;
            // reversing the same geometry reveals them in their own cells instead of dragging.
            GlassTabMotion(if (index == active) collector else cellCenter(index) + lead)
        }
    }

    private fun smoothStep(value: Float, start: Float, end: Float): Float {
        val t = ((value - start) / (end - start)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }
}
