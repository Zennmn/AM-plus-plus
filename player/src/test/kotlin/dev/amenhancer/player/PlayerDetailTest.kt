package dev.amenhancer.player

import android.view.MotionEvent
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.amenhancer.module.hook.*
import dev.amenhancer.module.model.LyricsInlinePronunciationAlignment
import dev.amenhancer.module.model.LyricsTypographyOverrides
import dev.amenhancer.player.contract.*
import io.github.zennmn.lyrickt.InlinePronunciationLayout
import io.github.zennmn.lyrickt.DefaultLyricInkTheme
import io.github.zennmn.lyrickt.LyricLine
import io.github.zennmn.lyrickt.LyricSong
import io.github.zennmn.lyrickt.LyricVoice
import io.github.zennmn.lyrickt.NativeLyricsView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

class PlayerDetailTest {
    @Test fun tabletLyricsFadeUsesMirroredLinearStopsAtBothEdges() {
        val edge = with(Density(2f)) { 100.dp.toPx() }
        val fade = tabletLyricsFadeStops(1000f, edge)
        assertEquals(listOf(0f, .2f, .8f, 1f), fade.map { it.first })
        assertEquals(listOf(0f, 1f, 1f, 0f), fade.map { it.second.alpha })
        assertEquals(listOf(0f, .5f, .5f, 1f), tabletLyricsFadeStops(300f, edge).map { it.first })
    }

    @Test fun lyricsTapToleratesConsumedMovesButRejectsDragsLongPressAndOtherFingers() {
        fun change(time: Long, x: Float, id: Long = 1L) = PointerInputChange(
            id = PointerId(id), uptimeMillis = time, position = Offset(x, 500f), pressed = true,
            previousUptimeMillis = 0L, previousPosition = Offset(0f, 500f), previousPressed = time > 0L,
            isInitiallyConsumed = false,
        )
        val down = change(0L, 0f)
        val move = change(499L, 8f).also { it.consume() }
        assertTrue(move.isLyricsTapCandidate(down, 8f, 500L))
        assertFalse(change(500L, 0f).isLyricsTapCandidate(down, 8f, 500L))
        assertFalse(change(40L, 8.1f).isLyricsTapCandidate(down, 8f, 500L))
        assertFalse(change(40L, 0f, 2L).isLyricsTapCandidate(down, 8f, 500L))
    }

    @Test fun lyricsTapStartsSixtyDpAboveTheEntireFooterInBothHandsetLayouts() {
        with(Density(2f)) {
            for (footer in listOf(560f, (48f + 40f) * density)) {
                val edge = 1200f - footer - 120f
                assertFalse(inLyricsControlsArea(edge - .01f, 1200, footer))
                assertTrue(inLyricsControlsArea(edge, 1200, footer))
                assertTrue(inLyricsControlsArea(1200f - footer, 1200, footer))
                assertTrue(inLyricsControlsArea(1199f, 1200, footer))
            }
        }
    }

