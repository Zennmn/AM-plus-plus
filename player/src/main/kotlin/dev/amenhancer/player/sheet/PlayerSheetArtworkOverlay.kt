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
import androidx.compose.ui.graphics.toAndroidRectF
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Constraints
import com.kyant.shapes.RoundedRectangle
import dev.amenhancer.module.automix.AutoMixCoverDissolve
import dev.amenhancer.module.hook.AutoMixCoverLayer
import dev.amenhancer.player.ArtworkImage
import dev.amenhancer.player.OutgoingArtwork
import dev.amenhancer.player.WholeArtwork
import dev.amenhancer.player.artworkCardSize
import dev.amenhancer.player.cardAspect
import dev.amenhancer.player.cornerRadius
import dev.amenhancer.player.fitMiniArtwork
import dev.amenhancer.player.contract.PlayerAutoMix
import kotlin.math.abs
import kotlin.math.roundToInt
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
        content: (@Composable () -> Unit)? = null,
        musicVideo: Boolean = false,
        aspect: () -> Float = { 1f },
        placement: (Rect) -> ArtworkFrame,
    ) {
        SideEffect { transform = placement }
        DisposableEffect(this) {
            onDispose {
                local = Rect.Zero
                transform = null
            }
        }
        val slotSize = remember { object { var value = Size.Zero } }
        Box(modifier.onGloballyPositioned { image ->
            // Measure before the endpoint transform, relative to the settled slot. Shell scale cancels.
            local = slot?.takeIf { it.isAttached }?.localBoundingBoxOf(image, clipBounds = false) ?: Rect.Zero
        }) {
            val pose: (Size) -> ArtworkFrame? = { size ->
                if (artwork.sharing) null else placement(Rect(Offset.Zero, if (musicVideo) size else slotSize.value))
            }
            val picture: @Composable () -> Unit = content ?: { CoverImage(artwork) }
            val layerModifier = if (musicVideo) Modifier.fillMaxSize() else Modifier.fillMaxSize().layout { measurable, constraints ->
                val w = constraints.maxWidth
                val h = constraints.maxHeight
                slotSize.value = Size(w.toFloat(), h.toFloat())
                val card = artworkCardSize(minOf(w, h).toFloat(), aspect())
                val child = measurable.measure(Constraints.fixed(
                    card.width.roundToInt().coerceAtLeast(1),
                    card.height.roundToInt().coerceAtLeast(1),
                ))
                layout(w, h) { child.place(0, 0) }
            }
            ArtworkLayer(layerModifier, frame = pose, content = picture)
        }
    }
}

internal class SheetArtwork(
    val sheet: PlayerSheetState,
    private val trim: State<Boolean> = mutableStateOf(false),
    private val nativeMiniAspect: State<Float?> = mutableStateOf(null),
) {
    val trimBlackBars get() = trim.value
    var content by mutableStateOf(WholeArtwork)
    val region get() = if (trimBlackBars && displayedBitmap != null) content else WholeArtwork
    val mini = ArtworkAnchor()
    val full = ArtworkAnchor()
    var cover by mutableStateOf<AutoMixCoverLayer?>(null, neverEqualPolicy())
    var heldAspect by mutableStateOf<Float?>(null)
    var bitmap by mutableStateOf<Bitmap?>(null)
    var track by mutableStateOf<Pair<Long?, String?>?>(null)
    var requiredArtworkQueueId by mutableStateOf<Long?>(null)
    val displayedBitmap get() = bitmap.takeIf { requiredArtworkQueueId == null || track?.first == requiredArtworkQueueId }
    val fullActive by derivedStateOf { playerFullContentActive(sheet.morphProgress) }
    val miniAspect get() = nativeMiniAspect.value ?: displayedBitmap.cardAspect(region)
    // The native measurement is the whole slot. Compose already fitted its local anchor.
    val startFrame get() = sheet.miniArtwork?.fitMiniArtwork(miniAspect) ?: mini.frame?.let {
        it.copy(bounds = it.bounds.translate(sheet.miniContent.topLeft))
    }
    val sharing by derivedStateOf {
        sheet.transitioning && startFrame?.bounds?.isUsable() == true &&
            (sheet.geometry.nativeArtwork != null || full.frame?.bounds?.isUsable() == true)
    }
}

