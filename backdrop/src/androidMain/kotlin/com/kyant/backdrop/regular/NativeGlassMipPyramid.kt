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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsContext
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
import dev.amenhancer.backdrop.traceBackdrop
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

    fun prepare(base: IntSize, maximumLod: Float, reserved: Boolean): NativeGlassMipAtlas {
        val rectCount = nativeGlassMipRectCount(base, maximumLod)
        val previous = atlas
        if (previous?.matches(base, rectCount, reserved) == true) return previous
        val next = NativeGlassMipAtlas(base, rectCount, reserved)
        // A fixed base determines every prefix rectangle, even if the LOD count changes.
        if (previous?.base != base || previous.reserved != reserved) mipEffectChains.clear()
        while (mipEffectChains.size >= rectCount) mipEffectChains.removeAt(mipEffectChains.lastIndex)
        for (index in mipEffectChains.size + 1 until rectCount) {
            val key = "Glasmio.Regular.Compute13TapAtlas.$index.$reserved"
            val program = scope.cachedResource("$key.source") { compute13TapAtlas(index, reserved) }
            val shader = scope.obtainRuntimeShader(key, program).asAndroidRuntimeShader()
            next.configureMipStep(shader, index)
            val step = RenderEffect.createRuntimeShaderEffect(shader, "content")
            val chain = mipEffectChains.lastOrNull()
            mipEffectChains += if (chain == null) step else RenderEffect.createChainEffect(step, chain)
        }
        atlasLayer.renderEffect = mipEffectChains.lastOrNull()?.asComposeRenderEffect()
        return next.also { atlas = it }
    }

    fun record(rawBase: IntSize, source: DrawScope.() -> Unit): GraphicsLayer {
        val atlas = checkNotNull(atlas)
        atlasLayer.record(scope.sourceDensity, scope.layoutDirection, atlas.size) {
            clipRect(0f, 0f, atlas.base.width.toFloat(), atlas.base.height.toFloat()) {
                // ViewBackdrop checks this clip against its shared source strip.
                if (rawBase == atlas.base) source()
                else clipRect(0f, 0f, rawBase.width.toFloat(), rawBase.height.toFloat(), block = source)
            }
            if (atlas.recordsSourceSize) {
                // RenderEffect snapshots shader uniforms. Pass the live dimensions to the reused
                // chain in four alpha bytes beyond the mip tiles, independent of the color space.
                for (index in 0..3) {
                    val dimension = if (index < 2) rawBase.width else rawBase.height
                    val byte = (dimension shr (8 * (index % 2))) and 0xff
                    drawRect(
                        Color.White.copy(alpha = byte / 255f),
                        topLeft = Offset(index.toFloat(), atlas.sourceInfoRow.toFloat()),
                        size = Size(1f, 1f),
                    )
                }
            }
        }
        return atlasLayer
    }

    fun release() {
        context.releaseGraphicsLayer(atlasLayer)
        mipEffectChains.clear()
        atlas = null
    }
}

