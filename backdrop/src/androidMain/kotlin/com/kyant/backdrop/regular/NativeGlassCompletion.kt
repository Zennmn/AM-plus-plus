/*
 * Copyright 2026 NEORUAA and Glasmio contributors.
 * SPDX-License-Identifier: Apache-2.0
 * Adapted from Glasmio, commit 611819e.
 * AM++ changes: Fuse SDR completion and press highlights, with an opt-in dual-field variant.
 */

package com.kyant.backdrop.regular

import android.graphics.RuntimeShader
import androidx.annotation.RequiresApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import androidx.compose.ui.unit.IntSize
import com.kyant.backdrop.BackdropEffectScopeImpl
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.pow

@RequiresApi(33)
internal fun BackdropEffectScopeImpl.configureNativeGlassCompletion(
    shader: RuntimeShader,
    shadow: NativeNavigationShadowProfile?,
    guard: Float,
    clear: Boolean,
    outputSize: IntSize = IntSize(
        ceil(fullSize.width + 2f * guard).toInt(),
        ceil(fullSize.height + 2f * guard).toInt(),
    ),
) {
    val outputDensity = sourceDensity.density
    materialOutputOrigin = Offset(guard, guard)
    materialOutputSize = outputSize
    nativeMaterialCompleted = true

    shader.configureNativeGlassOutput(fullSize, guard, samplingScale, outputDensity, Offset(padding, padding))
    shader.configureNativeGlassStyle(clear)
    if (shadow != null) shader.setFloatUniform("nativeShadow", shadow.radius * outputDensity, shadow.opacity)
}

@RequiresApi(33)
internal fun RuntimeShader.configureNativeGlassOutput(
    size: Size,
    guard: Float,
    scale: Float,
    density: Float,
    textureOrigin: Offset,
) {
    setFloatUniform("nativeOutputOrigin", guard, guard)
    setFloatUniform("nativeOutputSize", size.width, size.height)
    setFloatUniform("nativeOutputScale", scale)
    setFloatUniform("nativeOutputDensity", density)
    setFloatUniform("nativeTextureOrigin", textureOrigin.x, textureOrigin.y)
}

@RequiresApi(33)
internal fun RuntimeShader.configureNativeGlassStyle(clear: Boolean) {
    setFloatUniform("nativeClear", if (clear) 1f else 0f)
    configureNativeVibrantColorMatrix(clear) { name, row -> setFloatUniform(name, row) }
}

@RequiresApi(33)
internal fun RuntimeShader.configureGlassAppearance(darkFraction: Float, clear: Boolean, minMax: Float, normal: Float) {
    setFloatUniform("nativeKeyThreshold", nativeGlassKeyThreshold(darkFraction, clear))
    setFloatUniform("nativeAtlasFillWeights", minMax * darkFraction, minMax * (1f - darkFraction), normal)
    if (darkFraction > 0f && darkFraction < 1f) setFloatUniform("materialAppearanceMix", darkFraction)
}

internal fun nativeGlassKeyThreshold(darkFraction: Float, clear: Boolean): Float {
    val lightAngle = 1.8500490071139892f
    val darkAngle = 1.3089969389957472f
    val angle = if (clear || darkFraction == 1f) darkAngle else lightAngle + (darkAngle - lightAngle) * darkFraction
    return cos(angle)
}

