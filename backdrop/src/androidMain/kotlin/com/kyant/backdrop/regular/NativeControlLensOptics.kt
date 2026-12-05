/*
 * Copyright 2026 NEORUAA and Glasmio contributors.
 * SPDX-License-Identifier: Apache-2.0
 * Adapted from Glasmio (611819e), NativeControlLens and NativeControlLensOptics.
 * AM++ specializes the optical programs to Tab planes with SDR hardware-linear reads.
 */

package com.kyant.backdrop.regular

private const val TabSampling = """
uniform shader content;
uniform float lensOrigin;
uniform float2 baseSize;
float4 tabRead(float2 p, float2 planeSize, float top) {
    float2 samplePoint = clamp(p, float2(.5), planeSize - .5) + float2(0.0, top);
    return float4(content.eval(samplePoint));
}
float4 tabRaw(float2 p) { return tabRead(p + lensOrigin, baseSize, 0.0); }
float4 tabOver(float4 source, float4 destination) {
    return source + destination * (1.0 - source.a);
}
"""

private const val TabGlyph = """
float4 tabGlyph(float2 p) { return tabRead(p + lensOrigin, baseSize, baseSize.y); }
"""

private const val TabFlatBody = """
uniform float idleTintAlpha;
float4 tabFlatBody(float2 p) {
    return tabOver(float4(0.0, 0.0, 0.0, idleTintAlpha), tabRaw(p));
}
"""

private const val TabIdle = """
uniform float2 blurSize;
uniform float4 idleRow0;
uniform float4 idleRow1;
uniform float4 idleRow2;
float4 tabIdle(float2 p) {
    float4 source = tabRead((p + lensOrigin) * .25, blurSize, baseSize.y * 2.0);
    float4 straight = float4(source.rgb / max(source.a, .000001), 1.0);
    return float4(dot(idleRow0, straight), dot(idleRow1, straight), dot(idleRow2, straight), 1.0);
}
"""

private const val TabLift = """
uniform float lensDensity;
uniform float lensProgress;
uniform float lensOpacity;
float4 tabMasks(float2 p, float3 f) {
    float coverage = nativeGlassShapeCoverage(f, 1.0);
    float aa = max(abs(f.y) + abs(f.z), .0001);
    float strip = nativeHighlightStrip(-(f.x - (2.0 / 3.0) * lensDensity), lensDensity, .75, aa);
    float key = strip * (nativeHighlightAngular(f.y, -.5) + nativeHighlightAngular(-f.y, -.5)) * lensOpacity;
    float ringDistance = glassField(p - float2(0.0, 8.0 * lensDensity), 0.0).x;
    float shadowDistance = glassField(p - float2(0.0, 7.0 * lensDensity), 0.0).x;
    float ring = clamp(nativeGaussianTail(ringDistance / (3.0 * lensDensity) * .7071067811865476)
        - nativeGaussianTail((ringDistance + 4.0 * lensDensity) / (3.0 * lensDensity) * .7071067811865476),
        0.0, 1.0) * .1 * lensOpacity;
    float shadow = nativeGaussianTail(shadowDistance / (8.0 * lensDensity)) * .001 * lensOpacity;
    return float4(coverage, key, ring, shadow);
}
float4 tabIdentityCapture(float4 filtered, float4 captured) {
    if (captured.a >= 1.0 || lensOpacity >= 1.0) return filtered;
    float a = filtered.a * lensOpacity;
    return float4(filtered.rgb - captured.rgb / max(captured.a, .000001) * (filtered.a - a), a);
}
"""

private const val TabOutput = """
uniform float outputOrigin;
uniform float2 outputSize;
bool tabInOutput(float2 p) {
    return all(greaterThanEqual(p, float2(0.0))) && all(lessThan(p, outputSize + 2.0 * outputOrigin));
}
"""

private const val TabSceneOptics = """
float4 tabMap(float3 field, float height) {
    return nativeControlDisplacementMapForRaster(float4(field, 1.0), max(height, .000001),
        1.0, 0.0, 0.0, float2(1.0, 0.0), 1.0);
}
float4 tabPortal(float2 p, float3 field) {
    float4 map = tabMap(field, 11.2 * lensDensity);
    if (map.b <= 0.0) return float4(0.0);
    float2 q = p + map.rg * (-17.5 * lensDensity * lensProgress);
    float innerD = glassField(p - float2(0.0, 7.0 * lensDensity * lensProgress), 0.0).x;
    float inner = (1.0 - nativeGaussianTail(innerD / (3.0 * lensDensity * lensProgress))) *
        .06 * lensOpacity * nativeGlassShapeCoverage(field, 1.0);
    return tabOver(float4(0.0, 0.0, 0.0, inner), tabGlyph(q) * map.b);
}
"""

