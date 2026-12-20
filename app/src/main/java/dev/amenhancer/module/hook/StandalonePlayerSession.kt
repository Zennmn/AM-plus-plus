package dev.amenhancer.module.hook

import android.content.res.Configuration
import android.os.Build
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import dev.amenhancer.glass.GlassHostView
import dev.amenhancer.module.config.TargetConfigClient
import dev.amenhancer.player.StandalonePlayerRoot
import dev.amenhancer.player.contract.*
import dev.amenhancer.player.playerMiniBounds
import dev.amenhancer.player.sheet.PlayerSheetState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

internal fun PlaybackQueue.playerQueue(generation: Long): PlayerQueueSnapshot {
    val queued = mutableListOf<PlayerQueueItem>()
    val upNext = mutableListOf<PlayerQueueItem>()
    val autoplay = mutableListOf<PlayerQueueItem>()
    tracks.forEach {
        val section = when {
            it.continuous -> autoplay
            it.queued -> queued
            else -> upNext
        }
        section += PlayerQueueItem(it.queueId, it.mediaId, it.title, it.artist)
    }
    return PlayerQueueSnapshot(generation, currentId, index.takeIf { it >= 0 }, count.takeIf { it >= 0 },
        queued = queued, upNext = upNext, autoplay = autoplay, canSkipToQueueItem = canSkip, isTruncated = truncated)
}

/** A pending first draw belongs to one uninterrupted non-empty queue. */
internal class PlayerOwnership(private val release: () -> Unit) {
    var owned = false
        private set
    var firstDraw = false
        private set
    private var generation = 0L

    fun drawn(post: (() -> Unit) -> Unit, takeOver: () -> Unit) {
        if (firstDraw) return
        firstDraw = true
        val stamp = generation
        post {
            if (stamp == generation) {
                takeOver()
                owned = true
            }
        }
    }

    fun clear() {
        generation++
        firstDraw = false
        if (owned) {
            owned = false
            release()
        }
    }
}

