package dev.amenhancer.player.sheet

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import com.kyant.shapes.RoundedRectangle
import dev.amenhancer.module.automix.AutoMixCoverDissolve
import dev.amenhancer.module.hook.AutoMixCoverLayer
import dev.amenhancer.player.ArtworkImage
import dev.amenhancer.player.contract.PlayerAutoMix
import kotlinx.coroutines.delay

data class ArtworkFrame(val bounds: Rect, val radius: Float, val shadow: Float = 0f, val opacity: Float = 1f)

internal class ArtworkAnchor {
    private var slot: LayoutCoordinates? = null
    private var local by mutableStateOf(Rect.Zero)
    private var transform by mutableStateOf<((Rect) -> ArtworkFrame)?>(null)
    val baseSize get() = local.size.takeIf { local.isUsable() }
    val frame get() = if (local.isUsable()) transform?.invoke(local) else null

    fun slotModifier() = Modifier.onPlaced { slot = it }

    @Composable
    fun Image(
        modifier: Modifier, artwork: SheetArtwork,
        overlay: (@Composable () -> Unit)? = null, content: (@Composable () -> Unit)? = null,
        placement: (Rect) -> ArtworkFrame,
    ) {
        SideEffect { transform = placement }
        DisposableEffect(this) {
            onDispose {
                local = Rect.Zero
                transform = null
            }
        }
        Box(modifier.onGloballyPositioned { image ->
            // Measure before the endpoint transform, relative to the settled slot. Shell scale cancels.
            local = slot?.takeIf { it.isAttached }?.localBoundingBoxOf(image, clipBounds = false) ?: Rect.Zero
        }) {
            ArtworkLayer(artwork, Modifier.fillMaxSize(), overlay = overlay, content = content) { size ->
                if (artwork.sharing) null else placement(Rect(Offset.Zero, size))
            }
        }
    }
}

internal class SheetArtwork(val sheet: PlayerSheetState) {
    val mini = ArtworkAnchor()
    val full = ArtworkAnchor()
    var cover by mutableStateOf<AutoMixCoverLayer?>(null, neverEqualPolicy())
    var bitmap by mutableStateOf<Bitmap?>(null)
    var track by mutableStateOf<Pair<Long?, String?>?>(null)
    var requiredArtworkQueueId by mutableStateOf<Long?>(null)
    val displayedBitmap get() = bitmap.takeIf { requiredArtworkQueueId == null || track?.first == requiredArtworkQueueId }
    val fullActive by derivedStateOf { playerFullContentActive(sheet.morphProgress) }
    val startFrame get() = sheet.miniArtwork ?: mini.frame?.let {
        it.copy(bounds = it.bounds.translate(sheet.miniContent.topLeft))
    }
    val sharing by derivedStateOf {
        sheet.transitioning && startFrame?.bounds?.isUsable() == true &&
            (sheet.geometry.nativeArtwork != null || full.frame?.bounds?.isUsable() == true)
    }
}

/** One capture and one clock for the sheet, including the shared artwork flight. */
@Composable
internal fun SheetArtwork.MixCover(mix: PlayerAutoMix?, handoff: Long?): Boolean {
    if (mix == null) return false
    val layer = remember(mix.serial) { AutoMixCoverLayer() }
    var finished by remember(layer) { mutableStateOf(false) }
    DisposableEffect(layer) {
        onDispose {
            cover = null
            layer.close()
        }
    }
    val image = bitmap?.takeIf { !it.isRecycled && it.width >= 32 && it.height >= 32 }
    val queueId = track?.first
    // A decoder may update pixels in place. Check the generation at the host sample cadence.
    val generation by remember(mix, image) { derivedStateOf {
        if (mix.sample.handoffMs == null) image?.generationId else null
    } }
    LaunchedEffect(layer, handoff, image, queueId, generation) {
        if (finished) return@LaunchedEffect
        val start = handoff
        if (start == null) {
            if (queueId == mix.leadId) layer.update(image, null, SystemClock.uptimeMillis())
            return@LaunchedEffect
        }
        // Metadata and the full-resolution image may arrive on different host ticks.
        val incoming = image.takeIf { queueId == mix.followId }
        while (layer.update(incoming, start, SystemClock.uptimeMillis())) {
            cover = layer
            val wait = start + AutoMixCoverDissolve.holdMs +
                (if (layer.ready) 0L else AutoMixCoverDissolve.dissolveMs) - SystemClock.uptimeMillis()
            if (wait > 0) delay(wait) else withFrameNanos { }
        }
        cover = null
        layer.close()
        finished = true
    }
    return handoff != null && !finished
}

internal fun playerArtworkOverlaySidePx(fullBaseSize: Size?, host: Rect): Float =
    fullBaseSize?.takeIf { it.width > 0f && it.height > 0f }?.minDimension ?: minOf(host.width, host.height)

internal fun playerArtworkContinuousCornerRadiusPx(end: ArtworkFrame?, overlaySidePx: Float): Float? {
    if (end == null || !end.bounds.isUsable() || overlaySidePx <= 0f) return null
    return (end.radius * overlaySidePx / end.bounds.width).takeIf { it.isFinite() && it > 0f }
}