internal fun tabSceneProgram(held: Boolean): String =
    GlassSdfShader + NativeGlassEdgeFunctions + NativeGlassRefractionFunctions +
        TabSampling + TabGlyph + TabLift + NativeControlDisplacementFunctions + TabSceneOptics +
        (if (held) "" else TabFlatBody + TabIdle + "uniform float lensRest;\n") + """
uniform float sceneSupport;
float4 tabBelow(float2 p, float3 field, float4 raw) {
    float4 map = tabMap(field, 36.0 * lensDensity);
    if (map.b <= 0.0) return raw;
    float4 warped = tabRaw(p + map.rg * (9.0 * lensProgress * lensDensity)) * map.b;
    float4 natural = tabOver(warped * lensOpacity, raw);
    ${if (held) "return natural;" else """
    float4 idle = mix(tabFlatBody(p), tabIdle(p), lensOpacity);
    return tabOver(idle * lensRest * nativeGlassShapeCoverage(field, 1.0), natural);
"""}
}
half4 main(float2 coordinate) {
    float2 p = coordinate - lensOrigin;
    if (any(lessThan(p, float2(-sceneSupport))) || any(greaterThan(p, size + sceneSupport)))
        return half4(0.0);
    float3 field = glassField(p, 0.0);
    float4 masks = tabMasks(p, field);
    float4 raw = tabRaw(p);
    float4 below = tabBelow(p, field, raw);
    float4 background = float4(0.0);
    if (any(greaterThan(masks, float4(.000001)))) {
        float displacement = nativeGlassDisplacement(field.x, 1.0 / max(.1 * size.y * lensProgress, .000001),
            -.15 * size.y * lensProgress);
        float2 inner = p + field.yz * displacement;
        float4 ray = displacement == 0.0 ? below : tabBelow(inner, glassField(inner, 0.0), tabRaw(inner));
        float3 original = below.rgb / max(below.a, .000001);
        float4 covered = mix(float4(0.0, 0.0, 0.0, masks.w),
            float4(ray.rgb / max(ray.a, .000001), 1.0), masks.x);
        covered = covered * (1.0 - masks.z) + float4(0.0, 0.0, 0.0, masks.z);
        background = tabIdentityCapture(nativeGlassBackgroundCompletion(
            covered, original, original, masks.y, lensOpacity, -.3), below);
    }
    float4 map = tabMap(field, .16 * size.y * lensProgress);
    float2 q = p + map.rg * (-.2 * size.y * lensProgress);
    float4 portal = tabPortal(q, glassField(q, 0.0)) * mix(1.0, map.b, lensOpacity);
    return half4(tabOver(portal, tabOver(background, below)));
}
"""

internal fun tabCompletionProgram(resting: Boolean): String {
    val common = GlassSdfShader + NativeGlassEdgeFunctions + TabSampling + TabOutput
    if (resting) return common + TabGlyph + TabFlatBody + """
half4 main(float2 coordinate) {
    if (!tabInOutput(coordinate)) return half4(0.0);
    float2 p = coordinate - outputOrigin;
    float coverage = nativeGlassShapeCoverage(glassField(p, 0.0), 1.0);
    if (coverage <= 0.0) return half4(0.0);
    float4 result = tabFlatBody(p) * coverage;
    return half4(tabOver(tabGlyph(p) * coverage, result));
}
"""
    return common + TabLift + NativeCasdfHighlightMaskFunctions + NativeVibrantColorMatrixFunctions + """
uniform float lensAberration;
float4 nativeControlForegroundSource(float2 p) {
    return tabRead(p + lensOrigin, baseSize, baseSize.y);
}
""" + NativeControlTabForegroundFunctions + """
half4 main(float2 coordinate) {
    if (!tabInOutput(coordinate)) return half4(0.0);
    float2 p = coordinate - outputOrigin;
    float3 f = glassField(p, 0.0);
    float coverage = nativeGlassShapeCoverage(f, 1.0);
    float4 masks = coverage >= 1.0 ? float4(1.0, 0.0, 0.0, 0.0) : tabMasks(p, f);
    float4 source = tabRaw(p);
    float alpha = mix(masks.w, 1.0, masks.x);
    alpha = alpha * (1.0 - masks.z) + masks.z;
    alpha += (1.0 - alpha) * masks.y;
    if (alpha <= .000001 && (source.a >= 1.0 ||
        (f.x > 2.1213203436 && (lensOpacity >= 1.0 ||
            glassField(p + f.yz * (-.2 * size.y * lensProgress), 0.0).x > 2.1213203436))))
        return half4(0.0);
    float4 actual = nativeControlForegroundSource(p);
    float4 foreground = nativeControlTabForeground(p, f, actual, size.y, lensAberration, 1.0);
    actual = tabOver(tabIdentityCapture(foreground, actual), actual);
    if (source.a < 1.0) alpha = (actual.a - source.a) / (1.0 - source.a);
    if (alpha <= .000001) return half4(0.0);
    float4 result = float4(actual.rgb - source.rgb * (1.0 - alpha), alpha);
    float mask = nativeCasdfHighlightCoverage(f.x, f.yz, lensDensity, 0.0, .75) * lensProgress;
    if (mask > 0.0) result = tabOver(nativeVibrantColorMatrix(mask, actual.rgb / max(actual.a, .000001)), result);
    return half4(result);
}
"""
}

