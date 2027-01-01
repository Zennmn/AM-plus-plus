package dev.amenhancer.player

import android.graphics.Bitmap
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.CompositingStrategy
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.zIndex
import com.kyant.shapes.RoundedRectangle
import dev.amenhancer.player.sheet.SheetArtwork
import dev.amenhancer.player.sheet.mix
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.roundToInt

internal const val PortraitArtworkRatio = .75f

internal data class PortraitArtworkBand(val videoHeight: Float, val blurTop: Float, val opaqueTop: Float, val blurEnd: Float)

internal fun portraitArtworkBand(width: Float, height: Float, titleTop: Float): PortraitArtworkBand {
    val videoHeight = (width / PortraitArtworkRatio).roundToInt().toFloat()
    val focus = minOf(titleTop, height * .63f, videoHeight * .91f).coerceAtLeast(0f)
    val start = (focus - width * .24f).coerceAtLeast(0f)
    return PortraitArtworkBand(videoHeight, start, minOf(start + width * .14f, focus), minOf(start + width * .64f, height))
}

// Cap the reflected tint so a white album background cannot turn shadows grey.
internal fun portraitShadow(base: Color): Color {
    val dark = lerp(base, Color.Black, .68f)
    val peak = maxOf(dark.red, dark.green, dark.blue)
    if (peak <= .14f) return dark
    val scale = .14f / peak
    return Color(dark.red * scale, dark.green * scale, dark.blue * scale)
}

// Older renderers use the album's background colour in place of each blurred pixel.
internal fun portraitShade(base: Color, dark: Color, top: Float, bottom: Float, titleTop: Float): Brush {
    fun smooth(t: Float) = t * t * (3f - 2f * t)
    val level = .2126f * base.red + .7152f * base.green + .0722f * base.blue
    val light = smooth(((level - .28f) / .27f).coerceIn(0f, 1f))
    val shoulder = (level - .5f).coerceAtLeast(0f)
    val roll = shoulder * shoulder / ((shoulder + .24f) * maxOf(level, .5f))
    val shade = .82f - .18f * light
    val tint = Color(dark.red * (1f - light), dark.green * (1f - light), dark.blue * (1f - light))
    val anchor = ((titleTop - top) / (bottom - top)).coerceIn(.01f, .99f)
    fun stop(y: Float): Pair<Float, Color> {
        val amount = smooth((y / anchor).coerceAtMost(1f))
        return y to tint.copy(alpha = 1f - (1f - roll * amount) * (1f - shade * y))
    }
    return Brush.verticalGradient(
        stop(0f), stop(anchor * .25f), stop(anchor * .5f), stop(anchor * .75f), stop(anchor), stop(1f),
        startY = top, endY = bottom,
    )
}

private val portraitBlurBuilder = AtomicReference<RuntimeShader>()

@RequiresApi(33)
internal fun progressivePortraitBlur(
    size: IntSize, radius: Float, end: Float, title: Float, tint: Color,
): RenderEffect {
    val shader = portraitBlurBuilder.getAndSet(null) ?: RuntimeShader(PortraitBlurShader)
    fun pass(x: Float, y: Float): RenderEffect {
        shader.setFloatUniform("direction", x, y)
        return RenderEffect.createRuntimeShaderEffect(shader, "content")
    }
    try {
        shader.setFloatUniform("maxRadius", radius)
        shader.setFloatUniform("blurEnd", end.coerceAtLeast(1f))
        shader.setFloatUniform("frame", size.width.toFloat(), size.height.toFloat(), title.coerceAtLeast(1f))
        shader.setFloatUniform("tint", tint.red, tint.green, tint.blue)
        return RenderEffect.createChainEffect(pass(0f, 1f), pass(1f, 0f))
    } finally {
        portraitBlurBuilder.compareAndSet(null, shader)
    }
}

