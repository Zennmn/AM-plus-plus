package dev.amenhancer.module.hook

import android.content.res.Configuration
import android.os.Build
import android.view.MotionEvent
import android.view.RoundedCorner
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowInsets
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
import dev.amenhancer.glass.GlassPolicy
import dev.amenhancer.module.config.TargetConfigClient
import dev.amenhancer.module.model.ModuleSettings
import dev.amenhancer.player.StandalonePlayerRoot
import dev.amenhancer.player.contract.*
import dev.amenhancer.player.playerMiniBounds
import dev.amenhancer.player.sheet.PlayerSheetState
import dev.amenhancer.player.sheet.containsPoint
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

    fun drawn(post: (() -> Unit) -> Unit, valid: () -> Boolean, takeOver: () -> Unit) {
        if (firstDraw || !valid()) return
        firstDraw = true
        val stamp = generation
        post {
            if (stamp == generation) {
                if (valid()) {
                    owned = true
                    takeOver()
                } else firstDraw = false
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

internal fun playerCornerRadius(sdk: Int, multiWindow: Boolean, pip: Boolean, radius: (Int) -> Int): Float =
    if (sdk < 31 || multiWindow || pip) 0f
    else (RoundedCorner.POSITION_TOP_LEFT..RoundedCorner.POSITION_BOTTOM_LEFT).maxOf(radius).toFloat()

/** Both anchors are at rest, independent of the current sheet and navigation translations. */
internal fun nativePlayerMini(
    host: Rect, density: Float, contentBottom: Float, navigationTop: Float?, safe: PlayerInsets,
): Rect {
    val available = Rect(host.left + safe.left, host.top + safe.top, host.right - safe.right, host.bottom - safe.bottom)
    val limit = if (navigationTop != null) minOf(available.bottom, navigationTop) else available.bottom
    val bottom = minOf(contentBottom, limit - GlassPolicy.GAP_DP * density)
    return playerMiniBounds(available, bottom, density)
}

internal fun playerLayerZ(status: PlayerSheetStatus, navigationZ: Float, blurZ: Float) = when (status) {
    PlayerSheetStatus.COLLAPSED, PlayerSheetStatus.HIDDEN -> minOf(navigationZ, blurZ)
    else -> maxOf(navigationZ, blurZ) + 1f
}

internal fun PlayerSheetState.dropGlass() {
    updateGeometry(geometry.copy(backdrop = null, glassEnabled = false))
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
    private val topNavigation = surface.regions().navigationPlacement == NavigationPlacement.TOP
    private val playback = surface.standalonePlayback()
    private var layer = GlassHostView(moduleContext(activity), bleedDp = 0)
    private val scope = CoroutineScope(AndroidUiDispatcher.CurrentThread + SupervisorJob())
    private val sheet = PlayerSheetState(scope, StandalonePlayerChromeGeometry(Rect.Zero, Rect.Zero, 0f, 0f),
        playback.expanded, onFrame = ::syncMotion)
    private var state by mutableStateOf(StandalonePlayerState())
    private var lyrics by mutableStateOf(PlayerLyricsState())
    private var configuration by mutableStateOf(Configuration(root.resources.configuration))
    private var back: PlayerBackHandler? = null
    private val predictiveBack = object : FragmentPlayerPredictiveBack {
        override fun start() = active && back?.startPredictiveBack() == true
        override fun update(progress: Float) { back?.updatePredictiveBack(progress) }
        override fun cancel() { back?.cancelPredictiveBack() }
        override fun commit() { back?.commitPredictiveBack() }
    }
    private val ownership = PlayerOwnership {
        surface.ownPredictiveBack(null)
        runCatching { playback.releaseMotion() }.onFailure {
            ModernXposedRuntime.log("Failed to restore native sheet endpoint", it)
        }
        surface.ownPlayer(null)
    }
    private var settings = config.settings()
    private var lastPublishedSettings: ModuleSettings? = null
    private var dualPane by mutableStateOf(settings.dualPaneEnabled)
    private var closed = false
    private var active = true
    private var failing = false
    private var last: PlaybackSnapshot? = null
    private var plainMaterial = false
    private val origin = IntArray(2)
    private val point = IntArray(2)
    private val preDraw = ViewTreeObserver.OnPreDrawListener {
        if (!closed && active && layer.isLaidOut) runCatching {
            val visible = state.currentQueueId != null
            val sampling = visible && !plainMaterial && sheet.status != PlayerSheetStatus.EXPANDED
            if (Build.VERSION.SDK_INT >= 33) when (val chrome = glass()) {
                is FragmentPhoneGlassSession -> chrome.setStandaloneMiniVisible(visible, sampling)
                is FragmentTabletGlassSession -> chrome.setStandaloneMiniVisible(sampling)
            }
            if (visible) {
                if (!ownership.owned) sheet.reset(playback.expanded)
                updateGeometry(surface.snapshot())
                syncMotion(sheet.p, sheet.status)
            }
        }.onFailure(::fail)
        true
    }

    fun start() {
        mountLayer()
        root.viewTreeObserver.addOnPreDrawListener(preDraw)
        playback.start(::publish, ::fail)
    }

    /** The collapse observer receives contentRoot-local events before child dispatch. */
    fun containsRootTouch(event: MotionEvent) = ownership.owned && active &&
        sheet.containsPoint(Offset(event.x - layer.left, event.y - layer.top))

    private fun mountLayer() {
        layer.onRenderFailure = ::renderFailed
        // Consume unhandled DOWN inside our hit area, even between controls during motion.
        layer.isClickable = true
        layer.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        layer.routeTouch = { event ->
            if (event.actionMasked != MotionEvent.ACTION_DOWN) null
            else if (!ownership.owned || !active || !sheet.containsPoint(Offset(event.x, event.y))) false
            else null
        }
        layer.content {
            val geometry = sheet.geometry
            if (state.currentQueueId != null && sheet.status != PlayerSheetStatus.HIDDEN) {
                CompositionLocalProvider(
                    LocalConfiguration provides configuration,
                    LocalDensity provides Density(geometry.density, geometry.fontScale),
                    LocalLayoutDirection provides geometry.layoutDirection,
                ) {
                    StandalonePlayerRoot(state, this, this, sheet, configuration.locales[0],
                        modifier = Modifier.drawWithContent {
                            drawContent()
                            if (state.currentQueueId != null && !closed && !ownership.firstDraw) {
                                ownership.drawn({ layer.post(it) }, {
                                    !closed && !failing && active && layer.isAttachedToWindow && back != null &&
                                        sheet.status != PlayerSheetStatus.HIDDEN &&
                                        geometry == sheet.geometry && geometry.hostBounds.width == layer.width.toFloat() &&
                                        geometry.hostBounds.height == layer.height.toFloat()
                                }, ::takeOver)
                            }
                        }, dualPane = dualPane, lyrics = lyrics, onBackHandlerChanged = { back = it })
                }
            }
        }
        // Tablet tabs precede the coordinator. Keep equal-Z navigation above a resting mini.
        val snapshot = surface.snapshot()
        val index = if (topNavigation) root.indexOfChild(snapshot.navigationBlur ?: snapshot.navigation)
            else root.indexOfChild(playback.coordinator) + 1
        check(index > 0)
        root.addView(layer, index, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun takeOver() {
        if (closed) return
        runCatching {
            playback.ownMotion { open -> if (open) sheet.expand() else sheet.collapse() }
            playback.syncMotion(sheet.p, if (sheet.p == 1f) 3 else 4)
            surface.ownPlayer { back?.handleBack() == true }
            surface.ownPredictiveBack(predictiveBack)
            ready()
        }.onFailure(::fail)
    }

    private fun syncMotion(progress: Float, status: PlayerSheetStatus) {
        if (!ownership.owned || failing) return
        val code = when (status) {
            PlayerSheetStatus.DRAGGING -> 1
            PlayerSheetStatus.SETTLING -> 2
            PlayerSheetStatus.EXPANDED -> 3
            PlayerSheetStatus.COLLAPSED -> 4
            PlayerSheetStatus.HIDDEN -> return
        }
        runCatching { playback.syncMotion(progress, code) }.onFailure(::fail)
    }

    @Suppress("DEPRECATION")
    private fun updateGeometry(snapshot: FragmentPlayerSurfaceSnapshot) {
        if (layer.width <= 0 || layer.height <= 0) {
            ownership.clear()
            return
        }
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
        val bars = if (Build.VERSION.SDK_INT >= 30 && insets != null) {
            val system = insets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars())
            insets(system.left, system.top, system.right, system.bottom)
        } else insets?.let { insets(it.stableInsetLeft, it.stableInsetTop,
            it.stableInsetRight, it.stableInsetBottom) } ?: PlayerInsets()
        val cutout = if (Build.VERSION.SDK_INT >= 28) insets?.displayCutout?.let {
            insets(it.safeInsetLeft, it.safeInsetTop, it.safeInsetRight, it.safeInsetBottom)
        } else null
        val screenRadius = playerCornerRadius(Build.VERSION.SDK_INT, activity.isInMultiWindowMode,
            activity.isInPictureInPictureMode) { position ->
            if (Build.VERSION.SDK_INT >= 31) insets?.getRoundedCorner(position)?.radius ?: 0 else 0
        }
        val navigation = snapshot.navigation
        val nav = Rect((navigation.left - layer.left).toFloat(), (navigation.top - layer.top).toFloat(),
            (navigation.right - layer.left).toFloat(), (navigation.bottom - layer.top).toFloat())
        val chrome = if (Build.VERSION.SDK_INT >= 33 && settings.phoneLiquidGlassEnabled) glass() else null
        val phone = chrome as? FragmentPhoneGlassSession
        val tablet = chrome as? FragmentTabletGlassSession
        val slot = phone?.playerMiniSlot() ?: tablet?.playerMiniSlot(maxOf(bars.bottom, cutout?.bottom ?: 0))
        val backdrop = if (plainMaterial || slot == null) null else phone?.playerBackdrop ?: tablet?.playerBackdrop
        val safe = PlayerInsets(maxOf(bars.left, cutout?.left ?: 0), maxOf(bars.top, cutout?.top ?: 0),
            maxOf(bars.right, cutout?.right ?: 0), maxOf(bars.bottom, cutout?.bottom ?: 0, slot?.bottomInset ?: 0))
        val coordinatorTop = (playback.coordinator.top - layer.top).toFloat()
        val collapsedTop = coordinatorTop + playback.collapsedTop
        val expandedTop = coordinatorTop + playback.expandedTop
        val mini = slot?.bounds?.let {
            Rect(it.left.toFloat() - layer.left, it.top.toFloat() - layer.top,
                it.right.toFloat() - layer.left, it.bottom.toFloat() - layer.top)
        } ?: snapshot.miniContent?.takeIf { it.width > 0 && it.height > 0 }?.let { content ->
            // Use layout offsets only. A host translation during exit cannot move the resting anchor.
            var child = content
            var bottom = collapsedTop + content.height
            while (child !== snapshot.playerSheet) {
                bottom += child.top
                child = child.parent as? View ?: return@let Rect.Zero
            }
            nativePlayerMini(host, density, bottom, nav.top.takeUnless { topNavigation }, safe)
        } ?: Rect.Zero
        sheet.updateGeometry(StandalonePlayerChromeGeometry(host, mini, collapsedTop, expandedTop,
            topBarBounds = nav.takeIf { topNavigation }, bottomBarBounds = nav.takeUnless { topNavigation },
            systemBars = safe, cutout = cutout ?: PlayerInsets(), density = density, fontScale = configuration.fontScale,
            layoutDirection = if (layer.layoutDirection == View.LAYOUT_DIRECTION_RTL) LayoutDirection.Rtl else LayoutDirection.Ltr,
            miniVisible = state.currentQueueId != null, backdrop = backdrop, glassEnabled = backdrop != null,
            screenCornerRadiusPx = screenRadius, collapseHorizontal = slot?.horizontal ?: 0f,
            collapseVertical = slot?.vertical ?: 0f, collapseContent = slot?.content ?: 0f,
            isDark = configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES,
            regular = !settings.clearGlass, diffusion = settings.glassDiffusion,
            adaptiveForeground = settings.glassAdaptiveForegroundEnabled))
        layer.z = playerLayerZ(sheet.status, navigation.z, snapshot.navigationBlur?.z ?: navigation.z)
        if (sheet.status == PlayerSheetStatus.HIDDEN && ownership.firstDraw) ownership.clear()
    }

    private fun publish(next: PlaybackSnapshot) {
        if (closed) return
        val settings = config.settings()
        if (!settings.standalonePlayerEnabled) return disable()
        if (next == last && settings == lastPublishedSettings) return
        lastPublishedSettings = settings
        this.settings = settings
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
                sheet.updateGeometry(sheet.geometry.copy(miniVisible = false))
            } else {
                layer.invalidate()
            }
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

    fun updateMaterial(settings: ModuleSettings) {
        this.settings = settings
        layer.invalidate()
    }

    fun dropGlass() {
        sheet.dropGlass()
        layer.invalidate()
    }

    private fun renderFailed(error: Throwable) {
        if (!sheet.geometry.glassEnabled || plainMaterial) return fail(error)
        // A failed GlassHostView stops drawing. Replace its composition once with plain material.
        plainMaterial = true
        ModernXposedRuntime.log("Standalone mini switched to plain material", error)
        root.post {
            if (!closed) runCatching {
                dropGlass()
                detachLayer()
                layer = GlassHostView(moduleContext(activity), bleedDp = 0)
                mountLayer()
                layer.foreground(active)
            }.onFailure(::fail)
        }
    }

    fun foreground(active: Boolean) {
        this.active = active
        if (!active) predictiveBack.cancel() else layer.invalidate()
        layer.foreground(active)
        playback.foreground(active)
    }

    fun disable() { if (!closed) fallback(null) }
    private fun fail(error: Throwable) {
        if (closed || failing) return
        failing = true
        root.post { if (!closed) fallback(error) }
    }

    private fun detachLayer() {
        layer.routeTouch = null
        layer.onRenderFailure = null
        root.removeView(layer)
    }

    override fun close() {
        if (closed) return
        closed = true
        root.viewTreeObserver.takeIf { it.isAlive }?.removeOnPreDrawListener(preDraw)
        scope.cancel()
        try { ownership.clear() } finally {
            try { playback.close() } finally { detachLayer() }
        }
    }
}
