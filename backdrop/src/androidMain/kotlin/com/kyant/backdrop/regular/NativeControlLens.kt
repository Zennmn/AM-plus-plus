/*
 * Copyright 2026 NEORUAA and Glasmio contributors.
 * SPDX-License-Identifier: Apache-2.0
 * Adapted from Glasmio (611819e), NativeControlLens and NativeGlassMipPyramid.
 * AM++ retains the SDR TabBarIndicator and owns its plane layers in the existing backdrop node.
 */

package com.kyant.backdrop.regular

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import androidx.annotation.RequiresApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.layer.CompositingStrategy
import androidx.compose.ui.graphics.GraphicsContext
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.BackdropEffectScope
import com.kyant.backdrop.BackdropEffectScopeImpl
import com.kyant.backdrop.asAndroidRuntimeShader
import com.kyant.backdrop.drawMaterialBackdrop
import com.kyant.backdrop.isRuntimeShaderSupported
import com.kyant.backdrop.supportsIndependentTransforms
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor

/**
 * SDR TabBarIndicator. [glyphs] is a recording-only transparent accent row.
 * [observePlacement] reads external transform state so moving layers refresh their sampling.
 */
fun Modifier.nativeTabBarIndicator(
    backdrop: Backdrop,
    glyphs: Backdrop,
    shape: () -> Shape,
    liftProgress: () -> Float,
    isDark: Boolean,
    minLayerSize: IntSize = IntSize.Zero,
    layerBlock: (GraphicsLayerScope.() -> Unit)? = null,
    observePlacement: (() -> Unit)? = null,
    active: (() -> Boolean)? = null,
): Modifier {
    val native = isRuntimeShaderSupported() &&
        backdrop.supportsIndependentTransforms() && glyphs.supportsIndependentTransforms()
    return drawMaterialBackdrop(
        backdrop = backdrop,
        auxiliaryBackdrop = glyphs,
        shape = shape,
        effects = if (native) TabLensEffects(liftProgress, isDark) else NoTabEffect,
        samplingScale = if (observePlacement == null) TabCaptureScale else { _, _, _ ->
            observePlacement()
            1f
        },
        minLayerSize = minLayerSize,
        layerBlock = layerBlock,
        exportedBackdrop = null,
        onDrawSurface = if (native) null else { { drawRect(tabBarIdleTint(isDark)) } },
        clipContent = false,
        onSampleMaterial = null,
        materialEnabled = active,
    )
}

private val TabCaptureScale: (Size, Density, Shape) -> Float = { _, _, _ -> 1f }
private val NoTabEffect: BackdropEffectScope.() -> Unit = {}
/** Flat equivalent of the original idle color matrices on typical light and dark material. */
fun tabBarIdleTint(isDark: Boolean): Color = Color.Black.copy(alpha = if (isDark) .36f else .10f)
private const val BlurScale = .25f
private const val TabOutputGuardDp = 25f

private fun tabPadding(heightPx: Float, density: Float): Float =
    ceil(37f * density + heightPx / 19f * 3.2f)

/** Source-local support at full lift, including the bounded flex scale. */
fun tabBarIndicatorCaptureOutsetPx(restingHeightPx: Float, density: Float): Float =
    tabPadding(restingHeightPx + 16f * density, density) * 1.33f

private data class TabLensEffects(val lift: () -> Float, val isDark: Boolean) : (BackdropEffectScope) -> Unit {
    override fun invoke(scope: BackdropEffectScope) {
        if (isRuntimeShaderSupported()) (scope as BackdropEffectScopeImpl).configureTabLens(lift(), isDark)
    }
}

