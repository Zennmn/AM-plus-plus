/*
 * Copyright 2026 NEORUAA and Glasmio contributors.
 * SPDX-License-Identifier: Apache-2.0
 * Adapted from Glasmio, commit 611819e.
 * AM++ changes: Share the native SDF shadow between fused and tablet transition rendering.
 */

package com.kyant.backdrop.regular

import android.graphics.Paint
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import androidx.annotation.RequiresApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.unit.IntSize
import kotlin.math.ceil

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

internal fun transitionGlassShadowBounds(
    body: Rect, viewport: Size, density: Float, profile: NativeNavigationShadowProfile,
): Rect = body.inflate(ceil(navigationShadowSupport(profile.radius, density)))
    .intersect(Rect(Offset.Zero, viewport))

@RequiresApi(33)
internal class TransitionGlassShadow {
    private val node = RenderNode("AM++ tablet transition shadow").apply {
        setClipToBounds(true)
        setUseCompositingLayer(true, Paint(Paint.FILTER_BITMAP_FLAG))
    }
    private val shader = transitionShadowShader.obtain()
    private val paint = Paint().apply { shader = this@TransitionGlassShadow.shader }
    private var recorded: MaskGeometry? = null

    fun draw(scope: DrawScope, body: Rect, radius: Float, profile: NativeNavigationShadowProfile, opacity: Float) {
        val bounds = transitionGlassShadowBounds(body, scope.size, scope.density, profile)
        if (bounds.isEmpty) return
        val next = MaskGeometry(body.size, bounds.size, bounds.topLeft - body.topLeft, radius, scope.density, profile)
        val previous = recorded
        if (next != previous) {
            shader.setFloatUniform("size", body.width, body.height)
            shader.setFloatUniform("cornerRadii", radius, radius, radius, radius)
            shader.setFloatUniform("shadowOrigin", next.origin.x, next.origin.y)
            if (previous == null) shader.setFloatUniform("shadowScale", TransitionCaptureScale)
            if (previous?.density != scope.density || previous.profile != profile) {
                configureTransitionShadowProfile(shader, profile, scope.density)
            }
            val raster = paddedCaptureSize(bounds.size * TransitionCaptureScale, padding = 0f)
            // One duplicated edge texel preserves linear sampling at the viewport clip.
            val padded = IntSize(raster.width + 1, raster.height + 1)
            val capacity = transitionLayerCapacity(padded, IntSize(node.width, node.height))
            if (capacity.width != node.width || capacity.height != node.height) {
                node.setPosition(0, 0, capacity.width, capacity.height)
            }
            shader.setFloatUniform("rasterLimit", raster.width - .5f, raster.height - .5f)
            val canvas = node.beginRecording()
            try {
                canvas.drawRect(0f, 0f, padded.width.toFloat(), padded.height.toFloat(), paint)
            } finally {
                node.endRecording()
            }
            recorded = next
        }
        node.alpha = opacity
        val canvas = scope.drawContext.canvas.nativeCanvas
        val save = canvas.save()
        try {
            canvas.clipRect(bounds.left, bounds.top, bounds.right, bounds.bottom)
            canvas.translate(bounds.left, bounds.top)
            canvas.scale(1f / TransitionCaptureScale, 1f / TransitionCaptureScale)
            canvas.drawRenderNode(node)
        } finally {
            canvas.restoreToCount(save)
        }
    }

    fun release() {
        node.discardDisplayList()
        node.setUseCompositingLayer(false, null)
        paint.shader = null
        transitionShadowShader.recycle(shader)
    }

    private data class MaskGeometry(
        val body: Size, val bounds: Size, val origin: Offset, val radius: Float,
        val density: Float, val profile: NativeNavigationShadowProfile,
    )
}

private val transitionShadowShader = TransitionGlassShader { TransitionShadowProgram }

@RequiresApi(33)
private fun configureTransitionShadowProfile(shader: RuntimeShader, profile: NativeNavigationShadowProfile, density: Float) {
    shader.setFloatUniform("shadowOffsetY", 8f * density)
    // Over opaque content, a black mask at .3 of the old alpha gives the same exterior attenuation.
    shader.setFloatUniform("nativeShadow", profile.radius * density, .3f * profile.opacity)
}

@RequiresApi(33)
internal fun recordTransitionShadowWarmup(profile: NativeNavigationShadowProfile, density: Float, draw: (Paint) -> Unit) {
    transitionShadowShader.use { shader ->
        configureTransitionShadowProfile(shader, profile, density)
        shader.setFloatUniform("size", 2f, 2f)
        shader.setFloatUniform("cornerRadii", 1f, 1f, 1f, 1f)
        shader.setFloatUniform("shadowOrigin", -1f, -1f)
        shader.setFloatUniform("shadowScale", TransitionCaptureScale)
        shader.setFloatUniform("rasterLimit", 1.5f, 1.5f)
        draw(Paint().apply { this.shader = shader })
    }
}

private const val TransitionShadowProgram = GlassSdfShader + NativeGlassEdgeFunctions + NativeExteriorShadowMain + """
uniform float2 shadowOrigin;
uniform float2 rasterLimit;
uniform float shadowScale;
uniform float shadowOffsetY;
half4 main(float2 coordinate) {
    float2 p = shadowOrigin + min(coordinate, rasterLimit) / shadowScale;
    float coverage = nativeGlassShapeCoverage(glassField(p, 0.0), 1.0);
    if (coverage >= 1.0) return half4(0.0);
    float shiftedDistance = glassField(p - float2(0.0, shadowOffsetY), 0.0).x;
    return half4(0.0, 0.0, 0.0, nativeExteriorShadow(shiftedDistance, coverage));
}
"""
