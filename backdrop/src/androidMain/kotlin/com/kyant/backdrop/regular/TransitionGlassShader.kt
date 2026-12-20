package com.kyant.backdrop.regular

internal fun transitionGlassBlurProgram(atlasSampler: String): String = atlasSampler + NativeAtlasMaterialFunctions + """
uniform float interiorDistance;
half4 main(float2 p) {
    if (p.x >= nativeAtlasBaseSize.x || p.y >= nativeAtlasBaseSize.y) return half4(0.0);
    return half4(nativeAtlasFiltered(p, float3(interiorDistance, 0.0, 0.0)));
}
"""

internal fun transitionGlassProgram(mixing: Boolean): String =
    GlassSdfShader + NativeGlassRefractionFunctions + NativeGlassEdgeFunctions +
        NativeCasdfHighlightMaskFunctions + NativeVibrantColorMatrixFunctions + navigationMaterialShaderFunctions(mixing) + """
uniform shader blurred;
uniform float2 sampleOrigin;
uniform float4 sampleClamp;
uniform float2 bodyOrigin;
uniform float4 finish;
uniform float edgeDensity;
uniform float edgeDepth;
uniform float4 lens;
uniform float3 edgeFillWeights;
uniform float outerOpacity;
uniform float nativeKeyThreshold;
uniform float nativeClear;

float4 readBlurred(float2 address) {
    return float4(blurred.eval(clamp(address, sampleClamp.xy, sampleClamp.zw)));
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

    float4 local = float4(0.0);
    bool hasLocal = false;
    float4 covered = float4(0.0);
    if (coverage > 0.0) {
        float inner = field.x * lens.x > -1.0 ? nativeGlassDisplacement(field.x, lens.x, lens.y) : 0.0;
        float4 filtered;
        if (inner != 0.0) {
            filtered = readBlurred(address + field.yz * inner);
            if (edgeFillWeights.x > 0.0 || edgeFillWeights.y > 0.0 || edgeFillWeights.z > 0.0) {
                local = readBlurred(address);
                hasLocal = true;
                float3 color = edgeFillWeights.x * min(filtered.rgb, local.rgb)
                    + edgeFillWeights.y * max(filtered.rgb, local.rgb)
                    + (1.0 - edgeFillWeights.x - edgeFillWeights.y) * filtered.rgb;
                filtered = float4(mix(color, local.rgb, edgeFillWeights.z), 1.0);
            }
        } else {
            local = readBlurred(address);
            hasLocal = true;
            filtered = local;
        }
        float exterior = nativeGlassRefractionWeight(field.x, -edgeDensity, 0.0, outerOpacity);
        if (exterior > 0.0) {
            float outer = nativeGlassDisplacement(field.x, lens.z, lens.w);
            filtered = mix(filtered, readBlurred(address + field.yz * outer), exterior);
        }
        covered = nativeNavigationMaterialFace(filtered) * coverage;
        if (nativeClear < 1.0) {
            float shifted = glassField(p - float2(0.0, 8.0 * edgeDensity), 0.0).x;
            float ring = nativeGlassRingCoverage(shifted, coverage, edgeDensity);
            covered = covered * (1.0 - ring) + float4(0.0, 0.0, 0.0, ring);
        }
    }
    float highlight = -field.x < 8.0 * edgeDensity + 1.0
        ? nativeCasdfHighlightCoverage(field.x, field.yz, edgeDensity, 0.0, .75) : 0.0;
    float3 original = covered.a < 1.0 && (highlight > 0.0 || key > .000001)
        ? (hasLocal ? local.rgb : readBlurred(address).rgb) : float3(0.0);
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
