package dev.amenhancer.player

import android.content.Context
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import android.view.TextureView
import android.view.View
import androidx.annotation.OptIn
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import dev.amenhancer.module.hook.PlaybackEditorialArtwork
import dev.amenhancer.player.contract.PlayerDetail
import dev.amenhancer.player.contract.PlayerSheetStatus

internal data class EditorialArtworkSource(val queueId: Long, val url: String, val portrait: Boolean)

internal fun PlaybackEditorialArtwork.source(queueId: Long, preferTall: Boolean = true): EditorialArtworkSource? {
    val tall = tallUrl
    if (preferTall && tall != null) return EditorialArtworkSource(queueId, tall, portrait = true)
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

private enum class EditorialPhase { Idle, Loading, TimedOut, Playing, Paused, Released }

internal fun acceptsEditorialFrame(expected: String?, actual: String?, surface: Any?, output: Any): Boolean =
    expected != null && expected == actual && surface === output

/** Only a changed URL or a new entry resets an exhausted source. Policy and surface waits are free. */
internal class EditorialSelection(val preferred: EditorialArtworkSource) {
    var current = preferred
        private set
    var exhausted = false
        private set
    private var usedAlternate = false
    private var retries = 0
    private var rejectedPreferred: String? = null
    private var rejectedAlternate: String? = null

    fun refresh(art: PlaybackEditorialArtwork): Boolean {
        val preferredTall = preferred.portrait || art.squareUrl == null
        val replacement = if (preferredTall) art.updatedTallUrl else art.updatedSquareUrl
        val other = if (preferredTall) art.updatedSquareUrl else art.updatedTallUrl
        when {
            rejectedPreferred != null && replacement != null && replacement != rejectedPreferred -> {
                current = preferred.copy(url = replacement)
                rejectedPreferred = null
                rejectedAlternate = null
            }
            rejectedAlternate != null && other != null && other != rejectedAlternate -> {
                current = current.copy(url = other)
                rejectedAlternate = null
            }
            else -> return false
        }
        retries = 0
        exhausted = false
        return true
    }

    fun retry(art: PlaybackEditorialArtwork, incompatible: Boolean): Long? {
        if (usedAlternate && rejectedPreferred != null && current.url != rejectedPreferred) {
            rejectedAlternate = current.url
        } else rejectedPreferred = current.url
        if (!incompatible) {
            if (refresh(art)) return 0
            if (retries < 2) return 500L shl retries++
        }
        if (!usedAlternate && art.tallUrl != null && art.squareUrl != null && art.tallUrl != art.squareUrl) {
            usedAlternate = true
            val tall = preferred.url != art.tallUrl
            val url = if (tall) art.updatedTallUrl ?: art.tallUrl else art.updatedSquareUrl ?: art.squareUrl
            current = EditorialArtworkSource(preferred.queueId, checkNotNull(url), portrait = false)
            retries = 0
            return 0
        }
        exhausted = true
        return null
    }
}

@OptIn(UnstableApi::class)
class EditorialArtworkPlayer(
    private val context: Context,
    private val beforePrepare: (queueId: Long, url: String) -> Boolean,
    private val canPlay: () -> Boolean,
) {
    private val main = Handler(Looper.getMainLooper())
    private val owner = Any()
    private var decoder: ExoPlayer? = null
    private var texture: EditorialTextureView? = null
    private var surface by mutableStateOf<Surface?>(null)
    internal val needsSurface get() = surface == null
    private var aspect = 0f
    private var artwork: PlaybackEditorialArtwork? = null
    private var selection: EditorialSelection? = null
    private var serial = 0L
    private var mediaId: String? = null
    private var phase = EditorialPhase.Released
    private var retryPending = false
    @Volatile private var upstreamOnly = false
    internal var source by mutableStateOf<EditorialArtworkSource?>(null)
        private set
    internal var ready by mutableStateOf(false)
        private set
    private val retry = Runnable {
        retryPending = false
        evaluate()
    }
    private val timeout = Runnable {
        // A slow stream may still deliver a valid frame. The poster stays visible meanwhile.
        if (phase == EditorialPhase.Loading) phase = EditorialPhase.TimedOut
    }

    fun warm(
        queueId: Long?,
        artwork: PlaybackEditorialArtwork?,
        layout: PlayerLayout?,
        immersiveLandscape: Boolean = true,
    ) {
        val preferTall = layout == PlayerLayout.Portrait || immersiveLandscape
        val preferred = queueId?.let { artwork?.source(it, preferTall) }
        this.artwork = artwork
        val selected = selection?.current?.url
        if (selection?.preferred != preferred || selected != null && artwork != null && !artwork.containsUrl(selected)) {
            selection = preferred?.let(::EditorialSelection)
            // Same album on a tablet: revalidate ownership for the new queue entry, but
            // keep the running media item, surface and first frame for the identical stream.
            if (layout == PlayerLayout.Tablet && preferred != null && ready &&
                source?.portrait == preferred.portrait && selected == preferred.url && canPlay() &&
                beforePrepare(preferred.queueId, preferred.url)) {
                source = preferred
            } else {
                upstreamOnly = false
                resetItem()
            }
        } else if (artwork != null && selection?.refresh(artwork) == true) {
            resetItem()
        }
        evaluate()
    }

    private fun resetItem() {
        main.removeCallbacks(retry)
        main.removeCallbacks(timeout)
        retryPending = false
        mediaId = null
        ready = false
        source = selection?.current
        phase = EditorialPhase.Idle
        decoder?.pause()
        if (source == null) decoder?.clearMediaItems()
    }

    private fun schedule(delay: Long) {
        retryPending = true
        main.postDelayed(retry, delay)
    }

    private fun evaluate() {
        val view = texture
        val item = source
        if (view == null || item == null || surface == null || !view.canShow() || !view.wantsPlayback || !canPlay()) {
            pause()
            return
        }
        if (retryPending || selection?.exhausted == true) return
        runCatching {
            if (mediaId == null) {
                if (activeOwner != null && activeOwner !== owner || !beforePrepare(item.queueId, item.url)) {
                    schedule(350)
                    return
                }
                activeOwner = owner
            }
            val player = decoder ?: createPlayer().also {
                decoder = it
                it.setVideoSurface(surface)
            }
            val params = player.trackSelectionParameters
            if (params.maxVideoWidth != view.width || params.maxVideoHeight != view.height) {
                player.trackSelectionParameters = params.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                    .setMaxVideoSize(view.width, view.height).build()
            }
            if (mediaId == null) {
                if (item.url.substringBefore('?').endsWith(".mp4", ignoreCase = true)) upstreamOnly = true
                val id = (++serial).toString()
                mediaId = id
                player.setMediaItem(MediaItem.Builder().setMediaId(id).setUri(item.url).build())
                player.prepare()
            }
            if (!player.playWhenReady) player.play()
            if (ready) phase = EditorialPhase.Playing
            else if (phase == EditorialPhase.Idle || phase == EditorialPhase.Paused) {
                phase = EditorialPhase.Loading
                main.postDelayed(timeout, 8_000)
            }
        }.onFailure { fail(it) }
    }

    private fun createPlayer(): ExoPlayer {
        val app = context.applicationContext
        val cached = EditorialVideoCache.factory(app)
        val upstream = DefaultDataSource.Factory(app)
        val sources = DataSource.Factory { (if (upstreamOnly) upstream else cached).createDataSource() }
        val player = ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(sources))
            .setLoadControl(DefaultLoadControl.Builder().setBufferDurationsMs(1_500, 4_000, 500, 1_000).build())
            .build()
        player.volume = 0f
        player.repeatMode = Player.REPEAT_MODE_ONE
        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onRenderedFirstFrame(eventTime: AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) {
                if (decoder !== player || eventTime.timeline.isEmpty) return
                val id = eventTime.timeline.getWindow(eventTime.windowIndex, Timeline.Window()).mediaItem.mediaId
                if (!acceptsEditorialFrame(mediaId, id, surface, output)) return
                main.removeCallbacks(timeout)
                ready = true
                phase = if (player.playWhenReady) EditorialPhase.Playing else EditorialPhase.Paused
            }
        })
        player.addListener(object : Player.Listener {
            private fun current() = decoder === player && mediaId != null && player.currentMediaItem?.mediaId == mediaId

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (!current() || videoSize.height <= 0) return
                aspect = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
                texture?.setVideoAspect(aspect)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (current() && playbackState == Player.STATE_READY &&
                    !player.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)) {
                    fail(IllegalStateException("No playable editorial video track"), incompatible = true)
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (!current()) return
                val incompatible = when (error.errorCode) {
                    PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
                    PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                    PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                    PlaybackException.ERROR_CODE_DECODING_FAILED -> true
                    else -> false
                }
                fail(error, incompatible)
            }
        })
        return player
    }

    private fun fail(error: Throwable, incompatible: Boolean = false) {
        val art = artwork ?: return
        Log.w("EditorialArtwork", "Editorial video playback failed", error)
        if (!incompatible) upstreamOnly = true
        val delay = selection?.retry(art, incompatible)
        resetItem()
        if (delay == null) decoder?.clearMediaItems() else schedule(delay)
    }

    internal fun bind(view: EditorialTextureView) {
        if (texture !== view) {
            texture?.let(::unbind)
            texture = view
            view.setVideoAspect(aspect)
        }
        val output = view.surfaceTexture
        if (surface == null && output != null) {
            surface = Surface(output)
            decoder?.setVideoSurface(surface)
        }
        evaluate()
    }

    internal fun unbind(view: EditorialTextureView) {
        if (texture !== view) return
        pause()
        texture = null
        ready = false
        decoder?.clearVideoSurface(surface)
        surface?.release()
        surface = null
    }

    fun pause() {
        main.removeCallbacks(timeout)
        if (decoder?.playWhenReady == true) decoder?.pause()
        if (mediaId != null) phase = EditorialPhase.Paused
    }

    fun release() {
        selection = null
        artwork = null
        resetItem()
        val player = decoder
        decoder = null
        phase = EditorialPhase.Released
        if (activeOwner === owner) activeOwner = null
        runCatching { player?.release() }.onFailure { Log.w("EditorialArtwork", "Editorial Video release failed", it) }
    }

    private companion object {
        var activeOwner: Any? = null
    }
}

