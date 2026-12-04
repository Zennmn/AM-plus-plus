/*
 * Flex geometry adapted from Glasmio (611819e), GlassSurface and GlassBottomBar.
 * Copyright 2026 NEORUAA and Glasmio contributors. Apache-2.0.
 * AM++ applies these transforms to the host's existing gesture and collapse geometry.
 */

package dev.amenhancer.glass

import androidx.compose.animation.core.spring
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tanh

/** Graphics layers can run their block before receiving a measured size. */
internal object GlassPressGeometry {
    fun flexSpring(pressed: Boolean, longDp: Float) = responseSpring(
        damping = if (pressed) .625f else lerp(.375f, .6f, flexSize(longDp)),
        response = if (pressed) lerp(.262f, .314f, flexSize(longDp)) else lerp(.4f, .36f, flexSize(longDp)),
    )

    private fun flexSize(longDp: Float): Float =
        if (longDp < 120f) 0f else ((longDp - 44f) / 116f).coerceIn(0f, 1f)

    fun responseSpring(damping: Float, response: Float, threshold: Float = .001f) =
        spring(damping, stiffness(response), threshold)

    fun stiffness(response: Float): Float = (4.0 * PI * PI / (response * response)).toFloat()

    private fun liftDp(shortDp: Float, longDp: Float): Float =
        if (longDp < 120f) 16f else 16f - 12f * ((shortDp - 44f) / 116f).coerceIn(0f, 1f)

    fun platterScale(expanded: Size, compactPx: Float, density: Float, collapse: Float, press: Float): Float {
        val t = collapse.coerceIn(0f, 1f)
        val lift = lerp(liftDp(expanded.minDimension / density, expanded.maxDimension / density),
            16f, t * t * (3f - 2f * t))
        val length = lerp(expanded.maxDimension, compactPx, collapse)
        return 1f + lift * density / length.coerceAtLeast(1f) * press
    }

    fun GraphicsLayerScope.applyDragScale(press: Float, offset: Offset) {
        if (size.isEmpty()) return
        val short = size.minDimension
        val long = size.maxDimension
        val scale = 1f + liftDp(short / density, long / density) * density / long * press
        translationX = short * tanh(.05f * offset.x / short)
        translationY = short * tanh(.05f * offset.y / short)
        val drag = 4.dp.toPx() / size.height
        val angle = atan2(offset.y, offset.x)
        scaleX = scale + drag * abs(cos(angle) * offset.x / long) * (size.width / size.height).coerceAtMost(1f)
        scaleY = scale + drag * abs(sin(angle) * offset.y / long) * (size.height / size.width).coerceAtMost(1f)
    }

    fun panelScale(widthPx: Float, expansionPx: Float, progress: Float): Float {
        if (!widthPx.isFinite() || widthPx <= 0f || !expansionPx.isFinite() || expansionPx < 0f) return 1f
        val p = if (progress.isFinite()) progress.coerceIn(0f, 1f) else 0f
        if (p == 0f) return 1f
        return (1f + expansionPx / widthPx * p).takeIf { it.isFinite() } ?: 1f
    }
}
