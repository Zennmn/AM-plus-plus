package dev.amenhancer.player

import android.graphics.Bitmap
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.CompositingStrategy
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.amenhancer.player.contract.PlayerSheetStatus
import dev.amenhancer.player.sheet.PlayerSheetState
import dev.amenhancer.player.sheet.isUsable
import dev.amenhancer.player.sheet.mix
import dev.amenhancer.player.sheet.playerPortraitReveal
import kotlin.math.roundToInt

private const val PortraitArtworkRatio = .75f

internal data class PortraitArtworkBand(val videoHeight: Float, val blurTop: Float, val opaqueTop: Float, val blurEnd: Float)

internal fun portraitArtworkBand(width: Float, height: Float, titleTop: Float): PortraitArtworkBand {
    val videoHeight = (width / PortraitArtworkRatio).roundToInt().toFloat()
    val focus = minOf(titleTop, height * .63f, videoHeight * .91f).coerceAtLeast(0f)
    val start = (focus - width * .24f).coerceAtLeast(0f)
    return PortraitArtworkBand(videoHeight, start, minOf(start + width * .14f, focus), minOf(start + width * .64f, height))
}

@RequiresApi(33)
private fun progressivePortraitBlur(size: IntSize, radius: Float, end: Float): androidx.compose.ui.graphics.RenderEffect {
    fun pass(x: Float, y: Float, extent: Int): RenderEffect {
        val shader = RuntimeShader(PortraitBlurShader).apply {
            setFloatUniform("direction", x, y)
            setFloatUniform("extent", extent.toFloat())
            setFloatUniform("maxRadius", radius)
            setFloatUniform("blurEnd", end.coerceAtLeast(1f))
        }
        return RenderEffect.createRuntimeShaderEffect(shader, "content")
    }
    return RenderEffect.createChainEffect(pass(0f, 1f, size.height), pass(1f, 0f, size.width)).asComposeRenderEffect()
}

