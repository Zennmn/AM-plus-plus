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
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.*
import androidx.compose.ui.viewinterop.AndroidView
import dev.amenhancer.module.hook.*
import dev.amenhancer.module.i18n.ModuleText.*
import dev.amenhancer.player.contract.*
import io.github.zennmn.lyrickt.LyricInkTheme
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
}

private class LyricHost(context: Context, theme: LyricInkTheme) :
    NativeLyricsView(context, theme, applyViewportFade = false) {
    init { wordLeadMs = 50L }

    var touch: ((Boolean) -> Unit)? = null
    var swipe: ((Boolean) -> Unit)? = null
    var installed: PreparedSong? = null
    private var origin = 0f
    private val slop = ViewConfiguration.get(context).scaledTouchSlop

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                origin = event.y
                touch?.invoke(true)
            }
            MotionEvent.ACTION_MOVE -> lyricSwipe(event.y - origin, slop)?.let {
                swipe?.invoke(it)
                origin = event.y
            }
        }
        var handled = false
        try {
            handled = super.dispatchTouchEvent(event)
            return handled
        } finally {
            if (!handled || action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) touch?.invoke(false)
        }
    }

    override fun onDetachedFromWindow() {
        touch?.invoke(false)
        super.onDetachedFromWindow()
    }

    fun release() {
        touch?.invoke(false)
        touch = null
        swipe = null
        onSeek = null
        onLyricLongPress = null
        playbackPositionReader = null
        setSong(null)
    }
}

internal val tabletLyricsFadeStops = listOf(
    0f to Color.Transparent, .15f to Color.White,
    .85f to Color.White, 1f to Color.Transparent,
)
private val tabletFade = Brush.verticalGradient(*tabletLyricsFadeStops.toTypedArray())

internal fun Modifier.viewportFade(
    top: Dp, tablet: Boolean = false,
    range: (Float) -> ClosedFloatingPointRange<Float>,
) = graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithCache {
    val mask = if (tablet) tabletFade else {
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
    fade: (Float) -> ClosedFloatingPointRange<Float>,
) {
    val tablet = layout == PlayerLayout.Tablet
    val playing = state.isPlaying && !pauseContentMotion
    val song = lyrics.song
    val prepared = key(song) {
        produceState<NativeLyricsView.PreparedSong?>(null) {
            if (song != null) value = withContext(Dispatchers.Default) { NativeLyricsView.prepareSong(song) }
        }.value
    }
    val gestures = !tablet && detail == PlayerDetail.Lyrics
    val controls = if (gestures) Modifier.lyricsControls(actions, state.page.controlsVisible, controlsHeightPx) else Modifier
    BoxWithConstraints(modifier.then(controls), contentAlignment = Alignment.Center) {
        if (prepared == null || song == null) {
            BasicText(text(if (song == null && state.page.lyrics == LyricsAvailability.Missing)
                PLAYER_NO_LYRICS else FETCHING_LYRICS), style = TextStyle(Color.White.copy(alpha = .7f), 16.sp))
            return@BoxWithConstraints
        }
        val bounds = artwork.sheet.geometry.hostBounds
        val density = LocalDensity.current
        val context = androidx.compose.ui.platform.LocalContext.current
        val handset = remember(context, density) { HandsetLyricInsets(context) }
        val viewport = remember(bounds, density, constraints, coverCenter) {
            if (coverCenter != null) {
                val metrics = TabletTypographyMetrics(bounds.width.toInt(), bounds.height.toInt(),
                    constraints.maxWidth, 0, density.density, density.fontScale)
                LyricViewport(lyricFocusCenter(coverCenter, constraints.maxHeight),
                    tabletTypography(metrics, context.resources.displayMetrics))
            } else handset.viewport(bounds.height.toInt())
        }
        val plain = song.timing == "None"
        val style = viewport.style(plain, lyrics.typography, lyrics.pronunciationAsPrimary)
        val seek = remember(prepared, actions) { LyricSeek(actions::seekTo) }
        var host by remember { mutableStateOf<LyricHost?>(null) }
        AndroidView(
            modifier = Modifier.fillMaxSize().viewportFade(if (layout == PlayerLayout.Narrow) 20.dp else 60.dp, tablet, fade),
            factory = { LyricHost(it, lyrics.theme).also { view -> host = view } },
            onRelease = { it.release() },
            update = { view ->
                view.touch = onLyricTouch
                view.swipe = if (gestures) actions::setControlsVisible else null
                view.playbackPositionReader = clock::positionMs
                view.lyricOffsetMs = lyrics.offsetMs
                view.onSeek = if (caps.canSeek) { target ->
                    seek.request(target, clock.positionMs(), SystemClock.uptimeMillis())
                } else null
                view.onLyricLongPress = lyrics.onLyricLongPress
                view.setViewport(viewport.focusCenter, style, viewport.topInset(plain, 0, handset.staticMargin))
                view.setFontWeight(lyrics.typography.fontWeight)
                view.setLightweightMode(lyrics.lightweight)
                view.setDistanceBlur(lyrics.distanceBlur, lyrics.blurOffsetPx)
                view.showAnnotations(lyrics.translation, lyrics.pronunciation)
                if (view.installed !== prepared) {
                    view.installed = prepared
                    view.setPreparedSong(prepared, clock.positionMs(), playing)
                }
            },
        )
        DisposableEffect(host, lyrics.observeTypeface) {
            val observation = host?.let { lyrics.observeTypeface?.invoke(it::refreshTypeface) }
            onDispose { observation?.close() }
        }
        LaunchedEffect(host, clock, playing, pauseContentMotion, seek, seek.receipt) {
            val view = host ?: return@LaunchedEffect
            while (true) {
                val position = clock.positionMs().coerceAtLeast(0)
                val target = seek.receipt?.targetMs
                if (target != null && !seek.pending(position, SystemClock.uptimeMillis())) {
                    view.confirmSeek(position, playing, target)
                } else view.syncPlayback(position, playing)
                // Hold this media sample. The next effect starts with the current player position.
                if (pauseContentMotion) break
                delay(if (seek.receipt != null) 50 else 500)
            }
        }
    }
}
