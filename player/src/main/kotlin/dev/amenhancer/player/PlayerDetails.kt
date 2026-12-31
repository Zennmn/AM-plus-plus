package dev.amenhancer.player

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.*
import androidx.compose.ui.viewinterop.AndroidView
import dev.amenhancer.module.hook.*
import dev.amenhancer.module.i18n.ModuleText.*
import dev.amenhancer.player.background.LyricBackdrop
import dev.amenhancer.player.contract.*
import io.github.zennmn.lyrickt.LyricInkTheme
import io.github.zennmn.lyrickt.LyricSong
import io.github.zennmn.lyrickt.LyricTypography
import io.github.zennmn.lyrickt.NativeLyricsView
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

internal const val LyricSeekPollMs = 50L

internal class LyricSeek(private val seek: (Long) -> Unit) {
    var latestRequest by mutableStateOf<PendingLyricSeek?>(null)
        private set
    var pollingLyrics by mutableStateOf(false)
    var dragPositionMs by mutableStateOf<Long?>(null)
    // The progress control owns the buffering deadline and checks duration,
    // command availability and target together. Do not accept an earlier transient
    // sample in the lyric poller while that control is still holding its target.
    var pendingRail by mutableStateOf<PendingSeek?>(null)
    // Completing a request must not restart polling before its position is drawn.
    private var awaiting = false
    private var supersededRequest: PendingLyricSeek? = null
    val receipt get() = if (awaiting) latestRequest else null

    fun request(position: Long, from: Long, now: Long, rail: PendingSeek? = null): PendingLyricSeek {
        supersededRequest = receipt?.takeUnless { it.expired(now) || it.targetMs == position }
        val request = PendingLyricSeek(position, from, now)
        pendingRail = rail
        awaiting = true
        latestRequest = request
        seek(position)
        return request
    }

    fun pending(position: Long, playing: Boolean, now: Long): Boolean {
        val request = receipt ?: return false
        val target = request.targetMs
        val origin = request.originMs
        val old = supersededRequest
        val elapsed = now - request.requestedAt
        val error = abs(position - target)
        val nearTarget = error == 0L || error < abs(position - origin)
        // Returning to the original position can look like a landing before either seek reaches the browser.
        val settlingOrigin = old != null && target == origin && elapsed < 2 * LyricSeekPollMs
        // A playing sample can move into the landing window before the host applies the latest seek.
        val couldBeOldPlayback = playing && (target != origin && position - origin in 0L..elapsed ||
            old != null && position - old.targetMs in 0L..(now - old.requestedAt))
        val landed = !settlingOrigin && !couldBeOldPlayback && (position != 0L || target == 0L) &&
            request.landed(position, playing, nearTarget, now) && (old == null || error < abs(position - old.targetMs))
        if (!request.expired(now) && !landed) return true
        awaiting = false
        return false
    }

    inline fun framePosition(read: () -> Long): Long? = if (receipt == null && dragPositionMs == null) read() else null

    inline fun pollOutsideLyrics(playing: Boolean, now: Long, read: () -> Long): Boolean =
        !pollingLyrics && receipt != null && pending(read().coerceAtLeast(0L), playing, now)

    fun positionForInstall(now: Long, read: () -> Long): Long? {
        pendingRail?.let { return it.railTime.first }
        if (receipt?.expired(now) == false) return null
        awaiting = false
        return read()
    }
}

internal fun lyricsMotionActive(foreground: Boolean, sheet: PlayerSheetStatus) =
    foreground && sheet != PlayerSheetStatus.COLLAPSED && sheet != PlayerSheetStatus.HIDDEN

