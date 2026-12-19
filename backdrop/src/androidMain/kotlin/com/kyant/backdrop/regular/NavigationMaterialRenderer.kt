/*
 * Copyright 2026 NEORUAA and Glasmio contributors.
 * SPDX-License-Identifier: Apache-2.0
 * Adapted from Glasmio, commit 611819e.
 * AM++ changes: Keep the SDR material endpoints and ease the dark face roll-off as the surface grows.
 */

package com.kyant.backdrop.regular

import android.graphics.RuntimeShader
import androidx.annotation.RequiresApi
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.colorspace.ColorSpaces

internal data class NavigationGlassMaterial(
    val saturation: Float,
    val black: Float,
    val white: Float,
    val luminanceRollOff: Float,
    val faceFill: Color,
    val tint: Color,
) {
    companion object {
        fun resolve(extent: Float, isDark: Boolean, tint: Color, diffusion: Float, clear: Boolean): NavigationGlassMaterial {
            val srgbTint = tint.convert(ColorSpaces.Srgb)
            if (clear) return NavigationGlassMaterial(1.06f, .125f, 1.08f, 0f, Color.Transparent, srgbTint)
            val lower = (2f * diffusion).coerceIn(0f, 1f)
            val upper = (2f * (diffusion - .5f)).coerceIn(0f, 1f)
            val baseRollOff = if (isDark) {
                val sizeProgress = ((extent - 104f) / 48f).coerceIn(0f, 1f)
                val easedProgress = sizeProgress * sizeProgress * (3f - 2f * sizeProgress)
                .4f + (.65f - .4f) * easedProgress
            } else 0f
            val rollOff = if (isDark && diffusion < .5f) {
                val sizeT = ((extent - 64f) / 40f).coerceIn(0f, 1f)
                val clearRollOff = .4f + (.55f - .4f) * sizeT
                clearRollOff + (baseRollOff - clearRollOff) * lower
            } else baseRollOff
            val fill = when {
                isDark && diffusion > .5f -> Color(.125f, .125f, .125f, .5f * upper)
                isDark -> Color.White.copy(alpha = 0f)
                diffusion < .5f -> Color.White.copy(alpha = .2f * lower)
                else -> Color.White.copy(alpha = .2f + .3f * upper)
            }
            return NavigationGlassMaterial(
                saturation = if (isDark) 1.3f else 1.2f,
                black = if (isDark) .125f else .4f,
                white = if (isDark) 1.125f else 1.03f,
                luminanceRollOff = rollOff,
                faceFill = fill,
                tint = srgbTint,
            )
        }
    }
}

@RequiresApi(33)
internal fun configureNavigationMaterial(
    shader: RuntimeShader,
    material: NavigationGlassMaterial,
    alternate: NavigationGlassMaterial? = null,
) {
    shader.setFloatUniform("nativeFace", material.saturation, material.black, material.white, material.luminanceRollOff)
    val fill = material.faceFill
    shader.setFloatUniform("nativeFaceFill", fill.red, fill.green, fill.blue, fill.alpha)
    if (alternate != null) {
        shader.setFloatUniform("darkFace", alternate.saturation, alternate.black, alternate.white, alternate.luminanceRollOff)
        val darkFill = alternate.faceFill
        shader.setFloatUniform("darkFaceFill", darkFill.red, darkFill.green, darkFill.blue, darkFill.alpha)
    }
    val tint = material.tint
    shader.setFloatUniform("nativeTint", tint.red, tint.green, tint.blue, (tint.alpha * 1.25f).coerceAtMost(1f))
}

internal fun navigationMaterialShaderFunctions(mixing: Boolean) = """
uniform float4 nativeFace;
uniform float4 nativeFaceFill;
uniform float4 nativeTint;
float nativeMaterialLuminance(float3 color) { return dot(color, float3(.2126, .7152, .0722)); }
float4 nativeMaterialFace(float4 sampled, float4 face, float4 fill) {
    float3 color = sampled.rgb;
    float luminance = nativeMaterialLuminance(color);
    if (face.w > 0.0) {
        float gain = clamp(1.0 - luminance * face.w, 0.0, 1.0);
        color = mix(float3(luminance * gain), color * gain, 1.0 + .3 * (1.0 - gain));
        luminance = nativeMaterialLuminance(color);
    }
    color = (luminance * (face.z - face.y) + face.y) + (color - luminance) * face.x;
    return float4(mix(color, fill.rgb, fill.a), sampled.a);
}
""" + if (mixing) """
uniform float4 darkFace;
uniform float4 darkFaceFill;
uniform float materialAppearanceMix;
float4 nativeNavigationMaterialFace(float4 sampled) {
    return mix(nativeMaterialFace(sampled, nativeFace, nativeFaceFill),
        nativeMaterialFace(sampled, darkFace, darkFaceFill), materialAppearanceMix);
}
""" else """
float4 nativeNavigationMaterialFace(float4 sampled) {
    return nativeMaterialFace(sampled, nativeFace, nativeFaceFill);
}
"""
