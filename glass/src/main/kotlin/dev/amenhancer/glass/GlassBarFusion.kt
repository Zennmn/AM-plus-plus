package dev.amenhancer.glass

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.runtimeShaderEffect
import dev.amenhancer.backdrop.VibrantBlur
import kotlin.math.ceil

/** A single live glass backplate while the two capsule outlines are still close enough to fuse. */
@Composable
internal fun GlassBarFusion(
    modifier: Modifier,
    backdrop: Backdrop,
    blur: VibrantBlur,
    isLight: Boolean,
    controls: () -> GlassBarControls,
    onSampleMaterial: (DrawScope.(DrawScope.() -> Unit) -> Unit)? = null,
) {
    val bleed = 32.dp
    val surface = remember(backdrop, blur, isLight, controls, onSampleMaterial) {
        Modifier.drawBackdrop(
            backdrop = backdrop,
            shape = { RectangleShape },
            clipCompositingStrategy = CompositingStrategy.Auto,
            highlight = null,
            shadow = null,
            effects = {
                // Backdrop first observes the effect before the drawing size is available.
                val frame = controls()
                if (!size.isSpecified) return@drawBackdrop
                val outset = bleed.roundToPx()
                val rowWidth = size.width - 2 * outset
                blur.applyTo(this)
                // The recorder offsets its sample by padding and places the layer back at -padding.
                padding = ceil(padding)
                val origin = outset + padding
                val rtl = layoutDirection == LayoutDirection.Rtl
                val mainRadiusX = frame.capsuleWidth / 2f
                val searchRadiusX = frame.searchWidth / 2f
                val mainX = frame.capsuleLeft(rowWidth, rtl) + mainRadiusX
                val searchX = frame.searchLeft(rowWidth, rtl) + searchRadiusX
                val pxPerDp = density
                runtimeShaderEffect("GlassBarFusion", FusionShader, "content") {
                    setFloatUniform("fusion", frame.fusionBlendPx)
                    setFloatUniform("panel", origin + mainX, origin + frame.top + frame.height / 2f,
                        mainRadiusX, frame.height / 2f)
                    setFloatUniform("search", origin + searchX, origin + frame.searchTop + frame.searchHeight / 2f,
                        searchRadiusX + frame.searchSurfaceOutsetPx, frame.searchHeight / 2f)
                    setFloatUniform("density", pxPerDp)
                    setColorUniform("tint", BottomBarGlass.surface(isLight))
                    setFloatUniform("rim", if (isLight) 0.5f else 0.4f,
                        if (isLight) 0.16f else 0.1f, if (isLight) 0.5f else 0.4f)
                }
            },
            onSampleMaterial = onSampleMaterial,
        )
    }
    Box(
        modifier
            .layout { measurable, constraints ->
                val outset = bleed.roundToPx()
                val width = constraints.maxWidth
                val height = constraints.maxHeight
                val child = measurable.measure(
                    Constraints.fixed(width + 2 * outset, height + 2 * outset)
                )
                layout(width, height) { child.place(-outset, -outset) }
            }
            .then(surface),
    )
}

// As in COUI's floating pair, locally blend the two real distance fields. The enclosing
// capsule bounds the deformation so joining cannot inflate the shared top/bottom edges.
private const val FusionShader = """
uniform shader content;
uniform float4 panel;
uniform float4 search;
uniform float fusion;
uniform float density;
layout(color) uniform half4 tint;
uniform float3 rim;

float3 capsule(float2 p, float4 body) {
    float2 center = p - body.xy;
    float r = min(body.z, body.w);
    float2 q = abs(center) - body.zw + r;
    float2 outer = max(q, 0.0);
    float magnitude = length(outer);
    float2 normal = magnitude > 0.001 ? outer / magnitude :
        (q.x > q.y ? float2(1.0, 0.0) : float2(0.0, 1.0));
    return float3(magnitude + min(max(q.x, q.y), 0.0) - r, normal * sign(center));
}

float unionWeight(float a, float b, float k) {
    return clamp(0.5 + 0.5 * (b - a) / max(k, 0.001), 0.0, 1.0);
}

float unionDistance(float a, float b, float weight, float k) {
    return mix(b, a, weight) - k * weight * (1.0 - weight);
}

half4 main(float2 p) {
    float3 a = capsule(p, panel);
    float3 b = capsule(p, search);
    float baseWeight = unionWeight(a.x, b.x, fusion);
    float baseDistance = unionDistance(a.x, b.x, baseWeight, fusion);
    float2 start = min(panel.xy - panel.zw, search.xy - search.zw);
    float2 end = max(panel.xy + panel.zw, search.xy + search.zw);
    float3 envelope = capsule(p, float4((start + end) * 0.5, (end - start) * 0.5));
    float3 surface = envelope.x > baseDistance ? envelope :
        float3(baseDistance, mix(b.yz, a.yz, baseWeight));
    float d = surface.x;
    float2 normal = surface.yz / max(length(surface.yz), 0.001);
    float coverage = 1.0 - smoothstep(-0.65, 0.65, d);
    if (coverage <= 0.0) return half4(0.0);

    float radius = mix(min(search.z, search.w), min(panel.z, panel.w), baseWeight);
    float depth = max(min(radius, 16.0 * density), 0.001);
    float edge = clamp(1.0 + d / depth, 0.0, 1.0);
    float bend = (1.0 - sqrt(max(1.0 - edge * edge, 0.0))) * min(2.0 * radius, 32.0 * density);
    half4 background = content.eval(p - bend * normal);
    half4 glass = half4(tint.rgb * tint.a, tint.a) + background * (1.0 - tint.a);

    float4 nearest = mix(search, panel, baseWeight);
    float2 direction = clamp(abs(p - nearest.xy) / max(nearest.zw, float2(1.0)), 0.0, 1.0);
    float dark = rim.x * mix(0.4, 1.0, direction.x) * (1.0 - smoothstep(rim.z * density, rim.z * density + 0.6, -d));
    float light = rim.y * (1.0 - smoothstep(density, density + 0.6, -d));
    light += 0.10 * (1.0 - smoothstep(0.0, 6.0 * density, nearest.w - abs(p.y - nearest.y)));
    glass.rgb = min(half3(glass.a), glass.rgb * (1.0 - half(dark)) + glass.a * half(light * direction.y));
    return glass * half(coverage);
}
"""
