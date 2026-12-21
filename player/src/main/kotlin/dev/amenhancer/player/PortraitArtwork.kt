package dev.amenhancer.player

import android.graphics.Bitmap
import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.CompositingStrategy
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import dev.amenhancer.player.sheet.ArtworkFrame
import dev.amenhancer.player.sheet.mix
import kotlin.math.roundToInt

private const val PortraitArtworkRatio = .75f

internal data class PortraitArtworkBand(val videoHeight: Float, val blurTop: Float, val opaqueTop: Float)

internal fun portraitArtworkBand(width: Float, height: Float, titleTop: Float): PortraitArtworkBand {
    val videoHeight = (width / PortraitArtworkRatio).roundToInt().toFloat()
    val focus = minOf(titleTop, height * .63f, videoHeight * .91f).coerceAtLeast(0f)
    val start = (focus - width * .24f).coerceAtLeast(0f)
    return PortraitArtworkBand(videoHeight, start, minOf(start + width * .14f, focus))
}

internal fun portraitCardAlpha(progress: Float): Float = (2f * progress - 1f).coerceIn(0f, 1f)

internal fun portraitArtworkBounds(viewport: Size, square: Rect, progress: Float): Rect {
    if (viewport.isEmpty()) return Rect.Zero
    val amount = progress.coerceIn(0f, 1f)
    val width = mix(viewport.width, square.width, amount)
    return Rect(square.topLeft * amount, Size(width, viewport.height * width / viewport.width))
}

internal fun portraitArtworkClipHeight(bounds: Rect, square: Rect, progress: Float): Float =
    mix(bounds.height, minOf(bounds.height, square.height), progress.coerceIn(0f, 1f))

private class PortraitArtworkClip(private val height: Float, private val radius: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline =
        Outline.Rounded(RoundRect(Rect(0f, 0f, size.width, minOf(size.height, height)), CornerRadius(radius)))
}

@Composable
internal fun PortraitArtwork(
    playback: EditorialArtworkPlayer,
    video: EditorialArtworkSource,
    still: Bitmap?,
    play: Boolean,
    titleTop: Float,
    backgroundColor: Int?,
    progress: State<Float>,
    reveal: () -> Float,
    square: () -> ArtworkFrame?,
) {
    val source = rememberGraphicsLayer()
    val reflected = rememberGraphicsLayer()
    val band = rememberGraphicsLayer()
    Box(Modifier.fillMaxSize()
        .graphicsLayer {
            val p = progress.value.coerceIn(0f, 1f)
            val target = square()
            val fade = reveal() * (1f - portraitCardAlpha(p))
            alpha = if (play) fade.coerceAtLeast(EditorialTextureMinAlpha) else fade
            if (target != null && p > 0f && !size.isEmpty()) {
                val bounds = portraitArtworkBounds(size, target.bounds, p)
                val scale = bounds.width / size.width
                transformOrigin = TransformOrigin(0f, 0f)
                translationX = bounds.left
                translationY = bounds.top
                scaleX = scale
                scaleY = scale
                alpha *= mix(1f, target.opacity, p)
                clip = scale > 0f
                if (clip) shape = PortraitArtworkClip(portraitArtworkClipHeight(bounds, target.bounds, p) / scale,
                    target.radius / scale)
            }
        }
        .drawWithCache {
            if (size.isEmpty()) return@drawWithCache onDrawWithContent { }
            val (videoHeight, top, opaque) = portraitArtworkBand(size.width, size.height, titleTop)
            val height = size.height - top
            val reflect = videoHeight < size.height
            val stretch = maxOf(2f, (size.height - videoHeight) / videoHeight.coerceAtLeast(1f))
            // Limit the lower pass to a small texture. On older releases, bilinear upscaling softens it.
            val sampleWidth = size.width.roundToInt().coerceIn(1, if (Build.VERSION.SDK_INT >= 31) 160 else 48)
            val sx = sampleWidth / size.width
            val sampleHeight = (height * sx).roundToInt().coerceAtLeast(1)
            val sy = sampleHeight / height
            val sampleSize = IntSize(sampleWidth, sampleHeight)
            reflected.clip = true
            reflected.compositingStrategy = CompositingStrategy.Offscreen
            if (Build.VERSION.SDK_INT >= 31) {
                val radius = sampleWidth * .22f
                reflected.renderEffect = RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP)
                    .asComposeRenderEffect()
            }
            band.compositingStrategy = CompositingStrategy.Offscreen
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
                reflected.record(size = sampleSize) {
                    scale(sx, sy, Offset.Zero) {
                        translate(top = -top) {
                            if (reflect) {
                                // Overlap one sample at the mirror seam so filtering cannot expose the base.
                                val edge = videoHeight - 1f / sy / (stretch + 1f)
                                scale(1f, -stretch, Offset(0f, edge)) { drawLayer(source) }
                            }
                            drawLayer(source)
                        }
                    }
                }
                band.record(size = sampleSize) {
                    drawLayer(reflected)
                    drawRect(mask, blendMode = BlendMode.DstIn)
                }
                translate(top = top) {
                    scale(1f / sx, 1f / sy, Offset.Zero) { drawLayer(band) }
                }
                drawRect(shade)
            }
        }) {
        Box(Modifier.fillMaxWidth().wrapContentHeight(Alignment.Top, unbounded = true).aspectRatio(PortraitArtworkRatio)) {
            if (still != null) Image(still.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            if (play) EditorialArtworkTexture(playback, video, Modifier.fillMaxSize())
        }
    }
}
