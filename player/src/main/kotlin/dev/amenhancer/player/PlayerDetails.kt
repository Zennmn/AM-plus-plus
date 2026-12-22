package dev.amenhancer.player

import android.content.Context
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.*
import androidx.compose.ui.viewinterop.AndroidView
import dev.amenhancer.module.hook.*
import dev.amenhancer.module.i18n.ModuleText.*
import dev.amenhancer.player.contract.*
import io.github.zennmn.lyrickt.LyricInkTheme
import io.github.zennmn.lyrickt.LyricSong
import io.github.zennmn.lyrickt.NativeLyricsView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

internal class LyricSeek(private val seek: (Long) -> Unit) {
    var receipt by mutableStateOf<PendingLyricSeek?>(null)
        private set

    fun request(position: Long, from: Long, now: Long) {
        receipt = PendingLyricSeek(position, from, now)
        seek(position)
    }

    fun pending(position: Long, now: Long): Boolean {
        val request = receipt ?: return false
        // The browser has no discontinuity callback here. An exact landing is authoritative.
        if (!request.expired(now) && !request.landed(position, false, position == request.targetMs, now)) return true
        receipt = null
        return false
    }

    inline fun framePosition(read: () -> Long): Long? = if (receipt == null) read() else null
}

internal fun lyricsMotionActive(selected: Boolean, foreground: Boolean, sheet: PlayerSheetStatus) =
    selected && foreground && sheet != PlayerSheetStatus.COLLAPSED && sheet != PlayerSheetStatus.HIDDEN

internal class LyricHost(context: Context, theme: LyricInkTheme) :
    NativeLyricsView(context, theme, applyViewportFade = false) {
    init { wordLeadMs = 50L }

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
        prepared: PreparedSong?, playbackId: Any?, positionMs: () -> Long, playing: Boolean, active: Boolean = true,
    ): Boolean {
        val sameTrack = hasInstalledSong(playbackId)
        if (active != playbackActive) {
            // Align a preloaded document while motion is still paused, before its first visible frame.
            if (active && sameTrack && prepared != null) syncPlayback(positionMs(), playing, discontinuity = true)
            setMotionPaused(!active)
            playbackActive = active
        }
        if (installed === prepared && installedPlaybackId == playbackId) return false
        if (!sameTrack || prepared == null) updateInput(false, null)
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
        setSong(null)
        installed = null
        installedPlaybackId = null
    }
}

private val TabletLyricsEdgeFade = 100.dp

internal fun tabletLyricsFadeStops(height: Float, edge: Float): List<Pair<Float, Color>> {
    val fraction = (edge / height.coerceAtLeast(1f)).coerceIn(0f, .5f)
    return listOf(0f to Color.Transparent, fraction to Color.White,
        1f - fraction to Color.White, 1f to Color.Transparent)
}

