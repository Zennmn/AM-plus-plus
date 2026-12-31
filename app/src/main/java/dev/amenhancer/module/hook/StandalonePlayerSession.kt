package dev.amenhancer.module.hook

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Picture
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.os.Build
import android.os.SystemClock
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.view.RoundedCorner
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowInsets
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.core.view.children
import com.kyant.backdrop.Backdrop
import dev.amenhancer.glass.GlassHostView
import dev.amenhancer.glass.GlassPolicy
import dev.amenhancer.module.config.TargetConfigClient
import dev.amenhancer.module.host.GlassFirstFrame
import dev.amenhancer.module.model.ModuleSettings
import dev.amenhancer.player.EditorialArtworkPlayer
import dev.amenhancer.player.NativeMiniArtwork
import dev.amenhancer.player.PlayerLayout
import dev.amenhancer.player.StandalonePlayerRoot
import dev.amenhancer.player.contract.*
import dev.amenhancer.player.playerLayout
import dev.amenhancer.player.playerMiniBounds
import dev.amenhancer.player.sheet.ArtworkFrame
import dev.amenhancer.player.sheet.PlayerSheetState
import dev.amenhancer.player.sheet.containsPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

internal fun PlaybackQueue.playerQueue(
    generation: Long,
    serviceGeneration: Long? = null,
    cached: (String) -> android.graphics.Bitmap? = { null },
    load: suspend (String) -> android.graphics.Bitmap? = { null },
): PlayerQueueSnapshot {
    val queued = mutableListOf<PlayerQueueItem>()
    val upNext = mutableListOf<PlayerQueueItem>()
    val autoplay = mutableListOf<PlayerQueueItem>()
    fun item(track: PlaybackTrack): PlayerQueueItem {
        val artwork = track.artworkUri?.let { uri ->
            PlayerArtworkState(track.queueId, track.mediaId, uri, generation,
                load = { load(uri) }, peek = { cached(uri) })
        }
        return PlayerQueueItem(track.queueId, track.mediaId, track.title, track.artist, artwork, track.explicit)
    }
    tracks.forEach {
        val section = when {
            it.continuous -> autoplay
            it.queued -> queued
            else -> upNext
        }
        section += item(it)
    }
    return PlayerQueueSnapshot(generation, currentId, index.takeIf { it >= 0 }, count.takeIf { it >= 0 },
        history = history.map(::item), queued = queued, upNext = upNext, autoplay = autoplay,
        canSkipToQueueItem = canSkip, isTruncated = truncated, canMove = canMove,
        current = current?.let(::item), previous = previous?.let(::item), next = next?.let(::item),
        canRemove = canRemove, serviceGeneration = serviceGeneration)
}

internal fun PlayerQueueSnapshot.resolveMix(
    sample: AutoMixVisualSample, previous: PlayerAutoMix?, artwork: PlayerArtworkState? = null,
): PlayerAutoMix? {
    if (!sample.appliesTo(currentQueueId)) return null
    val pair = previous?.takeIf { it.serial == sample.stamp.serial }
    fun track(id: Long?) = current?.takeIf { it.queueId == id } ?: sequenceOf(queued, upNext, autoplay, history)
        .flatMap { it.asSequence() }.firstOrNull { it.queueId == id }
    val outgoing = track(sample.leadId) ?: pair?.outgoing
    val incoming = track(sample.followId) ?: pair?.incoming
    val leadArtwork = if (currentQueueId == sample.followId && sample.handoffMs == null) {
        artwork?.takeIf { it.queueId == sample.leadId } ?: pair?.leadArtwork
    } else null
    if (pair == null) return PlayerAutoMix(sample, outgoing, incoming, leadArtwork)
    pair.sample = sample
    pair.outgoing = outgoing
    pair.incoming = incoming
    pair.leadArtwork = leadArtwork
    return pair
}

/** The expanded page can outlive the host view that presented it. */
internal data class ExpandedPlayerState(
    val taskId: Int,
    val serviceGeneration: Long,
    val queueId: Long,
    val mediaId: String?,
    val page: PlayerPageState,
) {
    fun canRestore(
        generation: Long?, collapsed: Boolean = false, snapshot: PlaybackSnapshot? = null,
        supportsMusicVideo: Boolean = false,
    ) = serviceGeneration == generation && !collapsed && (snapshot == null ||
        serviceGeneration == snapshot.serviceGeneration && queueId == snapshot.queue.currentId &&
        mediaId == snapshot.mediaId && (!snapshot.isVideo || supportsMusicVideo))

    fun restorePage(lyrics: LyricsAvailability) = page.copy(lyrics = lyrics, overlay = null)
}

/** A queue snapshot alone never takes ownership of the native player. */
internal class PlayerOwnership(
    private val stopEditorialArtwork: () -> Unit = {},
    private val release: () -> Unit,
) {
    var handoff by mutableStateOf<GlassFirstFrame?>(null)
        private set
    val owned get() = handoff != null

    fun onComposed(frame: GlassFirstFrame, show: () -> Unit) {
        if (frame !== handoff || !frame.pending) return
        show()
        frame.ready()
    }

    inline fun allowFirstDraw(
        frame: GlassFirstFrame, now: Long, restoring: Boolean,
        discardRestore: () -> Unit, fail: (Throwable) -> Unit,
    ): Boolean {
        if (!frame.allowDraw(now, enabled = true)) return false
        if (restoring && !owned) {
            discardRestore()
        } else {
            val stage = if (restoring) "restoration" else "composition"
            fail(IllegalStateException("Standalone player $stage timed out"))
        }
        return restoring
    }

    fun acquire(status: PlayerSheetStatus, firstFrame: GlassFirstFrame? = null, takeOver: () -> Unit): Boolean {
        if (status == PlayerSheetStatus.HIDDEN) return false
        if (!owned) {
            val frame = firstFrame ?: GlassFirstFrame()
            handoff = frame
            try {
                takeOver()
            } catch (error: Throwable) {
                frame.ready()
                try { clear() } catch (cleanup: Throwable) { error.addSuppressed(cleanup) }
                throw error
            }
        }
        return true
    }

    inline fun applyGeometry(
        sheet: PlayerSheetState, candidate: StandalonePlayerChromeGeometry, returning: Boolean,
        qualityDetailsOpen: Boolean, afterUpdate: () -> Unit,
    ): Boolean {
        // EXPANDED already implies a usable previous geometry in PlayerSheetState.
        if (owned && !returning && sheet.status == PlayerSheetStatus.EXPANDED &&
            sheet.geometry.hostBounds == candidate.hostBounds && !candidate.hasUsableAnchors()) return false
        sheet.updateGeometry(candidate)
        afterUpdate()
        if (owned && sheet.status == PlayerSheetStatus.HIDDEN && !qualityDetailsOpen) clear()
        return true
    }

    private fun StandalonePlayerChromeGeometry.hasUsableAnchors(): Boolean {
        fun valid(bounds: Rect) = bounds.isFinite && !bounds.isEmpty && hostBounds.intersect(bounds) == bounds
        val travel = collapsedSheetTop - expandedSheetTop
        return travel.isFinite() && travel > 0f && valid(collapsedMiniBounds) && valid(miniContentBounds) &&
            valid(miniMaterialBounds) && valid(miniTouchBounds)
    }

    fun clear() = clear(null)

    private fun clear(keepExpanded: (() -> Unit)?) {
        if (!owned) return
        try { keepExpanded?.invoke() } finally {
            handoff = null
            release()
        }
    }

    fun releaseForVideo(keepExpanded: () -> Unit) {
        stopEditorialArtwork()
        clear(keepExpanded)
    }
}

