package dev.amenhancer.player

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.TextureView
import android.view.View
import androidx.annotation.OptIn
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import dev.amenhancer.module.hook.PlaybackEditorialArtwork
import dev.amenhancer.player.contract.PlayerDetail
import dev.amenhancer.player.contract.PlayerSheetStatus
import kotlin.math.roundToInt

internal data class EditorialArtworkSource(val queueId: Long, val url: String, val portrait: Boolean)

internal fun PlaybackEditorialArtwork.source(queueId: Long, portraitLayout: Boolean): EditorialArtworkSource? {
    val tall = tallUrl
    if (portraitLayout && tall != null) return EditorialArtworkSource(queueId, tall, portrait = true)
    return (squareUrl ?: tall)?.let { EditorialArtworkSource(queueId, it, portrait = false) }
}

internal enum class EditorialArtworkTarget { Released, Paused, Playing }

internal fun editorialArtworkTarget(
    status: PlayerSheetStatus, transitioning: Boolean, visible: Boolean, focused: Boolean, isVideo: Boolean,
    layout: PlayerLayout, detail: PlayerDetail?,
) = when {
    !visible || isVideo -> EditorialArtworkTarget.Released
    status == PlayerSheetStatus.EXPANDED && !transitioning && focused &&
        (layout != PlayerLayout.Portrait || detail == null) -> EditorialArtworkTarget.Playing
    else -> EditorialArtworkTarget.Paused
}

internal fun editorialCenterCrop(view: Size, videoAspect: Float): Size {
    if (view.isEmpty() || videoAspect <= 0f) return Size(1f, 1f)
    val aspect = view.width / view.height
    return Size(maxOf(1f, videoAspect / aspect), maxOf(1f, aspect / videoAspect))
}

/** A new output needs a frame of its own. The reveal belongs to the source across rebinds. */
internal class EditorialArtworkVisit(val source: EditorialArtworkSource) {
    private var prepareRequested = false
    private var attempted = false
    private var retriedOnBind = false
    private var retriedOnOpen = false
    var failed by mutableStateOf(false)
        private set
    var prepareDenied by mutableStateOf(false)
    var revealed by mutableStateOf(false)
        private set
    var outputReady by mutableStateOf(false)
        private set
    var still by mutableStateOf<Bitmap?>(null)
        private set

    fun captureStill(capture: () -> Bitmap?) {
        if (outputReady && still == null) still = capture()
    }

    fun canPresent(mounted: Boolean, deferColdMount: Boolean) = mounted || revealed || !deferColdMount

    fun requestPrepare(allowed: Boolean, opening: Boolean = false, binding: Boolean = false): Boolean {
        if (!allowed || prepareRequested) return false
        if (attempted) {
            when {
                opening && !retriedOnOpen -> retriedOnOpen = true
                binding && !failed && !retriedOnBind -> retriedOnBind = true
                else -> return false
            }
        }
        failed = false
        prepareDenied = false
        prepareRequested = true
        return true
    }

    fun beginPrepare() {
        prepareRequested = false
        attempted = true
    }

    fun fail() {
        still = null
        failed = true
    }

    fun firstFrame() {
        revealed = true
        outputReady = true
    }

    fun detachOutput() { outputReady = false }
}

