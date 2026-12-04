/*
 * Copyright 2026 NEORUAA and Glasmio contributors.
 * SPDX-License-Identifier: Apache-2.0
 * Adapted from Glasmio, commit 611819e.
 * AM++ changes: Keep the SDR edge and CASDF highlight endpoints for Regular and Clear.
 */

package com.kyant.backdrop.regular

internal const val NativeGlassEdgeFunctions = """
float nativeGaussianTail(float value) {
    float x = clamp(value, -2.0, 2.0);
    float q = x * x;
    return (((0.00295448 * q - 0.03445430) * q + 0.168213) * q - 0.560546) * x + 0.5;
}
float nativeHighlightStrip(float depth, float height, float curvature, float aa) {
    float u = clamp(depth / max(height, 0.000001), 0.0, 1.0);
    float profile = mix(u < 1.0 ? 1.0 : 0.0, 1.0 - u, curvature);
    return profile * clamp(depth / aa + 0.5, 0.0, 1.0)
        * clamp((height - depth) / aa + 0.5, 0.0, 1.0);
}
float nativeHighlightAngular(float alignment, float threshold) {
    return clamp((alignment - threshold) / max(1.0 - threshold, 0.000001), 0.0, 1.0);
}
float nativeHighlightBias(float coverage, float bias) {
    return coverage / max(1.0 + bias * (1.0 - coverage), 0.000001);
}
float nativeGlassShapeCoverage(float3 field, float shapeAlpha) {
    float aa = max(abs(field.y) + abs(field.z), 0.0001);
    return clamp(.5 - field.x / aa, 0.0, 1.0) * shapeAlpha;
}
float nativeGlassStrokeKeyFill(float3 field, float density, float shapeAlpha, float threshold) {
    float aa = max(abs(field.y) + abs(field.z), .0001);
    float coverage = nativeGlassShapeCoverage(field, shapeAlpha);
    float height = .5333333333333333 * density;
    // Captured height + offset == 0 and offset < 0 selects stroke_mode in the CPU builder.
    float strip = (1.0 - coverage) * clamp((height - field.x) / aa + .5, 0.0, 1.0) * shapeAlpha;
    float key = strip * nativeHighlightAngular(field.y, threshold);
    float fill = strip * nativeHighlightAngular(-field.y, threshold);
    return nativeHighlightBias(key, .5) + nativeHighlightBias(fill, .5);
}
float nativeGlassRingCoverage(float shiftedDistance, float coverage, float density) {
    float a = shiftedDistance / (5.0 * density) * .7071067811865476;
    float b = (shiftedDistance + 4.0 * density) / (5.0 * density) * .7071067811865476;
    return clamp(nativeGaussianTail(a) - nativeGaussianTail(b), 0.0, 1.0)
        * .06 * coverage;
}
float4 nativeGlassBackgroundCompletion(float4 coveredFace, float3 original, float3 originalFace,
    float keyFill, float faceOpacity, float colorBias) {
    if (keyFill <= .000001) return coveredFace;
    float alpha = coveredFace.a;
    float3 color = coveredFace.rgb;
    if (alpha < 1.0) {
        float3 corrected = colorBias < 0.0 ? min(originalFace, original) : max(originalFace, original);
        float3 completion = mix(original, corrected, faceOpacity * keyFill);
        color += (1.0 - alpha) * completion;
    }
    color *= 1.0 + colorBias * keyFill * (3.0 - 2.0 * color);
    float extendedAlpha = alpha + (1.0 - alpha) * keyFill;
    if (alpha < 1.0) color -= (1.0 - extendedAlpha) * original;
    // Backdrop-relative RGB may be signed. Coverage and completion must not clamp it.
    return float4(color, extendedAlpha);
}
"""

internal const val NativeCasdfHighlightMaskFunctions = """
float nativeCasdfHighlightCoverage(float signedDistance, float2 gradient,
    float height, float angle, float curvature) {
    float depth = -signedDistance;
    if (depth < -5.0) return 0.0;
    float2 normal = normalize(gradient);
    float aa = max(abs(normal.x) + abs(normal.y), 0.0001);
    float alignment = dot(normal, float2(sin(angle), -cos(angle)));
    float direct = nativeHighlightStrip(depth, height, curvature, aa);
    float diffuse = nativeHighlightStrip(depth, height * 8.0, 1.0, aa);
    float spread = cos(1.3962634015954636);
    float diffuseSpread = cos(1.3962634015954636 * 0.65);
    float key = direct * nativeHighlightAngular(alignment, spread);
    float fill = direct * nativeHighlightAngular(-alignment, spread);
    float diffuseKey = diffuse * nativeHighlightAngular(alignment, diffuseSpread);
    float diffuseFill = diffuse * nativeHighlightAngular(-alignment, diffuseSpread);
    return key + fill + nativeHighlightBias(diffuseKey, 11.333333333333334)
        + nativeHighlightBias(diffuseFill, 11.333333333333334);
}
"""

// SDR highlight matrices applied to the reconstructed backdrop.
private val RegularHighlightRows = arrayOf(
    floatArrayOf(1.1201999187f, -.1894000024f, -.0189999994f),
    floatArrayOf(-.0562999994f, .9870999455f, -.0190999992f),
    floatArrayOf(-.0562999994f, -.1893000007f, 1.1574000120f),
)

private val ClearHighlightRows = arrayOf(
    floatArrayOf(1.3191999197f, -.0477999970f, -.0046999999f),
    floatArrayOf(-.0142000001f, 1.2855999470f, -.0047999998f),
    floatArrayOf(-.0142000001f, -.0475999974f, 1.3284999132f),
)

internal fun configureNativeVibrantColorMatrix(clear: Boolean = false, set: (String, FloatArray) -> Unit) {
    val rows = if (clear) ClearHighlightRows else RegularHighlightRows
    rows.forEachIndexed { index, row -> set("nativeVibrantRow$index", row) }
    set("nativeVibrantBias", if (clear) ClearHighlightBias else RegularHighlightBias)
}

private val ClearHighlightBias = floatArrayOf(.1999999881f)
private val RegularHighlightBias = floatArrayOf(.1471000016f)

internal const val NativeVibrantColorMatrixFunctions = """
uniform float3 nativeVibrantRow0;
uniform float3 nativeVibrantRow1;
uniform float3 nativeVibrantRow2;
uniform float nativeVibrantBias;
float4 nativeVibrantColorMatrix(float mask, float3 backdrop) {
    float3 transformed = float3(dot(nativeVibrantRow0, backdrop),
        dot(nativeVibrantRow1, backdrop), dot(nativeVibrantRow2, backdrop)) + nativeVibrantBias;
    return float4(clamp(transformed, float3(-.75), float3(1.2)) * mask, mask);
}
"""