    @Test fun sharedViewportUsesFullPlayerForSixSizesAndStaticKeepsOnlyInsets() {
        val metrics = TabletTypographyMetrics(4000, 1600, 1800, 0, 2f, 1f)
        val style = tabletTypography(metrics) { it / 2f }
        assertEquals(listOf(50f, 35f, 25f, 25f, 17.5f, 17.5f), listOf(style.mainTextSizeSp,
            style.backgroundTextSizeSp, style.translationTextSizeSp, style.pronunciationTextSizeSp,
            style.backgroundTranslationTextSizeSp, style.backgroundPronunciationTextSizeSp))
        assertEquals(28f, style.lineSpacingDp)
        assertEquals(50f, style.leftContentInsetDp)
        assertEquals(122f, style.rightContentInsetDp)
        assertEquals(150f, tabletTypography(metrics.copy(rightClearance = 300)) { it / 2f }.rightContentInsetDp)
        val viewport = LyricViewport(lyricFocusCenter(830.6f, 800), style)
        assertEquals(800f, viewport.focusCenter)
        val options = LyricsTypographyOverrides(2, 3, 600, LyricsInlinePronunciationAlignment.ALIGNED)
        val timed = viewport.style(false, options, true)
        assertFalse(timed.inheritBackgroundAnnotationSizes)
        assertTrue(timed.pronunciationAsPrimary)
        assertEquals(InlinePronunciationLayout.AMLL, timed.inlinePronunciationLayout)
        val plain = viewport.style(true, options, false)
        assertNull(plain.mainTextSizeSp)
        assertEquals(style.leftContentInsetDp, plain.leftContentInsetDp)
        assertEquals(style.rightContentInsetDp, plain.rightContentInsetDp)
        assertEquals(3f, plain.lineSpacingOffsetDp, 0f)
        assertNull(viewport.topInset(false, 10, 30))
        val phone = viewport.copy(handsetScrollOffsetPx = handsetScrollOffset(1000, 2))
        assertEquals(88, phone.topInset(false, 10, 30))
        assertEquals(40, phone.topInset(true, 10, 30))
        assertEquals(0, handsetScrollOffset(10, 2))
    }

    @Test fun pausedTapOnlySeeksAndRejectsStaleReceiptsUntilLandingOrTimeout() {
        val commands = mutableListOf<Long>()
        val seek = LyricSeek { commands.add(it) }
        seek.request(5000, 1000, 0)
        assertNull(seek.framePosition { error("The frame reader must preserve the tap preview") })
        assertTrue(seek.pending(1000, 100))
        seek.request(7000, 1000, 200)
        assertTrue(seek.pending(5000, 300))
        assertFalse(seek.pending(7000, 400))
        assertEquals(7000L, seek.framePosition { 7000L })
        seek.request(7100, 7000, 500)
        assertTrue(seek.pending(7010, 600))
        assertTrue(seek.pending(7000, 2999))
        assertFalse(seek.pending(7000, 3000))
        assertEquals(listOf(5000L, 7000L, 7100L), commands)
    }

    @Test fun seekReceiptsDistinguishDiscontinuitiesFromOldClockSamples() {
        val request = PendingLyricSeek(2000, 2100, 100)
        assertFalse(request.landed(2100, false, false, 200))
        assertTrue(request.landed(2000, false, true, 200))
        assertFalse(request.landed(2450, false, true, 200))
        assertTrue(request.landed(2450, true, true, 200))
        assertFalse(request.expired(2599))
        assertTrue(request.expired(2600))
    }

    @Test fun enteringLyricsShowsControlsAndOnlyActivePlaybackStartsTheTimer() {
        assertEquals(5000L, LyricsHideDelayMs)
        for (layout in PlayerLayout.entries) {
            val page = PlayerPageState(controlsVisible = false).selectDetail(PlayerDetail.Lyrics, layout == PlayerLayout.Tablet)
            assertTrue(page.controlsVisible)
            fun hide(expanded: Boolean = true, playing: Boolean = true, blocked: Boolean = false) =
                canHideLyricsControls(layout, page.detail, expanded, playing, blocked)
            assertEquals(layout != PlayerLayout.Tablet, hide())
            assertFalse(hide(playing = false))
            assertFalse(hide(expanded = false))
            assertFalse(hide(blocked = true))
            assertFalse(canHideLyricsControls(layout, PlayerDetail.Queue, true, true, false))
        }
    }

    @Test fun lyricSwipeLocksItsInitialAxisUntilTheNextGesture() {
        val swipe = LyricSwipe(8)
        swipe.begin(Offset.Zero)
        assertNull(swipe.move(Offset(8f, 8f)))
        assertNull(swipe.move(Offset(9f, 9f)))
        assertNull(swipe.move(Offset(10f, -50f)))
        swipe.reset()
        swipe.begin(Offset(10f, 50f))
        assertEquals(false, swipe.move(Offset(13f, 40f)))
        assertEquals(true, swipe.move(Offset(75f, 55f)))
        assertNull(swipe.move(Offset(90f, 60f)))
    }