internal const val NativeControlDisplacementFunctions = """
float4 nativeControlDisplacementMapForRaster(float4 field, float height, float curvature,
    float effectOffset, float maskOffset, float2 angle, float pixelScale) {
    float q = field.x + effectOffset;
    float depth = -q;
    float aa = max((abs(field.y) + abs(field.z)) * pixelScale, .0001);
    float maskDepth = depth - maskOffset;
    float coverage = maskDepth < -5.0 ? 0.0 : clamp(maskDepth / aa + .5, 0.0, 1.0) * field.a;
    float u = clamp(depth / height, 0.0, 1.0);
    float flatProfile = 1.0 - (u < 1.0 ? .2929 : 0.0);
    float rounded = sqrt(1.0 - (1.0 - u) * (1.0 - u));
    float profile = mix(flatProfile, rounded, curvature);
    float2 direction = float2(dot(field.yz, float2(angle.x, -angle.y)), dot(field.yz, angle.yx));
    float edge = clamp((q + height) / aa + .5, 0.0, 1.0);
    return float4(direction * (1.0 - profile) * edge, coverage, 1.0);
}
"""

private const val NativeControlStraightColor = """float3 nativeControlForegroundStraight(float4 source) {
    return source.rgb / max(source.a, .000001);
}
"""

private const val NativeControlSpectralAccumulate = """        float3 s = nativeControlForegroundStraight(sampled);
        float rw = max(1.0 - float(band) * (1.0 / 3.0), 0.0) * 0.5;
        float gw = max(1.0 - abs(float(band) - 3.0) * (1.0 / 3.0), 0.0) * (1.0 / 3.0);
        float bw = max(1.0 - float(6 - band) * (1.0 / 3.0), 0.0) * 0.5;
        color += float3(s.r * rw, s.g * gw, s.b * bw);
        alpha += sampled.a;
    }
    alpha = alpha / 7.0 * coverage;
    return float4(color * alpha * colorGain, alpha) * attenuation;
}
"""

internal const val NativeControlTabForegroundFunctions = NativeControlStraightColor + """
float4 nativeControlTabForeground(float2 p, float3 field, float4 center, float height,
    float amount, float pixelScale) {
    float edge = -height / 5.0;
    float opacity = mix(1.0, 0.0, clamp((field.x - edge) / (0.0 - edge), 0.0, 1.0));
    float attenuation = 1.0 - opacity;
    if (attenuation <= 0.0) return float4(0.0);
    float aa = max((abs(field.y) + abs(field.z)) * pixelScale, .0001);
    float coverage = clamp(.5 - field.x / aa, 0.0, 1.0);
    // The spectral foreground has zero premultiplied color outside its coverage.
    if (coverage == 0.0) return float4(0.0);
    // Refraction is zero. A fragment with nonzero attenuation is shallower than
    // height/5, so its zero-height aberration profile is still at full amplitude.
    float2 delta = float2(dot(float2(-.2588190451025207, .9659258262890683), field.yz),
        dot(float2(.9659258262890683, .2588190451025207), field.yz)) * amount;
    bool dispersed = any(notEqual(delta, float2(0.0)));
    float colorGain = 1.0;
    float3 color = float3(0.0);
    float alpha = 0.0;
    for (int band = 0; band < 7; ++band) {
        float4 sampled = center;
        if (dispersed && band != 3) {
            float offset = (3.0 - float(band)) * (1.0 / 3.0);
            sampled = nativeControlForegroundSource(p + delta * offset);
        }
""" + NativeControlSpectralAccumulate