internal class StandalonePlayerSession(
    private val surface: FragmentPlayerSurfacePort,
    private val config: TargetConfigClient,
    private val glass: () -> FragmentGlassSessionLifecycle?,
    private val ready: () -> Unit,
    private val fallback: (Throwable?) -> Unit,
) : AutoCloseable, StandalonePlayerActions, StandalonePlayerClock {
    val activity = surface.activity
    private val root = surface.snapshot().contentRoot
    private val playback = surface.standalonePlayback()
    private val layer = GlassHostView(moduleContext(activity), bleedDp = 0)
    private val scope = CoroutineScope(AndroidUiDispatcher.CurrentThread + SupervisorJob())
    private val sheet = PlayerSheetState(scope, StandalonePlayerChromeGeometry(Rect.Zero, Rect.Zero, 0f, 0f),
        playback.expanded) { open -> runCatching { playback.target(open) }.onFailure(::fail) }
    private var state by mutableStateOf(StandalonePlayerState())
    private var lyrics by mutableStateOf(PlayerLyricsState())
    private var configuration by mutableStateOf(Configuration(root.resources.configuration))
    private var back: PlayerBackHandler? = null
    private var subscription: HostSubscription? = null
    private val ownership = PlayerOwnership { surface.ownPlayer(null) }
    private var dualPane by mutableStateOf(config.settings().dualPaneEnabled)
    private var lastSettings: dev.amenhancer.module.model.ModuleSettings? = null
    private var closed = false
    private var active = true
    private var failing = false
    private var last: PlaybackSnapshot? = null
    private var lastMini: Rect? = null
    private val origin = IntArray(2)
    private val point = IntArray(2)
    private val layoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        if (!closed && active && layer.isLaidOut) updateGeometry(surface.snapshot())
    }

    fun start() {
        layer.onRenderFailure = ::fail
        // Consume unhandled DOWN inside our hit area, even between controls during motion.
        layer.isClickable = true
        layer.routeTouch = { event ->
            if (event.actionMasked != MotionEvent.ACTION_DOWN) null
            else if (!ownership.owned || !active || sheet.status == PlayerSheetStatus.HIDDEN ||
                (sheet.status == PlayerSheetStatus.COLLAPSED &&
                    !sheet.geometry.miniTouchBounds.contains(Offset(event.x, event.y)))) false
            else null
        }
        layer.content {
            val geometry = sheet.geometry
            if (state.currentQueueId != null && !geometry.hostBounds.isEmpty) {
                CompositionLocalProvider(
                    LocalConfiguration provides configuration,
                    LocalDensity provides Density(geometry.density, geometry.fontScale),
                    LocalLayoutDirection provides geometry.layoutDirection,
                ) {
                    StandalonePlayerRoot(state, this, this, sheet, configuration.locales[0],
                        modifier = Modifier.drawWithContent {
                            drawContent()
                            if (state.currentQueueId != null && !closed && !ownership.firstDraw) {
                                ownership.drawn({ layer.post(it) }, ::takeOver)
                            }
                        }, dualPane = dualPane, lyrics = lyrics, onBackHandlerChanged = { back = it })
                }
            }
        }
        val index = root.indexOfChild(playback.coordinator)
        check(index >= 0)
        layer.addOnLayoutChangeListener(layoutListener)
        root.addView(layer, index + 1, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        subscription = surface.observe { snapshot ->
            if (!closed && active && layer.isLaidOut) updateGeometry(snapshot)
        }
        playback.start(::publish, ::fail)
    }

    private fun takeOver() {
        if (closed) return
        runCatching {
            check(back != null && layer.isAttachedToWindow)
            surface.ownPlayer { back?.handleBack() == true }
            ready()
        }.onFailure(::fail)
    }

    @Suppress("DEPRECATION")
    private fun updateGeometry(snapshot: FragmentPlayerSurfaceSnapshot) {
        if (layer.width <= 0 || layer.height <= 0) return
        val resources = root.resources
        if (configuration != resources.configuration) configuration = Configuration(resources.configuration)
        val density = resources.displayMetrics.density
        val host = Rect(0f, 0f, layer.width.toFloat(), layer.height.toFloat())
        layer.getLocationInWindow(origin)
        fun bounds(view: View): Rect {
            view.getLocationInWindow(point)
            val x = (point[0] - origin[0]).toFloat()
            val y = (point[1] - origin[1]).toFloat()
            return Rect(x, y, x + view.width, y + view.height)
        }
        val window = bounds(activity.window.decorView)
        val insets = layer.rootWindowInsets
        fun insets(l: Int, t: Int, r: Int, b: Int) = PlayerInsets(
            (window.left + l).toInt().coerceAtLeast(0), (window.top + t).toInt().coerceAtLeast(0),
            (host.right - window.right + r).toInt().coerceAtLeast(0),
            (host.bottom - window.bottom + b).toInt().coerceAtLeast(0))
        val bars = insets?.let { insets(it.systemWindowInsetLeft, it.systemWindowInsetTop,
            it.systemWindowInsetRight, it.systemWindowInsetBottom) } ?: PlayerInsets()
        val cutout = if (Build.VERSION.SDK_INT >= 28) insets?.displayCutout?.let {
            insets(it.safeInsetLeft, it.safeInsetTop, it.safeInsetRight, it.safeInsetBottom)
        } else null
        val nav = bounds(snapshot.navigation)
        val top = nav.center.y < host.center.y
        val chrome = if (Build.VERSION.SDK_INT >= 33) glass() else null
        val phone = chrome as? FragmentPhoneGlassSession
        val backdrop = phone?.playerBackdrop ?: (chrome as? FragmentTabletGlassSession)?.playerBackdrop
        val slot = phone?.playerMiniSlot()
        val anchor = snapshot.miniTouchPanel ?: snapshot.miniContent
        val measured = anchor?.let(::bounds)?.takeUnless { it.isEmpty }
        val resting = snapshot.expansion <= .001f && sheet.p == 0f
        val bottom = if (resting && measured != null && measured.overlaps(host))
            measured.bottom + (slot?.third ?: 0f)
        else if (top) host.bottom - bars.bottom - 12f * density else nav.top - 8f * density
        val default = playerMiniBounds(host, bottom.coerceAtMost(host.bottom - bars.bottom), density)
        val mini = if (slot != null && host.width < 600 * density && host.height >= host.width)
            default.copy(left = slot.first.toFloat(), right = host.right - slot.second) else default
        if (resting || host != sheet.geometry.hostBounds || lastMini == null) lastMini = mini
        val collapsed = checkNotNull(lastMini)
        sheet.updateGeometry(StandalonePlayerChromeGeometry(host, collapsed, collapsed.top, 0f,
            topBarBounds = nav.takeIf { top }, bottomBarBounds = nav.takeUnless { top },
            systemBars = bars, cutout = cutout ?: PlayerInsets(), density = density, fontScale = configuration.fontScale,
            layoutDirection = if (layer.layoutDirection == View.LAYOUT_DIRECTION_RTL) LayoutDirection.Rtl else LayoutDirection.Ltr,
            miniVisible = state.currentQueueId != null, backdrop = backdrop, glassEnabled = backdrop != null))
    }

    private fun publish(next: PlaybackSnapshot) {
        if (closed) return
        val settings = config.settings()
        if (!settings.standalonePlayerEnabled) return disable()
        if (next == last && settings == lastSettings) return
        lastSettings = settings
        dualPane = settings.dualPaneEnabled
        val queue = if (last?.queue == next.queue) state.queue else next.queue.playerQueue(state.queue.generation + 1)
        last = next
        val variant = when (next.variant) {
            PlaybackVariant.LOSSLESS -> PlayerAudioQualityState.Variant.Lossless
            PlaybackVariant.HI_RES -> PlayerAudioQualityState.Variant.HiResLossless
            PlaybackVariant.ATMOS -> PlayerAudioQualityState.Variant.DolbyAtmos
            PlaybackVariant.DOLBY_AUDIO -> PlayerAudioQualityState.Variant.DolbyAudio
            null -> null
        }
        val availability = when (next.lyrics) {
            PlaybackLyrics.Pending -> LyricsAvailability.Pending
            PlaybackLyrics.Missing -> LyricsAvailability.Missing
            is PlaybackLyrics.Available -> LyricsAvailability.Available
        }
        lyrics = (next.lyrics as? PlaybackLyrics.Available)?.let {
            PlayerLyricsState(it.song, it.typography, settings.lyricsTypography.fontWeight, settings.futureBlurEnabled,
                settings.lyricBlurRadiusOffsetPx, it.translation, it.pronunciation, it.offsetMs)
        } ?: PlayerLyricsState()
        val hadTrack = state.currentQueueId != null
        state = StandalonePlayerState(next.mediaId, next.title, next.artist, next.album, queue,
            next.playing, next.buffering, next.shuffle == true,
            when (next.repeat) { 1 -> RepeatMode.One; 2 -> RepeatMode.All; else -> RepeatMode.Off },
            next.favorite == true, PlayerCapabilities(next.canToggle, next.previous, next.next, next.canSeek,
                next.shuffle != null, next.repeat != null, next.favorite != null, next.more, true, variant != null),
            PlayerArtworkState(queue.currentQueueId, next.mediaId, next.artworkKey, next.generation, next.bitmap, next.color,
                pending = next.artworkPending),
            page = state.page.copy(lyrics = availability),
            audioQuality = PlayerAudioQualityState(variant, next.bitDepth, next.sampleRate, next.codec, next.hiResAvailable))
        if (hadTrack != (queue.currentQueueId != null)) {
            if (queue.currentQueueId == null) {
                ownership.clear()
                sheet.collapse()
            }
            if (layer.isLaidOut) updateGeometry(surface.snapshot())
        }
    }

    override fun positionMs() = playback.positionMs()
    override fun durationMs() = playback.durationMs()
    override fun togglePlayPause() = playback.perform(PlaybackAction.TOGGLE)
    override fun previous() = playback.perform(PlaybackAction.PREVIOUS)
    override fun next() = playback.perform(PlaybackAction.NEXT)
    override fun seekTo(positionMs: Long) = playback.perform(PlaybackAction.SEEK, positionMs)
    override fun toggleShuffle() = playback.perform(PlaybackAction.SHUFFLE)
    override fun cycleRepeat() = playback.perform(PlaybackAction.REPEAT)
    override fun toggleFavorite() = playback.perform(PlaybackAction.FAVORITE)
    override fun showMore() = playback.perform(PlaybackAction.MORE)
    override fun selectOutput() = playback.perform(PlaybackAction.OUTPUT)
    override fun playQueueItem(queueId: Long) = playback.perform(PlaybackAction.PLAY_QUEUE, queueId)
    override fun requestExpand() = sheet.expand()
    override fun requestCollapse() = sheet.collapse()
    override fun showQualityDetails() { state = state.copy(page = state.page.copy(overlay = PlayerOverlay.QualityDetails)) }
    override fun closeOverlay() { state = state.copy(page = state.page.copy(overlay = null)) }
    override fun setControlsVisible(visible: Boolean) { state = state.copy(page = state.page.copy(controlsVisible = visible)) }
    override fun selectDetail(detail: PlayerDetail?) {
        val host = sheet.geometry.hostBounds
        state = state.copy(page = state.page.selectDetail(detail, dualPane && host.width > host.height && host.height >= 600 * sheet.geometry.density))
    }

    fun refreshSettings() = playback.refresh()

    fun foreground(active: Boolean) {
        this.active = active
        layer.foreground(active)
        playback.foreground(active)
    }

    fun disable() { if (!closed) fallback(null) }
    private fun fail(error: Throwable) {
        if (closed || failing) return
        failing = true
        root.post { if (!closed) fallback(error) }
    }

    override fun close() {
        if (closed) return
        closed = true
        subscription?.close()
        playback.close()
        scope.cancel()
        layer.removeOnLayoutChangeListener(layoutListener)
        layer.routeTouch = null
        layer.onRenderFailure = null
        try { ownership.clear() } finally { root.removeView(layer) }
    }
}
