/*
 * Copyright 2026 NEORUAA and Glasmio contributors.
 * SPDX-License-Identifier: Apache-2.0
 * Adapted from Glasmio, commit 611819e.
 * AM++ changes: Keep one hardware-linear atlas producer and add opt-in menu completion.
 */

package com.kyant.backdrop.regular

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import androidx.annotation.RequiresApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.toSize
import com.kyant.backdrop.BackdropEffectScopeImpl
import com.kyant.backdrop.asAndroidRuntimeShader
import kotlin.math.ceil
import kotlin.math.log2

@RequiresApi(33)
internal fun BackdropEffectScopeImpl.navigationGlassFilter(
    diffusion: Float,
    clear: Boolean,
    isDark: Boolean,
    tint: Color,
    exteriorShadow: Boolean,
    pressGlow: ((Size) -> GlassPressGlow?)?,
    minLayerSize: IntSize,
    lobeUnion: (() -> GlassLobeUnion)? = null,
    maxLensDisplacementPx: Float = 0f,
    darkFraction: (() -> Float)? = null,
    materialReferenceSize: Size? = null,
    reuseTransitionLayers: Boolean = false,
) {
    if (fullSize.isEmpty()) return
    val extent = navigationMaterialExtent(fullSize, sourceDensity.density, materialReferenceSize)
    val profile = navigationGlassGeometry(extent, clear)
    val hostFraction = if (isDark) 1f else 0f
    val shadow = if (exteriorShadow && !clear) navigationNativeShadowProfile(extent) else null
    val guard = regularOutputGuard(sourceDensity.density, shadow)
    val finishScale = if (reuseTransitionLayers) navigationGlassTransitionFinishScale(fullSize) else 1f

    val lower = (2f * diffusion).coerceIn(0f, 1f)
    val upper = (2f * (diffusion - .5f)).coerceIn(0f, 1f)
    val belowMidpoint = diffusion < .5f
    val baseRadius = profile.blurRadius * density
    val radius = if (clear) baseRadius * lower else baseRadius
    val fillRadius = if (clear) {
        if (diffusion > .5f) 8f * density else 0f
    } else radius * (8f / 5f)
    val minMax = if (clear) 0f else .9f * (if (belowMidpoint) .75f + .25f * lower else 1f)
    val normal = if (clear) upper else if (belowMidpoint) .5f * lower else .5f + .5f * upper
    val maximumLod = nativeNavigationGlassLod(maxOf(radius, fillRadius))
    padding = regularCapturePadding(profile, density, samplingScale, maximumLod, guard,
        maxLensDisplacementPx / sourceDensity.density)
    val rawBase = paddedCaptureSize(size, padding)
    // The reserved atlas carries the live input size and keeps its mip chain across nearby frames.
    val reserved = reuseTransitionLayers || (minLayerSize.width > 0 && minLayerSize.height > 0)
    val atlasBase = navigationGlassLayerBackingSize(navigationGlassAtlasBaseSize(
        rawBase, minLayerSize, extent, sourceDensity.density, samplingScale, maximumLod, clear, exteriorShadow,
    ), reuseTransitionLayers)
    val outputSize = navigationGlassLayerBackingSize(navigationGlassOutputSize(
        fullSize, minLayerSize, extent, sourceDensity.density, guard, clear, exteriorShadow, finishScale,
    ), reuseTransitionLayers)
    val pyramid = cachedResource("Glasmio.Regular.Mip", NativeGlassMipPyramid::release) {
        NativeGlassMipPyramid(this)
    }
    val atlas = pyramid.prepare(atlasBase, maximumLod, reserved)
    materializedMipAtlas = { source, _ ->
        val recorded = pyramid.record(rawBase, source)
        val replay: androidx.compose.ui.graphics.drawscope.DrawScope.() -> Unit = { drawLayer(recorded) }
        replay
    }
    effectTextureSize = atlas.size

    val regularKey = "Glasmio.Regular.${atlas.rectCount}.${shadow != null}.$reserved.${finishScale < 1f}"
    val key = if (lobeUnion == null) regularKey else "$regularKey.menu"
    val outputDensity = sourceDensity.density
    val textureDensity = density
    val cornerRadii = if (lobeUnion == null) glassCornerRadii(shape, size, layoutDirection, this) else null
    fun completion(pressed: Boolean, mixing: Boolean): RuntimeShader {
        val appearanceKey = if (mixing) "$key.mix" else key
        val shaderKey = if (pressed) "$appearanceKey.press" else appearanceKey
        val program = cachedResource("$shaderKey.source") {
            nativeGlassCompletionProgram(
                atlas.samplingShader(), shadow != null, pressed, lobeUnion != null, mixing, finishScale < 1f,
            )
        }
        val shader = obtainRuntimeShader(shaderKey, program).asAndroidRuntimeShader()
        atlas.configure(shader, rawBase)
        if (cornerRadii != null) {
            shader.setFloatUniform("size", size.width, size.height)
            shader.setFloatUniform("cornerRadii", cornerRadii)
        }
        shader.setFloatUniform("pointScale", density)
        shader.setFloatUniform("nativeAtlasRadii", radius, fillRadius)
        shader.setFloatUniform("nativeAtlasBlurParameters", profile.mainBlurDistance0, profile.mainBlurAlpha0, profile.mainBlurAlpha1)
        shader.setFloatUniform("nativeAtlasLensParameters", 1f / (profile.innerHeight * density), -profile.innerAmount * density,
            1f / (profile.outerHeight * density), profile.outerAmount * density)
        shader.setFloatUniform("nativeAtlasOuterOpacity", if (clear) 0f else .6f)
        configureNativeGlassCompletion(shader, shadow, guard, clear, outputSize, finishScale)
        return shader
    }

    // A transition shares the atlas and filtered sample. Endpoint programs contain no mix.
    fun RuntimeShader.configureFace(liveExtent: Float, isDark: Boolean, menuTint: Color, mixing: Boolean) {
        val face = NavigationGlassMaterial.resolve(liveExtent, isDark, menuTint, diffusion, clear)
        val alternate = if (mixing) NavigationGlassMaterial.resolve(liveExtent, true, menuTint, diffusion, clear) else null
        configureNavigationMaterial(this, face, alternate)
    }

    var lastUnion: GlassLobeUnion? = null
    var lastPress: GlassPressGlow? = null
    var lastFraction = Float.NaN
    var lastShader: RuntimeShader? = null
    var idle: androidx.compose.ui.graphics.RenderEffect? = null
    updateCompletion = update@{
        // Clear has identical light/dark recipes, including the edge and press glow.
        val fraction = if (clear) hostFraction else darkFraction?.invoke()?.coerceIn(0f, 1f) ?: hostFraction
        val union = lobeUnion?.invoke()
        val press = pressGlow?.invoke(fullSize)?.takeIf { it.progress > 0f }
        if (fraction == lastFraction && union == lastUnion && press == lastPress) return@update null

        val mixing = fraction > 0f && fraction < 1f
        val wasMixing = lastFraction > 0f && lastFraction < 1f
        val switchShader = mixing != wasMixing || (press == null) != (lastPress == null)
        val appearanceChanged = fraction != lastFraction
        val faceChanged = switchShader || union != lastUnion || (appearanceChanged && !mixing)
        lastUnion = union
        lastPress = press
        lastFraction = fraction
        if (appearanceChanged) idle = null
        if (switchShader) lastShader = null
        if (press == null && union == null) idle?.let { return@update it }

        val shader = lastShader ?: completion(press != null, mixing).also { lastShader = it }
        if (appearanceChanged || switchShader) shader.configureGlassAppearance(fraction, clear, minMax, normal)
        if (union == null) {
            if (faceChanged) shader.configureFace(extent, fraction == 1f, tint, mixing)
            if (press != null) configurePressGlow(shader, press, fullSize, outputDensity, fraction, tint, clear)
        } else if (faceChanged || press != null) {
            shader.configureUnion(union, samplingScale, guard)
            val progress = union.lensProgress
            val face = union.primary.bounds
            val source = union.secondary?.bounds ?: face
            val liveExtent = (minOf(source.width, source.height) * (1f - union.contentProgress) +
                minOf(face.width, face.height) * union.contentProgress) / outputDensity
            val liveProfile = navigationGlassGeometry(liveExtent, clear)
            val height = liveProfile.innerHeight * textureDensity * (1f - progress) + union.lensHeight * samplingScale * progress
            val amount = -liveProfile.innerAmount * textureDensity * (1f - progress) + union.lensAmount * samplingScale * progress
            shader.setFloatUniform("nativeAtlasLensParameters", 1f / height.coerceAtLeast(.001f), amount,
                1f / (liveProfile.outerHeight * textureDensity), liveProfile.outerAmount * textureDensity)
            shader.setFloatUniform("nativeAtlasBlurParameters",
                liveProfile.mainBlurDistance0, liveProfile.mainBlurAlpha0, liveProfile.mainBlurAlpha1)
            // The shared configurator boosts preset tint alpha by 1.25. Keep menu tint
            // literal so a bright white source still reveals its refracted backing.
            val menuTint = if (union.tint == Color.Unspecified) tint else union.tint.copy(alpha = union.tint.alpha / 1.25f)
            shader.configureFace(liveExtent, fraction == 1f, menuTint, mixing)
            if (shadow != null) {
                val liveShadow = navigationNativeShadowProfile(liveExtent)
                shader.setFloatUniform("nativeShadow", liveShadow.radius * outputDensity, liveShadow.opacity)
            }
            if (press != null) {
                configurePressGlow(shader, press.copy(position = press.position - source.topLeft),
                    source.size, outputDensity, fraction, menuTint, clear)
                shader.setFloatUniform("pressCenter", press.position.x, press.position.y)
            }
        }
        val effect = RenderEffect.createRuntimeShaderEffect(shader, "content").asComposeRenderEffect()
        if (press == null && union == null && !mixing) idle = effect
        effect
    }
}

