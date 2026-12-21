package dev.amenhancer.player.sheet

import androidx.compose.ui.geometry.Offset
import dev.amenhancer.player.contract.PlayerSheetStatus
import kotlin.math.abs

/** Matches the rounded shell drawn by PlayerSheetContainer, including its animated radius. */
internal fun PlayerSheetState.shellCornerRadiusPx(): Float {
    val source = miniMaterial.height / 2f
    val target = geometry.screenCornerRadiusPx
    if (portraitTransition) return playerPortraitCornerRadius(
        if (portraitFillsPage) checkNotNull(artwork.startFrame).radius else source,
        maxOf(target, 16f * geometry.density), morphProgress, frame.bounds.top - geometry.hostBounds.top,
    )
    return if (transitioning && closing) mix(source, target, morphProgress.coerceIn(0f, 1f))
        else playerContainerCornerRadius(source, target, morphProgress)
}

/** Distance from the inset rectangle covers the four corners even for fractional animation frames. */
fun PlayerSheetState.containsPoint(point: Offset): Boolean {
    if (status == PlayerSheetStatus.HIDDEN || !geometry.hostBounds.contains(point)) return false
    val bounds = pageBounds
    if (!bounds.contains(point)) return false
    val radius = minOf(shellCornerRadiusPx(), bounds.width / 2f, bounds.height / 2f)
    val dx = (abs(point.x - bounds.center.x) - (bounds.width / 2f - radius)).coerceAtLeast(0f)
    val dy = (abs(point.y - bounds.center.y) - (bounds.height / 2f - radius)).coerceAtLeast(0f)
    return dx * dx + dy * dy <= radius * radius
}