internal class EditorialTextureView(
    context: Context, private val playback: EditorialArtworkPlayer,
) : TextureView(context), TextureView.SurfaceTextureListener {
    private val crop = Matrix()
    private var aspect = 0f
    var wantsPlayback = false
        private set

    init {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        surfaceTextureListener = this
    }

    fun showPlayback(play: Boolean) {
        wantsPlayback = play
        playback.bind(this)
    }

    fun canShow(): Boolean = isAttachedToWindow && isHardwareAccelerated && isShown &&
        hasWindowFocus() && windowVisibility == View.VISIBLE && width > 0 && height > 0

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) = playback.bind(this)
    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = playback.bind(this)
    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        playback.unbind(this)
        return true
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        playback.bind(this)
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        playback.bind(this)
    }

    override fun onDetachedFromWindow() {
        playback.unbind(this)
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        applyCrop()
        playback.bind(this)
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
}

// Only the raw texture gets the bootstrap alpha. Its opaque reflection must wait for a real frame.
internal fun editorialTextureAlpha(needsSurface: Boolean, fade: Float) =
    if (needsSurface) 1f / 255f else fade

@Composable
internal fun rememberEditorialFade(
    playback: EditorialArtworkPlayer?, source: EditorialArtworkSource?,
): State<Float> {
    val ready = source != null && playback?.source == source && playback.ready
    val fade = animateFloatAsState(if (ready) 1f else 0f, tween(if (ready) 300 else 0))
    return remember(playback, source, ready) {
        derivedStateOf {
            if (ready && playback.ready && playback.source == source && !playback.needsSurface)
                fade.value else 0f
        }
    }
}

@Composable
internal fun EditorialArtworkTexture(
    playback: EditorialArtworkPlayer, source: EditorialArtworkSource?, play: Boolean, modifier: Modifier,
) {
    var mounted by remember(playback) { mutableStateOf(false) }
    if (!mounted) {
        if (source == null) return
        SideEffect { mounted = true }
    }
    AndroidView(
        factory = { EditorialTextureView(it, playback) },
        update = { it.showPlayback(play && source != null) },
        onRelease = playback::unbind,
        modifier = modifier,
    )
}