@RequiresApi(33)
private fun BackdropEffectScopeImpl.configureTabLens(lift: Float, isDark: Boolean) {
    if (size.isEmpty()) return
    val resting = lift <= 0f
    val held = lift >= 1f
    val progress = lift.coerceAtLeast(0f)
    val opacity = lift.coerceIn(0f, 1f)
    val guard = ceil(TabOutputGuardDp * density)
    val height = size.height
    val aberration = height / 19f * progress
    padding = tabPadding(height, density)
    val base = IntSize(ceil(size.width + padding * 2f).toInt(), ceil(height + padding * 2f).toInt())
    val blur = if (resting || held) IntSize.Zero else
        IntSize(ceil(base.width * BlurScale).toInt(), ceil(base.height * BlurScale).toInt())
    val support = guard + aberration * 2f + 4f
    val inset = if (resting) 0 else floor((padding - support).coerceAtLeast(0f)).toInt()
    val packing = NativeControlConsumerPacking(base, inset)
    val planes = cachedResource("Glasmio.Tab.Planes", NativeControlPlanes::release) {
        NativeControlPlanes(graphicsContext)
    }
    val corners = glassCornerRadii(shape, size, layoutDirection, this)
    if (!resting && !held) {
        val sigma = 2f * density * BlurScale
        planes.updateBlurEffects(base, blur, sigma) { axis ->
            val radius = ceil(sigma * 3f).toInt()
            val weights = cachedResource("Glasmio.Tab.Weights.$sigma") {
                FloatArray(radius * 2 + 1) {
                    val x = it - radius
                    exp(-.5f * x * x / (sigma * sigma))
                }.also { array ->
                    val sum = array.sum()
                    for (i in array.indices) array[i] /= sum
                }
            }
            val key = "Glasmio.Tab.Gaussian.$radius.$axis"
            val program = cachedResource("$key.source") { tabGaussianProgram(radius) }
            val shader = obtainRuntimeShader(key, program).asAndroidRuntimeShader()
            shader.setFloatUniform("axis", if (axis == 0) 1f else 0f, if (axis == 0) 0f else 1f)
            shader.setFloatUniform("inputScale", if (axis == 0) BlurScale else 1f)
            shader.setSize("inputSize", if (axis == 0) base else blur)
            shader.setSize("blurSize", blur)
            shader.setFloatUniform("weights", weights)
            shader.effect()
        }
    }
    fun configureBody(shader: RuntimeShader, origin: Float) {
        shader.setFloatUniform("size", size.width, size.height)
        shader.setFloatUniform("cornerRadii", corners)
        shader.setFloatUniform("lensOrigin", origin)
    }
    if (!resting) {
        val key = "Glasmio.Tab.Scene.$held"
        val shader = obtainRuntimeShader(key, cachedResource("$key.source") { tabSceneProgram(held) })
            .asAndroidRuntimeShader()
        configureBody(shader, padding)
        shader.setSize("baseSize", base)
        shader.setFloatUniform("sceneSupport", support)
        shader.setFloatUniform("lensDensity", density)
        shader.setFloatUniform("lensProgress", progress)
        shader.setFloatUniform("lensOpacity", opacity)
        if (!held) configureIdleBody(shader, blur, isDark, opacity)
        planes.setSceneEffect(shader.effect())
    }
    val key = "Glasmio.Tab.Completion.$resting"
    val shader = obtainRuntimeShader(key, cachedResource("$key.source") { tabCompletionProgram(resting) })
        .asAndroidRuntimeShader()
    configureBody(shader, padding - inset)
    shader.setFloatUniform("outputOrigin", guard)
    shader.setFloatUniform("outputSize", size.width, size.height)
    if (resting) {
        shader.setSize("baseSize", base)
        shader.setFloatUniform("idleTintAlpha", tabBarIdleTint(isDark).alpha)
    } else {
        shader.setSize("baseSize", packing.size)
        shader.setFloatUniform("lensDensity", density)
        shader.setFloatUniform("lensProgress", progress)
        shader.setFloatUniform("lensOpacity", opacity)
        shader.setFloatUniform("lensAberration", aberration)
        configureNativeVibrantColorMatrix { name, row -> shader.setFloatUniform(name, row) }
    }
    materializedMipAtlas = { source, auxiliary ->
        planes.record(sourceDensity, layoutDirection, base, blur, resting, packing, source, auxiliary)
    }
    effectTextureSize = if (resting) IntSize(base.width, base.height * 2 + blur.height) else packing.storageSize
    materialOutputSize = IntSize(ceil(size.width + guard * 2).toInt(), ceil(height + guard * 2).toInt())
    materialOutputOrigin = Offset(guard, guard)
    nativeMaterialCompleted = true
    renderEffect = shader.effect()
}

@RequiresApi(33)
private fun configureIdleBody(shader: RuntimeShader, blur: IntSize, isDark: Boolean, opacity: Float) {
    shader.setSize("blurSize", blur)
    shader.setFloatUniform("lensRest", 1f - opacity)
    shader.setFloatUniform("idleTintAlpha", tabBarIdleTint(isDark).alpha)
    val rows = if (isDark) TabIdleDark else TabIdleLight
    shader.setFloatUniform("idleRow0", rows[0])
    shader.setFloatUniform("idleRow1", rows[1])
    shader.setFloatUniform("idleRow2", rows[2])
}

private val TabIdleLight = arrayOf(
    floatArrayOf(1.1850999594f, -.0502000004f, -.0049999999f, -.1999999881f),
    floatArrayOf(-.0148999998f, 1.1498999596f, -.0050999997f, -.1999999881f),
    floatArrayOf(-.0148999998f, -.0499999970f, 1.1948999166f, -.1999999881f),
)
private val TabIdleDark = arrayOf(
    floatArrayOf(1.1297999620f, -.2360999882f, -.0236999989f, -.0700000003f),
    floatArrayOf(-.0700999945f, .9639999866f, -.0237999987f, -.0700000003f),
    floatArrayOf(-.0701999962f, -.2360000014f, 1.1761999130f, -.0700000003f),
)

@RequiresApi(33)
private fun RuntimeShader.setSize(name: String, size: IntSize) =
    setFloatUniform(name, size.width.toFloat(), size.height.toFloat())

@RequiresApi(33)
private fun RuntimeShader.effect() = RenderEffect.createRuntimeShaderEffect(this, "content").asComposeRenderEffect()