internal fun navigationGlassLayerBackingSize(size: IntSize, reuseTransitionLayers: Boolean): IntSize {
    if (!reuseTransitionLayers) return size
    val step = 64
    fun roundUp(pixels: Int) = ((pixels + step - 1) / step) * step
    return IntSize(roundUp(size.width), roundUp(size.height))
}

private fun RuntimeShader.configureUnion(union: GlassLobeUnion, scale: Float, guard: Float) {
    val primary = union.primary
    val secondary = union.secondary ?: primary
    fun bounds(name: String, lobe: GlassLobe) {
        val b = lobe.bounds
        setFloatUniform(name, b.center.x * scale, b.center.y * scale, b.width * .5f * scale, b.height * .5f * scale)
    }
    bounds("primaryLobe", primary)
    bounds("secondaryLobe", secondary)
    setFloatUniform("lobeRadii", primary.radii.x * scale, primary.radii.y * scale,
        secondary.radii.x * scale, secondary.radii.y * scale)
    setFloatUniform("lobeBlend", if (union.secondary == null) 0f else 1f, union.smoothing * scale)
    val a = primary.bounds
    val b = secondary.bounds
    val outset = guard + union.smoothing * .25f * maxOf(primary.cornerAspect, secondary.cornerAspect) + 1f
    setFloatUniform("lobeOutputBounds", minOf(a.left, b.left) - outset, minOf(a.top, b.top) - outset,
        maxOf(a.right, b.right) + outset, maxOf(a.bottom, b.bottom) + outset)
}