/** Same-window mip production and the retained, half-resolution frost for a tablet transition. */
@RequiresApi(33)
internal class NativeGlassTransitionPyramid(
    private val context: GraphicsContext,
    base: IntSize,
    maximumLod: Float,
) {
    private val atlas = NativeGlassMipAtlas(base, nativeGlassMipRectCount(base, maximumLod), reserved = false)

    private fun texture() = context.createGraphicsLayer().apply {
        clip = true
        compositingStrategy = CompositingStrategy.Offscreen
    }

    private val original = texture()
    private val filters = List(atlas.rectCount - 1) { texture() }
    private val levels = listOf(original) + List(filters.size) { texture() }
    private val packed = if (filters.isEmpty()) original else context.createGraphicsLayer().apply { clip = true }
    val blurred = texture()

    fun record(scope: DrawScope, material: TransitionGlassMaterial, darkFraction: Float, source: DrawScope.() -> Unit) {
        traceBackdrop("AM++/glass/recordTransitionSource") {
            original.record(scope, scope.layoutDirection, atlas.base, source)
        }
        if (filters.isNotEmpty()) traceBackdrop("AM++/glass/recordTransitionMip") {
            val downsample = RuntimeShader(NativeMipTextureStage)
            filters.forEachIndexed { index, filter ->
                val input = levels[index]
                val src = atlas.rects[index].size
                val dst = atlas.rects[index + 1].size
                downsample.setFloatUniform("mipSizes", src.width.toFloat(), src.height.toFloat(),
                    dst.width.toFloat(), dst.height.toFloat())
                filter.renderEffect = RenderEffect.createRuntimeShaderEffect(downsample, "content").asComposeRenderEffect()
                // HWUI needs the preceding level's full input support. Only the smaller
                // output rectangle is drawn into the next retained, unfiltered texture.
                filter.record(scope, scope.layoutDirection, src) { drawLayer(input) }
                levels[index + 1].record(scope, scope.layoutDirection, dst) {
                    clipRect(0f, 0f, dst.width.toFloat(), dst.height.toFloat()) { drawLayer(filter) }
                }
            }
            packed.record(scope, scope.layoutDirection, atlas.size) {
                atlas.rects.forEachIndexed { index, tile ->
                    translate(tile.left.toFloat(), tile.top.toFloat()) { drawLayer(levels[index]) }
                }
            }
        }
        traceBackdrop("AM++/glass/recordTransitionBlur") {
            val blur = RuntimeShader(transitionGlassBlurProgram(atlas.samplingShader()))
            atlas.configure(blur, atlas.base)
            val optics = material.optics
            optics.configure(blur)
            blur.setFloatUniform("interiorDistance", material.interiorDistance)
            blur.setFloatUniform("nativeAtlasFillWeights", optics.minMax * darkFraction, optics.minMax * (1f - darkFraction),
                optics.normal)
            packed.renderEffect = RenderEffect.createRuntimeShaderEffect(blur, "content").asComposeRenderEffect()
            // Retain the filtered pixels as a layer in this window. Cropping the moving consumer
            // cannot change the blur filter's clip or make it run again.
            blurred.record(scope, scope.layoutDirection, atlas.base) { drawLayer(packed) }
        }
    }

    fun release() {
        context.releaseGraphicsLayer(blurred)
        packed.renderEffect = null
        if (packed !== original) context.releaseGraphicsLayer(packed)
        levels.asReversed().forEach(context::releaseGraphicsLayer)
        filters.asReversed().forEach {
            it.renderEffect = null
            context.releaseGraphicsLayer(it)
        }
    }
}

internal fun nativeGlassMipRectCount(base: IntSize, maximumLod: Float): Int {
    val levelsUntilSinglePixel = Int.SIZE_BITS - maxOf(base.width, base.height).countLeadingZeroBits()
    return minOf(ceil(maximumLod).toInt() + 1, levelsUntilSinglePixel)
}

private fun IntSize.halfMipSize(): IntSize =
    IntSize((width / 2).coerceAtLeast(1), (height / 2).coerceAtLeast(1))

@RequiresApi(33)
internal class NativeGlassMipAtlas(val base: IntSize, val rectCount: Int, val reserved: Boolean) {
    val rects = run {
        val row = base.width <= base.height
        var levelSize = base
        var offset = 0
        List(rectCount) { index ->
            if (index == 0) return@List IntRect(0, 0, base.width, base.height)
            levelSize = levelSize.halfMipSize()
            val x = if (row) offset else base.width
            val y = if (row) base.height else offset
            offset += if (row) levelSize.width else levelSize.height
            IntRect(x, y, x + levelSize.width, y + levelSize.height)
        }
    }
    val recordsSourceSize = reserved && rectCount > 1
    val sourceInfoRow = rects.maxOf { it.bottom }
    val size = IntSize(rects.maxOf { it.right }, sourceInfoRow + if (recordsSourceSize) 1 else 0)
    private val rectUniforms = FloatArray(rectCount * 4).also { coordinates ->
        rects.forEachIndexed { index, rect ->
            coordinates[index * 4] = rect.left.toFloat()
            coordinates[index * 4 + 1] = rect.top.toFloat()
            coordinates[index * 4 + 2] = rect.width.toFloat()
            coordinates[index * 4 + 3] = rect.height.toFloat()
        }
    }
    private val samplingRects = if (reserved) rectUniforms.copyOf() else rectUniforms