/** Only raw and the bounded scene are consumed by the lifted completion. */
private class NativeControlConsumerPacking(base: IntSize, val inset: Int) {
    val size = IntSize(base.width - inset * 2, base.height - inset * 2)
    val rawRect = IntRect(0, 0, size.width, size.height)
    val sceneRect = IntRect(0, size.height, size.width, size.height * 2)
    val storageSize = IntSize(size.width, sceneRect.bottom)
}

private class NativeControlPlanes(private val context: GraphicsContext) {
    private val layers = ArrayList<GraphicsLayer>(4)
    private fun layer() = context.createGraphicsLayer().also {
        it.clip = true
        it.compositingStrategy = CompositingStrategy.Offscreen
        layers += it
    }
    private val raw by lazy(::layer)
    private val horizontal by lazy(::layer)
    private val vertical by lazy(::layer)
    private val scene by lazy(::layer)
    private var gaussianBase = IntSize.Zero
    private var gaussianBlur = IntSize.Zero
    private var gaussianSigma = 0f
    private var blurBase = IntSize.Zero
    private var sceneBase = IntSize.Zero
    private var sceneBlur = IntSize.Zero
    private var recordedDirection = LayoutDirection.Ltr

    fun release() = layers.forEach(context::releaseGraphicsLayer)

    inline fun updateBlurEffects(
        base: IntSize,
        blur: IntSize,
        sigma: Float,
        effect: (Int) -> androidx.compose.ui.graphics.RenderEffect,
    ) {
        val blurChanged = gaussianBlur != blur || gaussianSigma != sigma
        if (gaussianBase != base || blurChanged) horizontal.renderEffect = effect(0)
        if (blurChanged) vertical.renderEffect = effect(1)
        gaussianBase = base
        gaussianBlur = blur
        gaussianSigma = sigma
    }

    fun setSceneEffect(effect: androidx.compose.ui.graphics.RenderEffect) {
        scene.renderEffect = effect
    }

    fun record(
        density: Density,
        layoutDirection: LayoutDirection,
        base: IntSize,
        blur: IntSize,
        resting: Boolean,
        packing: NativeControlConsumerPacking,
        source: DrawScope.() -> Unit,
        auxiliary: DrawScope.() -> Unit,
    ): DrawScope.() -> Unit {
        val rawHeight = base.height * 2
        val rawSize = IntSize(base.width, rawHeight)
        val hasBlur = blur != IntSize.Zero
        raw.record(density, layoutDirection, rawSize) {
            clipRect(0f, 0f, base.width.toFloat(), base.height.toFloat(), block = source)
            clipRect(0f, base.height.toFloat(), base.width.toFloat(), rawHeight.toFloat()) {
                translate(top = base.height.toFloat(), block = auxiliary)
            }
        }
        val directionChanged = recordedDirection != layoutDirection
        if (hasBlur && (base != blurBase || directionChanged)) {
            // H samples directly at quarter-grid coordinates in the full raw plane.
            horizontal.record(density, layoutDirection, base) { drawLayer(raw) }
            vertical.record(density, layoutDirection, blur) { drawLayer(horizontal) }
            blurBase = base
        }
        val planes: DrawScope.() -> Unit = {
            drawLayer(raw)
            if (hasBlur) translate(top = rawHeight.toFloat()) { drawLayer(vertical) }
        }
        recordedDirection = layoutDirection
        if (resting) return planes
        if (base != sceneBase || blur != sceneBlur || directionChanged) {
            val sceneInputSize = IntSize(base.width, rawHeight + blur.height)
            scene.record(density, layoutDirection, sceneInputSize, planes)
            sceneBase = base
            sceneBlur = blur
        }
        val inset = packing.inset.toFloat()
        return {
            drawPackedPlane(raw, packing.rawRect, inset)
            drawPackedPlane(scene, packing.sceneRect, inset)
        }
    }

    private fun DrawScope.drawPackedPlane(layer: GraphicsLayer, rect: IntRect, inset: Float) {
        clipRect(rect.left.toFloat(), rect.top.toFloat(), rect.right.toFloat(), rect.bottom.toFloat()) {
            translate(rect.left - inset, rect.top - inset) { drawLayer(layer) }
        }
    }
}

private fun tabGaussianProgram(radius: Int) = """
uniform shader content;
uniform float2 axis;
uniform float inputScale;
uniform float2 inputSize;
uniform float2 blurSize;
uniform float weights[${2 * radius + 1}];
half4 main(float2 p) {
    if (any(greaterThanEqual(p, blurSize))) return half4(0.0);
    float4 result = float4(0.0);
    for (int i = -$radius; i <= $radius; ++i) {
        float2 q = clamp(p + axis * float(i), float2(.5), blurSize - .5);
        q = clamp(q / inputScale, float2(.5), inputSize - .5);
        result += float4(content.eval(q)) * weights[i + $radius];
    }
    return half4(result);
}
"""
