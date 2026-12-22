package com.kyant.backdrop.regular

import android.graphics.RuntimeShader
import androidx.annotation.RequiresApi

/** One spare builder per pass. Borrowers own the uniforms and any effects snapshot them. */
@RequiresApi(33)
internal class TransitionGlassShader(private val source: (Int) -> String) {
    private var spare: Pair<Int, RuntimeShader>? = null

    fun obtain(levelCount: Int = 1): RuntimeShader =
        synchronized(this) {
            spare?.takeIf { it.first == levelCount }?.second?.also { spare = null }
        } ?: RuntimeShader(source(levelCount))

    @Synchronized
    fun recycle(shader: RuntimeShader, levelCount: Int = 1) {
        spare = levelCount to shader
    }

    inline fun <T> use(levelCount: Int = 1, block: (RuntimeShader) -> T): T {
        val shader = obtain(levelCount)
        try { return block(shader) } finally { recycle(shader, levelCount) }
    }
}

internal val transitionGlassShaders = Array(2) { index ->
    TransitionGlassShader { levelCount -> transitionGlassProgram(levelCount, mixing = index == 1) }
}

internal fun transitionGlassBlurProgram(atlasSampler: String): String = atlasSampler + NativeAtlasMaterialFunctions + """
uniform float interiorDistance;
half4 main(float2 p) {
    if (p.x >= nativeAtlasBaseSize.x || p.y >= nativeAtlasBaseSize.y) return half4(0.0);
    return half4(nativeAtlasFiltered(p, float3(interiorDistance, 0.0, 0.0)));
}
"""

private fun transitionAtlasSampler(levelCount: Int) = buildString {
    appendLine("uniform shader content;")
    appendLine("uniform float4 sampleClamp;")
    appendLine("uniform float nativeAtlasLastLevel;")
    if (levelCount > 1) {
        appendLine("uniform float4 mipTransforms[${levelCount - 1}];")
        appendLine("uniform float4 mipClamps[${levelCount - 1}];")
    }
    appendLine("float4 nativeAtlasBilinear(float2 coordinate, int level) {")
    appendLine("    float4 bounds = sampleClamp;")
    // AGSL requires literal uniform array indices on some devices.
    for (level in 1 until levelCount) {
        appendLine("    if (level == $level) {")
        appendLine("        float4 t = mipTransforms[${level - 1}];")
        appendLine("        coordinate = coordinate * t.xy + t.zw;")
        appendLine("        bounds = mipClamps[${level - 1}];")
        appendLine("    }")
    }
    appendLine("    return float4(content.eval(clamp(coordinate, bounds.xy, bounds.zw)));")
    appendLine("}")
    append(NativeAtlasHardwareLinearLodFunctions)
    append(NativeAtlasLodFromRadius)
}

internal fun transitionGlassProgram(levelCount: Int, mixing: Boolean): String =
    GlassSdfShader + transitionAtlasSampler(levelCount) + NativeAtlasMaterialFunctions + NativeGlassEdgeFunctions +
        NativeCasdfHighlightMaskFunctions + NativeVibrantColorMatrixFunctions + navigationMaterialShaderFunctions(mixing) + """
uniform float2 sampleOrigin;
uniform float2 blurOffset;
uniform float blurScale;
uniform float4 blurClamp;
uniform float2 bodyOrigin;
uniform float4 finish;
uniform float edgeDensity;
uniform float edgeDepth;
uniform float opticalDepth;
uniform float nativeKeyThreshold;
uniform float nativeClear;

float4 readBlurred(float2 address) {
    return float4(content.eval(clamp(blurOffset + address * blurScale, blurClamp.xy, blurClamp.zw)));
}

half4 transitionInterior(float2 address) {
    float4 completed = nativeNavigationMaterialFace(readBlurred(address));
    float tintAlpha = nativeTint.a;
    completed = float4(nativeTint.rgb * tintAlpha, tintAlpha) + completed * (1.0 - tintAlpha);
    return half4(completed);
}

half4 transitionEdge(float2 p, float2 address, float3 field) {
    float coverage = nativeGlassShapeCoverage(field, 1.0);
    float key = coverage < 1.0 ? nativeGlassStrokeKeyFill(field, edgeDensity, 1.0, nativeKeyThreshold) : 0.0;
    if (coverage <= 0.0 && key <= .000001) return half4(0.0);

    float4 covered = float4(0.0);
    if (coverage > 0.0) {
        // Ring coverage can extend past the lens and variable blur. Reuse the bake there.
        float3 rawField = float3(field.x * ${TransitionCaptureScale}, field.yz);
        float4 filtered = field.x <= -opticalDepth ? readBlurred(address) : nativeAtlasFiltered(address, rawField);
        covered = nativeNavigationMaterialFace(filtered) * coverage;
        if (nativeClear < 1.0) {
            float shifted = glassField(p - float2(0.0, 8.0 * edgeDensity), 0.0).x;
            float ring = nativeGlassRingCoverage(shifted, coverage, edgeDensity);
            covered = covered * (1.0 - ring) + float4(0.0, 0.0, 0.0, ring);
        }
    }
    float highlight = -field.x < 8.0 * edgeDensity + 1.0
        ? nativeCasdfHighlightCoverage(field.x, field.yz, edgeDensity, 0.0, .75) : 0.0;
    float3 original = float3(0.0);
    if (covered.a < 1.0 && (highlight > 0.0 || key > .000001)) {
        float4 raw = nativeAtlasBilinear(address, 0);
        original = nativeAtlasFlush(raw.rgb / max(raw.a, .000001));
    }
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
    return half4(completed);
}

half4 main(float2 coordinate) {
    if (coordinate.x < finish.x || coordinate.y < finish.y ||
        coordinate.x >= finish.z || coordinate.y >= finish.w) return half4(0.0);
    float2 p = coordinate - bodyOrigin;
    float2 address = sampleOrigin + coordinate * ${TransitionCaptureScale};
    float2 inset = min(p, size - p);
    // Outside the influence of a corner, distance to the straight edges suffices.
    if (min(inset.x, inset.y) >= edgeDepth &&
        max(inset.x, inset.y) >= 2.0 * cornerRadii.x) {
        return transitionInterior(address);
    }
    float3 field = glassField(p, 0.0);
    if (field.x <= -edgeDepth) return transitionInterior(address);
    return transitionEdge(p, address, field);
}
"""

internal fun transitionGlassProgram(mixing: Boolean): String = transitionGlassProgram(5, mixing)