internal fun navigationGlassAtlasBaseSize(
    rawBase: IntSize,
    minLayerSize: IntSize,
    extent: Float,
    sourceDensity: Float,
    samplingScale: Float,
    maximumLod: Float,
    clear: Boolean,
    exteriorShadow: Boolean,
): IntSize {
    if (minLayerSize.width <= 0 || minLayerSize.height <= 0) return rawBase
    // Reserve padding at the largest short edge, including any allowed rebound.
    val floorExtent = maxOf(extent, minOf(minLayerSize.width, minLayerSize.height) / sourceDensity)
    val floorProfile = navigationGlassGeometry(floorExtent, clear)
    val floorShadow = if (exteriorShadow && !clear) navigationNativeShadowProfile(floorExtent) else null
    val floorPadding = regularCapturePadding(
        floorProfile, sourceDensity * samplingScale, samplingScale, maximumLod, regularOutputGuard(sourceDensity, floorShadow),
    )
    val floorBase = paddedCaptureSize(minLayerSize.toSize() * samplingScale, floorPadding)
    return IntSize(maxOf(rawBase.width, floorBase.width), maxOf(rawBase.height, floorBase.height))
}

internal fun navigationGlassOutputSize(
    fullSize: Size,
    minLayerSize: IntSize,
    extent: Float,
    sourceDensity: Float,
    guard: Float,
    clear: Boolean,
    exteriorShadow: Boolean,
    finishScale: Float = 1f,
): IntSize {
    val live = IntSize(
        ceil((fullSize.width + 2f * guard) * finishScale).toInt(),
        ceil((fullSize.height + 2f * guard) * finishScale).toInt(),
    )
    if (minLayerSize.width <= 0 || minLayerSize.height <= 0) return live
    val floorExtent = maxOf(extent, minOf(minLayerSize.width, minLayerSize.height) / sourceDensity)
    val floorShadow = if (exteriorShadow && !clear) navigationNativeShadowProfile(floorExtent) else null
    val floorGuard = regularOutputGuard(sourceDensity, floorShadow)
    return IntSize(
        maxOf(live.width, ceil((minLayerSize.width + 2f * floorGuard) * finishScale).toInt()),
        maxOf(live.height, ceil((minLayerSize.height + 2f * floorGuard) * finishScale).toInt()),
    )
}