/** One capture and one clock for the sheet, including the shared artwork flight. */
@Composable
internal fun SheetArtwork.MixCover(mix: PlayerAutoMix?, handoff: Long?, outgoing: OutgoingArtwork?): Boolean {
    if (mix == null) return false
    val layer = remember(mix.serial) { AutoMixCoverLayer() }
    var finished by remember(layer) { mutableStateOf(false) }
    DisposableEffect(layer) {
        onDispose {
            cover = null
            heldAspect = null
            layer.close()
        }
    }
    val image = bitmap?.takeIf { !it.isRecycled && it.width >= 32 && it.height >= 32 }
    val queueId = track?.first
    // A decoder may update pixels in place. Check the generation at the host sample cadence.
    val generation by remember(mix, image) { derivedStateOf {
        if (mix.sample.handoffMs == null) image?.generationId else null
    } }
    val crop = if (handoff == null) region else outgoing?.content ?: WholeArtwork
    LaunchedEffect(layer, handoff, image, queueId, generation, crop) {
        if (finished) return@LaunchedEffect
        val start = handoff
        if (start == null) {
            if (queueId == mix.leadId) {
                layer.update(image, null, SystemClock.uptimeMillis(), crop.toAndroidRectF())
            }
            return@LaunchedEffect
        }
        // Metadata and the full-resolution image may arrive on different host ticks.
        val incoming = image.takeIf { queueId == mix.followId }
        val leadAspect = outgoing?.image.cardAspect(crop)
        val source = crop.toAndroidRectF()
        while (layer.update(incoming, start, SystemClock.uptimeMillis(), source)) {
            cover = layer
            val wait = start + AutoMixCoverDissolve.holdMs +
                (if (layer.ready) 0L else AutoMixCoverDissolve.dissolveMs) - SystemClock.uptimeMillis()
            heldAspect = leadAspect.takeIf { !layer.ready || wait > 0L }
            if (wait > 0) delay(wait) else withFrameNanos { }
        }
        cover = null
        heldAspect = null
        layer.close()
        finished = true
    }
    return handoff != null && !finished
}

internal fun playerArtworkOverlaySidePx(fullBaseSize: Size?, host: Rect): Float =
    fullBaseSize?.takeIf { it.width > 0f && it.height > 0f }?.minDimension ?: minOf(host.width, host.height)

internal fun playerArtworkContinuousCornerRadiusPx(end: ArtworkFrame?, overlaySidePx: Float): Float? {
    if (end == null || !end.bounds.isUsable() || overlaySidePx <= 0f) return null
    return (end.cornerRadius() * overlaySidePx / end.bounds.size.maxDimension).takeIf { it.isFinite() && it > 0f }
}