internal fun nativeGlassCompletionProgram(atlasSampler: String, shadow: Boolean, pressed: Boolean,
    lobeUnion: Boolean = false, mixing: Boolean = false): String =
    (if (lobeUnion) GlassLobeUnionShader else GlassSdfShader) +
        atlasSampler + NativeAtlasMaterialFunctions + NativeGlassEdgeFunctions +
        NativeCasdfHighlightMaskFunctions + NativeVibrantColorMatrixFunctions + navigationMaterialShaderFunctions(mixing) +
        (if (shadow) NativeExteriorShadowMain else "") + (if (pressed) NativePressGlow else "") + """
uniform float2 nativeOutputOrigin;
uniform float2 nativeOutputSize;
uniform float nativeOutputScale;
uniform float nativeOutputDensity;
uniform float2 nativeTextureOrigin;
uniform float nativeKeyThreshold;
uniform float nativeClear;
${if (lobeUnion) "uniform float4 lobeOutputBounds;" else ""}
half4 main(float2 coordinate) {
    if (coordinate.x < 0.0 || coordinate.y < 0.0 ||
        coordinate.x >= nativeOutputSize.x + 2.0 * nativeOutputOrigin.x ||
        coordinate.y >= nativeOutputSize.y + 2.0 * nativeOutputOrigin.y) return half4(0.0);

    float2 p = coordinate - nativeOutputOrigin;
    ${if (lobeUnion) """
    if (p.x < lobeOutputBounds.x || p.y < lobeOutputBounds.y ||
        p.x > lobeOutputBounds.z || p.y > lobeOutputBounds.w) return half4(0.0);
    """ else ""}
    float2 texturePoint = p * nativeOutputScale;
    float3 rawField = glassField(texturePoint, 0.0);
    float3 field = float3(rawField.x / nativeOutputScale, rawField.yz);
    float coverage = nativeGlassShapeCoverage(field, 1.0);
    float key = coverage < 1.0 ? nativeGlassStrokeKeyFill(field, nativeOutputDensity, 1.0, nativeKeyThreshold) : 0.0;
    bool needsRing = nativeClear < 1.0 && coverage > 0.0 && field.x >= -36.0 * nativeOutputDensity;
    float shiftedDistance = 0.0;
    if (needsRing${if (shadow) " || coverage < 1.0" else ""}) {
        float2 shifted = texturePoint - float2(0.0, 8.0 * nativeOutputDensity * nativeOutputScale);
        shiftedDistance = glassField(shifted, 0.0).x / nativeOutputScale;
    }
    float ring = needsRing ? nativeGlassRingCoverage(shiftedDistance, coverage, nativeOutputDensity) : 0.0;
    float shadow = ${if (shadow) "nativeExteriorShadow(shiftedDistance, coverage)" else "0.0"};
    if (coverage <= 0.0 && key <= .000001 && shadow <= .000001) return half4(0.0);

    float2 address = nativeTextureOrigin + texturePoint;
    float4 filtered = coverage > 0.0 ? nativeAtlasFiltered(address, rawField) : float4(0.0);
    float highlight = -field.x < 8.0 * nativeOutputDensity + 1.0
        ? nativeCasdfHighlightCoverage(field.x, field.yz, nativeOutputDensity, 0.0, .75) : 0.0;
    float4 originalRaw = float4(0.0);
    float3 original = float3(0.0);
    if (coverage != 1.0 || filtered.a != 1.0 || highlight > 0.0 || key > .000001) {
        originalRaw = nativeAtlasBilinear(address, 0);
        original = nativeAtlasFlush(originalRaw.rgb / max(originalRaw.a, .000001));
    }
    if (coverage <= 0.0) filtered = float4(original, 1.0);
    float4 face = nativeNavigationMaterialFace(filtered);
    float4 shadowResult = float4(originalRaw.rgb * .7 * shadow, (.3 + .7 * originalRaw.a) * shadow);
    float4 covered = mix(shadowResult, face, coverage);
    covered = covered * (1.0 - ring) + float4(0.0, 0.0, 0.0, ring);
    float3 originalFace = key > .000001 && covered.a < 1.0
        ? nativeNavigationMaterialFace(float4(original, 1.0)).rgb : float3(0.0);
    float4 completed = nativeGlassBackgroundCompletion(covered, original, originalFace, key, 1.0, -.3);
    float tintAlpha = coverage * nativeTint.a;
    completed = float4(nativeTint.rgb * tintAlpha, tintAlpha) + completed * (1.0 - tintAlpha);
    if (highlight > 0.0) {
        float3 actual = completed.rgb + (1.0 - completed.a) * original;
        float4 light = nativeVibrantColorMatrix(highlight, actual);
        completed = light + completed * (1.0 - light.a);
    }
    ${if (pressed) """
    if (coverage > 0.0) {
        float3 actual = completed.rgb + (1.0 - completed.a) * original;
        completed.rgb += coverage * (nativePressGlow(actual, p) - actual);
    }