internal class LyricHost(context: Context, theme: LyricInkTheme, private val focusClearancePx: Float? = null) :
    NativeLyricsView(context, theme, applyViewportFade = false) {
    init { wordLeadMs = 50L }

    var backdrop: LyricBackdrop? = null
    var origin = Offset.Zero
    override fun backdropLuminanceAt(x: Float, y: Float): Float =
        backdrop?.luminance(x + origin.x, y + origin.y) ?: 0f

    // Read by the fade brush only. Use the measured group, including translations and readings.
    var focusTopPx by mutableFloatStateOf(0f)
        private set
    var focusBottomPx by mutableFloatStateOf(0f)
        private set

    override fun focusTop(rowHeight: Int): Float {
        val top = super.focusTop(rowHeight)
        val clearance = focusClearancePx ?: return top
        // Give up the fade margin before cropping the first line of a wrapped group.
        val aligned = maxOf(top, minOf(clearance, (height - rowHeight).coerceAtLeast(0).toFloat()))
        focusTopPx = aligned
        focusBottomPx = aligned + rowHeight
        return aligned
    }

    var touch: ((Boolean) -> Unit)? = null
    var swipe: ((Boolean) -> Unit)? = null
    var installed: PreparedSong? = null
        private set
    private var installedPlaybackId: Any? = null
    private var playbackActive = true
    var acceptsInput = false
        private set
    private var touching = false
    private val gesture = LyricSwipe(ViewConfiguration.get(context).scaledTouchSlop)

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (!acceptsInput) return false
        val action = event.actionMasked
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                gesture.begin(Offset(event.x, event.y))
                touching = true
                touch?.invoke(true)
            }
            MotionEvent.ACTION_MOVE -> if (touching) {
                gesture.move(Offset(event.x, event.y))?.let { swipe?.invoke(it) }
            }
        }
        var handled = false
        try {
            handled = super.dispatchTouchEvent(event)
            return handled
        } finally {
            if (!handled || action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                endTouch()
            }
        }
    }

    private fun endTouch() {
        gesture.reset()
        if (!touching) return
        touching = false
        touch?.invoke(false)
    }

    fun hasInstalledSong(playbackId: Any?): Boolean = installed != null && installedPlaybackId == playbackId

    var previewedRequest: PendingLyricSeek? = null

    fun updateDrag(target: Long?, seek: LyricSeek, clock: StandalonePlayerClock, playing: Boolean) {
        if (target != null) {
            previewSeek(target, dragging = true)
        } else if (isScrubbing || seek.pendingRail != null) {
            // A commit can end at a different coordinate than the last MOVE. On
            // cancellation restore the outstanding seek, or the current host clock.
            val pending = seek.receipt
            previewedRequest = pending
            if (pending != null) previewSeek(pending.targetMs)
            else confirmSeek(clock.positionMs(), playing)
        }
    }

    fun updateInput(enabled: Boolean, playbackId: Any?) {
        acceptsInput = enabled && playbackId != null && hasInstalledSong(playbackId)
        importantForAccessibility = if (acceptsInput) IMPORTANT_FOR_ACCESSIBILITY_AUTO
            else IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        if (acceptsInput || !touching) return
        val now = SystemClock.uptimeMillis()
        val cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
        try {
            super.dispatchTouchEvent(cancel)
        } finally {
            cancel.recycle()
            endTouch()
        }
    }

    fun install(
        prepared: PreparedSong?, playbackId: Any?, positionMs: () -> Long?, playing: Boolean, active: Boolean = true,
    ): Boolean {
        val sameTrack = hasInstalledSong(playbackId)
        if (active != playbackActive) {
            // Align a preloaded document while motion is still paused, before its first visible frame.
            if (active && sameTrack && prepared != null) {
                positionMs()?.let { confirmSeek(it, playing) }
            }
            setMotionPaused(!active)
            playbackActive = active
        }
        if (installed === prepared && installedPlaybackId == playbackId) return false
        if (!sameTrack || prepared == null) {
            previewedRequest = null
            updateInput(false, null)
        }
        when {
            prepared == null -> setSong(null)
            sameTrack -> replacePreparedSong(prepared)
            active -> setPreparedSong(prepared, positionMs(), playing)
            else -> setPreparedSong(prepared)
        }
        installed = prepared
        installedPlaybackId = playbackId
        return true
    }

    override fun onDetachedFromWindow() {
        endTouch()
        super.onDetachedFromWindow()
    }

    fun release() {
        updateInput(false, null)
        touch = null
        swipe = null
        onSeek = null
        onLyricLongPress = null
        playbackPositionReader = null
        hdrHeadroom = 1f
        backdrop = null
        previewedRequest = null
        setSong(null)
        installed = null
        installedPlaybackId = null
    }
}

