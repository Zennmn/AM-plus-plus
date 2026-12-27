package dev.amenhancer.player

import android.content.Context
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.SurfaceTexture
import android.view.TextureView
import android.view.View
import android.view.ViewOutlineProvider
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.amenhancer.module.i18n.ModuleText.PLAYER_VIDEO_FULL_SCREEN
import dev.amenhancer.player.contract.PlayerSheetStatus
import dev.amenhancer.player.sheet.ArtworkFrame
import dev.amenhancer.player.sheet.mix

private const val DefaultAspect = 16f / 9f
private val CardRadius = 12.dp

private fun musicVideoAspect(ratio: Float?) = ratio?.takeIf { it.isFinite() && it > 0f } ?: DefaultAspect

private fun fitVideo(slot: Size, aspect: Float) =
    Size(minOf(slot.width, slot.height * aspect), minOf(slot.height, slot.width / aspect))

internal fun musicVideoCardSize(slot: Size, ratio: Float?): Size =
    fitVideo(slot, musicVideoAspect(ratio).coerceIn(.75f, 2.4f))

internal fun musicVideoTextureScale(view: Size, ratio: Float?): Size {
    if (view.isEmpty()) return Size(1f, 1f)
    val fitted = fitVideo(view, musicVideoAspect(ratio))
    return Size(fitted.width / view.width, fitted.height / view.height)
}

internal fun musicVideoCardBounds(base: Rect, headerSide: Float, shift: Offset, entry: Float): Rect {
    if (base.isEmpty || entry == 0f) return base
    val scale = mix(1f, headerSide / base.size.maxDimension, entry)
    val size = base.size * scale
    val center = base.center + shift * entry
    return Rect(center - Offset(size.width / 2, size.height / 2), size)
}

internal fun musicVideoFullScreenAlpha(entry: Float): Float = (1f - entry * 2f).coerceIn(0f, 1f)

@Composable
internal fun PlayerUi.MusicVideoCover(
    modifier: Modifier, entry: State<Float>?, shiftX: Dp, shiftY: Dp, header: Dp, queue: QueuePosition?,
) {
    val density = LocalDensity.current
    val ratio = state.videoAspectRatio
    BoxWithConstraints(modifier) {
        val card = musicVideoCardSize(Size(maxWidth.value, maxHeight.value), ratio)
        artwork.full.Image(Modifier.align(Alignment.Center).size(card.width.dp, card.height.dp),
            artwork, content = { MusicVideoPicture(entry) }, musicVideo = true) { base ->
            val progress = (entry?.value ?: 0f).coerceIn(0f, 1f)
            with(density) {
                val bounds = musicVideoCardBounds(base, header.toPx(), Offset(shiftX.toPx(),
                    shiftY.toPx() + (queue?.offset ?: 0f)), progress)
                ArtworkFrame(bounds, mix(CardRadius.toPx(), 8.dp.toPx(), progress),
                    18.dp.toPx() * (1f - progress), mix(1f, queue?.opacity ?: 1f, progress))
            }
        }
    }
}

@Composable
private fun PlayerUi.MusicVideoPicture(entry: State<Float>?) {
    val track = state.currentQueueId to state.mediaId
    var frameReady by remember(track) { mutableStateOf(false) }
    val onFrame by rememberUpdatedState<(Boolean) -> Unit>({ frameReady = it })
    val onTexture by rememberUpdatedState(actions::musicVideoTextureChanged)
    val radius = with(LocalDensity.current) { CardRadius.toPx() }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = { MusicVideoTextureView(it, radius, { texture, available -> onTexture(texture, available) },
                { ready -> onFrame(ready) }) },
            modifier = Modifier.fillMaxSize(),
            update = { it.update(track, state.videoAspectRatio) },
            onRelease = MusicVideoTextureView::dispose,
        )
        val poster = artwork.bitmap.takeIf { artwork.track == track }
        if (!frameReady && poster != null && !poster.isRecycled) {
            Image(poster.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        }
        if (artwork.sheet.status == PlayerSheetStatus.EXPANDED &&
            musicVideoFullScreenAlpha(entry?.value ?: 0f) > 0f) {
            FullScreenButton(Modifier.align(AbsoluteAlignment.TopLeft), entry)
        }
    }
}

@Composable
private fun PlayerUi.FullScreenButton(modifier: Modifier, entry: State<Float>?) {
    val onTouch by rememberUpdatedState(onChildTouch)
    val enabled = controlsActive && (entry == null || detail == null)
    val label = text(PLAYER_VIDEO_FULL_SCREEN)
    Box(
        modifier.size(48.dp).graphicsLayer {
            alpha = musicVideoFullScreenAlpha(entry?.value ?: 0f)
        }.semantics { contentDescription = label }.pointerInput(enabled) {
            if (!enabled) return@pointerInput
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false)
                onTouch(true)
                try { waitForUpOrCancellation() } finally { onTouch(false) }
            }
        }.playerClick(enabled, actions::launchMusicVideoFullScreen),
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(34.dp).background(Color.Black.copy(alpha = .58f), RoundedCornerShape(8.dp)),
            contentAlignment = Alignment.Center) {
            Icon(Glyph.FullScreen, Modifier.size(20.dp), Color.White)
        }
    }
}

private class MusicVideoTextureView(
    context: Context,
    radius: Float,
    private val onTexture: (SurfaceTexture, Boolean) -> Unit,
    private val onFrame: (Boolean) -> Unit,
) : TextureView(context), TextureView.SurfaceTextureListener {
    private val videoTransform = Matrix()
    private var ratio: Float? = null
    private var track: Pair<Long?, String?>? = null
    private var frameReady = false

    init {
        isOpaque = false
        surfaceTextureListener = this
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radius)
            }
        }
    }

    fun update(track: Pair<Long?, String?>, ratio: Float?) {
        if (this.track != track) {
            this.track = track
            frameReady = false
        }
        if (this.ratio != ratio) {
            this.ratio = ratio
            applyVideoTransform()
        }
    }

    private fun applyVideoTransform() {
        val scale = musicVideoTextureScale(Size(width.toFloat(), height.toFloat()), ratio)
        videoTransform.setScale(scale.width, scale.height, width / 2f, height / 2f)
        setTransform(videoTransform)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        applyVideoTransform()
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        frameReady = false
        onFrame(false)
        onTexture(surface, true)
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
        if (!frameReady && surface.timestamp != 0L) {
            frameReady = true
            onFrame(true)
        }
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        onTexture(surface, false)
        onFrame(false)
        return true
    }

    fun dispose() {
        surfaceTexture?.let { onTexture(it, false) }
        surfaceTextureListener = null
    }
}