    @Test fun gradientFollowsRailAndSubtractsEntryTravel() {
        assertEquals(450f..600f, controlsFadeRange(1000f, 0f, 0f, 600f))
        assertEquals(625f..775f, controlsFadeRange(1000f, .3f, 100f, 600f))
        assertEquals(1000f..1150f, controlsFadeRange(1000f, .6f, 0f, 600f))
    }

    @Test fun queueUsesAnInlineCurrentSlotAndSnapsAtHistoryThreshold() {
        fun item(id: Long) = PlayerQueueItem(id, null, "", "")
        val queue = PlayerQueueSnapshot(currentQueueId = 3, history = listOf(item(1)), queued = listOf(item(2)),
            upNext = listOf(item(3), item(4)), autoplay = listOf(item(5)))
        assertEquals(listOf(2L, 4L, 5L), queue.upcoming().map { it.queueId })
        assertEquals(0f, playerQueueSnapTarget(49f, 84f, 400f, -1, true, true, 200f))
        assertEquals(200f, playerQueueSnapTarget(50f, 84f, 400f, -1, true, true, 200f))
        assertEquals(-84f, playerQueueSnapTarget(-50f, 84f, 400f, 1, true, true))
        assertEquals(0f, playerQueueSnapTarget(-50f, 84f, 400f, 1, true, false))
        assertEquals(220f, playerQueueTailHeight(400f, 180f, 56f, 60f, 84f))
        assertEquals(95f, playerQueueTailHeight(400f, 1200f, 56f, 95f, 84f))
    }