internal val NarrowLyricsFocusClearance = 8.dp
private val TabletLyricsEdgeFade = 100.dp

internal fun tabletLyricsFadeStops(height: Float, edge: Float): List<Pair<Float, Color>> {
    val fraction = (edge / height.coerceAtLeast(1f)).coerceIn(0f, .5f)
    return listOf(0f to Color.Transparent, fraction to Color.White,
        1f - fraction to Color.White, 1f to Color.Transparent)
}

internal fun Modifier.viewportFade(
    top: Dp, tablet: Boolean = false,
    range: (Float) -> ClosedFloatingPointRange<Float>,
    landscapeFocus: (() -> LyricHost?)? = null,
) = drawWithCache {
    val mask = if (tablet) Brush.verticalGradient(*tabletLyricsFadeStops(size.height, TabletLyricsEdgeFade.toPx()).toTypedArray())
    else {
        val h = size.height.coerceAtLeast(1f)
        val fade = range(h)
        val focus = landscapeFocus?.invoke()
        val upper = focus?.let { minOf(it.focusTopPx, h * .17f) } ?: top.toPx()
        // Keep a soft lower edge after the controls disappear, never over the focused group.
        val lower = focus?.let { maxOf(it.focusBottomPx, h * .66f) } ?: h
        val start = (minOf(fade.start, lower) / h).coerceIn(0f, 1f)
        val end = (fade.endInclusive / h).coerceIn(start, 1f)
        val tail = when {
            lower < h -> 0f
            fade.start >= h -> 1f
            fade.endInclusive <= h -> 0f
            else -> (fade.endInclusive - h) / (fade.endInclusive - fade.start)
        }
        Brush.verticalGradient(
            0f to if (upper > 0f) Color.Transparent else Color.Black,
            (upper / h).coerceIn(0f, start) to Color.Black,
            start to Color.Black,
            end to Color.Black.copy(alpha = tail),
            endY = h,
        )
    }
    onDrawWithContent {
        drawContent()
        drawRect(mask, blendMode = BlendMode.DstIn)
    }
}

internal fun PointerInputChange.isLyricsTapCandidate(down: PointerInputChange, slop: Float, timeout: Long) =
    id == down.id && uptimeMillis - down.uptimeMillis < timeout && (position - down.position).getDistance() <= slop

private fun Modifier.lyricsControls(actions: StandalonePlayerActions, visible: Boolean, controlsHeightPx: Float) =
    semantics { onClick { actions.setControlsVisible(true); true } }.pointerInput(actions, visible, controlsHeightPx) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (!inLyricsControlsArea(down.position.y, size.height, controlsHeightPx)) return@awaitEachGesture
            while (true) {
                val change = awaitPointerEvent(PointerEventPass.Initial).changes.singleOrNull() ?: break
                if (!change.isLyricsTapCandidate(down, viewConfiguration.touchSlop, viewConfiguration.longPressTimeoutMillis)) break
                if (change.changedToUpIgnoreConsumed()) {
                    // Claim the release before NativeLyricsView can seek.
                    if (!change.isConsumed) {
                        change.consume()
                        actions.setControlsVisible(!visible)
                    }
                    break
                }
            }
        }
    }