private fun paddedCaptureSize(size: Size, padding: Float): IntSize =
    IntSize(ceil(size.width + 2f * padding).toInt(), ceil(size.height + 2f * padding).toInt())

/** Source-local outset covering both styles and all diffusion values at this size. */
fun regularGlassCaptureOutsetPx(shortEdgePx: Float, density: Float, maxLensDisplacementPx: Float = 0f): Float {
    val extent = shortEdgePx / density
    val scale = navigationGlassCaptureScale(extent, density)
    val textureDensity = density * scale
    val lod = nativeNavigationGlassLod(maxOf(RegularGlassFrostDp * textureDensity * (8f / 5f), 8f * textureDensity))
    val guard = regularOutputGuard(density, navigationNativeShadowProfile(extent))
    return maxOf(
        regularCapturePadding(navigationGlassGeometry(extent, clear = false), textureDensity, scale, lod, guard,
            maxLensDisplacementPx / density),
        regularCapturePadding(navigationGlassGeometry(extent, clear = true), textureDensity, scale, lod, guard,
            maxLensDisplacementPx / density),
    ) / scale
}

internal fun regularOutputGuard(density: Float, shadow: NativeNavigationShadowProfile?): Float =
    ceil(maxOf(.5333333333333333f * density + 1f, navigationShadowSupport(shadow?.radius ?: 0f, density)))

internal fun regularCapturePadding(
    profile: NavigationGlassGeometry,
    textureDensity: Float,
    samplingScale: Float,
    maximumLod: Float,
    guard: Float,
    lensOutsetDp: Float = 0f,
): Float {
    val mipPadding = ceil(
        navigationGlassMipSupport(maximumLod) + maxOf(profile.innerAmount, profile.outerAmount, lensOutsetDp) * textureDensity
    )
    // Exterior pixels can sample L0 for the shadow; only the face needs the recursive mip margin.
    val margin = maxOf(mipPadding / samplingScale, guard + 2f)
    val viewport = alignNavigationGlassCapture(
        Rect(-margin, -margin, margin, margin), Offset.Zero, mipPadding, samplingScale, maximumLod,
    )
    return -viewport.left * samplingScale
}

private fun nativeNavigationGlassLod(radius: Float): Float {
    val packed = radius * 1.6f
    return log2(if (packed < 2f) 1f + packed * .5f else packed)
}

internal const val NativeGlassRefractionFunctions = """
float nativeGlassDisplacement(float signedDistance, float inverseHeight, float signedAmount) {
    float u = clamp(-signedDistance * inverseHeight, 0.0, 1.0);
    return signedAmount * (1.0 - clamp(sqrt(u * (2.0 - u)), 0.0, 1.0));
}
float nativeGlassRefractionWeight(float signedDistance, float threshold0, float threshold1, float opacity) {
    float width = threshold1 - threshold0;
    float progress = width != 0.0 ? clamp((signedDistance - threshold0) / width, 0.0, 1.0)
        : step(threshold1, signedDistance);
    return opacity * progress;
}
"""