    fun matches(base: IntSize, rectCount: Int, reserved: Boolean): Boolean =
        this.base == base && this.rectCount == rectCount && this.reserved == reserved

    fun configureMipStep(shader: RuntimeShader, index: Int) {
        shader.setFloatUniform("mipRects", rectUniforms.copyOf((index + 1) * 4))
        if (reserved) shader.setFloatUniform("mipSourceRow", sourceInfoRow.toFloat())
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
        append(nativeAtlasHardwareLinearBilinear(reserved))
        append(NativeAtlasHardwareLinearLodFunctions)
        append(NativeAtlasLodFromRadius)
    }

    fun configure(shader: RuntimeShader, rawBase: IntSize) {
        if (reserved) {
            var levelSize = rawBase
            for (index in 0 until rectCount) {
                samplingRects[index * 4 + 2] = levelSize.width.toFloat()
                samplingRects[index * 4 + 3] = levelSize.height.toFloat()
                levelSize = levelSize.halfMipSize()
            }
        }
        shader.setFloatUniform("nativeAtlasBaseSize", base.width.toFloat(), base.height.toFloat())
        shader.setFloatUniform("nativeAtlasLastLevel", rects.lastIndex.toFloat())
        shader.setFloatUniform("nativeAtlasRects", samplingRects)
    }
}

private const val NativeMipHalfKernelBody = """
    half4 axisInner = half4(nativeMipBilinear(srcRect, center + float2(0.0, -inner.y))) + half4(nativeMipBilinear(srcRect, center + float2(-inner.x, 0.0)));
    axisInner = axisInner + half4(nativeMipBilinear(srcRect, center + float2(0.0, inner.y)));
    axisInner = axisInner + half4(nativeMipBilinear(srcRect, center + float2(inner.x, 0.0)));
    half4 value = axisInner * half(.0902099609375) + half4(nativeMipBilinear(srcRect, center)) * half(.10546875);
    half4 diagonal = half4(nativeMipBilinear(srcRect, center - inner)) + half4(nativeMipBilinear(srcRect, center + float2(-inner.x, inner.y)));
    diagonal = diagonal + half4(nativeMipBilinear(srcRect, center + float2(inner.x, -inner.y)));
    diagonal = diagonal + half4(nativeMipBilinear(srcRect, center + inner));
    value = value + diagonal * half(.07708740234375);
    half4 axisOuter = half4(nativeMipBilinear(srcRect, center + float2(-outer.x, 0.0))) + half4(nativeMipBilinear(srcRect, center + float2(0.0, -outer.y)));
    axisOuter = axisOuter + half4(nativeMipBilinear(srcRect, center + float2(0.0, outer.y)));
    axisOuter = axisOuter + half4(nativeMipBilinear(srcRect, center + float2(outer.x, 0.0)));
    value = value + axisOuter * half(.05633544921875);
"""

private const val NativeMipHalfKernelFlush = """
    value.rgb = half3(abs(float(value.r)) < .00010001659393310547 ? 0.0 : float(value.r),
        abs(float(value.g)) < .00010001659393310547 ? 0.0 : float(value.g),
        abs(float(value.b)) < .00010001659393310547 ? 0.0 : float(value.b));
"""

