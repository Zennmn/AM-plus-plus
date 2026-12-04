/*
 * Copyright 2026 NEORUAA and Glasmio contributors.
 * SPDX-License-Identifier: Apache-2.0
 * Adapted from Glasmio, commit 611819e.
 * AM++ changes: Keep only the Regular geometry, capture scale and mip alignment.
 */

package com.kyant.backdrop.regular

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

internal data class NavigationGlassGeometry(
    val innerHeight: Float,
    val innerAmount: Float,
    val outerHeight: Float,
    val outerAmount: Float,
    val mainBlurDistance0: Float,
    val mainBlurAlpha0: Float,
    val mainBlurAlpha1: Float,
)

internal fun navigationGlassGeometry(extent: Float): NavigationGlassGeometry {
    val progress = navigationGlassSizeProgress(extent)
    return NavigationGlassGeometry(
        min(extent * .25f, 20f), min(extent * .5f, 60f),
        max(16f, extent * .2f), max(16f, extent * .25f),
        -extent * .5f, .8f * progress, .4f * progress,
    )
}

internal fun navigationGlassSizeProgress(extent: Float): Float =
    ((extent - 64f) / 96f).coerceIn(0f, 1f)

/** Scalar policy used by the capture node without allocating a profile on each frame. */
internal fun navigationGlassCaptureScale(minimumDimension: Float, density: Float): Float {
    val sizeScale = 50f / minimumDimension
    return (if (density > 0f) min(sizeScale, 1.2f / density) else sizeScale).coerceIn(.25f, .5f)
}

internal fun navigationGlassMipSupport(maximumLod: Float): Float = 4.5f * (2f.pow(ceil(maximumLod)) - 1f)

/** Expand the capture without changing the phase of the anchor's native mip pyramid. */
internal fun alignNavigationGlassCapture(
    viewport: Rect,
    anchorOrigin: Offset,
    padding: Float,
    scale: Float,
    maximumLod: Float,
): Rect {
    val origin = anchorOrigin - Offset(padding / scale, padding / scale)
    val stride = 2f.pow(ceil(maximumLod)) / scale
    return Rect(
        origin.x + floor((viewport.left - origin.x) / stride) * stride,
        origin.y + floor((viewport.top - origin.y) / stride) * stride,
        viewport.right,
        viewport.bottom,
    )
}