// The common falloff must be evaluated after upscaling. Rounding it in the small
// reflection texture turns entire rows into visible steps on flat artwork.
internal const val PortraitFalloffShader = """
    uniform float2 band;

    half4 main(float2 coord) {
        float depth = (coord.y - band.x) * band.y;
        // Static interleaved gradient noise. No animation or texture fetches.
        float noise = fract(52.9829189 * fract(dot(coord, float2(0.06711056, 0.00583715))));
        float shade = 0.64 * depth + (noise - 0.5) * (1.7 / 255.0);
        return half4(0.0, 0.0, 0.0, max(shade, 0.0));
    }
"""

// Specialized two-pass progressive Gaussian for the 160 px reflection band.
internal const val PortraitBlurShader = """
    uniform shader content;
    uniform float2 direction;
    uniform float maxRadius;
    uniform float blurEnd;
    uniform float3 frame;
    uniform float3 tint;

    half4 main(float2 point) {
        // Repeat the last filtered pixel in the one-texel margin on the left,
        // right and bottom, so the final upscale never blends with transparency.
        float2 pos = clamp(point - float2(1.0, 0.0), float2(0.5), frame.xy - 0.5);
        float2 coord = pos + float2(1.0, 0.0);
        float extent = dot(frame.xy, direction);
        // Let the sides soften first, keeping the middle in focus until just above the title.
        float edge = smoothstep(0.10, 0.50, abs(pos.x / frame.x - 0.5));
        float progress = coord.y + frame.x * 0.10 * edge;
        float radius = maxRadius * smoothstep(0.25 * blurEnd, blurEnd, progress);
        float4 sum = content.eval(coord);
        float sigma = max(radius * 0.5, 1.0);
        float inverseSigmaSquared = 1.0 / (sigma * sigma);
        float ratio = exp(-0.5 * inverseSigmaSquared);
        float ratioStep = exp(-inverseSigmaSquared);
        float weight = 1.0;
        float total = 1.0;
        float center = dot(pos, direction);
        // Room to the last texel centre on each side, not the transparent layer boundary.
        float2 room = float2(center, extent - center) - 0.5;
        for (float i = 1.0; i < 64.0; i += 2.0) {
            if (i - 1.0 >= radius) { break; }
            weight *= ratio;
            ratio *= ratioStep;
            // Fade in the last tap instead of introducing a new row at each whole radius.
            float low = weight * min(1.0, radius - (i - 1.0));
            float high = 0.0;
            if (i < radius) {
                weight *= ratio;
                ratio *= ratioStep;
                high = weight * min(1.0, radius - i);
            }
            float pair = low + high;
            float distance = i + high / pair;
            // At an unpaired edge tap, keep only the inner weight and sample it exactly.
            if (i <= room.x) {
                float w = i + 1.0 <= room.x ? pair : low;
                sum += w * content.eval(coord - direction * min(distance, room.x));
                total += w;
            }
            if (i <= room.y) {
                float w = i + 1.0 <= room.y ? pair : low;
                sum += w * content.eval(coord + direction * min(distance, room.y));
                total += w;
            }
        }
        float4 pixel = sum / total;
        if (direction.y > 0.0) {
            // Tone the filtered colour only on the last pass. Keep the original
            // shadow tint in dark areas and the reflected hue in light areas.
            float level = dot(pixel.rgb, float3(0.2126, 0.7152, 0.0722));
            float light = smoothstep(0.28, 0.55, level);
            float shoulder = max(level - 0.5, 0.0);
            float roll = shoulder * shoulder / ((shoulder + 0.24) * max(level, 0.5));
            float depth = coord.y / extent;
            // Factor out the common falloff applied at display resolution. Keep
            // the local correction on both the underlying cover and its blur.
            float shadow = (1.0 - light) * depth / (1.0 - 0.64 * depth);
            float transmission = (1.0 - roll * smoothstep(0.0, frame.z, coord.y)) * (1.0 - 0.18 * shadow);
            float blur = smoothstep(0.10, 0.28, progress / frame.x);
            pixel.rgb *= transmission * blur;
            pixel.rgb += tint * (pixel.a * mix(0.82, 0.64, light) * shadow);
            // Distribute rounding of the residual shadow between columns.
            float bias = fract(dot(coord, float2(37.0, 73.0)) / 128.0) - 0.5;
            pixel.rgb = max(pixel.rgb + (bias / 255.0) * (1.0 - light) * pixel.a * blur, float3(0.0));
            pixel.a *= 1.0 - transmission * (1.0 - blur);
        }
        return half4(pixel);
    }
"""

