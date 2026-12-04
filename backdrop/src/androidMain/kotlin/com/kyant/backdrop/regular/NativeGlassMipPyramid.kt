/*
 * Copyright 2026 NEORUAA and Glasmio contributors.
 * SPDX-License-Identifier: Apache-2.0
 * Adapted from Glasmio, commit 611819e.
 * AM++ changes: Keep only Compute13Tap, hardware-linear sampling and packed regular mip levels.
 */

package com.kyant.backdrop.regular

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import androidx.annotation.RequiresApi
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.CompositingStrategy
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import com.kyant.backdrop.BackdropEffectScopeImpl
import com.kyant.backdrop.asAndroidRuntimeShader
import kotlin.math.ceil

@RequiresApi(33)
internal class NativeGlassMipPyramid(private val scope: BackdropEffectScopeImpl) {
    private val context = scope.graphicsContext
    private val levels = mutableListOf<GraphicsLayer>()
    private val packed = context.createGraphicsLayer().apply { clip = true }
    private var atlas: NativeGlassMipAtlas? = null
    private var recorded: NativeGlassMipAtlas? = null

    fun prepare(base: IntSize, maximumLod: Float): NativeGlassMipAtlas {
        val requested = ceil(maximumLod).toInt()
        val sizes = mutableListOf(base)
        while (sizes.last() != IntSize(1, 1) && sizes.size <= requested) {
            val previous = sizes.last()
            sizes += IntSize((previous.width / 2).coerceAtLeast(1), (previous.height / 2).coerceAtLeast(1))
        }
        val previous = atlas
        if (previous != null && previous.base == base && previous.rectCount == sizes.size) return previous

        val row = base.width <= base.height
        var offset = 0
        val rects = sizes.mapIndexed { index, size ->
            if (index == 0) return@mapIndexed IntRect(0, 0, size.width, size.height)
            val x = if (row) offset else base.width
            val y = if (row) base.height else offset
            offset += if (row) size.width else size.height
            IntRect(x, y, x + size.width, y + size.height)
        }
        while (levels.size > sizes.size) context.releaseGraphicsLayer(levels.removeAt(levels.lastIndex))
        while (levels.size < sizes.size) {
            levels += context.createGraphicsLayer().apply {
                clip = true
                compositingStrategy = CompositingStrategy.Offscreen
            }
        }
        for (index in 1 until sizes.size) {
            val input = sizes[index - 1]
            val output = sizes[index]
            // The previous atlas already stores both dimensions for every surviving level.
            if (previous != null && index < previous.rectCount &&
                previous.rects[index - 1].size == input && previous.rects[index].size == output) continue
            val shader = scope.obtainRuntimeShader("Glasmio.Regular.Compute13Tap.$index", Compute13Tap).asAndroidRuntimeShader()
            shader.setFloatUniform("inputSize", input.width.toFloat(), input.height.toFloat())
            shader.setFloatUniform("outputSize", output.width.toFloat(), output.height.toFloat())
            levels[index].renderEffect = RenderEffect.createRuntimeShaderEffect(shader, "content").asComposeRenderEffect()
        }
        return NativeGlassMipAtlas(base, rects).also { atlas = it }
    }

    fun record(source: DrawScope.() -> Unit): GraphicsLayer {
        val atlas = checkNotNull(atlas)
        fun GraphicsLayer.record(size: IntSize, draw: DrawScope.() -> Unit) =
            record(scope.sourceDensity, scope.layoutDirection, size, draw)

        levels[0].record(atlas.base, source)
        // Effect reuse is independent of recording the connections and packing for a new atlas.
        if (recorded !== atlas) {
            for (index in 1 until atlas.rectCount) {
                val input = atlas.rects[index - 1]
                val previous = levels[index - 1]
                levels[index].record(IntSize(input.width, input.height)) { drawLayer(previous) }
            }
            packed.record(atlas.size) {
                atlas.rects.forEachIndexed { index, rect ->
                    translate(rect.left.toFloat(), rect.top.toFloat()) {
                        clipRect(0f, 0f, rect.width.toFloat(), rect.height.toFloat()) {
                            drawLayer(levels[index])
                        }
                    }
                }
            }
            recorded = atlas
        }
        return packed
    }

    fun release() {
        context.releaseGraphicsLayer(packed)
        levels.forEach(context::releaseGraphicsLayer)
        levels.clear()
        atlas = null
        recorded = null
    }
}

@RequiresApi(33)
internal class NativeGlassMipAtlas(val base: IntSize, val rects: List<IntRect>) {
    val rectCount get() = rects.size
    val size = IntSize(rects.maxOf { it.right }, rects.maxOf { it.bottom })