internal enum class VideoTransition { NONE, RELEASE_TO_VIDEO, RETAKE_EXPANDED }

internal fun videoTransition(
    wasVideo: Boolean,
    isVideo: Boolean,
    owned: Boolean,
    hostExpanded: Boolean,
    hasTrack: Boolean,
    supportsMusicVideo: Boolean = false,
): VideoTransition = when {
    supportsMusicVideo -> VideoTransition.NONE
    isVideo && (!wasVideo || owned) -> VideoTransition.RELEASE_TO_VIDEO
    wasVideo && !isVideo && !owned && hostExpanded && hasTrack -> VideoTransition.RETAKE_EXPANDED
    else -> VideoTransition.NONE
}

internal inline fun miniDragHit(
    touch: Offset, mini: Rect, phoneSheet: Rect?, navigationHit: () -> Boolean,
): Boolean = if (phoneSheet == null) mini.contains(touch)
    else (mini.contains(touch) || phoneSheet.contains(touch)) && !navigationHit()

internal fun miniDragIntent(dx: Float, dy: Float, slop: Int, phone: Boolean): Boolean? {
    // The phone sheet's vertical drag range makes ViewDragHelper use vertical slop alone.
    if (phone) return true.takeIf { dy < -slop }
    val horizontal = kotlin.math.abs(dx)
    if (horizontal <= slop && kotlin.math.abs(dy) <= slop) return null
    return -dy > horizontal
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

internal fun playerMotionNeedsResync(
    status: PlayerSheetStatus, syncedTop: Int?, actualTop: Int,
    previousEndpoints: IntOffset = IntOffset.Zero, endpoints: IntOffset = previousEndpoints,
) = status == PlayerSheetStatus.EXPANDED && (syncedTop != actualTop || previousEndpoints != endpoints)

internal fun nativeMiniReturnOffset(resting: Boolean, collapsedTop: Int, sheetTop: Int, slot: Rect?, miniPanel: Rect?) = when {
    resting -> 0f
    slot != null && miniPanel != null -> slot.top - miniPanel.top
    else -> (collapsedTop - sheetTop).toFloat()
}

internal fun PlayerSheetState.dropGlass() {
    updateGeometry(geometry.copy(backdrop = null, glassEnabled = false))
}

internal fun recordMiniWithoutArtwork(content: View, artwork: View): Picture {
    val visibility = artwork.visibility
    artwork.visibility = View.INVISIBLE
    return try {
        Picture().apply {
            val canvas = beginRecording(content.width, content.height)
            try { content.draw(canvas) } finally { endRecording() }
        }
    } finally {
        artwork.visibility = visibility
    }
}

internal class StandalonePlayerSession(
    private val surface: FragmentPlayerSurfacePort,
    private val playback: StandalonePlaybackPort,
    private val config: TargetConfigClient,
    private val glass: () -> FragmentGlassSessionLifecycle?,
    private var restore: ExpandedPlayerState?,
    private var restoreFrame: GlassFirstFrame?,
    private val ready: () -> Unit,
    private val fallback: (Throwable) -> Unit,
) : AutoCloseable, StandalonePlayerActions, StandalonePlayerClock {
    val activity = surface.activity
    val taskId = activity.taskId
    private val root: ViewGroup
    private val nativeSheet: View
    private val navigation: View
    private var navigationBlur: View?
    init {
        val snapshot = surface.snapshot()
        root = snapshot.contentRoot
        nativeSheet = snapshot.playerSheet
        navigation = snapshot.navigation
        navigationBlur = snapshot.navigationBlur
    }
    private val topNavigation = surface.regions().navigationPlacement == NavigationPlacement.TOP
    private var layer = GlassHostView(moduleContext(activity), bleedDp = 0)
    private val scope = CoroutineScope(AndroidUiDispatcher.CurrentThread + SupervisorJob())
    private val sheet = PlayerSheetState(scope, StandalonePlayerChromeGeometry(Rect.Zero, Rect.Zero, 0f, 0f),
        playback.expanded, onFrame = { _, _ -> motionPending = true; root.invalidate() }, onTargetChanged = ::onTargetChanged)
    private var state by mutableStateOf(StandalonePlayerState())
    private val qualityDetailsOpen get() = state.page.overlay == PlayerOverlay.QualityDetails
    private val editorialPlayer = EditorialArtworkPlayer(layer.context, ::prepareEditorialArtwork, ::canPlayEditorialArtwork)
    private var lyrics by mutableStateOf(PlayerLyricsState())
    private var configuration by mutableStateOf(Configuration(root.resources.configuration))
    private var back: PlayerBackHandler? = null
    private val predictiveBack = object : FragmentPlayerPredictiveBack {
        override fun start() = active && back?.startPredictiveBack() == true
        override fun update(progress: Float) { back?.updatePredictiveBack(progress) }
        override fun cancel() { back?.cancelPredictiveBack() }
        override fun commit() { back?.commitPredictiveBack() }
    }
    private var wasExpanded = false
    private var syncedSheetTop: Int? = null
    private var motionEndpoints = IntOffset.Zero
    private var geometryDirty = true
    private var geometryBackdrop: Backdrop? = null
    private var phoneMiniSlotRevision = 0
    private var lastSlotBounds: PlayerMiniSlotFrame? = null
    private val layout = ViewTreeObserver.OnGlobalLayoutListener {
        geometryDirty = true
        if (!windowVisible) statusBar.close()
    }
    private val ownership = PlayerOwnership(::handBackEditorialArtwork, ::releaseNativePlayer)
    private val statusBar = PlayerStatusBar(activity.window, surface::freezePlayerBarInsets)

    private var settings by mutableStateOf(config.settings())
    private var lastPublishedSettings: ModuleSettings? = null
    private var closed = false
    private var active by mutableStateOf(true)
    private var started by mutableStateOf(true)
    private val windowVisible get() = started && active && root.isAttachedToWindow &&
        root.isShown && root.windowVisibility == View.VISIBLE
    private var failing = false
    private var replayOpenOnFailure = false
    private var last: PlaybackSnapshot? = null
    private val isVideo get() = last?.isVideo == true
    private val usesNativeVideoPlayer get() = isVideo && !playback.supportsMusicVideo
    private var plainMaterial = false
    private val origin = IntArray(2)
    private val point = IntArray(2)
    private var reported = false
    private val slop = ViewConfiguration.get(activity).scaledTouchSlop
    private var tracker: VelocityTracker? = null
    private var down = Offset.Zero
    private var downOnMini = false
    private var lastY = 0f
    private var draggingMini = false
    private var cancelling = false
    private var motionPending = false
    private var lastMini: View? = null
    private val nativeMini = NativeMiniArtwork(scope)
    private val staticMini get() = !state.isVideo && state.artwork.editorialArtwork == null
    private var lastBlur: View? = null
    private var lastInsets: WindowInsets? = null

    private fun miniArtwork(content: View): View? =
        if (staticMini) playback.miniArtworkSlot(content) else playback.miniArtwork(content)

    private fun syncNativeMini() {
        if (!started || !staticMini || state.currentQueueId == null) return nativeMini.close()
        val slot = lastMini?.let(playback::miniArtworkSlot) ?: return nativeMini.close()
        nativeMini.update(slot, state.artwork.bitmap, playback.miniArtworkRadius, settings.trimArtworkBlackBarsEnabled)
    }

    fun syncFrame(anchors: FragmentPlayerSurfaceSnapshot): Boolean {
        if (closed || failing) return false
        val wasOwned = ownership.owned
        val insets = layer.rootWindowInsets
        if (anchors.miniContent !== lastMini || anchors.miniBlur !== lastBlur || lastInsets != insets ||
            anchors.navigationBlur !== navigationBlur) {
            lastMini = anchors.miniContent
            lastBlur = anchors.miniBlur
            lastInsets = insets
            navigationBlur = anchors.navigationBlur
            geometryDirty = true
        }
        // The native thumbnail can be replaced or laid out after the first snapshot,
        // including while the full Compose layer is invisible.
        syncNativeMini()
        if (motionPending) {
            motionPending = false
            syncMotion(sheet.p, sheet.status)
        }
        restore?.let { saved ->
            runCatching {
                if (!saved.canRestore(playback.serviceGeneration, collapsed = root.isLaidOut && playback.collapsedOrHidden)) {
                    discardRestore()
                }
            }.onFailure(::fail)
        }
        if (!closed && !failing && windowVisible && layer.isLaidOut &&
            state.currentQueueId != null && !usesNativeVideoPlayer) runCatching {
            if (!ownership.owned && playback.expanded) open(playback.nativeLyricsSelected)
            if (!ownership.owned) {
                if (sheet.status == PlayerSheetStatus.HIDDEN || layer.width.toFloat() != sheet.geometry.hostBounds.width ||
                    layer.height.toFloat() != sheet.geometry.hostBounds.height) {
                    sheet.reset(false)
                    updateGeometry(surface.snapshot())
                }
            } else refreshOwnedGeometry()
            syncStatusBar()
        }.onFailure(::fail)
        if (ownership.owned) syncGlass(true)
        return wasOwned && !ownership.owned
    }

    fun allowDraw(): Boolean {
        // An expand request can arrive in pre-draw, after the resting mini was composed.
        val restoring = restoreFrame != null
        val frame = restoreFrame ?: ownership.handoff
        val windowDraws = if (restoring) root.isShown && root.windowVisibility == View.VISIBLE else active
        return if (windowDraws && !closed && !failing && frame?.pending == true) {
            val allow = ownership.allowFirstDraw(frame, SystemClock.uptimeMillis(), restoring, ::discardRestore, ::fail)
            if (!allow && frame.pending) root.postInvalidateOnAnimation()
            allow
        } else true
    }

    fun start() {
        mountLayer()
        root.viewTreeObserver.addOnGlobalLayoutListener(layout)
        playback.onExpand(::open)
        playback.start(::publish, ::fail)
    }

    private fun open(lyrics: Boolean): Boolean {
        if (closed || failing || !active || !started || usesNativeVideoPlayer ||
            state.currentQueueId == null || back == null || !root.isAttachedToWindow || !layer.isLaidOut) return false
        return try {
            if (restore != null && !playback.expanded) discardRestore()
            if (ownership.owned && (sheet.status == PlayerSheetStatus.DRAGGING || sheet.status == PlayerSheetStatus.SETTLING)) return true
            if (!ownership.owned) {
                val snapshot = surface.snapshot()
                sheet.reset(playback.expanded)
                updateGeometry(snapshot)
                val frame = restoreFrame
                // This traversal may reach the native anchors after the restoration deadline.
                if (frame?.pending == true && windowVisible &&
                    ownership.allowFirstDraw(frame, SystemClock.uptimeMillis(), true, ::discardRestore, ::fail)) return false
                if (!ownership.acquire(sheet.status, frame) { takeOver(snapshot) }) return false
                restore?.let { saved ->
                    val page = saved.restorePage(state.page.lyrics)
                    state = state.copy(page = page)
                    val detailOpen = if (sheet.geometry.playerLayout() == PlayerLayout.Tablet) page.tabletDetailOpen
                        else page.detailVisible
                    playback.showQueue(detailOpen && page.detail == PlayerDetail.Queue)
                }
            }
            if (!ownership.owned) return false
            if (lyrics && restore == null) selectDetail(PlayerDetail.Lyrics)
            sheet.expand()
            if (failing) {
                ownership.clear()
                return false
            }
            replayOpenOnFailure = true
            true
        } catch (error: Throwable) {
            fail(error)
            runCatching { ownership.clear() }.onFailure {
                ModernXposedRuntime.log("Could not release failed player open", it)
            }
            false
        }
    }

    fun expandedState(): ExpandedPlayerState? {
        if (closed || failing) return null
        val generation = playback.serviceGeneration ?: return null
        if (restoreFrame?.pending == true) {
            return restore?.takeIf { it.serviceGeneration == generation }
        }
        if (ownership.handoff?.pending != false || sheet.status != PlayerSheetStatus.EXPANDED ||
            last?.serviceGeneration != generation) return null
        val queueId = state.currentQueueId ?: return null
        return ExpandedPlayerState(taskId, generation, queueId, state.mediaId,
            state.page.copy(lyrics = LyricsAvailability.Pending, overlay = null))
    }

    private fun finishRestore() {
        restoreFrame?.ready()
        restoreFrame = null
        restore = null
    }

    private fun discardRestore() {
        val frame = checkNotNull(restoreFrame)
        finishRestore()
        if (ownership.handoff !== frame) return
        replayOpenOnFailure = false
        state = state.copy(page = PlayerPageState(lyrics = state.page.lyrics))
        playback.showQueue(false)
        ownership.clear()
    }

    private fun releaseTouch() {
        tracker?.recycle()
        tracker = null
        draggingMini = false
    }

    private fun phoneNavigationHit(event: MotionEvent, touch: Offset): Boolean {
        if (Build.VERSION.SDK_INT >= 33) {
            (glass() as? FragmentPhoneGlassSession)?.navigationTouch(event)?.let { return it }
        }
        // BottomNavigationView's menu is its touch row, inside the view's padding and insets.
        return (navigation as ViewGroup).children.any { it.isShown && localBounds(it).contains(touch) }
    }

    /** Observe at the root before CoordinatorLayout can intercept the first vertical MOVE. */
    fun observeContentTouch(event: MotionEvent): Boolean? {
        if (cancelling || closed || !active || failing || usesNativeVideoPlayer) return null
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            releaseTouch()
            if (ownership.owned || state.currentQueueId == null || back == null || !layer.isLaidOut) return null
            val content = surface.snapshot().miniContent ?: return null
            if (!content.isShown) return null
            val touch = Offset(event.x - layer.left, event.y - layer.top)
            val mini = localBounds(content)
            val phoneSheet = if (topNavigation) null else {
                if (!playback.collapsedOrHidden) return null
                localBounds(nativeSheet).intersect(localBounds(playback.coordinator))
            }
            if (!miniDragHit(touch, mini, phoneSheet) { phoneNavigationHit(event, touch) }) return null
            downOnMini = mini.contains(touch)
            down = Offset(event.x, event.y)
            tracker = VelocityTracker.obtain()
        }
        val velocity = tracker ?: return null
        velocity.addMovement(event)
        if (!draggingMini && (ownership.owned || event.pointerCount != 1 ||
                downOnMini && event.eventTime - event.downTime >= ViewConfiguration.getLongPressTimeout())) {
            releaseTouch()
            return null
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                if (!draggingMini) {
                    val dy = event.y - down.y
                    val up = miniDragIntent(event.x - down.x, dy, slop, phone = !topNavigation) ?: return null
                    if (!up) { releaseTouch(); return null }
                    sheet.reset(false)
                    val snapshot = surface.snapshot()
                    updateGeometry(snapshot)
                    val acquired = runCatching { ownership.acquire(sheet.status) { takeOver(snapshot) } }
                        .onFailure(::fail).getOrDefault(false)
                    if (!acquired) { releaseTouch(); return null }
                    // Cancel through the original parent so its entire touch-target chain is cleared.
                    val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
                    cancelling = true
                    try { root.dispatchTouchEvent(cancel) } finally { cancelling = false; cancel.recycle() }
                    draggingMini = true
                    lastY = event.y
                    sheet.beginDrag()
                    if (!topNavigation) sheet.dragBy(dy + slop)
                    return true
                }
                sheet.dragBy(event.y - lastY)
                lastY = event.y
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val claimed = draggingMini
                if (claimed) {
                    velocity.computeCurrentVelocity(1000)
                    sheet.endDrag(velocity.yVelocity, event.actionMasked == MotionEvent.ACTION_CANCEL)
                }
                releaseTouch()
                return true.takeIf { claimed }
            }
        }
        return true.takeIf { draggingMini }
    }

    private fun releaseNativePlayer() {
        try {
            handBackEditorialArtwork()
            closePlaybackMenu()
            syncedSheetTop = null
            motionEndpoints = IntOffset.Zero
            state = state.copy(autoMix = null)
            try {
                surface.ownPredictiveBack(null)
                runCatching { playback.releaseMotion() }.onFailure {
                    ModernXposedRuntime.log("Failed to restore native sheet endpoint", it)
                }
                surface.ownPlayer(null)
            } finally {
                try {
                    playback.releaseMusicVideoCard(restoreMini = started && !playback.expanded)
                } finally {
                    releaseTouch()
                    layer.visibility = View.INVISIBLE
                    syncGlass(false)
                    sheet.updateGeometry(sheet.geometry.copy(miniRecording = null, miniDarkFraction = null))
                }
            }
        } finally {
            statusBar.close()
        }
    }

    private fun syncGlass(owned: Boolean) {
        if (Build.VERSION.SDK_INT < 33) return
        val sampling = owned && !plainMaterial && sheet.needsGlassCapture
        when (val chrome = glass()) {
            is FragmentPhoneGlassSession -> chrome.setStandaloneMotion(owned, sampling,
                if (owned) sheet.p else surface.snapshot().expansion)
            is FragmentTabletGlassSession -> {
                val status = sheet.status
                chrome.setStandaloneMotion(sheet.p.takeIf { owned }, sampling,
                    status == PlayerSheetStatus.DRAGGING || status == PlayerSheetStatus.SETTLING)
            }
        }
    }

    private fun mountLayer() {
        layer.visibility = if (ownership.owned) View.VISIBLE else View.INVISIBLE
        layer.onRenderFailure = ::renderFailed
        layer.setOnApplyWindowInsetsListener { view, insets ->
            geometryDirty = true
            view.onApplyWindowInsets(insets)
        }
        // Consume unhandled DOWN inside our hit area, even between controls during motion.
        layer.isClickable = true
        layer.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        layer.routeTouch = { event ->
            if (event.actionMasked != MotionEvent.ACTION_DOWN) null
            else if (!ownership.owned || !active ||
                !qualityDetailsOpen && !sheet.containsPoint(Offset(event.x, event.y))) false
            else null
        }
        layer.content {
            val geometry = sheet.geometry
            if (qualityDetailsOpen || state.currentQueueId != null && sheet.status != PlayerSheetStatus.HIDDEN && !usesNativeVideoPlayer) {
                CompositionLocalProvider(
                    LocalConfiguration provides configuration,
                    LocalDensity provides Density(geometry.density, geometry.fontScale),
                    LocalLayoutDirection provides geometry.layoutDirection,
                ) {
                    StandalonePlayerRoot(state, this, this, sheet, configuration.locales[0],
                        lyrics = lyrics, foreground = active,
                        lyricHdrWindow = if (settings.lyricsHdrGlow) activity.window else null,
                        visible = started, onBackHandlerChanged = { back = it },
                        editorialPlayer = editorialPlayer, loadEditorialPreview = playback::editorialPreviewArtwork,
                        trimBlackBars = settings.trimArtworkBlackBarsEnabled,
                        immersiveLandscapeArtwork = settings.immersiveLandscapeArtworkEnabled,
                        nativeMiniAspect = nativeMini.displayedAspect,
                        lyricsGlassEnabled = settings.phoneLiquidGlassEnabled && !plainMaterial,
                        hostResourceContext = activity)
                    // The Compose Mini fallback and native recording share the first-frame handoff.
                    ownership.handoff?.takeIf { it.pending }?.let { frame ->
                        SideEffect {
                            runCatching {
                                ownership.onComposed(frame, ::showPlayer)
                                root.invalidate()
                            }.onFailure(::fail)
                        }
                    }
                }
            }
        }
        // Tablet tabs precede the coordinator. Keep equal-Z navigation above a resting mini.
        val index = if (topNavigation) root.indexOfChild(navigationBlur ?: navigation)
            else root.indexOfChild(playback.coordinator) + 1
        check(index > 0)
        root.addView(layer, index, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun onTargetChanged(open: Boolean) {
        if (open) refreshEditorialArtwork() else {
            replayOpenOnFailure = false
            closePlaybackMenu()
        }
        // A track or window change can invalidate the opening pixels while the sheet is expanded.
        if (!open && sheet.geometry.miniRecording == null) {
            captureMini(surface.snapshot().miniContent, returning = true)
        }
    }

    private fun captureMini(
        content: View?, returning: Boolean = false, findArtwork: () -> View? = { content?.let(::miniArtwork) },
    ) {
        if (content == null) return
        if (!returning && (!content.isShown || content.alpha <= 0f)) return
        if (!content.isLaidOut || content.width <= 0 || content.height <= 0) return
        if (sheet.geometry.nativeArtwork == null) return
        val artworkView = findArtwork() ?: return
        val recording = runCatching { recordMiniWithoutArtwork(content, artworkView) }
            .onFailure { ModernXposedRuntime.log("Native mini capture unavailable", it) }.getOrNull()
        sheet.updateGeometry(sheet.geometry.copy(miniRecording = recording))
    }

    private fun takeOver(snapshot: FragmentPlayerSurfaceSnapshot) {
        if (!isVideo) playback.ownEditorialArtwork(true)
        val artworkView by lazy(LazyThreadSafetyMode.NONE) { snapshot.miniContent?.let(::miniArtwork) }
        if (sheet.p == 0f) captureMini(snapshot.miniContent) { artworkView }
        if (sheet.p == 0f && Build.VERSION.SDK_INT >= 33 && settings.phoneLiquidGlassEnabled) {
            val pressed = sheet.geometry
            // Taking ownership clears the lens and native content transforms before we measure the return slot.
            syncGlass(true)
            updateGeometry(snapshot, returning = true) { artworkView }
            sheet.releaseMiniPress(pressed)
        }
        playback.ownMotion(::onMix) { open ->
            if (open) sheet.expand()
            else if (restore != null) {
                playback.syncMotion(0f, 4)
                sheet.reset(false)
                discardRestore()
            } else sheet.collapse()
        }
        wasExpanded = sheet.status == PlayerSheetStatus.EXPANDED
        if (wasExpanded) ownMusicVideoCard()
        motionPending = true
        root.invalidate()
    }

    private fun showPlayer() {
        surface.ownPlayer { back?.handleBack() == true }
        surface.ownPredictiveBack(predictiveBack)
        layer.visibility = View.VISIBLE
        refreshEditorialArtwork()
        finishRestore()
        if (!reported) { reported = true; ready() }
    }

    private fun syncMotion(progress: Float, status: PlayerSheetStatus) {
        if (!ownership.owned || failing) return
        val expanded = status == PlayerSheetStatus.EXPANDED
        if (wasExpanded && !expanded) editorialPlayer.pause()
        wasExpanded = expanded
        val code = when (status) {
            PlayerSheetStatus.DRAGGING -> 1
            PlayerSheetStatus.SETTLING -> 2
            PlayerSheetStatus.EXPANDED -> 3
            PlayerSheetStatus.COLLAPSED -> 4
            PlayerSheetStatus.HIDDEN -> return
        }
        runCatching {
            if (expanded) ownMusicVideoCard()
            playback.syncMotion(progress, code)
            if (expanded) {
                syncedSheetTop = nativeSheet.top
                refreshEditorialArtwork()
            }
            if (status == PlayerSheetStatus.COLLAPSED) {
                updateGeometry(surface.snapshot(), returning = true)
                if (!qualityDetailsOpen) ownership.clear()
            }
        }.onFailure(::fail)
    }

    private fun syncStatusBar() {
        statusBar.update(settings.dualPaneHideStatusBarEnabled, sheet.geometry.playerLayout(), sheet.status,
            shown = windowVisible && !closed && !failing && ownership.handoff?.pending == false,
            fullScreen = playback.musicVideoFullScreen)
    }

    private fun ownMusicVideoCard(resuming: Boolean = false) {
        if (started && active && ownership.owned && isVideo && !closed && !failing)
            playback.ownMusicVideoCard(resuming)
    }

    private fun playerGlass() = if (Build.VERSION.SDK_INT >= 33 && settings.phoneLiquidGlassEnabled) glass() else null

    private fun FragmentGlassSessionLifecycle?.playerBackdrop() =
        if (plainMaterial || Build.VERSION.SDK_INT < 33) null else when (this) {
            is FragmentPhoneGlassSession -> playerBackdrop
            is FragmentTabletGlassSession -> playerBackdrop
            else -> null
        }

    private fun refreshOwnedGeometry() {
        val status = sheet.status
        updateLayerZ(status)
        val movedAtRest = playerMotionNeedsResync(status, syncedSheetTop, nativeSheet.top)
        val chrome = playerGlass()
        val slotRevision = if (Build.VERSION.SDK_INT >= 33) (chrome as? FragmentPhoneGlassSession)?.miniSlotRevision ?: 0 else 0
        if (!geometryDirty && !movedAtRest && configuration == root.resources.configuration &&
            chrome.playerBackdrop() === geometryBackdrop && slotRevision == phoneMiniSlotRevision) return

        val endpoints = updateGeometry(surface.snapshot()) ?: return
        if (!ownership.owned) return
        if (playerMotionNeedsResync(sheet.status, syncedSheetTop, nativeSheet.top, motionEndpoints, endpoints)) {
            motionEndpoints = endpoints
            syncMotion(1f, PlayerSheetStatus.EXPANDED)
        }
    }

    private fun updateLayerZ(status: PlayerSheetStatus) {
        val layerStatus = if (qualityDetailsOpen) PlayerSheetStatus.EXPANDED else status
        val z = playerLayerZ(layerStatus, navigation.z, navigationBlur?.z ?: navigation.z)
        if (layer.z != z) layer.z = z
    }

    /** Map the local image through every native scale, translation, and parent scroll. */
    private fun localBounds(view: View, body: Rect = Rect(0f, 0f, view.width.toFloat(), view.height.toFloat())): Rect {
        val rect = RectF(body.left, body.top, body.right, body.bottom)
        var child = view
        while (child !== root) {
            val parent = child.parent as? View ?: return Rect.Zero
            child.matrix.mapRect(rect)
            rect.offset((child.left - parent.scrollX).toFloat(), (child.top - parent.scrollY).toFloat())
            child = parent
        }
        rect.offset(-layer.left.toFloat(), -layer.top.toFloat())
        return Rect(rect.left, rect.top, rect.right, rect.bottom)
    }

    @Suppress("DEPRECATION")
    private fun updateGeometry(
        snapshot: FragmentPlayerSurfaceSnapshot, returning: Boolean = false,
        findArtwork: () -> View? = { snapshot.miniContent?.let(::miniArtwork) },
    ): IntOffset? {
        geometryDirty = false
        if (layer.width <= 0 || layer.height <= 0) {
            if (ownership.owned) ownership.clear()
            return null
        }
        val resources = root.resources
        val configurationChanged = configuration != resources.configuration
        if (configurationChanged) configuration = Configuration(resources.configuration)
        val density = resources.displayMetrics.density
        val layoutDirection = if (layer.layoutDirection == View.LAYOUT_DIRECTION_RTL) LayoutDirection.Rtl else LayoutDirection.Ltr
        val previous = sheet.geometry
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
        val nav = Rect((navigation.left - layer.left).toFloat(), (navigation.top - layer.top).toFloat(),
            (navigation.right - layer.left).toFloat(), (navigation.bottom - layer.top).toFloat())
        val chrome = playerGlass()
        geometryBackdrop = chrome.playerBackdrop()
        val slot: PlayerMiniSlot?
        val isPhone: Boolean
        if (Build.VERSION.SDK_INT >= 33) {
            val phone = chrome as? FragmentPhoneGlassSession
            val tablet = chrome as? FragmentTabletGlassSession
            isPhone = phone != null
            phoneMiniSlotRevision = phone?.miniSlotRevision ?: 0
            slot = phone?.playerMiniSlot() ?: tablet?.playerMiniSlot(maxOf(bars.bottom, cutout?.bottom ?: 0))
        } else {
            isPhone = false
            phoneMiniSlotRevision = 0
            slot = null
        }
        val slotBoundsInRoot = slot?.bounds
        val slotMoved = lastSlotBounds != slotBoundsInRoot
        lastSlotBounds = slotBoundsInRoot
        val backdrop = geometryBackdrop.takeIf { slot != null }
        val safe = PlayerInsets(maxOf(bars.left, cutout?.left ?: 0), maxOf(bars.top, cutout?.top ?: 0),
            maxOf(bars.right, cutout?.right ?: 0), maxOf(bars.bottom, cutout?.bottom ?: 0, slot?.bottomInset ?: 0))
        val coordinatorTop = (playback.coordinator.top - layer.top).toFloat()
        val endpoints = IntOffset(playback.collapsedTop, playback.expandedTop)
        val collapsedTop = coordinatorTop + endpoints.x
        val expandedTop = coordinatorTop + endpoints.y
        val frozen = previous.takeIf { ownership.owned && !returning && it.hostBounds == host &&
            sheet.status != PlayerSheetStatus.EXPANDED && !slotMoved &&
            it.collapsedSheetTop == collapsedTop && it.expandedSheetTop == expandedTop && it.systemBars == safe &&
            it.collapseHorizontal == (slot?.horizontal ?: 0f) && it.collapseVertical == (slot?.vertical ?: 0f) &&
            it.collapseContent == (slot?.content ?: 0f) }
        val resting = (!ownership.owned || returning) && sheet.p == 0f
        val slotBounds = slot?.bounds?.let {
            Rect(it.left.toFloat() - layer.left, it.top.toFloat() - layer.top,
                it.right.toFloat() - layer.left, it.bottom.toFloat() - layer.top)
        }
        // The phone's peek remains parked while the coordinator is hidden. Project its Mini
        // content and cover from the native panel into the live collapse slot for the return.
        val phoneMini = if (!resting && frozen == null && isPhone && slotBounds != null)
            snapshot.miniTouchPanel?.let { localBounds(it) }?.takeUnless { it.isEmpty } else null
        val offset = nativeMiniReturnOffset(resting, endpoints.x, snapshot.playerSheet.top, slotBounds, phoneMini)
        val content = snapshot.miniContent
        val contentBounds = frozen?.miniContentBounds ?: content?.let { localBounds(it).translate(0f, offset) }
            ?.takeIf { !it.isEmpty && host.intersect(it) == it }
        val native = if (frozen != null) frozen.nativeArtwork else findArtwork()?.let { view ->
            val bounds = localBounds(view).translate(0f, offset)
            if (bounds.isEmpty) null else ArtworkFrame(bounds, playback.miniArtworkRadius * bounds.width / view.width)
        } ?: previous.nativeArtwork?.takeIf { ownership.owned }
        // Only a resting native layer has a live lens. During expansion the slot is the return target.
        val measured = if (resting && slot?.input != null) {
            slot.material?.takeIf { it.isShown && it.isLaidOut && it.contentAlpha > 0f }?.let {
                localBounds(it, slot.input.materialBounds(it, slot.hintScale))
            }?.takeIf { !it.isEmpty && host.intersect(it) == it }
        } else null
        val mini = frozen?.miniMaterialBounds ?: measured ?: slotBounds ?: contentBounds
            ?: content?.takeIf { it.width > 0 && it.height > 0 }?.let {
                var child = it
                var bottom = collapsedTop + it.height
                while (child !== snapshot.playerSheet) {
                    bottom += child.top
                    child = child.parent as? View ?: return@let Rect.Zero
                }
                nativePlayerMini(host, density, bottom, nav.top.takeUnless { topNavigation }, safe)
            } ?: Rect.Zero
        val candidate = StandalonePlayerChromeGeometry(host, mini, collapsedTop, expandedTop,
            miniContentBounds = contentBounds ?: mini,
            miniRecording = previous.miniRecording?.takeIf {
                !configurationChanged && previous.hostBounds == host && previous.layoutDirection == layoutDirection &&
                    content != null && content.width == it.width && content.height == it.height
            },
            miniDarkFraction = if (frozen != null) frozen.miniDarkFraction else slot?.input?.darkFraction,
            topBarBounds = nav.takeIf { topNavigation }, bottomBarBounds = nav.takeUnless { topNavigation },
            systemBars = safe, cutout = cutout ?: PlayerInsets(), density = density, fontScale = configuration.fontScale,
            layoutDirection = layoutDirection,
            miniVisible = state.currentQueueId != null, backdrop = backdrop, glassEnabled = backdrop != null,
            screenCornerRadiusPx = screenRadius, collapseHorizontal = frozen?.collapseHorizontal ?: slot?.horizontal ?: 0f,
            collapseVertical = frozen?.collapseVertical ?: slot?.vertical ?: 0f,
            collapseContent = frozen?.collapseContent ?: slot?.content ?: 0f, nativeArtwork = native,
            isDark = configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES,
            regular = !settings.clearGlass, diffusion = settings.glassDiffusion,
            adaptiveForeground = settings.glassAdaptiveForegroundEnabled)
        val applied = ownership.applyGeometry(sheet, candidate, returning, qualityDetailsOpen) {
            refreshEditorialArtwork()
            updateLayerZ(sheet.status)
        }
        if (!applied) {
            geometryDirty = true
            return null
        }
        return endpoints
    }

    private fun onMix(sample: AutoMixVisualSample) {
        if (closed || isVideo) return
        val mix = state.autoMix
        if (!sample.appliesTo(state.currentQueueId)) {
            if (mix != null) {
                if (sample.stamp.serial == mix.serial && !sample.stamp.phase.visible) {
                    mix.sample = sample.copy(handoffMs = mix.sample.handoffMs ?: sample.handoffMs)
                }
                mix.leadArtwork = null
                state = state.copy(autoMix = null)
                refreshEditorialArtwork()
            }
        } else {
            val sameMix = mix?.takeIf { it.serial == sample.stamp.serial }
            val handedOff = sameMix?.sample?.handoffMs == null && sample.handoffMs != null
            if (sameMix != null) {
                sameMix.sample = sample
                if (handedOff) sameMix.leadArtwork = null
            } else state = state.copy(autoMix = state.queue.resolveMix(sample, mix, state.artwork))
            if (sameMix == null || handedOff) refreshEditorialArtwork()
        }
    }

    private fun refreshEditorialArtwork() {
        val layout = sheet.geometry.playerLayout()
        val artwork = state.editorialPlaybackArtwork
        val queueId = artwork?.queueId.takeIf { layout != null && started && !closed && !failing && !isVideo }
        if (ownership.owned && !isVideo) playback.ownEditorialArtwork(true)
        editorialPlayer.warm(queueId, artwork?.editorialArtwork, layout, settings.immersiveLandscapeArtworkEnabled)
    }

    private fun canPlayEditorialArtwork(): Boolean =
        started && active && ownership.owned && !closed && !failing && !isVideo &&
            sheet.status == PlayerSheetStatus.EXPANDED && layer.isShown

    private fun prepareEditorialArtwork(queueId: Long, url: String): Boolean {
        val artwork = state.editorialPlaybackArtwork ?: return false
        val art = artwork.editorialArtwork ?: return false
        return canPlayEditorialArtwork() &&
            root.isAttachedToWindow && root.windowVisibility == View.VISIBLE &&
            artwork.queueId == queueId && art.containsUrl(url) &&
            playback.prepareEditorialArtwork()
    }

    private fun handBackEditorialArtwork() {
        editorialPlayer.release()
        playback.ownEditorialArtwork(false)
    }

    private fun publish(next: PlaybackSnapshot) {
        if (closed || failing) return
        if (restore?.canRestore(playback.serviceGeneration, snapshot = next,
                supportsMusicVideo = playback.supportsMusicVideo) == false) discardRestore()
        if (sheet.geometry.miniRecording != null &&
            (state.currentQueueId != next.queue.currentId || state.mediaId != next.mediaId ||
                state.title != next.title || state.artist != next.artist || state.isPlaying != next.playing)) {
            sheet.updateGeometry(sheet.geometry.copy(miniRecording = null))
        }
        // A transport tap does not need to rebuild lyrics, artwork or the queue.
        val previous = last
        if (previous != null && !next.isVideo && sheet.status == PlayerSheetStatus.EXPANDED && ownership.owned &&
            (previous.playing != next.playing || previous.buffering != next.buffering) &&
            settings == lastPublishedSettings && previous.copy(playing = next.playing, buffering = next.buffering) == next) {
            last = next
            state = state.copy(isPlaying = next.playing, isBuffering = next.buffering)
            return
        }
        val settings = config.settings()
        if (next == last && settings == lastPublishedSettings) return
        lastPublishedSettings = settings
        if (this.settings != settings) geometryDirty = true
        this.settings = settings
        val queue = if (last?.queue == next.queue && state.queue.serviceGeneration == next.serviceGeneration) state.queue
        else next.queue.playerQueue(state.queue.generation + 1, next.serviceGeneration,
            playback::cachedQueueArtwork, playback::queueArtwork)
        val wasVideo = isVideo
        if (state.currentQueueId != queue.currentQueueId || state.mediaId != next.mediaId || wasVideo != next.isVideo) {
            closePlaybackMenu()
        }
        last = next
        if (!wasVideo && next.isVideo && playback.supportsMusicVideo) handBackEditorialArtwork()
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
            PlayerLyricsState(
                song = it.song, typography = settings.lyricsTypography,
                theme = playback.lyricsTheme, observeTypeface = playback::observeTypeface,
                lightweight = settings.lyricsLightweightMode, pronunciationAsPrimary = it.pronunciationAsPrimary,
                showHdrReference = settings.lyricsHdrGlow && settings.lyricsHdrReference,
                distanceBlur = settings.futureBlurEnabled, blurOffsetPx = settings.lyricBlurRadiusOffsetPx,
                translation = it.translation, pronunciation = it.pronunciation, offsetMs = it.offsetMs,
            )
        } ?: PlayerLyricsState()
        val hadTrack = state.currentQueueId != null
        state = StandalonePlayerState(next.mediaId, next.title, next.artist, next.album, queue,
            next.playing, next.buffering, next.shuffle == true,
            when (next.repeat) { 1 -> RepeatMode.One; 2 -> RepeatMode.All; else -> RepeatMode.Off },
            next.favorite, PlayerCapabilities(next.canToggle, next.previous, next.next, next.canSeek,
                next.shuffle != null, next.repeat != null, next.canFavorite, next.more, true, variant != null,
                canOpenAudioQualitySettings = playback.canOpenAudioQualitySettings, canNavigateTitle = next.canNavigateTitle,
                canToggleFavorite = next.canToggleFavorite),
            PlayerArtworkState(queue.currentQueueId, next.mediaId, next.artworkKey, next.generation, next.bitmap, next.color,
                pending = next.artworkPending, editorialArtwork = next.editorialArtwork),
            page = state.page.copy(lyrics = availability),
            autoMixEnabled = settings.autoMixEnabled.takeIf { !next.isVideo && playback.canSetAutoMix },
            autoplay = next.autoplay,
            autoMix = state.autoMix?.takeUnless { next.isVideo }?.let { queue.resolveMix(it.sample, it, state.artwork) },
            audioQuality = PlayerAudioQualityState(variant, next.bitDepth, next.sampleRate, next.codec, next.hiResAvailable),
            isVideo = next.isVideo,
            videoAspectRatio = next.videoAspectRatio, lyricsMenu = next.lyricsMenu, moreActions = state.moreActions,
            explicit = next.explicit, vocalAttenuation = next.vocalAttenuation, titleActions = state.titleActions)
        syncNativeMini()
        if (usesNativeVideoPlayer) releaseTouch()
        if (sheet.status == PlayerSheetStatus.EXPANDED) ownMusicVideoCard()
        when (videoTransition(wasVideo, next.isVideo, ownership.owned,
                playback.expanded, queue.currentQueueId != null, playback.supportsMusicVideo)) {
            VideoTransition.RELEASE_TO_VIDEO -> ownership.releaseForVideo {
                runCatching { playback.syncMotion(1f, 3) }.onFailure {
                    ModernXposedRuntime.log("Failed to keep native sheet expanded for video", it)
                }
                sheet.reset(true)
            }
            VideoTransition.RETAKE_EXPANDED -> open(false)
            VideoTransition.NONE -> if (!usesNativeVideoPlayer && hadTrack != (queue.currentQueueId != null)) {
                if (queue.currentQueueId == null) {
                    releaseTouch()
                    if (!qualityDetailsOpen) ownership.clear()
                    sheet.updateGeometry(sheet.geometry.copy(miniVisible = false))
                } else {
                    root.invalidate()
                }
            }
        }
        root.invalidate()
        refreshEditorialArtwork()
    }

    override fun positionMs() = playback.positionMs()
    override fun durationMs() = playback.durationMs()
    override fun togglePlayPause() = playback.perform(PlaybackAction.TOGGLE)
    override fun previous() = playback.perform(PlaybackAction.PREVIOUS)
    override fun next() = playback.perform(PlaybackAction.NEXT)
    override fun swipeTrack(currentId: Long, targetId: Long, forward: Boolean) =
        playback.swipeTrack(currentId, targetId, forward)
    override fun seekTo(positionMs: Long) = playback.perform(PlaybackAction.SEEK, positionMs)
    override fun toggleShuffle() = playback.perform(PlaybackAction.SHUFFLE)
    override fun toggleAutoplay() = playback.perform(PlaybackAction.AUTOPLAY)
    override fun toggleAutoMix() {
        val enabled = state.autoMixEnabled ?: return
        if (playback.setAutoMix(!enabled)) state = state.copy(autoMixEnabled = !enabled)
    }
    override fun setVocalAttenuationEnabled(queueId: Long, enabled: Boolean) {
        if (active && ownership.owned && sheet.status == PlayerSheetStatus.EXPANDED && state.page.overlay == null)
            playback.setVocalAttenuationEnabled(queueId, enabled)
    }
    override fun setVocalAttenuationLevel(queueId: Long, level: Float) {
        if (active && ownership.owned && sheet.status == PlayerSheetStatus.EXPANDED && state.page.overlay == null)
            playback.setVocalAttenuationLevel(queueId, level)
    }
    override fun cycleRepeat() = playback.perform(PlaybackAction.REPEAT)
    override fun toggleFavorite() = playback.perform(PlaybackAction.FAVORITE)
    override fun openTitleNavigation(queueId: Long) {
        if (!active || closed || failing || !ownership.owned || sheet.status != PlayerSheetStatus.EXPANDED ||
            state.page.overlay != null || queueId != state.currentQueueId || !state.capabilities.canNavigateTitle) return
        val rows = playback.openTitleNavigation(queueId)
        if (rows.isNotEmpty()) {
            state = state.copy(page = state.page.copy(overlay = PlayerOverlay.TitleNavigation), titleActions = rows)
        }
    }

    override fun selectTitleAction(position: Int) {
        if (state.page.overlay != PlayerOverlay.TitleNavigation) return
        val action = state.titleActions[position]
        closeOverlay()
        if (active && !closed && !failing && ownership.owned && sheet.status == PlayerSheetStatus.EXPANDED) action.select()
    }

    override fun showMore() {
        if (!active || closed || failing || sheet.status != PlayerSheetStatus.EXPANDED || state.page.overlay != null) return
        state = state.copy(page = state.page.copy(overlay = PlayerOverlay.More))
        playback.openMoreActions { rows ->
            if (state.page.overlay == PlayerOverlay.More) {
                if (rows.isNullOrEmpty()) closeOverlay()
                else state = state.copy(moreActions = rows)
            }
        }
    }
    override fun selectMoreAction(position: Int) {
        val action = state.moreActions?.firstOrNull { it.position == position && it.enabled } ?: return
        state = state.copy(page = state.page.copy(overlay = null), moreActions = null)
        playback.selectMoreAction(position)
        if (action.collapsesPlayer) sheet.collapse()
    }
    override fun selectOutput() = playback.perform(PlaybackAction.OUTPUT)
    override fun moveQueueItem(id: Long, target: Long) = playback.moveQueueItem(id, target)
    override fun removeQueueItem(queueId: Long) = playback.removeQueueItem(queueId)
    override fun playQueueItem(queueId: Long) = playback.perform(PlaybackAction.PLAY_QUEUE, queueId)
    override fun requestExpand() = sheet.expand()
    override fun requestCollapse() = sheet.collapse()
    override fun musicVideoTextureChanged(texture: SurfaceTexture, available: Boolean) {
        playback.musicVideoTextureChanged(texture, available)
    }
    override fun launchMusicVideoFullScreen() {
        if (active && !closed && !failing && ownership.owned && isVideo && sheet.status == PlayerSheetStatus.EXPANDED) {
            statusBar.close()
            playback.launchMusicVideoFullScreen()
        }
    }
    override fun showQualityDetails() {
        if (!active || closed || failing || sheet.status != PlayerSheetStatus.EXPANDED ||
            state.page.overlay != null || state.audioQuality.variant == null) return
        state = state.copy(page = state.page.copy(overlay = PlayerOverlay.QualityDetails),
            capabilities = state.capabilities.copy(canOpenAudioQualitySettings = playback.canOpenAudioQualitySettings))
    }
    override fun openAudioQualitySettings() {
        if (active && !closed && !failing && ownership.owned && sheet.status == PlayerSheetStatus.EXPANDED &&
            state.page.overlay == null && state.audioQuality.variant != null) {
            playback.perform(PlaybackAction.AUDIO_QUALITY_SETTINGS)
        }
    }
    override fun closeOverlay() {
        val overlay = state.page.overlay
        state = state.copy(page = state.page.copy(overlay = null), moreActions = null, titleActions = emptyList())
        if (overlay == PlayerOverlay.More) playback.closeMoreActions()
        if (overlay == PlayerOverlay.QualityDetails && ownership.owned && (state.currentQueueId == null ||
                sheet.status == PlayerSheetStatus.COLLAPSED || sheet.status == PlayerSheetStatus.HIDDEN)) {
            ownership.clear()
            updateLayerZ(sheet.status)
        }
    }

    private fun closePlaybackMenu() {
        if (state.page.overlay == PlayerOverlay.More || state.page.overlay == PlayerOverlay.TitleNavigation) closeOverlay()
    }
    override fun performLyricsMenuAction(queueId: Long, songId: Long?, action: TabletTranslationAction) =
        playback.performLyricsMenuAction(queueId, songId, action)
    override fun setControlsVisible(visible: Boolean) { state = state.copy(page = state.page.copy(controlsVisible = visible)) }
    override fun selectDetail(detail: PlayerDetail?) {
        val layout = sheet.geometry.playerLayout()
        if (layout == PlayerLayout.Portrait && detail != null &&
            (detail != PlayerDetail.Lyrics || state.page.lyrics != LyricsAvailability.Missing)) {
            editorialPlayer.pause()
        }
        playback.showQueue(detail == PlayerDetail.Queue)
        state = state.copy(page = state.page.selectDetail(detail, layout == PlayerLayout.Tablet))
    }

    fun refreshSettings() {
        val latest = config.settings()
        if (settings != latest) geometryDirty = true
        settings = latest
        syncNativeMini()
        refreshEditorialArtwork()
        playback.refresh()
        root.invalidate()
    }

    fun updateMaterial(settings: ModuleSettings) {
        this.settings = settings
        geometryDirty = true
        refreshEditorialArtwork()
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

    fun visible(started: Boolean) {
        this.started = started
        syncNativeMini()
        if (started) {
            geometryDirty = true
            root.invalidate()
            refreshEditorialArtwork()
        } else {
            statusBar.close()
            closePlaybackMenu()
            editorialPlayer.release()
            playback.releaseMusicVideoCard()
        }
    }

    fun foreground(active: Boolean) {
        if (active) started = true
        this.active = active
        if (!active) {
            statusBar.close()
            closePlaybackMenu()
            editorialPlayer.pause()
            if (draggingMini) sheet.endDrag(0f, cancelled = true)
            releaseTouch()
            predictiveBack.cancel()
        } else {
            geometryDirty = true
            root.invalidate()
            refreshEditorialArtwork()
            if (sheet.status != PlayerSheetStatus.COLLAPSED && sheet.status != PlayerSheetStatus.HIDDEN)
                ownMusicVideoCard(resuming = true)
        }
        layer.foreground(active)
        playback.foreground(active)
    }

    private fun fail(error: Throwable) {
        if (closed || failing) return
        failing = true
        finishRestore()
        root.post {
            if (closed) return@post
            restoreNativeAfterFailure(error)
            fallback(error)
        }
    }

    fun restoreNativeAfterFailure(error: Throwable) {
        if (closed) return
        runCatching { close() }.onFailure(error::addSuppressed)
        if (replayOpenOnFailure) runCatching { playback.restoreNativeOpen() }.onFailure(error::addSuppressed)
    }

    private fun detachLayer() {
        editorialPlayer.pause()
        layer.routeTouch = null
        layer.onRenderFailure = null
        layer.setOnApplyWindowInsetsListener(null)
        root.removeView(layer)
    }

    override fun close() {
        if (closed) return
        closed = true
        nativeMini.close()
        finishRestore()
        root.viewTreeObserver.takeIf { it.isAlive }?.let {
            it.removeOnGlobalLayoutListener(layout)
        }
        releaseTouch()
        scope.cancel()
        try {
            if (ownership.owned) ownership.clear() else handBackEditorialArtwork()
        } finally {
            try { statusBar.close() } finally {
                try { playback.close() } finally { detachLayer() }
            }
        }
    }
}
