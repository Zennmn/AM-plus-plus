/*
 * Copyright 2026 NEORUAA and Glasmio contributors.
 * SPDX-License-Identifier: Apache-2.0
 * Adapted from Glasmio, commit 611819e.
 * AM++ changes: Expose the Regular-only entry through the existing backdrop node.
 */

package com.kyant.backdrop.regular

import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.BackdropEffectScope
import com.kyant.backdrop.BackdropEffectScopeImpl
import com.kyant.backdrop.backdrops.LayerBackdrop
import com.kyant.backdrop.drawMaterialBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.isRuntimeShaderSupported
import com.kyant.shapes.Capsule
import com.kyant.shapes.RoundedRectangularShape

/** Local pixel centre and independent appearance/dissipation progress for a Regular face. */
data class GlassPressGlow(val position: Offset, val progress: Float, val dissipation: Float = 0f)

/**
 * Draw an SDR glass face, Regular by default. Geometry providers run in the draw and layer phases.
 * Other outlines and versions without RuntimeShader use the clipped backdrop and platform blur.
 */
fun Modifier.regularGlass(
    backdrop: Backdrop,
    shape: () -> Shape = { Capsule() },
    isDark: Boolean,
    diffusion: Float = .5f,
    clear: Boolean = false,
    tint: Color = Color.Transparent,
    exteriorShadow: Boolean = true,
    minLayerSize: IntSize = IntSize.Zero,
    layerBlock: (GraphicsLayerScope.() -> Unit)? = null,
    exportedBackdrop: LayerBackdrop? = null,
    onDrawSurface: (DrawScope.() -> Unit)? = null,
    clipContent: Boolean = true,
    onSampleMaterial: (DrawScope.(Long, DrawScope.() -> Unit) -> Unit)? = null,
    pressGlow: ((Size) -> GlassPressGlow?)? = null,
): Modifier {
    val native = isRuntimeShaderSupported()
    val surface: (DrawScope.() -> Unit)? = if (tint.alpha > 0f) {
        {
            if (!native || !shape().supportsRegularField()) drawRect(tint)
            onDrawSurface?.invoke(this)
        }
    } else onDrawSurface
    return drawMaterialBackdrop(
        backdrop = backdrop,
        shape = shape,
        effects = RegularGlassEffects(diffusion.coerceIn(0f, 1f), clear, isDark, tint, exteriorShadow, pressGlow, minLayerSize),
        samplingScale = RegularCaptureScale,
        minLayerSize = minLayerSize,
        layerBlock = layerBlock,
        exportedBackdrop = exportedBackdrop,
        onDrawSurface = surface,
        clipContent = clipContent,
        onSampleMaterial = onSampleMaterial,
        captureBeforeTransform = native && pressGlow != null,
    )
}

private val RegularCaptureScale: (Size, Density, Shape) -> Float = { size, density, shape ->
    if (isRuntimeShaderSupported() && shape.supportsRegularField()) {
        navigationGlassCaptureScale(size.minDimension / density.density, density.density)
    } else 1f
}

private data class RegularGlassEffects(
    val diffusion: Float,
    val clear: Boolean,
    val isDark: Boolean,
    val tint: Color,
    val exteriorShadow: Boolean,
    val pressGlow: ((Size) -> GlassPressGlow?)?,
    val minLayerSize: IntSize,
) : (BackdropEffectScope) -> Unit {
    override fun invoke(scope: BackdropEffectScope) = with(scope) {
        if (isRuntimeShaderSupported() && shape.supportsRegularField()) {
            (this as BackdropEffectScopeImpl).navigationGlassFilter(
                diffusion, clear, isDark, tint, exteriorShadow, pressGlow, minLayerSize,
            )
        } else {
            blur(navigationGlassFallbackBlur(diffusion, clear).toPx())
        }
    }
}

/** Platform blur where the native optical field is unavailable. */
fun navigationGlassFallbackBlur(diffusion: Float, clear: Boolean): Dp {
    val d = diffusion.coerceIn(0f, 1f)
    return (if (!clear) RegularGlassFrostDp * (2f * d)
        else if (d <= .5f) ClearGlassFrostDp * (2f * d)
        else ClearGlassFrostDp + (8f - ClearGlassFrostDp) * ((d - .5f) * 2f)).dp
}

private fun Shape.supportsRegularField(): Boolean =
    this === RectangleShape || this is RoundedRectangularShape || this is CornerBasedShape