// The same masked band on API 26–30 uses separable weighted samples on the hardware canvas.
// Accumulating with SrcOver keeps the unshifted sample at the edges of the strip.
private val portraitBlurOffsets = floatArrayOf(-.65f, -.29f, .29f, .65f)
private val portraitBlurAlphas = floatArrayOf(.09f / .55f, .18f / .73f, .18f / .91f, .09f)

private fun DrawScope.portraitBlurPass(layer: GraphicsLayer, direction: Offset, paint: Paint) {
    drawLayer(layer)
    val bounds = Rect(Offset.Zero, size)
    val canvas = drawContext.canvas
    for (index in portraitBlurOffsets.indices) {
        val offset = direction * portraitBlurOffsets[index]
        paint.alpha = portraitBlurAlphas[index]
        canvas.saveLayer(bounds, paint)
        translate(offset.x, offset.y) { drawLayer(layer) }
        canvas.restore()
    }
}

internal fun portraitCardAlpha(progress: Float): Float = (2f * progress - 1f).coerceIn(0f, 1f)

internal fun portraitArtworkBounds(viewport: Size, square: Rect, progress: Float): Rect {
    val amount = progress.coerceIn(0f, 1f)
    val width = mix(viewport.width, square.width, amount)
    return Rect(square.topLeft * amount, Size(width, viewport.height * (width / viewport.width.coerceAtLeast(1f))))
}

// A reused layer may retain its previous clip after the title is measured again.
internal fun GraphicsLayer.clipPortraitBand(sampleSize: IntSize) {
    setRectOutline(size = sampleSize.toSize())
    clip = true
}