@Composable
internal fun PlayerUi.LyricsPage(
    modifier: Modifier, layout: PlayerLayout, coverCenter: Float?, controlsHeightPx: Float,
    selected: Boolean, lyricInset: Dp = 0.dp,
    fade: (Float) -> ClosedFloatingPointRange<Float>,
) {
    val tablet = layout == PlayerLayout.Tablet
    val active = lyricsMotionActive(hostVisible, artwork.sheet.status)
    val playing = state.isPlaying
    val playbackId = state.lyricsPlaybackId
    val available = state.page.lyrics == LyricsAvailability.Available
    val song = lyrics.song.takeIf { available }
    val prepared = key(playbackId) {
        produceState<Pair<LyricSong, NativeLyricsView.PreparedSong>?>(null, song) {
            if (song != null) {
                val hint = if (active && song.timing != "None") {
                    val media = lyricSeek.dragPositionMs ?: lyricSeek.receipt?.targetMs ?: clock.positionMs()
                    (media - lyrics.offsetMs).coerceAtLeast(0L)
                } else 0L
                value = withContext(Dispatchers.Default) { song to NativeLyricsView.prepareSong(song, hint) }
            }
        }.value
    }
    val pageInput = selected && active && controlsActive && artwork.sheet.status == PlayerSheetStatus.EXPANDED &&
        state.page.overlay == null && lyricsMenu?.blocking != true
    val gestures = !tablet && pageInput && available && playbackId != null && prepared != null
    val controls = if (gestures) Modifier.lyricsControls(actions, state.page.controlsVisible, controlsHeightPx) else Modifier
    BoxWithConstraints(modifier.then(controls), contentAlignment = Alignment.Center) {
        var host by remember { mutableStateOf<LyricHost?>(null) }
        val document = prepared?.first ?: song
        if (prepared == null) {
            BasicText(text(if (song == null && state.page.lyrics == LyricsAvailability.Missing)
                PLAYER_NO_LYRICS else FETCHING_LYRICS), style = TextStyle(Color.White.copy(alpha = .7f), 16.sp))
            if (!tablet || document == null) return@BoxWithConstraints
        }
        val bounds = artwork.sheet.geometry.hostBounds
        val density = LocalDensity.current
        val context = androidx.compose.ui.platform.LocalContext.current
        val handset = remember(context, density) { HandsetLyricInsets(context) }
        val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
        val toolClearance = with(density) {
            if (tablet && (state.lyricsMenu?.buttonIconRes?.let { it != 0 } == true || state.vocalAttenuation != null)) {
                TabletLyricsMenuClearance.roundToPx()
            } else 0
        }
        val plain = document?.timing == "None"
        // The row renderer already excludes highlighted voices, browsing and lightweight mode.
        val narrowTimed = layout == PlayerLayout.Narrow && !plain
        val blurOffset = if (narrowTimed) {
            lyrics.blurOffsetPx + with(density) { 1.75.dp.roundToPx() }
        } else lyrics.blurOffsetPx
        val topFade = if (layout == PlayerLayout.Narrow) 20.dp else 60.dp
        val viewport = remember(bounds, density, constraints, layout, coverCenter, lyricInset, plain, toolClearance, rtl) {
            if (layout == PlayerLayout.Narrow && !plain) {
                // Center the entire timed row, including wrapped words and pronunciation.
                LyricViewport(lyricFocusCenter(with(density) { lyricInset.toPx() }, constraints.maxHeight),
                    LyricTypography(leftContentInsetDp = 28f, rightContentInsetDp = 28f))
            } else if (coverCenter != null) {
                val metrics = TabletTypographyMetrics(bounds.width.toInt(), bounds.height.toInt(),
                    constraints.maxWidth, toolClearance, density.density, density.fontScale)
                val typography = tabletTypography(metrics, context.resources.displayMetrics)
                LyricViewport(lyricFocusCenter(coverCenter, constraints.maxHeight),
                    if (rtl) typography.copy(leftContentInsetDp = typography.rightContentInsetDp,
                        rightContentInsetDp = typography.leftContentInsetDp) else typography)
            } else handset.viewport(bounds.height.toInt())
        }
        val style = viewport.style(plain, lyrics.typography, lyrics.pronunciationAsPrimary)
        val hdr = if (selected && active) LocalLyricHdr.current else null
        val layer = Modifier.playerAdditiveLayer(lyricHighlights = hdr != null) { LayerOutsets(left = 8.dp, right = 8.dp) }
        val composite = if (Build.VERSION.SDK_INT >= 36 && selected && active && lyrics.showHdrReference &&
            !lyrics.lightweight && document?.timing == "Word") {
            val chart = remember(hdr, locale) {
                LyricHdrReference(hdr, text(LYRICS_HDR_DIRECT), text(LYRICS_HDR_BLENDED))
            }
            chart.outside.then(layer).then(chart.inside)
        } else layer
        AndroidView(
            modifier = Modifier.fillMaxSize()
                .onGloballyPositioned { host?.origin = it.positionInRoot() }
                .then(composite)
                .viewportFade(topFade, tablet, fade, if (narrowTimed) ({ host }) else null),
            factory = { context ->
                val clearance = if (layout == PlayerLayout.Narrow) with(density) { NarrowLyricsFocusClearance.toPx() } else null
                LyricHost(context, lyrics.theme, clearance).also { host = it }
            },
            onRelease = {
                if (host === it) host = null
                it.release()
            },
            update = { view ->
                view.touch = onChildTouch
                view.backdrop = lyricBackdrop
                view.hdrHeadroom = hdr?.floatValue ?: 1f
                view.swipe = if (gestures) actions::setControlsVisible else null
                view.playbackPositionReader = if (!active) null else { { lyricSeek.framePosition(clock::positionMs) } }
                view.lyricOffsetMs = lyrics.offsetMs
                view.onSeek = if (caps.canSeek) { target ->
                    if (view.acceptsInput) view.previewedRequest = lyricSeek.request(target, clock.positionMs(), SystemClock.uptimeMillis())
                } else null
                view.onLyricLongPress = lyrics.onLyricLongPress?.let { press -> { view.acceptsInput && press(it) } }
                val extraTop = with(density) { lyricInset.roundToPx() }
                view.setViewport(viewport.focusCenter, style, viewport.topInset(plain, extraTop, handset.staticMargin))
                view.setFontWeight(lyrics.typography.fontWeight)
                view.setLightweightMode(lyrics.lightweight)
                view.setDistanceBlur(lyrics.distanceBlur, blurOffset)
                view.showAnnotations(lyrics.translation, lyrics.pronunciation)
                view.install(prepared?.second, playbackId, {
                    lyricSeek.positionForInstall(SystemClock.uptimeMillis(), clock::positionMs)
                }, playing, active)
                view.updateInput(pageInput && available, playbackId)
            },
        )
        // Observe only this gesture. Pointer movement must not run the whole AndroidView update.
        val previewEnabled = selected && active && available
        val pendingRail = lyricSeek.pendingRail
        LaunchedEffect(host, prepared, lyricSeek, clock, playing, previewEnabled, pendingRail) {
            val view = host ?: return@LaunchedEffect
            if (!previewEnabled) {
                if (view.isScrubbing) view.updateDrag(null, lyricSeek, clock, playing)
                return@LaunchedEffect
            }
            snapshotFlow { lyricSeek.dragPositionMs }.collect { target ->
                view.updateDrag(target, lyricSeek, clock, playing)
            }
        }
        DisposableEffect(host, lyrics.observeTypeface) {
            val observation = host?.let { view -> lyrics.observeTypeface?.invoke { view.refreshTypeface() } }
            onDispose { observation?.close() }
        }
        if (active && prepared != null && host != null) DisposableEffect(lyricSeek) {
            lyricSeek.pollingLyrics = true
            onDispose { lyricSeek.pollingLyrics = false }
        }
        LaunchedEffect(host, clock, playing, active, prepared, lyricSeek, lyricSeek.latestRequest, pendingRail) {
            if (!active || prepared == null || pendingRail != null) return@LaunchedEffect
            val view = host ?: return@LaunchedEffect
            while (lyricSeek.pollingLyrics && lyricSeek.pendingRail == null) {
                if (view.hasInstalledSong(playbackId) && !view.isScrubbing && lyricSeek.dragPositionMs == null) {
                    val position = clock.positionMs().coerceAtLeast(0)
                    val request = lyricSeek.receipt
                    if (request == null) {
                        view.syncPlayback(position, playing)
                    } else if (!lyricSeek.pending(position, playing, SystemClock.uptimeMillis())) {
                        view.confirmSeek(position, playing, request.targetMs.takeIf { request === view.previewedRequest })
                        view.previewedRequest = null
                    }
                }
                delay(if (lyricSeek.receipt != null) LyricSeekPollMs else 500L)
            }
        }
    }
}