@Composable
internal fun PlayerSheetArtworkOverlay(artwork: SheetArtwork, portraitHandoff: Boolean, musicVideo: Boolean) {
    val sheet = artwork.sheet
    val host = sheet.geometry.hostBounds
    val pose: (Size) -> ArtworkFrame? = {
        val start = artwork.startFrame
        if (!artwork.sharing || start == null) null
        else playerSharedArtworkFrame(start, artwork.full.frame, sheet.miniMaterial, host, sheet.frame, portraitHandoff)
    }
    val density = LocalDensity.current
    val sidePx = playerArtworkOverlaySidePx(artwork.full.baseSize, host)
    val cardSize = if (musicVideo) Size(sidePx, sidePx) else {
        val cardAspect = artwork.full.frame?.bounds?.takeIf { it.isUsable() && !portraitHandoff }?.let { it.width / it.height }
            ?: artwork.miniAspect
        artworkCardSize(sidePx, cardAspect)
    }
    val continuousRadiusPx = playerArtworkContinuousCornerRadiusPx(artwork.full.frame, cardSize.maxDimension)
    val staticContinuousShape = remember(continuousRadiusPx, density) {
        continuousRadiusPx?.let { RoundedRectangle(with(density) { it.toDp() }) }
    }
    Box(Modifier.fillMaxSize().clearAndSetSemantics { }, contentAlignment = AbsoluteAlignment.TopLeft) {
        ArtworkLayer(
            Modifier.size(with(density) { cardSize.width.toDp() }, with(density) { cardSize.height.toDp() }),
            nativeClip = true,
            staticContinuousShape = staticContinuousShape,
            staticContinuousRadiusPx = continuousRadiusPx,
            frame = pose,
        ) {
            if (musicVideo) {
                ArtworkImage(artwork.displayedBitmap, Modifier.fillMaxSize().graphicsLayer {
                    // Compensate for the shared layer morphing between a square Mini and the MV rectangle.
                    val bounds = pose(size)?.bounds ?: return@graphicsLayer
                    if (!bounds.isUsable() || size.isEmpty()) return@graphicsLayer
                    val aspectScale = (bounds.width / bounds.height) / (size.width / size.height)
                    scaleX = maxOf(1f, 1f / aspectScale)
                    scaleY = maxOf(1f, aspectScale)
                })
            } else {
                CoverImage(artwork)
            }
        }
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

private class ArtworkShapeCache {
    var radius = Float.NaN
    var analytic: RoundedCornerShape? = null
    var continuous: RoundedRectangle? = null

    fun ensure(localRadius: Float, toDp: (Float) -> androidx.compose.ui.unit.Dp) {
        if (analytic != null && abs(localRadius - radius) <= .01f) return
        val dp = toDp(localRadius)
        radius = localRadius
        analytic = RoundedCornerShape(dp)
        continuous = RoundedRectangle(dp)
    }
}

/** Keep the analytic shadow outside the continuous image clip and avoid relayout during scaling. */
@Composable
private fun ArtworkLayer(
    modifier: Modifier,
    nativeClip: Boolean = false,
    staticContinuousShape: RoundedRectangle? = null,
    staticContinuousRadiusPx: Float? = null,
    frame: (Size) -> ArtworkFrame?,
    content: @Composable () -> Unit,
) {
    val shapes = remember { ArtworkShapeCache() }
    Box(modifier.graphicsLayer {
        val pose = frame(size)
        if (pose == null || !pose.bounds.isUsable() || size.width <= 0f || size.height <= 0f) {
            alpha = 0f
            shadowElevation = 0f
            return@graphicsLayer
        }
        transformOrigin = TransformOrigin(0f, 0f)
        translationX = pose.bounds.left
        translationY = pose.bounds.top
        scaleX = if (abs(pose.bounds.width - size.width) <= .5f) 1f else pose.bounds.width / size.width
        scaleY = if (abs(pose.bounds.height - size.height) <= .5f) 1f else pose.bounds.height / size.height
        alpha = pose.opacity
        val scale = minOf(scaleX, scaleY).coerceAtLeast(.0001f)
        val localRadius = pose.cornerRadius() / scale
        shapes.ensure(localRadius) { it.toDp() }
        shape = checkNotNull(shapes.analytic)
        clip = if (staticContinuousShape != null && staticContinuousRadiusPx != null) {
            localRadius > staticContinuousRadiusPx + .5f
        } else nativeClip
        shadowElevation = pose.shadow / scale
    }) {
        val continuousClip = when {
            staticContinuousShape != null && staticContinuousRadiusPx != null -> Modifier.graphicsLayer {
                val pose = frame(size) ?: return@graphicsLayer
                if (pose.bounds.isUsable() && size.width > 0f && size.height > 0f) {
                    val scale = minOf(pose.bounds.width / size.width, pose.bounds.height / size.height).coerceAtLeast(.0001f)
                    shape = staticContinuousShape
                    clip = pose.cornerRadius() / scale >= staticContinuousRadiusPx - .5f
                }
            }
            nativeClip -> Modifier
            else -> Modifier.graphicsLayer {
                val pose = frame(size) ?: return@graphicsLayer
                if (pose.bounds.isUsable() && size.width > 0f && size.height > 0f) {
                    val scale = minOf(pose.bounds.width / size.width, pose.bounds.height / size.height).coerceAtLeast(.0001f)
                    shapes.ensure(pose.cornerRadius() / scale) { it.toDp() }
                    shape = checkNotNull(shapes.continuous)
                    clip = true
                }
            }
        }
        Box(Modifier.fillMaxSize().then(continuousClip)) { content() }
    }
}

@Composable
private fun CoverImage(artwork: SheetArtwork) {
    ArtworkImage(artwork.displayedBitmap, Modifier.fillMaxSize().drawWithContent {
        drawContent()
        artwork.cover?.takeIf { it.showing }?.draw(drawContext.canvas.nativeCanvas,
            0f, 0f, size.width, size.height, 0f)
    }, artwork.region)
}