    fun samplingShader(): String = buildString {
        append("""
uniform shader content;
uniform float2 nativeAtlasBaseSize;
uniform float nativeAtlasLastLevel;
uniform float4 nativeAtlasRects[$rectCount];
float4 nativeAtlasRect(int level) {
""")
        // Literal accesses avoid dynamic uniform-array indexing on older AGSL compilers.
        for (level in 1 until rectCount) appendLine("    if (level == $level) return nativeAtlasRects[$level];")
        appendLine("    return nativeAtlasRects[0];")
        appendLine("}")
        append(NativeAtlasHardwareLinearBilinear)
        append(NativeAtlasHardwareLinearLodFunctions)
        append(NativeAtlasLodFromRadius)
    }

    fun configure(shader: RuntimeShader) {
        shader.setFloatUniform("nativeAtlasBaseSize", base.width.toFloat(), base.height.toFloat())
        shader.setFloatUniform("nativeAtlasLastLevel", rects.lastIndex.toFloat())
        val coordinates = FloatArray(rectCount * 4)
        rects.forEachIndexed { index, rect ->
            coordinates[index * 4] = rect.left.toFloat()
            coordinates[index * 4 + 1] = rect.top.toFloat()
            coordinates[index * 4 + 2] = rect.width.toFloat()
            coordinates[index * 4 + 3] = rect.height.toFloat()
        }
        shader.setFloatUniform("nativeAtlasRects", coordinates)
    }
}

private const val NativeMipHalfKernelBody = """
    half4 axisInner = half4(nativeMipBilinear(center + float2(0.0, -inner.y))) + half4(nativeMipBilinear(center + float2(-inner.x, 0.0)));
    axisInner = axisInner + half4(nativeMipBilinear(center + float2(0.0, inner.y)));
    axisInner = axisInner + half4(nativeMipBilinear(center + float2(inner.x, 0.0)));
    half4 value = axisInner * half(.0902099609375) + half4(nativeMipBilinear(center)) * half(.10546875);
    half4 diagonal = half4(nativeMipBilinear(center - inner)) + half4(nativeMipBilinear(center + float2(-inner.x, inner.y)));
    diagonal = diagonal + half4(nativeMipBilinear(center + float2(inner.x, -inner.y)));
    diagonal = diagonal + half4(nativeMipBilinear(center + inner));
    value = value + diagonal * half(.07708740234375);
    half4 axisOuter = half4(nativeMipBilinear(center + float2(-outer.x, 0.0))) + half4(nativeMipBilinear(center + float2(0.0, -outer.y)));
    axisOuter = axisOuter + half4(nativeMipBilinear(center + float2(0.0, outer.y)));
    axisOuter = axisOuter + half4(nativeMipBilinear(center + float2(outer.x, 0.0)));
    value = value + axisOuter * half(.05633544921875);
"""

private const val NativeMipHalfKernelFlush = """
    value.rgb = half3(abs(float(value.r)) < .00010001659393310547 ? 0.0 : float(value.r),
        abs(float(value.g)) < .00010001659393310547 ? 0.0 : float(value.g),
        abs(float(value.b)) < .00010001659393310547 ? 0.0 : float(value.b));
"""

private const val Compute13Tap = """
uniform shader content;
uniform float2 inputSize;
uniform float2 outputSize;
float4 nativeMipBilinear(float2 coordinate) {
    return float4(content.eval(clamp(coordinate, float2(.5), inputSize - .5)));
}
half4 main(float2 p) {
    if (p.x < 0.0 || p.y < 0.0 || p.x >= outputSize.x || p.y >= outputSize.y) return half4(0.0);
    float2 inner = inputSize / outputSize;
    float2 outer = 2.0 * inner;
    float2 center = (floor(p) + .5) * inner;
""" + NativeMipHalfKernelBody + NativeMipHalfKernelFlush + """
    return value;
}
"""

private const val NativeAtlasHardwareLinearBilinear = """float4 nativeAtlasBilinear(float2 coordinate, int level) {
    float4 rect = nativeAtlasRect(level);
    float2 pixel = clamp(coordinate / nativeAtlasBaseSize * rect.zw - .5, float2(0.0), rect.zw - 1.0);
    return float4(content.eval(rect.xy + pixel + .5));
}
"""

private const val NativeAtlasHardwareLinearLodFunctions = """float4 nativeAtlasSample(float2 coordinate, float lod) {
    float bounded = clamp(lod, 0.0, nativeAtlasLastLevel);
    int lower = int(floor(bounded));
    int upper = int(min(float(lower + 1), nativeAtlasLastLevel));
    return mix(nativeAtlasBilinear(coordinate, lower), nativeAtlasBilinear(coordinate, upper), fract(bounded));
}
"""

private const val NativeAtlasLodFromRadius = """float nativeGlassLod(float radius) {
    float packedRadius = max(radius, 0.0) * 1.6;
    return max(log2(packedRadius < 2.0 ? 1.0 + packedRadius * .5 : packedRadius), 0.0);
}
"""
