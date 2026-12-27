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
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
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

private val portraitBlurBuilder = AtomicReference<RuntimeShader>()

@RequiresApi(33)
internal fun progressivePortraitBlur(size: IntSize, radius: Float, end: Float): RenderEffect {
    val shader = portraitBlurBuilder.getAndSet(null) ?: RuntimeShader(PortraitBlurShader)
    fun pass(x: Float, y: Float, extent: Int): RenderEffect {
        shader.setFloatUniform("direction", x, y)
        shader.setFloatUniform("extent", extent.toFloat())
        shader.setFloatUniform("maxRadius", radius)
        shader.setFloatUniform("blurEnd", end.coerceAtLeast(1f))
        return RenderEffect.createRuntimeShaderEffect(shader, "content")
    }
    try {
        return RenderEffect.createChainEffect(pass(0f, 1f, size.height), pass(1f, 0f, size.width))
    } finally {
        portraitBlurBuilder.compareAndSet(null, shader)
    }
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
private fun Modifier.portraitBlur(titleTop: Float, backgroundColor: Int?, visible: () -> Boolean): Modifier {
    val visibility by rememberUpdatedState(visible)
    val active by remember { derivedStateOf { visibility() } }
    if (!active) return this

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
            Build.VERSION.SDK_INT >= 33 -> progressivePortraitBlur(sampleSize, radius, (end - top) * sy).asComposeRenderEffect()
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
            if (!active) return@onDrawWithContent drawContent()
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
    tablet: TabletArtwork? = null,
) {
    if (progress == null) {
        val slot = Modifier.fillMaxSize().graphicsLayer { alpha = opacity() }
        ArtworkImage(preview, if (tablet != null) slot.then(tablet.imageModifier) else slot.landscapeImage(surround, color), content)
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
    tablet: TabletArtwork? = null,
) {
    val portrait = source?.portrait == true || tablet != null
    val slot = Modifier.zIndex(if (portrait || source == null) -1f else 1f).fillMaxSize()
    val modifier = if (portrait && progress == null) {
        val layer = slot.graphicsLayer { alpha = editorialTextureAlpha(player.needsSurface, fade.value) }
        if (tablet != null) layer.then(tablet.imageModifier) else layer.landscapeImage(surround, color, video = true)
    } else if (portrait) {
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