@Composable
private fun Modifier.portraitBlur(titleTop: Float, backgroundColor: Int?, visible: () -> Boolean): Modifier {
    val visibility by rememberUpdatedState(visible)
    val active by remember { derivedStateOf { visibility() } }
    if (!active) return this

    val hardware = LocalView.current.isHardwareAccelerated
    val falloff = if (hardware && Build.VERSION.SDK_INT >= 33) remember { RuntimeShader(PortraitFalloffShader) } else null
    val source = rememberGraphicsLayer()
    val blurred = rememberGraphicsLayer()
    val band = rememberGraphicsLayer()
    val horizontal = if (Build.VERSION.SDK_INT < 31) rememberGraphicsLayer() else null
    val vertical = if (Build.VERSION.SDK_INT < 31) rememberGraphicsLayer() else null
    return drawWithCache {
        if (size.isEmpty()) return@drawWithCache onDrawWithContent { }
        val (videoHeight, top, opaque, end) = portraitArtworkBand(size.width, size.height, titleTop)
        val height = size.height - top
        val fillHeight = size.height - videoHeight
        // Reflect only the foot of the cover so the subject does not reappear under the controls.
        val stretch = maxOf(2f, fillHeight / (videoHeight * .22f).coerceAtLeast(1f))
        // Keep the guard texels inside the existing 160-pixel budget. Offset
        // both draws equally so the sharp and blurred images stay registered.
        val margin = if (falloff != null) 1 else 0
        val sampleWidth = size.width.roundToInt().coerceIn(1, 160 - 2 * margin)
        val sx = sampleWidth / size.width
        val sampleHeight = (height * sx).roundToInt().coerceAtLeast(1)
        val sy = sampleHeight / height
        val sampleSize = IntSize(sampleWidth + 2 * margin, sampleHeight + margin)
        val inset = margin / sx
        val radius = sampleWidth * .32f
        val base = backgroundColor?.let { Color(it).copy(alpha = 1f) } ?: Color.Black
        val dark = portraitShadow(base)
        blurred.clipPortraitBand(sampleSize)
        blurred.renderEffect = when {
            !hardware -> null
            Build.VERSION.SDK_INT >= 33 -> progressivePortraitBlur(
                IntSize(sampleWidth, sampleHeight), radius, (end - top) * sy, (titleTop - top) * sy, dark,
            ).asComposeRenderEffect()
            Build.VERSION.SDK_INT >= 31 -> RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP).asComposeRenderEffect()
            else -> null
        }
        band.compositingStrategy = CompositingStrategy.Offscreen
        val legacyPaint = Paint()
        val screenShade = if (Build.VERSION.SDK_INT >= 33 && falloff != null) {
            falloff.setFloatUniform("band", top, 1f / height)
            // Keep only the shader's dither. A second dither alternates row brightness.
            android.graphics.Paint(0).apply { shader = falloff }
        } else null
        // The fallback arc begins at the top corners and finishes later in the centre.
        val center = Offset(sampleWidth * .5f, -sampleWidth * .78f)
        val outer = (center - Offset(0f, ((opaque - top) * sy).coerceAtLeast(1f))).getDistance()
        val mask = Brush.radialGradient(
            center.getDistance() / outer to Color.Transparent, 1f to Color.Black,
            center = center, radius = outer,
        )
        val shade = portraitShade(base, dark, top, size.height, titleTop)
        onDrawWithContent {
            if (!active) return@onDrawWithContent drawContent()
            source.record { this@onDrawWithContent.drawContent() }
            // The 3:4 poster or the ready video already covers the upper area.
            if (fillHeight > 0f) drawRect(dark, Offset(0f, videoHeight), Size(size.width, fillHeight))
            drawLayer(source)
            blurred.record(size = sampleSize) {
                scale(sx, sy, Offset.Zero) {
                    translate(left = inset, top = -top) {
                        if (fillHeight > 0f) {
                            // Overlap one sample at the mirror seam so filtering cannot expose the base.
                            val edge = videoHeight - 1f / sy / (stretch + 1f)
                            scale(1f, -stretch, Offset(0f, edge)) { drawLayer(source) }
                        }
                        drawLayer(source)
                    }
                }
            }
            if (horizontal != null && vertical != null) {
                horizontal.record(size = sampleSize) { portraitBlurPass(blurred, Offset(radius, 0f), legacyPaint) }
                vertical.record(size = sampleSize) { portraitBlurPass(horizontal, Offset(0f, radius), legacyPaint) }
            }
            val progressive = screenShade != null && drawContext.canvas.nativeCanvas.isHardwareAccelerated
            if (!progressive) {
                band.record(size = sampleSize) {
                    drawLayer(vertical ?: blurred)
                    drawRect(mask, blendMode = BlendMode.DstIn)
                }
            }
            translate(left = -inset, top = top) {
                scale(1f / sx, 1f / sy, Offset.Zero) {
                    drawLayer(if (progressive) blurred else band)
                }
            }
            if (progressive) {
                drawContext.canvas.nativeCanvas.drawRect(0f, top, size.width, size.height, screenShade)
            } else {
                drawRect(shade)
            }
        }
    }
}

private fun GraphicsLayerScope.portraitFrame(artwork: SheetArtwork, progress: Float) {
    val p = progress.coerceIn(0f, 1f)
    val bounds = portraitArtworkBounds(size, artwork.full.frame?.bounds ?: Rect(Offset.Zero, size), p)
    val scale = bounds.width / size.width.coerceAtLeast(1f)
    transformOrigin = TransformOrigin(0f, 0f)
    translationX = bounds.left
    translationY = bounds.top
    scaleX = scale
    scaleY = scale
    alpha = 1f - portraitCardAlpha(p)
    val radius = 36.dp.toPx() * (p * 8f).coerceAtMost(1f)
    clip = true
    shape = RoundedCornerShape(radius / scale.coerceAtLeast(.01f))
}

private fun Modifier.portraitImage() =
    fillMaxWidth().wrapContentHeight(Alignment.Top, unbounded = true).aspectRatio(PortraitArtworkRatio)

