/*
 * Copyright 2026 NEORUAA and Glasmio contributors.
 * SPDX-License-Identifier: Apache-2.0
 * Adapted from Glasmio, commit 611819e.
 * AM++ changes: Fuse the isolated rounded/capsule exterior shadow into completion.
 */

package com.kyant.backdrop.regular

internal data class NativeNavigationShadowProfile(val radius: Float, val opacity: Float)

internal fun navigationNativeShadowProfile(extent: Float): NativeNavigationShadowProfile {
    val progress = navigationGlassSizeProgress(extent)
    return NativeNavigationShadowProfile(4f + 20f * progress, .04f + .56f * progress)
}

internal fun navigationShadowSupport(radius: Float, density: Float): Float =
    if (radius > 0f) (radius * 2f + 8f) * density + 1f else 0f

internal const val NativeExteriorShadowMain = """
uniform float2 nativeShadow;
float nativeExteriorShadow(float shiftedDistance, float coverage) {
    if (coverage >= 1.0 || shiftedDistance >= 2.0 * nativeShadow.x) return 0.0;
    return nativeGaussianTail(shiftedDistance / nativeShadow.x) * nativeShadow.y;
}
"""