    @Test fun queueDropCrossesMeasuredAutoplayGapAndClampsToMovableSongRows() {
        data class Row(
            override val key: Any, override val index: Int, override val offset: Int, override val size: Int,
        ) : LazyListItemInfo {
            override val contentType: Any? = null
        }
        val visible = listOf(
            Row(9L, 0, 0, 56), Row(10L, 3, 80, 56), Row("autoplay", 4, 136, 72),
            Row(11L, 5, 208, 56), Row(12L, 6, 264, 56), Row("tail", 7, 320, 100),
        )
        val movable = setOf(10L, 11L, 12L)
        assertEquals(10L, queueDropTarget(visible, movable, -192f))
        assertEquals(10L, queueDropTarget(visible, movable, 158f))
        assertEquals(11L, queueDropTarget(visible, movable, 236f))
        assertEquals(12L, queueDropTarget(visible, movable, 408f))
        // Edge scrolling can move the dragging row entirely out of the measured viewport.
        assertEquals(11L, queueDropTarget(visible.drop(2), movable, 140f))
        assertEquals(-56f, queueSectionTop(visible, mapOf<Any, Int>(9L to 1), 56f))
        assertEquals(80f, queueSectionTop(visible.drop(2), mapOf<Any, Int>(11L to 1, 12L to 2), 56f) { 72f })
        assertEquals(0f, queueReorderScrollSpeed(210f, 60f, 360f, 56f, 900f))
        assertEquals(-225f, queueReorderScrollSpeed(88f, 60f, 360f, 56f, 900f))
        assertEquals(900f, queueReorderScrollSpeed(361f, 60f, 360f, 56f, 900f))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class LyricHostLifecycleTest {
    @Test fun preloadedPortraitLyricsInstallWithoutReadingPlaybackOrEnablingInput() {
        val view = LyricHost(RuntimeEnvironment.getApplication(), DefaultLyricInkTheme)
        val song = NativeLyricsView.prepareSong(LyricSong(timing = "Line",
            lines = listOf(LyricLine(0, 2_000, LyricVoice("line")))))
        val noClock = { error("Hidden lyric page read the clock") }
        try {
            assertTrue(view.install(song, 1L, noClock, playing = true, active = false))
            assertFalse(view.acceptsInput)
            var samples = 0
            assertFalse(view.install(song, 1L, { samples++; 1_000L }, playing = true))
            assertEquals(1, samples)
            assertFalse(view.install(song, 1L, noClock, playing = true))
            view.updateInput(true, 1L)
            assertTrue(view.acceptsInput)
            view.updateInput(false, 1L)
            assertTrue(view.install(song, 2L, noClock, playing = true, active = false))
            assertFalse(view.acceptsInput)
        } finally {
            view.release()
        }
    }

    @Test fun lyricsArrivingDuringDragInstallLiveAndResyncAfterHidingWithoutReinstalling() {
        val view = LyricHost(RuntimeEnvironment.getApplication(), DefaultLyricInkTheme)
        val song = NativeLyricsView.prepareSong(LyricSong(timing = "Line",
            lines = listOf(LyricLine(0, 5_000, LyricVoice("line")))))
        val paused = NativeLyricsView::class.java.getDeclaredField("motionPaused").apply { isAccessible = true }
        val samples = mutableListOf<Long>()
        fun bind(active: Boolean, position: Long) = view.install(song, 1L, { samples.add(position); position }, true, active)
        try {
            view.install(null, 1L, { error("No lyrics") }, true, false)
            assertTrue(paused.getBoolean(view))
            assertTrue(bind(true, 1_000L))
            assertFalse(paused.getBoolean(view))
            assertFalse(view.acceptsInput)
            assertFalse(bind(false, 2_000L))
            assertTrue(paused.getBoolean(view))
            assertSame(song, view.installed)
            assertFalse(bind(true, 3_000L))
            assertFalse(paused.getBoolean(view))
            assertEquals(listOf(1_000L, 3_000L), samples)
        } finally {
            view.release()
        }
    }

    @Test fun onlyTheInstalledPlaybackItemAcceptsTouchAndRefreshesInPlace() {
        val view = LyricHost(RuntimeEnvironment.getApplication(), DefaultLyricInkTheme)
        val track = StandalonePlayerState(mediaId = "song", queue = PlayerQueueSnapshot(currentQueueId = 21L))
        val line = LyricLine(0, 2_000, LyricVoice("line"))
        val first = NativeLyricsView.prepareSong(LyricSong(timing = "Line", lines = listOf(line)))
        val translated = NativeLyricsView.prepareSong(LyricSong(timing = "Line",
            lines = listOf(line.copy(main = line.main.copy(translation = "translation")))))
        var installs = 0
        val position: () -> Long = { installs++; 1_000L }
        val touched = mutableListOf<Boolean>()
        view.touch = { touched.add(it) }

        assertEquals("song", track.copy(queue = PlayerQueueSnapshot()).lyricsPlaybackId)
        assertEquals(track.lyricsPlaybackId, track.copy(mediaId = "corrected").lyricsPlaybackId)
        assertTrue(view.install(first, track.lyricsPlaybackId, position, playing = false))
        view.updateInput(true, track.lyricsPlaybackId)
        assertTrue(view.acceptsInput)
        assertTrue(view.install(translated, track.lyricsPlaybackId, position, playing = false))
        assertSame(translated, view.installed)
        assertEquals(1, installs)

        val repeated = track.copy(queue = PlayerQueueSnapshot(currentQueueId = 22L)).lyricsPlaybackId
        view.updateInput(true, repeated)
        assertFalse(view.acceptsInput)
        val down = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, 4f, 4f, 0)
        try {
            assertFalse(view.dispatchTouchEvent(down))
            assertTrue(view.install(translated, repeated, position, playing = false))
            assertEquals(2, installs)
            view.updateInput(false, repeated)
            assertFalse(view.dispatchTouchEvent(down))
            assertTrue(touched.isEmpty())
        } finally {
            down.recycle()
            view.release()
        }
    }
}