internal const val NativeAtlasMaterialFunctions = NativeGlassRefractionFunctions + """
uniform float pointScale;
uniform float2 nativeAtlasRadii;
uniform float3 nativeAtlasBlurParameters;
uniform float4 nativeAtlasLensParameters;
uniform float3 nativeAtlasFillWeights;
uniform float nativeAtlasOuterOpacity;
float3 nativeAtlasFlush(float3 color) {
    return float3(abs(color.r) < .000001 ? 0.0 : color.r,
        abs(color.g) < .000001 ? 0.0 : color.g, abs(color.b) < .000001 ? 0.0 : color.b);
}
float nativeAtlasBlurOpacity(float distance) {
    float d = distance / max(pointScale, .00001);
    return d < -1.0 ? mix(nativeAtlasBlurParameters.y, nativeAtlasBlurParameters.z,
        clamp((d - nativeAtlasBlurParameters.x) / max(-1.0 - nativeAtlasBlurParameters.x, .00001), 0.0, 1.0))
        : (d < 0.0 ? mix(nativeAtlasBlurParameters.z, .5, d + 1.0) : 1.0);
}
float3 nativeAtlasRayAddress(float2 coordinate, float3 field, bool outer) {
    float inverseHeight = outer ? nativeAtlasLensParameters.z : nativeAtlasLensParameters.x;
    float amount = outer ? nativeAtlasLensParameters.w : nativeAtlasLensParameters.y;
    float displacement = nativeGlassDisplacement(field.x, inverseHeight, amount);
    float lod = nativeGlassLod(nativeAtlasRadii.x * nativeAtlasBlurOpacity(field.x + displacement));
    return float3(coordinate + field.yz * displacement, lod);
}
float4 nativeAtlasFiltered(float2 coordinate, float3 field) {
    bool hasFill = nativeAtlasRadii.y > 0.0 &&
        (nativeAtlasFillWeights.x > 0.0 || nativeAtlasFillWeights.y > 0.0 || nativeAtlasFillWeights.z > 0.0);
    float outerOpacity = nativeGlassRefractionWeight(field.x, -pointScale, 0.0, nativeAtlasOuterOpacity);
    float fillLod = hasFill ? nativeGlassLod(nativeAtlasRadii.y) : 0.0;
    float4 inner = float4(0.0), outer = float4(0.0), fillPair = float4(0.0);
    // The same hardware-linear LOD sampler serves both rays and the fill samples.
    for (int ray = 0; ray < 4; ++ray) {
        float3 address;
        if (ray == 0) {
            address = nativeAtlasRayAddress(coordinate, field, false);
        } else if (ray == 3) {
            if (outerOpacity <= 0.0) break;
            address = nativeAtlasRayAddress(coordinate, field, true);
        } else {
            if (!hasFill) continue;
            float offset = fillLod * .25;
            address = float3(ray == 1 ? coordinate - offset : coordinate + offset, fillLod);
        }
        float4 sampleValue = nativeAtlasSample(address.xy, address.z);
        if (ray == 0) inner = sampleValue;
        else if (ray == 1) fillPair = sampleValue;
        else if (ray == 2) fillPair = (fillPair + sampleValue) * .5;
        else outer = sampleValue;
    }
    float3 color = nativeAtlasFlush(inner.rgb / max(inner.a, .000001));
    if (hasFill) {
        float3 fill = nativeAtlasFlush(fillPair.rgb / max(fillPair.a, .000001));
        color = nativeAtlasFillWeights.x * min(color, fill) + nativeAtlasFillWeights.y * max(color, fill)
            + (1.0 - nativeAtlasFillWeights.x - nativeAtlasFillWeights.y) * color;
        color = mix(color, fill, nativeAtlasFillWeights.z);
    }
    float4 result = float4(color, 1.0);
    if (outerOpacity > 0.0) {
        outer.rgb = nativeAtlasFlush(outer.rgb);
        result = mix(result, outer, outerOpacity);
    }
    return result;
}
"""
