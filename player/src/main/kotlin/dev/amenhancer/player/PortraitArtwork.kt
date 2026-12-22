package dev.amenhancer.player

import android.graphics.Bitmap
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.kyant.shapes.RoundedRectangle
import dev.amenhancer.player.sheet.SheetArtwork
import dev.amenhancer.player.sheet.mix
import kotlin.math.roundToInt

private const val PortraitArtworkRatio = .75f

internal data class PortraitArtworkBand(val videoHeight: Float, val shadeTop: Float, val opaqueTop: Float)

internal fun portraitArtworkBand(width: Float, height: Float, titleTop: Float): PortraitArtworkBand {
    val videoHeight = (width / PortraitArtworkRatio).roundToInt().toFloat()
    val focus = minOf(titleTop, height * .63f, videoHeight * .91f).coerceAtLeast(0f)
    return PortraitArtworkBand(videoHeight, (focus - width * .24f).coerceAtLeast(0f), focus)
}

internal fun portraitCardAlpha(progress: Float): Float = (2f * progress - 1f).coerceIn(0f, 1f)

internal fun portraitArtworkBounds(viewport: Size, square: Rect, progress: Float): Rect {
    val amount = progress.coerceIn(0f, 1f)
    val width = mix(viewport.width, square.width, amount)
    return Rect(square.topLeft * amount, Size(width, viewport.height * (width / viewport.width.coerceAtLeast(1f))))
}

@Composable
internal fun rememberPortraitShade(viewport: Size, titleTop: Float, color: Int?): Brush =
    remember(viewport, titleTop, color) {
        val band = portraitArtworkBand(viewport.width, viewport.height, titleTop)
        val base = color?.let { Color(it).copy(alpha = 1f) } ?: Color.Black
        val dark = lerp(base, Color.Black, .68f)
        Brush.verticalGradient(listOf(dark.copy(alpha = 0f), dark),
            startY = band.shadeTop, endY = band.opaqueTop.coerceAtLeast(band.shadeTop + 1f))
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

@Composable
internal fun PortraitArtwork(
    preview: Bitmap?, artwork: SheetArtwork, progress: State<Float>, opacity: () -> Float, shade: Brush?,
) {
    Box(Modifier.fillMaxSize().graphicsLayer {
        portraitFrame(artwork, progress.value)
        alpha *= opacity()
    }.drawWithContent {
        drawContent()
        if (shade != null) drawRect(shade)
    }) {
        Box(Modifier.fillMaxWidth().wrapContentHeight(Alignment.Top, unbounded = true).aspectRatio(PortraitArtworkRatio)) {
            ArtworkImage(preview, Modifier.fillMaxSize())
        }
    }
}

/** A single slot behind portrait controls or immediately above the ordinary square card. */
@Composable
internal fun EditorialOverlay(
    player: EditorialArtworkPlayer, source: EditorialArtworkSource?, play: Boolean, artwork: SheetArtwork,
    shade: Brush?, progress: State<Float>?,
) {
    val portrait = source?.portrait == true
    val viewport = artwork.sheet.geometry.hostBounds
    val card = artwork.full.baseSize?.minDimension ?: viewport.minDimension
    val modifier = with(LocalDensity.current) {
        val dimensions = if (portrait) Modifier.requiredSize(viewport.width.toDp(), (viewport.width / PortraitArtworkRatio).toDp())
            else Modifier.requiredSize(card.toDp())
        Modifier.zIndex(if (portrait || source == null) -1f else 1f).fillMaxSize()
            .wrapContentSize(AbsoluteAlignment.TopLeft, unbounded = true).then(dimensions)
            .graphicsLayer {
                transformOrigin = TransformOrigin(0f, 0f)
                if (portrait) {
                    portraitFrame(artwork, progress?.value ?: 0f)
                } else {
                    val frame = artwork.full.frame
                    if (frame == null || frame.bounds.isEmpty || artwork.sharing || source == null) {
                        alpha = 0f
                        return@graphicsLayer
                    }
                    translationX = frame.bounds.left
                    translationY = frame.bounds.top
                    scaleX = frame.bounds.width / size.width
                    scaleY = frame.bounds.height / size.height
                    alpha = frame.opacity
                    shape = RoundedRectangle((frame.radius / scaleX).toDp())
                    clip = true
                }
            }
    }
    EditorialArtworkTexture(player, source, play, modifier, shade)
}