@Composable
internal fun PortraitArtwork(
    preview: Bitmap?, artwork: SheetArtwork, progress: State<Float>?, opacity: () -> Float,
    titleTop: Float, color: Int?, content: Rect = WholeArtwork, surround: LandscapeSurround? = null,
    tablet: TabletArtwork? = null, hdr: Boolean = false,
) {
    if (progress == null) {
        val slot = Modifier.fillMaxSize().graphicsLayer { alpha = opacity() }
        val image = if (tablet != null) slot.then(tablet.imageModifier) else slot.landscapeImage(surround, color, hdr = hdr)
        ArtworkImage(preview, image, content)
        return
    }
    Box(Modifier.fillMaxSize().graphicsLayer {
        portraitFrame(artwork, progress.value)
        alpha *= opacity()
    }.portraitBlur(titleTop, color) { opacity() > 0f && progress.value < 1f }) {
        ArtworkImage(preview, Modifier.portraitImage(), content)
    }
}

internal fun portraitVideoBlurVisible(fullActive: Boolean, progress: Float, needsSurface: Boolean, fade: Float) =
    fullActive && progress < 1f && !needsSurface && fade > 0f

/** A single slot behind portrait controls or immediately above the ordinary square card. */
@Composable
internal fun EditorialOverlay(
    player: EditorialArtworkPlayer, source: EditorialArtworkSource?, play: Boolean, artwork: SheetArtwork,
    titleTop: Float, color: Int?, progress: State<Float>?, fade: State<Float>, surround: LandscapeSurround? = null,
    tablet: TabletArtwork? = null, immersive: Boolean = source?.portrait == true || tablet != null, hdr: Boolean = false,
) {
    val slot = Modifier.zIndex(if (immersive || source == null) -1f else 1f).fillMaxSize()
    val modifier = if (immersive && progress == null) {
        val layer = slot.graphicsLayer { alpha = editorialTextureAlpha(player.needsSurface, fade.value) }
        if (tablet != null) layer.then(tablet.imageModifier) else layer.landscapeImage(surround, color, video = true, hdr = hdr)
    } else if (immersive) {
        // Blur in viewport coordinates. Only the inner TextureView is measured at 3:4.
        slot.graphicsLayer {
            portraitFrame(artwork, progress?.value ?: 0f)
            alpha *= editorialTextureAlpha(player.needsSurface, fade.value)
        }.portraitBlur(titleTop, color) {
            portraitVideoBlurVisible(artwork.fullActive, progress?.value ?: 0f, player.needsSurface, fade.value)
        }.portraitImage()
    } else {
        val card = artwork.full.baseSize?.minDimension ?: artwork.sheet.geometry.hostBounds.minDimension
        val clipCache = remember { object { var radius = Float.NaN; var shape: RoundedRectangle? = null } }
        slot.wrapContentSize(AbsoluteAlignment.TopLeft, unbounded = true)
            .requiredSize(with(LocalDensity.current) { card.toDp() })
            .graphicsLayer {
                val frame = artwork.full.frame
                if (frame == null || frame.bounds.isEmpty || artwork.sharing || source == null ||
                    size.width <= 0f || size.height <= 0f) {
                    alpha = 0f
                    return@graphicsLayer
                }
                transformOrigin = TransformOrigin(0f, 0f)
                translationX = frame.bounds.left
                translationY = frame.bounds.top
                scaleX = frame.bounds.width / size.width
                scaleY = frame.bounds.height / size.height
                alpha = frame.opacity * editorialTextureAlpha(player.needsSurface, fade.value)
                val scale = minOf(scaleX, scaleY).coerceAtLeast(.0001f)
                val localRadius = frame.cornerRadius() / scale
                if (clipCache.shape == null || abs(localRadius - clipCache.radius) > .01f) {
                    clipCache.radius = localRadius
                    clipCache.shape = RoundedRectangle(localRadius.toDp())
                }
                shape = checkNotNull(clipCache.shape)
                clip = true
            }
    }
    EditorialArtworkTexture(player, source, play, modifier)
}
