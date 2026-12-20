package dev.amenhancer.player

import android.content.Context
import android.view.MotionEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import androidx.compose.ui.viewinterop.AndroidView
import dev.amenhancer.module.hook.TabletLyricVisualPolicy
import dev.amenhancer.module.i18n.ModuleText.*
import dev.amenhancer.player.contract.*
import io.github.zennmn.lyrickt.NativeLyricsView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@Composable
internal fun PlayerUi.DetailPage(page: PlayerDetail, modifier: Modifier, tablet: Boolean = false) {
    Box(modifier, contentAlignment = Alignment.Center) {
        when (page) {
            PlayerDetail.Queue -> QueuePage(state.queue)
            PlayerDetail.Lyrics -> LyricsPage(tablet)
        }
    }
}

@Composable
private fun PlayerUi.QueuePage(queue: PlayerQueueSnapshot) {
    val sections = listOf(PLAYER_HISTORY to queue.history, PLAYER_QUEUED to queue.queued,
        PLAYER_UP_NEXT to queue.upNext, PLAYER_AUTOPLAY to queue.autoplay)
    LazyColumn(Modifier.fillMaxSize()) {
        for ((label, tracks) in sections) {
            if (tracks.isEmpty()) continue
            item {
                BasicText(text(label), Modifier.padding(vertical = 10.dp).semantics { heading() },
                    TextStyle(Color.White, 18.sp, FontWeight.Bold))
            }
            items(tracks) { track ->
                val current = track.queueId != null && track.queueId == queue.currentQueueId
                val canPlay = queue.canPlay(track)
                Row(Modifier.fillMaxWidth().semantics { selected = current }
                    .background(if (current) Color.White.copy(alpha = .18f) else Color.Transparent,
                        RoundedCornerShape(10.dp))
                    .playerClick(canPlay) {
                        if (queue.canPlay(track)) actions.playQueueItem(requireNotNull(track.queueId))
                    }.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Artwork(track.artwork, Modifier.size(42.dp), 6.dp, 42.dp)
                    Metadata(track.title, track.artist, Modifier.weight(1f).padding(horizontal = 10.dp), 15)
                    if (current) Icon(Glyph.Wave, Modifier.size(22.dp))
                }
            }
        }
        if (queue.isTruncated || sections.all { it.second.isEmpty() }) item {
            BasicText(text(if (queue.isTruncated) PLAYER_TRUNCATED else PLAYER_EMPTY_QUEUE),
                Modifier.padding(vertical = 16.dp), TextStyle(Color.White.copy(alpha = .7f), 15.sp))
        }
    }
}

private class LyricHost(context: Context, tablet: Boolean) :
    NativeLyricsView(context, applyViewportFade = !tablet) {
    var touch: ((Boolean) -> Unit)? = null
    var installed: PreparedSong? = null

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN) touch?.invoke(true)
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
        onSeek = null
        onLyricLongPress = null
        playbackPositionReader = null
        setSong(null)
    }
}

private val tabletFade = Brush.verticalGradient(
    0f to Color.Transparent, .0375f to Color.Transparent, .15f to Color.White,
    .85f to Color.White, 1f to Color.Transparent,
)

@Composable
private fun PlayerUi.LyricsPage(tablet: Boolean) {
    val song = lyrics.song
    val prepared = key(song) {
        produceState<NativeLyricsView.PreparedSong?>(null) {
            if (song != null) value = withContext(Dispatchers.Default) { NativeLyricsView.prepareSong(song) }
        }.value
    }
    if (prepared == null) {
        BasicText(text(if (song == null && state.page.lyrics == LyricsAvailability.Missing)
            PLAYER_NO_LYRICS else FETCHING_LYRICS), style = TextStyle(Color.White.copy(alpha = .7f), 16.sp))
        return
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val typography = lyrics.typography
        val density = LocalDensity.current
        val style = if (tablet && typography.mainTextSizeSp == null) typography.copy(
            mainTextSizeSp = TabletLyricVisualPolicy.textSizeSp(constraints.maxWidth.toFloat(),
                constraints.maxHeight.toFloat(), density.density * density.fontScale),
        ) else typography
        val fade = if (tablet) Modifier.graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                drawRect(tabletFade, blendMode = BlendMode.DstIn)
            } else Modifier
        var host by remember { mutableStateOf<LyricHost?>(null) }
        AndroidView(
            modifier = Modifier.fillMaxSize().then(fade),
            factory = { LyricHost(it, tablet).also { view -> host = view } },
            onRelease = { it.release() },
            update = { view ->
                view.touch = onLyricTouch
                view.playbackPositionReader = clock::positionMs
                view.lyricOffsetMs = lyrics.offsetMs
                view.onSeek = if (caps.canSeek) actions::seekTo else null
                view.onLyricLongPress = lyrics.onLyricLongPress
                view.setTypography(style)
                view.setFontWeight(lyrics.fontWeight)
                view.setDistanceBlur(lyrics.distanceBlur, lyrics.blurOffsetPx)
                view.showAnnotations(lyrics.translation, lyrics.pronunciation)
                if (view.installed !== prepared) {
                    view.installed = prepared
                    view.setPreparedSong(prepared, clock.positionMs(), state.isPlaying)
                }
            },
        )
        // NativeLyricsView reads the clock on animation frames. Also sync paused seeks.
        LaunchedEffect(host, clock, state.isPlaying) {
            val view = host ?: return@LaunchedEffect
            while (true) {
                view.syncPlayback(clock.positionMs().coerceAtLeast(0), state.isPlaying)
                delay(500)
            }
        }
    }
}