// Specialized two-pass progressive Gaussian for the 160 px reflection band.
private const val PortraitBlurShader = """
    uniform shader content;
    uniform float2 direction;
    uniform float extent;
    uniform float maxRadius;
    uniform float blurEnd;

    half4 main(float2 coord) {
        float radius = maxRadius * clamp(coord.y / blurEnd, 0.0, 1.0);
        float reach = floor(radius);
        float4 sum = content.eval(coord);
        if (reach < 1.0) { return half4(sum); }
        float sigma = max(radius * 0.5, 1.0);
        float inverseSigmaSquared = 1.0 / (sigma * sigma);
        float ratio = exp(-0.5 * inverseSigmaSquared);
        float ratioStep = exp(-inverseSigmaSquared);
        float weight = 1.0;
        float total = 1.0;
        float center = dot(coord, direction);
        for (float i = 1.0; i < 64.0; i += 2.0) {
            if (i > reach) { break; }
            weight *= ratio;
            ratio *= ratioStep;
            float low = weight;
            float high = 0.0;
            if (i < reach) {
                weight *= ratio;
                ratio *= ratioStep;
                high = weight;
            }
            float pair = low + high;
            float distance = i + high / pair;
            float2 offset = direction * distance;
            if (center - distance >= 0.0) {
                sum += pair * content.eval(coord - offset);
                total += pair;
            }
            if (center + distance < extent) {
                sum += pair * content.eval(coord + offset);
                total += pair;
            }
        }
        return half4(sum / total);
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

@Composable
internal fun PortraitArtwork(
    playback: EditorialArtworkPlayer,
    video: EditorialArtworkSource,
    preview: Bitmap?,
    sheet: PlayerSheetState,
    progress: State<Float>,
    play: Boolean,
    titleTop: Float,
    backgroundColor: Int?,
) {
    val source = rememberGraphicsLayer()
    val blurred = rememberGraphicsLayer()
    val band = rememberGraphicsLayer()
    val horizontal = if (Build.VERSION.SDK_INT < 31) rememberGraphicsLayer() else null
    val vertical = if (Build.VERSION.SDK_INT < 31) rememberGraphicsLayer() else null
    val detailsShowing by remember(progress) { derivedStateOf { progress.value >= 1f } }
    val detailsSettled by remember(progress) { derivedStateOf { progress.value <= 0f } }
    val present = sheet.status != PlayerSheetStatus.COLLAPSED && !detailsShowing
    Box(Modifier.fillMaxSize()
        .graphicsLayer {
            val p = progress.value.coerceIn(0f, 1f)
            val target = sheet.targetPortrait.takeIf { sheet.transitioning }
            val mini = sheet.artwork.startFrame
            val moving = target != null && mini?.bounds?.isUsable() == true
            // The background parent already applies the sheet's vertical displacement.
            val bounds = if (moving) sheet.movingArtwork(checkNotNull(target), checkNotNull(mini).bounds)
                else portraitArtworkBounds(size, sheet.artwork.full.frame?.bounds ?: Rect(Offset.Zero, size), p)
            val scale = bounds.width / size.width.coerceAtLeast(1f)
            transformOrigin = TransformOrigin(0f, 0f)
            translationX = bounds.left
            translationY = bounds.top
            scaleX = scale
            scaleY = scale
            val reveal = when {
                !sheet.transitioning -> 1f
                target == null -> 0f
                else -> playerPortraitReveal(sheet.morphProgress)
            }
            alpha = reveal * (1f - portraitCardAlpha(p))
            val lyricRadius = 36.dp.toPx() * (p * 8f).coerceAtMost(1f)
            val radius = if (moving) {
                val distance = sheet.frame.bounds.top - sheet.geometry.hostBounds.top
                val edge = minOf(16.dp.toPx(), distance.coerceAtLeast(0f))
                mix(checkNotNull(mini).radius, maxOf(edge, lyricRadius), sheet.morphProgress)
            } else lyricRadius
            clip = radius > 0f && !sheet.portraitFillsPage
            if (clip) shape = RoundedCornerShape(radius / scale.coerceAtLeast(.01f))
        }
        .drawWithCache {
            if (size.isEmpty()) return@drawWithCache onDrawWithContent { }
            val (videoHeight, top, opaque, end) = portraitArtworkBand(size.width, size.height, titleTop)
            val height = size.height - top
            val fillHeight = size.height - videoHeight
            val stretch = maxOf(2f, fillHeight / videoHeight.coerceAtLeast(1f))
            // Keep the same filter on the lower strip for the whole gesture.
            val sampleWidth = size.width.roundToInt().coerceIn(1, 160)
            val sx = sampleWidth / size.width
            val sampleHeight = (height * sx).roundToInt().coerceAtLeast(1)
            val sy = sampleHeight / height
            val sampleSize = IntSize(sampleWidth, sampleHeight)
            val radius = sampleWidth * .32f
            blurred.clip = true
            blurred.renderEffect = when {
                Build.VERSION.SDK_INT >= 33 -> progressivePortraitBlur(sampleSize, radius, (end - top) * sy)
                Build.VERSION.SDK_INT >= 31 -> RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP).asComposeRenderEffect()
                else -> null
            }
            band.compositingStrategy = CompositingStrategy.Offscreen
            val legacyPaint = Paint()
            val mask = Brush.verticalGradient(listOf(Color.Transparent, Color.Black),
                startY = 0f, endY = ((opaque - top) * sy).coerceAtLeast(1f))
            val base = backgroundColor?.let { Color(it).copy(alpha = 1f) } ?: Color.Black
            val dark = lerp(base, Color.Black, .68f)
            val shade = Brush.verticalGradient(
                0f to dark.copy(alpha = 0f),
                .38f to dark.copy(alpha = .3f),
                1f to dark.copy(alpha = .82f),
                startY = top, endY = size.height,
            )
            onDrawWithContent {
                source.record { this@onDrawWithContent.drawContent() }
                drawRect(dark)
                drawLayer(source)
                blurred.record(size = sampleSize) {
                    scale(sx, sy, Offset.Zero) {
                        translate(top = -top) {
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
                band.record(size = sampleSize) {
                    drawLayer(vertical ?: blurred)
                    drawRect(mask, blendMode = BlendMode.DstIn)
                }
                translate(top = top) {
                    scale(1f / sx, 1f / sy, Offset.Zero) { drawLayer(band) }
                }
                drawRect(shade)
            }
        }) {
        Box(Modifier.fillMaxWidth().wrapContentHeight(Alignment.Top, unbounded = true).aspectRatio(PortraitArtworkRatio)) {
            val current = playback.visitFor(video)
            val still = current?.still.takeIf { current?.outputReady != true } ?: preview
            if (still != null) Image(still.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            EditorialArtworkTexture(playback, video, play && detailsSettled, Modifier.fillMaxSize(), present = present)
        }
    }
}