""" else ""}
    return half4(completed);
}
"""

@RequiresApi(33)
internal fun configurePressGlow(
    shader: RuntimeShader,
    press: GlassPressGlow,
    size: Size,
    density: Float,
    darkFraction: Float,
    tint: Color,
    clear: Boolean,
) {
    val compact = size.maxDimension / density < 120f
    val flex = if (compact) 0f else ((size.minDimension / density - 44f) / 116f).coerceIn(0f, 1f)
    val opacity = press.progress.coerceIn(0f, 1f)
    val radius = minOf(size.minDimension * .75f, 80f * density) *
        (1f + 3f * press.dissipation.coerceIn(0f, 1f))
    val white = if (tint.alpha > 0f) {
        val rgb = tint.convert(ColorSpaces.Srgb)
        val luma = (.2126f * rgb.red + .7152f * rgb.green + .0722f * rgb.blue).coerceIn(0f, 1f)
        .7f - .45f * luma.pow(1.25f)
    } else if (clear) .7f else .4f + .35f * darkFraction
    shader.setFloatUniform("pressCenter", press.position.x.coerceIn(0f, size.width),
        press.position.y.coerceIn(0f, size.height))
    shader.setFloatUniform("pressRadius", radius, radius)
    shader.setFloatUniform("pressOpacity", opacity * (1f - flex), opacity * if (compact) 1f else .3f - .1f * flex)
    shader.setFloatUniform("pressDodgeGain", 1f / (1f - white))
}

private const val NativePressGlow = """
uniform float2 pressCenter;
uniform float2 pressRadius;
uniform float2 pressOpacity;
uniform float pressDodgeGain;
float nativePressShadow(float2 p) {
    float normalizedDistance = length((p - pressCenter) / max(pressRadius, float2(0.0001)));
    float x = min(normalizedDistance, 5.0);
    float z = x * x;
    // Collect the original eight-point Gauss-Legendre quadrature's fixed degree-eight
    // Bessel expansion into powers of x squared, preserving its nodes and truncation.
    float integral = 3.32834397e-16;
    integral = integral * z + 9.64113704e-14;
    integral = integral * z + 2.17530282e-11;
    integral = integral * z + 3.68878572e-9;
    integral = integral * z + 4.48217776e-7;
    integral = integral * z + 0.0000364921361;
    integral = integral * z + 0.00179845968;
    integral = integral * z + 0.0451020040;
    integral = integral * z + 0.393469334;
    return clamp(exp(-0.5 * z) * integral, 0.0, 1.0);
}
float3 nativePressGlow(float3 actual, float2 p) {
    // SDR already uses native-gamma colors. Both transfers preserve the underlying
    // alpha, with the rounded completion field supplying the bounds mask.
    float3 big = float3(
        dot(float3(1.1575000286, -.1430999935, -.0143999998), actual),
        dot(float3(-.0425000004, 1.0569999218, -.0144999996), actual),
        dot(float3(-.0425999984, -.1429999918, 1.1855999231), actual)) + .049999997;
    float3 lit = mix(actual, big, pressOpacity.x);
    float3 little = float3(
        dot(float3(1.3937, -.3577, -.0360), lit),
        dot(float3(-.1063, 1.1424, -.0361), lit),
        dot(float3(-.1064, -.3575, 1.4639), lit)) * pressDodgeGain;
    return mix(lit, little, pressOpacity.y * nativePressShadow(p));
}
"""