internal fun Modifier.viewportFade(
    top: Dp, tablet: Boolean = false,
    range: (Float) -> ClosedFloatingPointRange<Float>,
) = drawWithCache {
    val mask = if (tablet) Brush.verticalGradient(*tabletLyricsFadeStops(size.height, TabletLyricsEdgeFade.toPx()).toTypedArray())
    else {
        val h = size.height.coerceAtLeast(1f)
        val fade = range(h)
        val start = (fade.start / h).coerceIn(0f, 1f)
        val end = (fade.endInclusive / h).coerceIn(start, 1f)
        val tail = when {
            fade.start >= h -> 1f
            fade.endInclusive <= h -> 0f
            else -> (fade.endInclusive - h) / (fade.endInclusive - fade.start)
        }
        Brush.verticalGradient(
            0f to if (top > 0.dp) Color.Transparent else Color.Black,
            (top.toPx() / h).coerceIn(0f, start) to Color.Black,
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
    val active = lyricsMotionActive(selected, foreground, artwork.sheet.status)
    val playing = state.isPlaying
    val playbackId = state.lyricsPlaybackId
    val available = state.page.lyrics == LyricsAvailability.Available
    val song = lyrics.song.takeIf { available }
    val prepared = key(playbackId) {
        produceState<Pair<LyricSong, NativeLyricsView.PreparedSong>?>(null, song) {
            if (song != null) {
                value = withContext(Dispatchers.Default) { song to NativeLyricsView.prepareSong(song) }
            }
        }.value
    }
    val pageInput = active && controlsActive && artwork.sheet.status == PlayerSheetStatus.EXPANDED &&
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
        val viewport = remember(bounds, density, constraints, coverCenter, toolClearance, rtl) {
            if (coverCenter != null) {
                val metrics = TabletTypographyMetrics(bounds.width.toInt(), bounds.height.toInt(),
                    constraints.maxWidth, toolClearance, density.density, density.fontScale)
                val typography = tabletTypography(metrics, context.resources.displayMetrics)
                LyricViewport(lyricFocusCenter(coverCenter, constraints.maxHeight),
                    if (rtl) typography.copy(leftContentInsetDp = typography.rightContentInsetDp,
                        rightContentInsetDp = typography.leftContentInsetDp) else typography)
            } else handset.viewport(bounds.height.toInt())
        }
        val plain = document?.timing == "None"
        val style = viewport.style(plain, lyrics.typography, lyrics.pronunciationAsPrimary)
        val seek = remember(playbackId, actions) { LyricSeek(actions::seekTo) }
        AndroidView(
            modifier = Modifier.fillMaxSize()
                .playerAdditiveLayer { LayerOutsets(left = 8.dp, right = 8.dp) }
                .viewportFade(if (layout == PlayerLayout.Narrow) 20.dp else 60.dp, tablet, fade),
            factory = { context -> LyricHost(context, lyrics.theme).also { host = it } },
            onRelease = {
                if (host === it) host = null
                it.release()
            },
            update = { view ->
                view.touch = onChildTouch
                view.swipe = if (gestures) actions::setControlsVisible else null
                view.playbackPositionReader = if (!active) null else { { seek.framePosition(clock::positionMs) } }
                view.lyricOffsetMs = lyrics.offsetMs
                view.onSeek = if (caps.canSeek) { target ->
                    if (view.acceptsInput) seek.request(target, clock.positionMs(), SystemClock.uptimeMillis())
                } else null
                view.onLyricLongPress = lyrics.onLyricLongPress?.let { press -> { view.acceptsInput && press(it) } }
                val extraTop = with(density) { lyricInset.roundToPx() }
                view.setViewport(viewport.focusCenter, style, viewport.topInset(plain, extraTop, handset.staticMargin))
                view.setFontWeight(lyrics.typography.fontWeight)
                view.setLightweightMode(lyrics.lightweight)
                view.setDistanceBlur(lyrics.distanceBlur, lyrics.blurOffsetPx)
                view.showAnnotations(lyrics.translation, lyrics.pronunciation)
                view.install(prepared?.second, playbackId, clock::positionMs, playing, active)
                view.updateInput(pageInput && available, playbackId)
            },
        )
        DisposableEffect(host, lyrics.observeTypeface) {
            val observation = host?.let { view -> lyrics.observeTypeface?.invoke { view.refreshTypeface() } }
            onDispose { observation?.close() }
        }
        LaunchedEffect(host, clock, playing, active, prepared, seek, seek.receipt) {
            if (!active || prepared == null) return@LaunchedEffect
            val view = host ?: return@LaunchedEffect
            while (true) {
                if (view.hasInstalledSong(playbackId)) {
                    val position = clock.positionMs().coerceAtLeast(0)
                    val target = seek.receipt?.targetMs
                    if (target != null && !seek.pending(position, SystemClock.uptimeMillis())) {
                        view.confirmSeek(position, playing, target)
                    } else view.syncPlayback(position, playing)
                }
                delay(if (seek.receipt != null) 50 else 500)
            }
        }
    }
}
