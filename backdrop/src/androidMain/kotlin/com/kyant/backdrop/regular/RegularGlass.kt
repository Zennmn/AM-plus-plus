/*
 * Copyright 2026 NEORUAA and Glasmio contributors.
 * SPDX-License-Identifier: Apache-2.0
 * Adapted from Glasmio, commit 611819e.
 * AM++ changes: Expose Regular and its opt-in menu field through the existing backdrop node.
 */

package com.kyant.backdrop.regular

import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.MaterialSampler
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

/** Physical geometry in the fixed material layer's local pixels. */
data class GlassLobe(val bounds: Rect, val radii: Offset) {
    internal val cornerAspect: Float
        get() {
            val shortRadius = minOf(radii.x, radii.y)
            return if (shortRadius <= .001f) 1f else maxOf(radii.x, radii.y) / shortRadius
        }
}

data class GlassLobeUnion(
    val primary: GlassLobe,
    val secondary: GlassLobe?,
    val smoothing: Float,
    val contentProgress: Float = 1f,
    val lensProgress: Float = 0f,
    val lensHeight: Float = 0f,
    val lensAmount: Float = 0f,
    /** Material tint with a literal alpha for the menu's source-to-panel handoff. */
    val tint: Color = Color.Unspecified,
)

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
    onSampleMaterial: MaterialSampler? = null,
    pressGlow: ((Size) -> GlassPressGlow?)? = null,
    /** Keep the reserved mip atlas on one sampling grid during bounded size animation. */
    lockCaptureScaleToMinLayerSize: Boolean = false,
    lobeUnion: (() -> GlassLobeUnion)? = null,
    maxLensDisplacementPx: Float = 0f,
    /** Read in the draw phase, outside effect and atlas recording observation. */
    darkFraction: (() -> Float)? = null,
    /** Freeze the optical profile during a sheet morph. */
    materialReferenceSize: Size? = null,
    /** Reuse backing sizes and limit large-sheet fill while morphing. */
    reuseTransitionLayers: Boolean = false,
    materialEnabled: (() -> Boolean)? = null,
): Modifier {
    val native = isRuntimeShaderSupported()
    val surface: (DrawScope.() -> Unit)? = if (tint.alpha > 0f) {
        {
            if (!native || !shape().supportsRegularField()) drawRect(tint)
            onDrawSurface?.invoke(this)
        }
    } else onDrawSurface
    val samplingScale = when {
        materialReferenceSize != null && reuseTransitionLayers -> LargeTransitionCaptureScale
        materialReferenceSize != null -> SheetCaptureScale
        lockCaptureScaleToMinLayerSize && minLayerSize.width > 0 && minLayerSize.height > 0 ->
            { _: Size, density: Density, outline: Shape -> RegularCaptureScale(minLayerSize.toSize(), density, outline) }
        else -> RegularCaptureScale
    }
    return drawMaterialBackdrop(
        backdrop = backdrop,
        shape = shape,
        effects = RegularGlassEffects(diffusion.coerceIn(0f, 1f), clear, isDark, tint, exteriorShadow, pressGlow,
            minLayerSize, lobeUnion, maxLensDisplacementPx, darkFraction, materialReferenceSize,
            reuseTransitionLayers && materialReferenceSize != null),
        samplingScale = samplingScale,
        minLayerSize = minLayerSize,
        layerBlock = layerBlock,
        exportedBackdrop = exportedBackdrop,
        onDrawSurface = surface,
        clipContent = clipContent,
        onSampleMaterial = onSampleMaterial,
        captureBeforeTransform = native && pressGlow != null,
        materialEnabled = materialEnabled,
    )
}

private val SheetCaptureScale: (Size, Density, Shape) -> Float = { _, _, _ -> TransitionCaptureScale }
private val LargeTransitionCaptureScale: (Size, Density, Shape) -> Float = { size, _, _ ->
    TransitionCaptureScale * navigationGlassTransitionFinishScale(size)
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
    val lobeUnion: (() -> GlassLobeUnion)?,
    val maxLensDisplacementPx: Float,
    val darkFraction: (() -> Float)?,
    val materialReferenceSize: Size?,
    val reuseTransitionLayers: Boolean,
) : (BackdropEffectScope) -> Unit {
    override fun invoke(scope: BackdropEffectScope) = with(scope) {
        if (isRuntimeShaderSupported() && shape.supportsRegularField()) {
            (this as BackdropEffectScopeImpl).navigationGlassFilter(
                diffusion, clear, isDark, tint, exteriorShadow, pressGlow, minLayerSize, lobeUnion,
                maxLensDisplacementPx, darkFraction, materialReferenceSize, reuseTransitionLayers,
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