/** Main-thread playback owned by the standalone session. Media3 and its surface stay inside :player. */
@OptIn(UnstableApi::class)
class EditorialArtworkPlayer(
    private val context: Context,
    private val beforePrepare: (queueId: Long, url: String) -> Boolean,
    private val canPlay: () -> Boolean,
) {
    private val main = Handler(Looper.getMainLooper())
    private var decoder: ExoPlayer? = null
    private var texture: EditorialTextureView? = null
    private var aspect = 0f
    private var visit by mutableStateOf<EditorialArtworkVisit?>(null)
    private val prepare = Runnable(::prepareSource)
    private val cacheFrame = Runnable {
        val view = texture ?: return@Runnable
        // The still is read back once at rest, never in the glass motion callback.
        if (canPlay()) captureStill(view)
    }
    internal fun visitFor(source: EditorialArtworkSource): EditorialArtworkVisit? =
        visit?.takeIf { it.source == source && !it.failed }

    internal fun unavailableForHandoff(source: EditorialArtworkSource, expired: Boolean): Boolean =
        visit?.let { it.source == source && (it.failed || expired && it.prepareDenied) } == true

    fun warm(
        queueId: Long?, artwork: PlaybackEditorialArtwork?, portrait: Boolean, prepareNow: Boolean,
        opening: Boolean = false,
    ) {
        val source = queueId?.let { artwork?.source(it, portrait) }
        if (visit?.source != source) {
            release()
            visit = source?.let(::EditorialArtworkVisit)
        }
        if (visit?.requestPrepare(prepareNow && decoder == null, opening) == true) main.post(prepare)
    }

    private fun prepareSource() {
        val current = visit ?: return
        current.beginPrepare()
        val source = current.source
        if (decoder != null || current.failed) return
        runCatching {
            if (activeOwner != null && activeOwner !== this || !beforePrepare(source.queueId, source.url)) {
                // The view may have bound before the posted warm-up reached the native registry.
                if (current.requestPrepare(texture?.canShow() == true, binding = true)) main.postDelayed(prepare, 150)
                else current.prepareDenied = true
                return
            }
            activeOwner = this
            val app = context.applicationContext
            val dataSources = DataSource.Factory { EditorialVideoCache.factory(app).createDataSource() }
            val player = ExoPlayer.Builder(context)
                .setMediaSourceFactory(DefaultMediaSourceFactory(dataSources))
                .setLoadControl(DefaultLoadControl.Builder().setBufferDurationsMs(1_500, 4_000, 500, 1_000).build())
                .build().also { decoder = it }
            player.volume = 0f
            player.repeatMode = Player.REPEAT_MODE_ONE
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                .build()
            player.addListener(object : Player.Listener {
                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    if (decoder !== player || videoSize.height <= 0) return
                    aspect = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
                    texture?.setVideoAspect(aspect)
                }

                override fun onRenderedFirstFrame() {
                    val view = texture ?: return
                    if (decoder !== player) return
                    current.firstFrame()
                    cacheWhenPlaying(view, current)
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (decoder === player) fail(error)
                }
            })
            // The default media source factory recognizes .m3u8 and uses progressive extraction for MP4.
            player.setMediaItem(MediaItem.fromUri(source.url))
            player.playWhenReady = false
            player.prepare()
            val waiting = texture
            texture = null
            waiting?.let(::bind)
        }.onFailure(::fail)
    }

    private fun fail(error: Throwable) {
        Log.w("EditorialArtwork", "Editorial video playback failed", error)
        releaseDecoder()
        visit?.fail()
    }

    internal fun bind(view: EditorialTextureView) {
        val current = visitFor(view.source) ?: return
        if (!view.canShow()) return
        if (current.requestPrepare(decoder == null, binding = true)) main.post(prepare)
        runCatching {
            if (texture !== view) {
                texture?.let(::unbind)
                texture = view
                view.setVideoAspect(aspect)
                decoder?.setVideoTextureView(view)
            }
            if (view.wantsPlayback && canPlay()) {
                if (decoder?.playWhenReady == false) decoder?.play()
                cacheWhenPlaying(view, current)
            } else pause()
        }.onFailure(::fail)
    }

    private fun cacheWhenPlaying(view: EditorialTextureView, current: EditorialArtworkVisit) {
        if (view.wantsPlayback && canPlay() && current.outputReady && current.still == null) {
            view.removeCallbacks(cacheFrame)
            view.postOnAnimation(cacheFrame)
        }
    }

    internal fun unbind(view: EditorialTextureView) {
        if (texture !== view) return
        pause()
        view.removeCallbacks(cacheFrame)
        texture = null
        visit?.detachOutput()
        runCatching { decoder?.clearVideoTextureView(view) }.onFailure(::fail)
    }

    internal fun pause(view: EditorialTextureView) {
        if (texture === view) pause()
    }

    fun pause() {
        if (decoder?.playWhenReady == true) decoder?.pause()
    }

    fun pauseForDetail() {
        // PortraitArtwork keeps the paused texture through the flight, with its still/preview underneath.
        texture?.removeCallbacks(cacheFrame)
        pause()
    }

    fun captureForHandoff(leadId: Long?) {
        val view = texture ?: return
        if (view.source.queueId == leadId) captureStill(view)
    }

    private fun captureStill(view: EditorialTextureView) {
        visitFor(view.source)?.captureStill { if (view.canShow()) view.capture() else null }
    }

    fun release() {
        main.removeCallbacks(prepare)
        releaseDecoder()
        visit = null
    }

    private fun releaseDecoder() {
        val player = decoder
        val view = texture
        view?.removeCallbacks(cacheFrame)
        decoder = null
        texture = null
        aspect = 0f
        visit?.detachOutput()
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
    var wantsPlayback = false
        private set

    init { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }

    fun showPlayback(present: Boolean, play: Boolean) {
        wantsPlayback = play
        visibility = if (present) View.VISIBLE else View.INVISIBLE
        if (present) playback.bind(this) else playback.pause(this)
    }

    fun canShow(): Boolean = isAttachedToWindow && isHardwareAccelerated && isShown &&
        hasWindowFocus() && windowVisibility == View.VISIBLE && width > 0 && height > 0

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        playback.bind(this)
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (hasWindowFocus) playback.bind(this) else playback.pause(this)
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible) playback.bind(this) else playback.pause(this)
    }

    override fun onDetachedFromWindow() {
        playback.unbind(this)
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        applyCrop()
        if (w > 0 && h > 0) playback.bind(this) else playback.pause(this)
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
    playback: EditorialArtworkPlayer, source: EditorialArtworkSource, play: Boolean, modifier: Modifier,
    present: Boolean = play, fadeFirstFrame: Boolean = true, deferColdMount: Boolean = false,
) {
    val current = playback.visitFor(source) ?: return
    key(playback, source) {
        // Presentation can start on a paused frame. Playback follows the settled sheet independently.
        var mounted by remember { mutableStateOf(false) }
        val showing = present && current.canPresent(mounted, deferColdMount)
        if (showing && !mounted) SideEffect { mounted = true }
        if (showing || mounted) {
            val fade = if (showing && fadeFirstFrame) {
                animateFloatAsState(if (current.revealed) 1f else 0f, tween(300))
            } else null
            AndroidView(
                factory = { EditorialTextureView(it, playback, source) },
                update = { it.showPlayback(showing, play) },
                onRelease = playback::unbind,
                modifier = modifier.graphicsLayer {
                    alpha = when {
                        !showing -> 0f
                        current.outputReady -> (fade?.value ?: 1f).coerceAtLeast(EditorialTextureMinAlpha)
                        else -> EditorialTextureMinAlpha
                    }
                },
            )
        }
    }
}

@Composable
internal fun EditorialSquareArtwork(
    playback: EditorialArtworkPlayer, source: EditorialArtworkSource, play: Boolean, modifier: Modifier,
) {
    Box(modifier) {
        val current = playback.visitFor(source)
        val still = current?.still.takeIf { !play || current?.outputReady != true }
        if (still != null) Image(still.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        EditorialArtworkTexture(playback, source, play, Modifier.fillMaxSize())
    }
}