@Composable
internal fun PlayerSheetArtworkOverlay(artwork: SheetArtwork, portraitHandoff: Boolean, musicVideo: Boolean) {
    val sheet = artwork.sheet
    val chrome = sheet.geometry
    val host = chrome.hostBounds
    val density = LocalDensity.current
    val sidePx = playerArtworkOverlaySidePx(artwork.full.baseSize, host)
    val side = with(density) { sidePx.toDp() }
    val continuousRadiusPx = playerArtworkContinuousCornerRadiusPx(artwork.full.frame, sidePx)
    val staticContinuousShape = remember(continuousRadiusPx, density) {
        continuousRadiusPx?.let { RoundedRectangle(with(density) { it.toDp() }) }
    }
    val pose: (Size) -> ArtworkFrame? = {
        val start = artwork.startFrame
        if (!artwork.sharing || start == null) null
        else playerSharedArtworkFrame(start, artwork.full.frame, sheet.miniMaterial, host, sheet.frame, portraitHandoff)
    }
    Box(Modifier.fillMaxSize().clearAndSetSemantics { }, contentAlignment = AbsoluteAlignment.TopLeft) {
        ArtworkLayer(artwork, Modifier.size(side), nativeClip = true,
            staticContinuousShape = staticContinuousShape, staticContinuousRadiusPx = continuousRadiusPx,
            content = if (musicVideo) {
                {
                    ArtworkImage(artwork.displayedBitmap, Modifier.fillMaxSize().graphicsLayer {
                        // Compensate for the shared layer morphing between a square Mini and the MV rectangle.
                        val bounds = pose(size)?.bounds ?: return@graphicsLayer
                        if (!bounds.isUsable() || size.isEmpty()) return@graphicsLayer
                        val aspectScale = (bounds.width / bounds.height) / (size.width / size.height)
                        scaleX = maxOf(1f, 1f / aspectScale)
                        scaleY = maxOf(1f, aspectScale)
                    })
                }
            } else null, frame = pose)
    }
}

internal fun playerSharedArtworkFrame(
    start: ArtworkFrame, end: ArtworkFrame?, miniMaterial: Rect, host: Rect, frame: PlayerSheetMotionFrame,
    portraitHandoff: Boolean,
): ArtworkFrame {
    val p = frame.morphProgress.coerceIn(0f, 1f)
    val opacity = when {
        portraitHandoff -> 1f - playerBackgroundAlpha(p)
        end != null -> mix(1f, end.opacity.coerceIn(0f, 1f), p)
        else -> start.opacity
    }
    // Keep the measured Mini inset until the full slot is placed.
    if (end == null) return start.copy(
        bounds = start.bounds.translate(frame.bounds.topLeft - miniMaterial.topLeft), opacity = opacity,
    )
    val bounds = playerArtworkRect(start.bounds, end.bounds.translate(host.topLeft), miniMaterial, host, frame)
    return ArtworkFrame(bounds, mix(start.radius, end.radius, p), mix(start.shadow, end.shadow, p), opacity)
}

/** Keep the analytic shadow outside the continuous image clip on both sides of the handoff. */
@Composable
private fun ArtworkLayer(
    artwork: SheetArtwork,
    modifier: Modifier,
    nativeClip: Boolean = false,
    staticContinuousShape: RoundedRectangle? = null,
    staticContinuousRadiusPx: Float? = null,
    overlay: (@Composable () -> Unit)? = null,
    content: (@Composable () -> Unit)? = null,
    frame: (Size) -> ArtworkFrame?,
) {
    Box(modifier.graphicsLayer {
        val pose = frame(size)
        if (pose == null || !pose.bounds.isUsable()) {
            alpha = 0f
            shadowElevation = 0f
            return@graphicsLayer
        }
        transformOrigin = TransformOrigin(0f, 0f)
        translationX = pose.bounds.left
        translationY = pose.bounds.top
        scaleX = pose.bounds.width / size.width
        scaleY = pose.bounds.height / size.height
        alpha = pose.opacity
        val localRadius = pose.radius / scaleX
        shape = RoundedCornerShape(localRadius.toDp())
        clip = if (staticContinuousShape != null && staticContinuousRadiusPx != null) {
            localRadius > staticContinuousRadiusPx + .5f
        } else nativeClip
        shadowElevation = pose.shadow / scaleX
    }) {
        val continuousClip = when {
            staticContinuousShape != null && staticContinuousRadiusPx != null -> Modifier.graphicsLayer {
                val pose = frame(size) ?: return@graphicsLayer
                if (pose.bounds.isUsable()) {
                    shape = staticContinuousShape
                    clip = pose.radius * size.width / pose.bounds.width >= staticContinuousRadiusPx - .5f
                }
            }
            nativeClip -> Modifier
            else -> Modifier.graphicsLayer {
                val pose = frame(size) ?: return@graphicsLayer
                if (pose.bounds.isUsable()) {
                    shape = RoundedRectangle((pose.radius * size.width / pose.bounds.width).toDp())
                    clip = true
                }
            }
        }
        Box(Modifier.fillMaxSize().then(continuousClip)) {
            if (content != null) {
                content()
            } else {
                ArtworkImage(artwork.displayedBitmap, Modifier.fillMaxSize().drawWithContent {
                    drawContent()
                    artwork.cover?.takeIf { it.showing }?.draw(drawContext.canvas.nativeCanvas,
                        0f, 0f, size.width, size.height, 0f)
                })
            }
            overlay?.invoke()
        }
    }
}
