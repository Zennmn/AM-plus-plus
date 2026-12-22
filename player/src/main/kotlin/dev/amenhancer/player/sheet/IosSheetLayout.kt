// Adapted from Glasmio (7117f623), Apache-2.0. See THIRD_PARTY_NOTICES.md.
package dev.amenhancer.player.sheet

import androidx.compose.runtime.Immutable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.IntOffset
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal enum class IosSheetPlacement { Bottom, Floating, FullScreen }

/** Natural detent bounds and the scaled display frame, all in pixels. */
@Immutable
internal data class IosSheetLayout(
    val placement: IosSheetPlacement,
    val naturalWidth: Float,
    val naturalLeft: Float,
    val containerHeight: Float,
    val fullTop: Float,
    val safeBottom: Float,
    val density: Float,
    val windowHeight: Float,
) {
    fun anchors(): GlasmioSheetAnchors {
        val medium = if (placement != IosSheetPlacement.FullScreen) {
            val ratio = if (windowHeight / density > 568f) 0.56f else 0.63f
            val maximumDetentValue = max(0f, containerHeight - fullTop - safeBottom)
            val mediumHeight = min(containerHeight - fullTop, (maximumDetentValue * ratio).roundToInt() + safeBottom)
            (containerHeight - mediumHeight).takeIf { it > fullTop && it < containerHeight }
        } else null
        return GlasmioSheetAnchors(hidden = windowHeight, large = fullTop, medium = medium)
    }

    fun frame(naturalOffset: Float, lowestDetentTop: Float): IosSheetFrame {
        val expansion = if (lowestDetentTop <= fullTop) 1f else
            ((lowestDetentTop - naturalOffset) / (lowestDetentTop - fullTop)).coerceIn(0f, 1f)
        val inset = if (placement == IosSheetPlacement.Bottom) 8f * density * (1f - expansion) else 0f
        val scale = max(0.01f, (naturalWidth - inset * 2f) / naturalWidth)
        val boundsTop = if (placement == IosSheetPlacement.Floating) {
            naturalOffset.coerceIn(fullTop, lowestDetentTop)
        } else min(naturalOffset, lowestDetentTop)
        val naturalHeight = containerHeight - boundsTop
        val translation = naturalOffset - boundsTop
        return IosSheetFrame(naturalHeight, scale, inset, naturalLeft + inset,
            containerHeight - inset - naturalHeight * scale + translation)
    }

    companion object {
        fun page(width: Float, height: Float, safeTop: Float, safeLeft: Float, safeBottom: Float,
                 safeRight: Float, density: Float): IosSheetLayout {
            val centeredWidth = width - 2f * max(safeLeft, safeRight)
            val placement = when {
                height < 480f * density -> IosSheetPlacement.FullScreen
                centeredWidth >= 840f * density -> IosSheetPlacement.Floating
                else -> IosSheetPlacement.Bottom
            }
            if (placement == IosSheetPlacement.Floating) {
                val naturalWidth = min(936f * density, centeredWidth - 2f * 25f * density)
                val availableBottom = (height - safeBottom).coerceAtLeast(1f)
                val fullTop = (safeTop + 44f * density).coerceAtMost(availableBottom - 1f)
                return IosSheetLayout(placement, naturalWidth, (width - naturalWidth) / 2f,
                    availableBottom, fullTop, 0f, density, height)
            }
            val fullTop = if (placement == IosSheetPlacement.FullScreen) 0f else safeTop.coerceAtMost(height - 1f)
            return IosSheetLayout(placement, width, 0f, height, fullTop, safeBottom, density, height)
        }
    }
}

@Immutable
internal data class IosSheetFrame(
    val naturalHeight: Float,
    val scale: Float,
    val sideInset: Float,
    val visibleLeft: Float,
    val visibleTop: Float,
) {
    fun contentOrigin(translation: Float) = IntOffset(visibleLeft.roundToInt(), (visibleTop + translation).roundToInt())

    fun materialBounds(naturalWidth: Int, translation: Float): Rect {
        val origin = contentOrigin(translation)
        return Rect(
            Offset(origin.x.toFloat(), origin.y.toFloat()),
            Size(naturalWidth * scale, naturalHeight.roundToInt() * scale),
        )
    }
}
