package dev.amenhancer.player

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.util.Log
import android.view.TextureView
import android.view.View
import androidx.annotation.OptIn
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import dev.amenhancer.module.hook.PlaybackEditorialArtwork
import dev.amenhancer.player.contract.PlayerSheetStatus
import kotlin.math.roundToInt

internal data class EditorialArtworkSource(val queueId: Long, val url: String, val portrait: Boolean)

internal fun PlaybackEditorialArtwork.source(queueId: Long, portraitLayout: Boolean): EditorialArtworkSource? {
    val tall = tallUrl
    if (portraitLayout && tall != null) return EditorialArtworkSource(queueId, tall, portrait = true)
    return (squareUrl ?: tall)?.let { EditorialArtworkSource(queueId, it, portrait = false) }
}

internal fun editorialArtworkActive(
    status: PlayerSheetStatus, transitioning: Boolean, visible: Boolean, focused: Boolean, isVideo: Boolean,
    mixing: Boolean,
) = status == PlayerSheetStatus.EXPANDED && !transitioning && visible && focused && !isVideo && !mixing

internal fun editorialCenterCrop(view: Size, videoAspect: Float): Size {
    if (view.isEmpty() || videoAspect <= 0f) return Size(1f, 1f)
    val aspect = view.width / view.height
    return Size(maxOf(1f, videoAspect / aspect), maxOf(1f, aspect / videoAspect))
}

internal data class FrozenPortraitArtwork(val source: EditorialArtworkSource, val bitmap: Bitmap)

/** Main-thread playback owned by the standalone session. Media3 and its surface stay inside :player. */
@OptIn(UnstableApi::class)
class EditorialArtworkPlayer(private val beforePrepare: (queueId: Long, url: String) -> Boolean) {
    private var decoder: ExoPlayer? = null
    private var texture: EditorialTextureView? = null
    internal var failed by mutableStateOf<EditorialArtworkSource?>(null)
        private set
    internal var rendered by mutableStateOf<EditorialArtworkSource?>(null)
        private set
    internal var frozen by mutableStateOf<FrozenPortraitArtwork?>(null)
        private set

    internal fun bind(view: EditorialTextureView) {
        val source = view.source
        if (texture === view || failed == source || !view.isAttachedToWindow || !view.isHardwareAccelerated ||
            !view.isShown || !view.hasWindowFocus() || view.windowVisibility != View.VISIBLE ||
            view.width <= 0 || view.height <= 0) return
        if (activeOwner != null && activeOwner !== this) return
        releaseDecoder()
        if (!beforePrepare(source.queueId, source.url)) return
        runCatching {
            failed = null
            texture = view
            activeOwner = this
            val player = ExoPlayer.Builder(view.context).setLoadControl(
                DefaultLoadControl.Builder().setBufferDurationsMs(1_500, 4_000, 500, 1_000).build(),
            ).build().also { decoder = it }
            player.volume = 0f
            player.repeatMode = Player.REPEAT_MODE_ONE
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                .build()
            player.addListener(object : Player.Listener {
                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    if (decoder === player && videoSize.height > 0)
                        view.setVideoAspect(videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height)
                }

                override fun onRenderedFirstFrame() {
                    if (decoder === player) rendered = source
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (decoder === player) fail(source)
                }
            })
            player.setVideoTextureView(view)
            // The default media source factory recognizes .m3u8 and uses progressive extraction for MP4.
            player.setMediaItem(MediaItem.fromUri(source.url))
            player.playWhenReady = true
            player.prepare()
        }.onFailure { fail(source) }
    }

    private fun fail(source: EditorialArtworkSource) {
        failed = source
        release()
    }

    internal fun unbind(view: EditorialTextureView) {
        if (texture === view) releaseDecoder()
    }

    /** Keep one frame for the portrait shrink while releasing the decoder and its surface. */
    fun pauseForDetail() {
        val view = texture ?: return
        val source = view.source
        val frame = if (source.portrait && rendered == source) view.capture() else null
        releaseDecoder()
        frozen = frame?.let { FrozenPortraitArtwork(source, it) }
    }

    internal fun clearFrozen() { frozen = null }

    fun release() {
        releaseDecoder()
        clearFrozen()
    }

    private fun releaseDecoder() {
        val player = decoder
        val view = texture
        decoder = null
        texture = null
        rendered = null
        if (activeOwner === this) activeOwner = null
        if (player != null) runCatching {
            try { player.clearVideoTextureView(view) } finally { player.release() }
        }.onFailure { Log.w("EditorialArtwork", "Editorial Video release failed", it) }
    }

    private companion object {
        var activeOwner: EditorialArtworkPlayer? = null
    }
}

internal class EditorialTextureView(
    context: Context, private val playback: EditorialArtworkPlayer, val source: EditorialArtworkSource,
) : TextureView(context) {
    private val crop = Matrix()
    private var aspect = 0f

    init { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        playback.bind(this)
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (hasWindowFocus) playback.bind(this) else playback.unbind(this)
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible) playback.bind(this) else playback.unbind(this)
    }

    override fun onDetachedFromWindow() {
        playback.unbind(this)
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        applyCrop()
        if (w > 0 && h > 0) playback.bind(this) else playback.unbind(this)
    }

    fun setVideoAspect(aspect: Float) {
        this.aspect = aspect
        applyCrop()
    }

    private fun applyCrop() {
        val scale = editorialCenterCrop(Size(width.toFloat(), height.toFloat()), aspect)
        crop.setScale(scale.width, scale.height, width / 2f, height / 2f)
        setTransform(crop)
    }

    fun capture(): Bitmap? = runCatching {
        if (!isAvailable || width <= 0 || height <= 0) return null
        val w = minOf(width, 540)
        getBitmap(w, (height * w.toFloat() / width).roundToInt().coerceAtLeast(1))
    }.getOrNull()
}

// Keep TextureView in the hardware display list so Android can create the surface before the fade.
internal const val EditorialTextureMinAlpha = 1f / 255f

@Composable
internal fun EditorialArtworkTexture(
    playback: EditorialArtworkPlayer, source: EditorialArtworkSource, modifier: Modifier,
) {
    if (playback.failed == source) return
    key(playback, source) {
        AndroidView(
            factory = { EditorialTextureView(it, playback, source) },
            update = playback::bind,
            onRelease = playback::unbind,
            modifier = modifier,
        )
    }
}

@Composable
internal fun EditorialSquareArtwork(playback: EditorialArtworkPlayer, source: EditorialArtworkSource, modifier: Modifier) {
    val ready = playback.rendered == source
    val fade by animateFloatAsState(if (ready) 1f else 0f, tween(300))
    EditorialArtworkTexture(playback, source, modifier.graphicsLayer {
        alpha = if (playback.rendered == source) fade.coerceAtLeast(EditorialTextureMinAlpha) else EditorialTextureMinAlpha
    })
}
