/*
 * Copyright 2026 NEORUAA and Glasmio contributors.
 * SPDX-License-Identifier: Apache-2.0
 * Adapted from Glasmio, commit 611819e.
 * AM++ changes: Specialize the face and uniform builder for fixed Regular diffusion and sRGB tint.
 */

package com.kyant.backdrop.regular

import android.graphics.RuntimeShader
import androidx.annotation.RequiresApi
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.colorspace.ColorSpaces

// GlassDiffusion at its default 0.5: fixed min/max mix, normal fill and light face fill.
internal const val RegularDiffusionMinMaxWeight = .9f
internal const val RegularDiffusionNormalWeight = .5f

internal data class NavigationGlassMaterial(
    val saturation: Float,
    val black: Float,
    val white: Float,
    val luminanceRollOff: Float,
    val faceFill: Float,
    val tint: Color,
) {
    companion object {
        fun regular(extent: Float, isDark: Boolean, tint: Color) = NavigationGlassMaterial(
            saturation = if (isDark) 1.3f else 1.2f,
            black = if (isDark) .125f else .4f,
            white = if (isDark) 1.125f else 1.03f,
            luminanceRollOff = if (!isDark) 0f else if (extent > 128f) .65f else .4f,
            faceFill = if (isDark) 0f else .2f,
            tint = tint.convert(ColorSpaces.Srgb),
        )
    }
}

@RequiresApi(33)
internal fun configureNavigationMaterial(shader: RuntimeShader, material: NavigationGlassMaterial) {
    shader.setFloatUniform("nativeFace", material.saturation, material.black, material.white, material.luminanceRollOff)
    shader.setFloatUniform("nativeFaceFill", material.faceFill)
    val tint = material.tint
    shader.setFloatUniform("nativeTint", tint.red, tint.green, tint.blue, (tint.alpha * 1.25f).coerceAtMost(1f))
}

internal const val NavigationMaterialShaderFunctions = """
uniform float4 nativeFace;
uniform float nativeFaceFill;
uniform float4 nativeTint;
float nativeMaterialLuminance(float3 color) { return dot(color, float3(.2126, .7152, .0722)); }
float4 nativeNavigationMaterialFace(float4 sampled) {
    float3 color = sampled.rgb;
    float luminance = nativeMaterialLuminance(color);
    if (nativeFace.w > 0.0) {
        float gain = clamp(1.0 - luminance * nativeFace.w, 0.0, 1.0);
        color = mix(float3(luminance * gain), color * gain, 1.0 + .3 * (1.0 - gain));
        luminance = nativeMaterialLuminance(color);
    }
    color = (luminance * (nativeFace.z - nativeFace.y) + nativeFace.y) + (color - luminance) * nativeFace.x;
    return float4(mix(color, float3(1.0), nativeFaceFill), sampled.a);
}
"""
