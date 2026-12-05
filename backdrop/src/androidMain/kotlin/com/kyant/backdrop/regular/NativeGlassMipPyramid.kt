/*
 * Copyright 2026 NEORUAA and Glasmio contributors.
 * SPDX-License-Identifier: Apache-2.0
 * Adapted from Glasmio, commit 611819e.
 * AM++ changes: Pack hardware-linear Compute13Tap mip levels in a single capture layer.
 */

package com.kyant.backdrop.regular

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import androidx.annotation.RequiresApi
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.layer.CompositingStrategy
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import com.kyant.backdrop.BackdropEffectScopeImpl
import com.kyant.backdrop.asAndroidRuntimeShader
import kotlin.math.ceil

@RequiresApi(33)
internal class NativeGlassMipPyramid(private val scope: BackdropEffectScopeImpl) {
    private val context = scope.graphicsContext
    private val atlasLayer = context.createGraphicsLayer().apply {
        clip = true
        compositingStrategy = CompositingStrategy.Offscreen
    }
    private val mipEffectChains = mutableListOf<RenderEffect>()
    private var atlas: NativeGlassMipAtlas? = null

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
        val next = NativeGlassMipAtlas(base, rects)
        // A fixed base determines every prefix rectangle, even if the LOD count changes.
        if (previous?.base != base) mipEffectChains.clear()
        while (mipEffectChains.size >= rects.size) mipEffectChains.removeAt(mipEffectChains.lastIndex)
        for (index in mipEffectChains.size + 1 until rects.size) {
            val key = "Glasmio.Regular.Compute13TapAtlas.$index"
            val program = scope.cachedResource("$key.source") { compute13TapAtlas(index) }
            val shader = scope.obtainRuntimeShader(key, program).asAndroidRuntimeShader()
            next.configureMipStep(shader, index)
            val step = RenderEffect.createRuntimeShaderEffect(shader, "content")
            val chain = mipEffectChains.lastOrNull()
            mipEffectChains += if (chain == null) step else RenderEffect.createChainEffect(step, chain)
        }
        atlasLayer.renderEffect = mipEffectChains.lastOrNull()?.asComposeRenderEffect()
        return next.also { atlas = it }
    }

    fun record(source: DrawScope.() -> Unit): GraphicsLayer {
        val atlas = checkNotNull(atlas)
        atlasLayer.record(scope.sourceDensity, scope.layoutDirection, atlas.size) {
            clipRect(0f, 0f, atlas.base.width.toFloat(), atlas.base.height.toFloat()) { source() }
        }
        return atlasLayer
    }

    fun release() {
        context.releaseGraphicsLayer(atlasLayer)
        mipEffectChains.clear()
        atlas = null
    }
}

@RequiresApi(33)
internal class NativeGlassMipAtlas(val base: IntSize, val rects: List<IntRect>) {
    val rectCount get() = rects.size
    val size = IntSize(rects.maxOf { it.right }, rects.maxOf { it.bottom })
    private val rectUniforms = FloatArray(rectCount * 4).also { coordinates ->
        rects.forEachIndexed { index, rect ->
            coordinates[index * 4] = rect.left.toFloat()
            coordinates[index * 4 + 1] = rect.top.toFloat()
            coordinates[index * 4 + 2] = rect.width.toFloat()
            coordinates[index * 4 + 3] = rect.height.toFloat()
        }
    }

    fun configureMipStep(shader: RuntimeShader, index: Int) {
        shader.setFloatUniform("mipRects", rectUniforms.copyOf((index + 1) * 4))
    }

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
        shader.setFloatUniform("nativeAtlasRects", rectUniforms)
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

private fun compute13TapAtlas(index: Int): String = buildString {
    append("""
uniform shader content;
uniform float4 mipRects[${index + 1}];
bool nativeMipContains(float2 p, float4 rect) {
    float2 local = p - rect.xy;
    return local.x >= 0.0 && local.y >= 0.0 && local.x < rect.z && local.y < rect.w;
}
float4 nativeMipBilinear(float2 coordinate) {
    float4 srcRect = mipRects[${index - 1}];
    return float4(content.eval(clamp(srcRect.xy + coordinate, srcRect.xy + .5, srcRect.xy + srcRect.zw - .5)));
}
half4 main(float2 p) {
    if (nativeMipContains(p, mipRects[0])) return content.eval(p);
    float4 dstRect = mipRects[$index];
    if (nativeMipContains(p, dstRect)) {
        float4 srcRect = mipRects[${index - 1}];
        float2 local = p - dstRect.xy;
        float2 inner = srcRect.zw / dstRect.zw;
        float2 outer = 2.0 * inner;
        float2 center = (floor(local) + .5) * inner;
""")
    append(NativeMipHalfKernelBody.prependIndent("    "))
    append(NativeMipHalfKernelFlush.prependIndent("    "))
    appendLine("        return value;")
    appendLine("    }")
    for (level in 1 until index) {
        appendLine("    if (nativeMipContains(p, mipRects[$level])) return content.eval(p);")
    }
    appendLine("    return half4(0.0);")
    appendLine("}")
}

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
