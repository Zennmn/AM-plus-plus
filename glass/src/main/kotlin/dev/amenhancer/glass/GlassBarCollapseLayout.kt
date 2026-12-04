package dev.amenhancer.glass

/**
 * Control geometry in the expanded row's local pixels. The main capsule is start-anchored;
 * the independently moving search keeps its end edge anchored and joins the same baseline.
 */
data class GlassBarControls(
    val capsuleWidth: Float,
    val searchWidth: Float,
    val height: Float,
    val top: Float,
    val restingCapsuleWidth: Float,
    val restingTabsWidth: Float,
    val searchHeight: Float,
    val searchTop: Float,
    val searchEndInsetPx: Float,
    /** Restore the glass's outer edge after joining, independently of the tab face's inset. */
    val searchSurfaceOutsetPx: Float,
    /** Search owns its face and tap target, even while the two surfaces still share a contour. */
    val searchSeparated: Boolean,
    /** Local smooth-union width; the two real faces are the only shape contributors. */
    val fusionBlendPx: Float,
    /** Both distance fields meet under the same signed-distance surface. */
    val sharedSurface: Boolean,
) {
    fun capsuleLeft(rowWidth: Float, rtl: Boolean): Float = if (rtl) rowWidth - capsuleWidth else 0f

    fun searchLeft(rowWidth: Float, rtl: Boolean): Float =
        if (rtl) searchEndInsetPx else rowWidth - searchEndInsetPx - searchWidth
}

/**
 * The one entry point for the collapse's control geometry, shared by the Compose renderer and the
 * host's native touch hit test so the drawn control and its hit region cannot drift apart.
 */
object GlassBarCollapseLayout {
    /** The row's own horizontal inset, the same one the panel pads its tab row by. */
    private const val TAB_INSET_DP = 4f
    private const val FUSION_RANGE_DP = 12f
    private const val FUSION_BLEND_DP = 24f

    /**
     * [rowWidthPx] and [rowHeightPx] are the **expanded** row's size in pixels, [density] resolves
     * the policy's dp constants, and [leadingWidthPx] is the leading action's expanded width.
     *
     * [progress] is the raw spring output, overshoot included, with the expand side limited to the
     * [GlassBarCollapsePolicy.GAP_DP] gap that is the room the growing edge actually has.
     */
    fun controls(
        rowWidthPx: Float,
        rowHeightPx: Float,
        density: Float,
        tabsCount: Int,
        progress: Float,
        collapseReboundScale: Float = 1f,
        expandReboundScale: Float = 1f,
        leadingWidthPx: Float = 0f,
        detachedSearch: Boolean = false,
    ): GlassBarControls {
        val policy = GlassBarCollapsePolicy
        val controlPx = policy.CONTROL_DP * density
        val p = policy.progress(progress)
        // The room each control's growing edge has: the gap between it and the mini player.
        val expandRoomPx = policy.GAP_DP * density
        // Width keeps its horizontal spring rebound. A face that has regained its expanded
        // height must not grow taller again as the return spring crosses zero.
        val height = policy.capsuleHeight(rowHeightPx, controlPx, if (detachedSearch) p else progress)
        val top = (rowHeightPx - height) / 2f + policy.collapseDrop(rowHeightPx, controlPx, progress)
        val searchSeparated = detachedSearch && policy.searchInMotion(progress)
        // Capsule, moving search, mini and native touch regions all read the controller's one spring.
        val capsuleTravel = progress
        val cellWidthPx = GlassTabGeometry(
            rowWidthPx, TAB_INSET_DP * density, leadingWidthPx, tabsCount,
        ).tabWidth
        val capsuleWidth = policy.capsuleWidth(
            rowWidthPx, controlPx, capsuleTravel,
            collapseReboundScale, expandReboundScale, expandRoomPx,
        )
        val searchWidth = policy.searchWidth(
            cellWidthPx, controlPx, rowWidthPx, capsuleTravel,
            collapseReboundScale, expandReboundScale, expandRoomPx,
        )
        val restingTravel = policy.progress(capsuleTravel)
        // Keep the final tab's weighted slot even while its face moves out. Otherwise the tab row
        // changes from four weighted children to five at spring-rest and flashes during rejoin.
        val expandedTabsWidth = rowWidthPx
        val restingCapsuleWidth = policy.lerp(rowWidthPx, controlPx, restingTravel)
        val restingTabsWidth = if (detachedSearch && tabsCount > 2) {
            // The search slot stays in the row, but only the other destinations occupy the main
            // capsule. Let those tabs reach their expanded cells before search finishes joining.
            val inset = 2f * TAB_INSET_DP * density + leadingWidthPx
            val otherTabsWidth = minOf(cellWidthPx * (tabsCount - 1),
                (restingCapsuleWidth - inset).coerceAtLeast(0f))
            inset + otherTabsWidth * tabsCount / (tabsCount - 1)
        } else policy.lerp(expandedTabsWidth, controlPx, restingTravel)
        val searchHeight = height
        val searchTop = top + height - searchHeight
        val searchEndInset = if (detachedSearch) TAB_INSET_DP * density * (1f - restingTravel) else 0f
        // The tab face stays centred in its original cell, whose end edge is inset by 4dp.
        // Once the faces have joined, the glass must already reach the row's outer edge;
        // otherwise that 4dp only reappears when the final frame restores the normal panel.
        val searchSurfaceOutset = searchEndInset * (1f - smoothStep(p, 0.10f, 0.18f))
        val geometricGap = rowWidthPx - searchWidth - capsuleWidth
        val gap = geometricGap - searchEndInset
        val fusionRange = minOf(FUSION_RANGE_DP * density, 0.25f * minOf(height, searchHeight))
        val fusionActivation = if (searchSeparated && p < 1f && fusionRange > 0f && rowWidthPx > 2f * controlPx) {
            smoothStep(p, 0f, 0.12f) * (1f - smoothStep(gap, 0f, fusionRange))
        } else 0f
        return GlassBarControls(
            capsuleWidth = capsuleWidth,
            searchWidth = searchWidth,
            height = height,
            top = top,
            restingCapsuleWidth = restingCapsuleWidth,
            restingTabsWidth = restingTabsWidth,
            searchHeight = searchHeight,
            searchTop = searchTop,
            searchEndInsetPx = searchEndInset,
            searchSurfaceOutsetPx = searchSurfaceOutset,
            searchSeparated = searchSeparated,
            fusionBlendPx = FUSION_BLEND_DP * density * fusionActivation,
            // Stay on the shared material until its deformation has vanished, including the
            // interval after the two contours have naturally stopped intersecting.
            sharedSurface = searchSeparated && (gap <= 0f || fusionActivation > 0f),
        )
    }

    private fun smoothStep(value: Float, start: Float, end: Float): Float {
        if (!value.isFinite()) return 0f
        if (end <= start) return if (value >= end) 1f else 0f
        val t = ((value - start) / (end - start)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }
}
