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
import dev.amenhancer.player.portraitArtworkBounds
import dev.amenhancer.player.contract.PlayerAutoMix
import kotlinx.coroutines.delay

data class ArtworkFrame(
    val bounds: Rect, val radius: Float, val shadow: Float = 0f, val opacity: Float = 1f,
    val portraitBounds: Rect? = null,
)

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
        overlay: (@Composable () -> Unit)? = null, placement: (Rect) -> ArtworkFrame,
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
            ArtworkLayer(artwork, Modifier.fillMaxSize(), overlay = overlay) { size ->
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
    var portraitProgress by mutableStateOf<State<Float>?>(null)
    private var frozenPortrait by mutableStateOf<ArtworkFrame?>(null)
    val portraitFrame: ArtworkFrame? by derivedStateOf(structuralEqualityPolicy()) {
        val progress = portraitProgress ?: return@derivedStateOf null
        frozenPortrait?.let { return@derivedStateOf it }
        val p = progress.value
        if (p >= 1f) return@derivedStateOf null
        val viewport = sheet.geometry.hostBounds.size
        val target = full.frame ?: ArtworkFrame(Rect(Offset.Zero, viewport), 0f, opacity = 0f)
        target.copy(portraitBounds = portraitArtworkBounds(viewport, target.bounds, p))
    }
    val targetFrame get() = portraitFrame ?: full.frame

    fun freezePortrait() { frozenPortrait = portraitFrame }
    fun resetPortrait() { frozenPortrait = null }

    val fullActive by derivedStateOf { playerFullContentActive(sheet.morphProgress) }
    val startFrame get() = sheet.miniArtwork ?: mini.frame?.let {
        it.copy(bounds = it.bounds.translate(sheet.miniContent.topLeft))
    }
    val sharing by derivedStateOf {
        sheet.transitioning && startFrame?.bounds?.isUsable() == true &&
            (sheet.geometry.nativeArtwork != null || targetFrame?.bounds?.isUsable() == true)
    }
}

/** One capture and one clock for the sheet, including the shared artwork flight. */
@Composable
internal fun SheetArtwork.MixCover(mix: PlayerAutoMix?) {
    if (mix == null) return
    val layer = remember(mix.serial) { AutoMixCoverLayer() }
    DisposableEffect(layer) {
        onDispose {
            cover = null
            layer.close()
        }
    }
    val handoff by remember(mix) { derivedStateOf { mix.sample.handoffMs } }
    val image = bitmap?.takeIf { !it.isRecycled && it.width >= 32 && it.height >= 32 }
    val queueId = track?.first
    // A decoder may update pixels in place. Check the generation at the host sample cadence.
    val generation by remember(mix, image) { derivedStateOf {
        if (mix.sample.handoffMs == null) image?.generationId else null
    } }
    LaunchedEffect(layer, handoff, image, queueId, generation) {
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
    }
}

internal fun playerArtworkOverlaySidePx(fullBaseSize: Size?, host: Rect): Float =
    fullBaseSize?.takeIf { it.width > 0f && it.height > 0f }?.minDimension ?: minOf(host.width, host.height)

internal fun playerArtworkContinuousCornerRadiusPx(end: ArtworkFrame?, overlaySidePx: Float): Float? {
    if (end == null || !end.bounds.isUsable() || overlaySidePx <= 0f) return null
    return (end.radius * overlaySidePx / end.bounds.width).takeIf { it.isFinite() && it > 0f }
}

@Composable
internal fun PlayerSheetArtworkOverlay(artwork: SheetArtwork) {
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
    val nativeCover = chrome.miniArtworkRecording.takeIf { sheet.portraitTransition }
    Box(Modifier.fillMaxSize().clearAndSetSemantics { }, contentAlignment = AbsoluteAlignment.TopLeft) {
        ArtworkLayer(artwork, Modifier.size(side), nativeClip = true,
            staticContinuousShape = staticContinuousShape, staticContinuousRadiusPx = continuousRadiusPx,
            overlay = if (nativeCover != null) {
                {
                    Box(Modifier.fillMaxSize().graphicsLayer {
                        alpha = 1f - playerPortraitReveal(sheet.morphProgress)
                    }.nativeMini(nativeCover))
                }
            } else null,
        ) {
            val start = artwork.startFrame
            if (!artwork.sharing || start == null) return@ArtworkLayer null
            val frame = sheet.frame
            // Keep the native cover opaque and attached to the shell until the full slot is placed.
            val end = artwork.targetFrame ?: return@ArtworkLayer start.copy(bounds = start.bounds.translate(
                frame.bounds.topLeft - sheet.miniMaterial.topLeft))
            val p = frame.morphProgress.coerceIn(0f, 1f)
            val card = end.bounds.translate(host.topLeft)
            val portrait = sheet.targetPortrait
            val rect = if (portrait != null) {
                val target = playerPortraitCardTarget(portrait, card, end.opacity, p)
                sheet.movingArtwork(target, start.bounds).translate(host.topLeft + sheet.motionOffset)
            } else playerArtworkRect(start.bounds, card, sheet.miniMaterial, host, frame)
            val reveal = if (portrait != null) playerPortraitReveal(p) else p
            ArtworkFrame(rect, mix(start.radius, end.radius, p), mix(start.shadow, end.shadow, p),
                playerArtworkOpacity(end.opacity, reveal))
        }
    }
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
            ArtworkImage(artwork.bitmap, Modifier.fillMaxSize().drawWithContent {
                drawContent()
                artwork.cover?.takeIf { it.showing }?.draw(drawContext.canvas.nativeCanvas,
                    0f, 0f, size.width, size.height, 0f)
            })
            overlay?.invoke()
        }
    }
}