private const val NativeMipBilinear = """
float4 nativeMipBilinear(float4 srcRect, float2 coordinate) {
    return float4(content.eval(clamp(srcRect.xy + coordinate, srcRect.xy + .5, srcRect.xy + srcRect.zw - .5)));
}
"""

private const val NativeMipTextureStage = """
uniform shader content;
uniform float4 mipSizes;
""" + NativeMipBilinear + """
half4 main(float2 p) {
    if (p.x >= mipSizes.z || p.y >= mipSizes.w) return half4(0.0);
    float4 srcRect = float4(0.0, 0.0, mipSizes.xy);
    float2 inner = mipSizes.xy / mipSizes.zw;
    float2 outer = 2.0 * inner;
    float2 center = (floor(p) + .5) * inner;
""" + NativeMipHalfKernelBody + NativeMipHalfKernelFlush + """
    return value;
}
"""

private const val NativeMipSourceSize = """
uniform float mipSourceRow;
float2 nativeMipSourceSize() {
    float y = mipSourceRow + .5;
    float4 bytes = floor(float4(content.eval(float2(.5, y)).a, content.eval(float2(1.5, y)).a,
        content.eval(float2(2.5, y)).a, content.eval(float2(3.5, y)).a) * 255.0 + .5);
    return bytes.xz + bytes.yw * 256.0;
}
"""

private fun compute13TapAtlas(index: Int, reserved: Boolean): String = buildString {
    append("""
uniform shader content;
uniform float4 mipRects[${index + 1}];
${if (reserved) NativeMipSourceSize else ""}
bool nativeMipContains(float2 p, float4 rect) {
    float2 local = p - rect.xy;
    return local.x >= 0.0 && local.y >= 0.0 && local.x < rect.z && local.y < rect.w;
}
${NativeMipBilinear}
half4 main(float2 p) {
    if (nativeMipContains(p, mipRects[0])) return content.eval(p);
    ${if (reserved) "if (p.y >= mipSourceRow) return content.eval(p);" else ""}
    float4 dstRect = mipRects[$index];
    if (nativeMipContains(p, dstRect)) {
        float4 srcRect = mipRects[${index - 1}];
        float2 local = p - dstRect.xy;
${if (reserved) """
        srcRect.zw = max(floor(nativeMipSourceSize() / ${1 shl (index - 1)}.0), float2(1.0));
        dstRect.zw = max(floor(srcRect.zw * .5), float2(1.0));
        if (!nativeMipContains(p, dstRect)) return half4(0.0);
""" else ""}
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

private fun nativeAtlasHardwareLinearBilinear(reserved: Boolean) = """float4 nativeAtlasBilinear(float2 coordinate, int level) {
    float4 rect = nativeAtlasRect(level);
    float2 baseSize = ${if (reserved) "min(nativeAtlasBaseSize, nativeAtlasRects[0].zw)" else "nativeAtlasBaseSize"};
    float2 pixel = clamp(coordinate / baseSize * rect.zw - .5, float2(0.0), rect.zw - 1.0);
    return float4(content.eval(rect.xy + pixel + .5));
}
"""

private const val NativeAtlasHardwareLinearLodFunctions = """float4 nativeAtlasSample(float2 coordinate, float lod) {
    float bounded = clamp(lod, 0.0, nativeAtlasLastLevel);
    int lower = int(floor(bounded));
    int upper = int(min(float(lower + 1), nativeAtlasLastLevel));
    float weight = fract(bounded);
    float4 sampled = nativeAtlasBilinear(coordinate, lower);
    if (lower == upper || weight == 0.0) return sampled;
    return mix(sampled, nativeAtlasBilinear(coordinate, upper), weight);
}
"""

private const val NativeAtlasLodFromRadius = """float nativeGlassLod(float radius) {
    float packedRadius = max(radius, 0.0) * 1.6;
    return max(log2(packedRadius < 2.0 ? 1.0 + packedRadius * .5 : packedRadius), 0.0);
}
"""
