package dev.amenhancer.player

import android.app.Activity
import android.view.MotionEvent
import android.view.View.MeasureSpec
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
import io.github.zennmn.lyrickt.LyricToken
import io.github.zennmn.lyrickt.LyricTypography
import io.github.zennmn.lyrickt.LyricVoice
import io.github.zennmn.lyrickt.NativeLyricsView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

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
        assertTrue(seek.pending(1000, playing = false, now = 100))
        seek.request(7000, 1000, 200)
        assertTrue(seek.pending(5000, playing = false, now = 300))
        assertFalse(seek.pending(7000, playing = false, now = 400))
        assertEquals(7000L, seek.framePosition { 7000L })
        seek.request(7100, 7000, 500)
        assertTrue(seek.pending(7010, playing = false, now = 600))
        assertTrue(seek.pending(7000, playing = false, now = 2999))
        assertFalse(seek.pending(7000, playing = false, now = 3000))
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

    @Test fun newerScrubRejectsAnOlderLandingInsideItsTolerance() {
        val commands = mutableListOf<Long>()
        val seek = LyricSeek { commands.add(it) }
        seek.request(8_000L, 2_000L, 0L)
        val latest = seek.request(7_750L, 2_010L, 20L)

        assertTrue(seek.pending(8_000L, playing = false, now = 70L))
        assertTrue(seek.pending(7_960L, playing = false, now = 120L))
        assertNull(seek.framePosition { error("The previous seek must not reach the frame reader") })
        assertFalse(seek.pending(7_740L, playing = false, now = 170L))
        assertSame(latest, seek.latestRequest)
        assertEquals(7_740L, seek.framePosition { 7_740L })

        seek.request(200L, 7_740L, 220L)
        assertTrue(seek.pending(0L, playing = false, now = 270L))
        assertFalse(seek.pending(210L, playing = false, now = 320L))
        assertEquals(listOf(8_000L, 7_750L, 200L), commands)
    }

    @Test fun rapidScrubBackToTheOriginWaitsForTheOutstandingSeek() {
        val seek = LyricSeek {}
        seek.request(8_000L, 2_000L, 0L)
        seek.request(2_000L, 2_000L, 20L)
        assertTrue(seek.pending(2_000L, playing = false, now = 30L))
        assertTrue(seek.pending(8_000L, playing = false, now = 100L))
        assertFalse(seek.pending(2_000L, playing = false, now = 150L))

        seek.request(2_150L, 2_000L, 200L)
        assertTrue(seek.pending(2_000L, playing = false, now = 250L))
        assertFalse(seek.pending(2_140L, playing = false, now = 300L))
    }

    @Test fun offscreenScrubAllowsFirstFrameAlignmentAfterLandingOrExpiry() {
        val seek = LyricSeek {}
        seek.request(8_000L, 2_000L, 0L)
        assertTrue(seek.pollOutsideLyrics(playing = true, now = 50L) { 2_050L })
        assertFalse(seek.pollOutsideLyrics(playing = true, now = 150L) { 8_450L })
        assertNull(seek.receipt)
        assertEquals(9_000L, seek.positionForInstall(1_050L) { 9_000L })

        seek.request(12_000L, 9_000L, 1_100L)
        assertNull(seek.positionForInstall(3_599L) { error("Still waiting for the seek") })
        assertEquals(11_500L, seek.positionForInstall(3_600L) { 11_500L })
        assertNull(seek.receipt)
    }

    @Test fun offscreenScrubHandsItsPendingReceiptBackToLyrics() {
        val seek = LyricSeek {}
        val request = seek.request(8_000L, 2_000L, 0L)
        assertTrue(seek.pollOutsideLyrics(playing = true, now = 50L) { 2_050L })

        seek.pollingLyrics = true
        assertFalse(seek.pollOutsideLyrics(playing = true, now = 100L) { error("The lyrics page owns this seek") })
        assertNull(seek.positionForInstall(100L) { error("The pending receipt must still block alignment") })
        assertSame(request, seek.receipt)
        assertFalse(seek.pending(8_450L, playing = true, now = 150L))
        assertNull(seek.receipt)
        assertEquals(8_470L, seek.framePosition { 8_470L })
    }

    @Test fun playingScrubsAcceptAdvancedLandingsButRejectOldPlayback() {
        val seek = LyricSeek {}
        seek.request(2_150L, 2_000L, 0L)
        assertTrue(seek.pending(2_100L, playing = true, now = 100L))
        assertTrue(seek.pending(2_550L, playing = true, now = 550L))
        assertFalse(seek.pending(2_640L, playing = true, now = 570L))

        seek.request(2_500L, 2_640L, 600L)
        assertTrue(seek.pending(2_660L, playing = true, now = 620L))
        assertFalse(seek.pending(2_520L, playing = true, now = 660L))

        seek.request(7_500L, 2_520L, 700L)
        seek.request(7_750L, 2_530L, 1_000L)
        assertTrue(seek.pending(8_150L, playing = true, now = 1_350L))
        assertTrue(seek.pending(8_220L, playing = false, now = 1_370L))
        assertFalse(seek.pending(8_220L, playing = true, now = 1_370L))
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

    private data class Row(
        override val key: Any, override val index: Int, override val offset: Int, override val size: Int,
    ) : LazyListItemInfo {
        override val contentType: Any? = null
    }

    @Test fun queueDropCrossesMeasuredAutoplayGapAndClampsToMovableSongRows() {
        val visible = listOf(
            Row(9L, 0, 0, 56), Row(10L, 3, 80, 56), Row("autoplay", 4, 136, 72),
            Row(11L, 5, 208, 56), Row(12L, 6, 264, 56), Row("tail", 7, 320, 100),
        )
        val movable = setOf(10L, 11L, 12L)
        assertEquals(10L, queueDropTarget(visible, movable, -192f))
        assertEquals(10L, queueDropTarget(visible, movable, 158f))
        assertEquals(11L, queueDropTarget(visible, movable, 236f))
        assertEquals(12L, queueDropTarget(visible, movable, 408f))
        assertEquals(11L, queueDropTarget(visible, movable, 140f, top = 136f))
        // Edge scrolling can move the dragging row entirely out of the measured viewport.
        assertEquals(11L, queueDropTarget(visible.drop(2), movable, 140f))
        assertEquals(-56f, queueSectionTop(visible, mapOf<Any, Int>(9L to 1), 56f))
        assertEquals(80f, queueSectionTop(visible.drop(2), mapOf<Any, Int>(11L to 1, 12L to 2), 56f) { 72f })
        assertEquals(0f, queueReorderScrollSpeed(210f, 60f, 360f, 56f, 900f))
        assertEquals(-292.5f, queueReorderScrollSpeed(88f, 60f, 360f, 56f, 900f))
        assertEquals(900f, queueReorderScrollSpeed(361f, 60f, 360f, 56f, 900f))
    }

    @Test fun queueReorderKeepsLocalSlotAcrossMetadataAndStaleHostUpdatesUntilAcknowledged() {
        val host = (1L..5L).map { PlayerQueueItem(it, "same", "old", "") }
        val drag = QueueReorder(5L, 4, 300f)
        drag.slot = 2
        assertEquals(listOf(1L, 2L, 5L, 3L, 4L), drag.display(host, 4).map { it.queueId })
        val updated = host.map { it.copy(title = "new") }
        drag.slot = 1
        val dropped = drag.display(updated, 4)
        assertEquals(listOf(1L, 5L, 2L, 3L, 4L), dropped.map { it.queueId })
        assertEquals("new", dropped[1].title)
        assertEquals(2L, drag.release(updated))
        assertNull(drag.release(updated))
        assertEquals(dropped, drag.display(updated, 4))
        assertSame(dropped, drag.display(dropped, 1))
        val removed = updated.dropLast(1)
        assertSame(removed, drag.display(removed, -1))
    }

    @Test fun queueReorderCommitsTheOriginalDestinationOnceAndSkipsRoundTrips() {
        val host = (1L..5L).map { PlayerQueueItem(it, null, "", "") }
        val drag = QueueReorder(2L, 1, 200f)
        drag.slot = 4
        drag.slot = 3
        assertEquals(listOf(1L, 3L, 4L, 2L, 5L), drag.display(host, 1).map { it.queueId })
        assertEquals(4L, drag.release(host))
        val returned = QueueReorder(2L, 1, 200f)
        returned.slot = 0
        returned.slot = 1
        assertSame(host, returned.display(host, 1))
        assertNull(returned.release(host))
    }

    @Test fun queueEdgeScrollStartsPromptlyAndKeepsTheRowBelowStickyControls() {
        fun speed(y: Float) = queueReorderScrollSpeed(y, 100f, 400f, 56f, 900f)
        assertEquals(0f, speed(156f))
        assertTrue(speed(155f) <= -90f)
        assertTrue(speed(146f) < speed(155f))
        assertEquals(-speed(155f), speed(345f))
        assertEquals(-900f, speed(20f))
        assertEquals(128f, queueDragCenter(-200f, 100f, 400f, 56f))
        assertEquals(372f, queueDragCenter(700f, 100f, 400f, 56f))
        assertEquals(168f, queueDragCenter(168f, 100f, 400f, 56f))
        assertEquals(110f, queueDragCenter(500f, 100f, 120f, 56f))
    }

    @Test fun queueScrollKeepsTheHandleVisibleAndStopsAtSongsInsteadOfHistoryOrTail() {
        fun step(rows: List<Row>, delta: Float) = queueDragScrollDelta(rows, 7L, delta, 100f, 400f, 3, 30)
        val source = Row(7L, 16, 200, 56)
        assertEquals(-36f, step(listOf(source), -36f))
        assertEquals(36f, step(listOf(source), 36f))
        assertEquals(-4f, step(listOf(source.copy(offset = 395)), -36f))
        assertEquals(5f, step(listOf(source.copy(offset = 50)), 36f))
        assertEquals(-8f, step(listOf(Row(1L, 3, 92, 56), source), -36f))
        assertEquals(0f, step(listOf(Row(1L, 3, 100, 56), source), -36f))
        assertEquals(6f, step(listOf(source, Row(9L, 30, 350, 56)), 36f))
        assertEquals(0f, step(listOf(source, Row(9L, 30, 344, 56)), 36f))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class LyricHostLifecycleTest {
    @Test @Config(qualifiers = "w792dp-h360dp-land-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun narrowLyricsKeepTheFirstLineOfTallGroupsAndCenterShortOnes() {
        Robolectric.buildActivity(Activity::class.java).setup().use { activity ->
            val clearance = with(Density(activity.get())) { NarrowLyricsFocusClearance.toPx() }
            val view = LyricHost(activity.get(), DefaultLyricInkTheme, focusClearancePx = clearance)
            activity.get().setContentView(view)
            view.setLightweightMode(true)
            view.setMotionPaused(true)
            view.setViewport(72f, LyricTypography(leftContentInsetDp = 28f, rightContentInsetDp = 28f))
            view.showAnnotations(true, true)
            val tokens = List(10) { i ->
                LyricToken(2_000L + 200 * i, 2_200L + 200 * i, "文字", pronunciation = "mo ji")
            }
            val tall = LyricVoice(tokens.joinToString("") { it.text }, tokens, translation = "translation")
            view.setSong(LyricSong(timing = "Word", lines = listOf(
                LyricLine(0, 2_000, LyricVoice("first")),
                LyricLine(2_000, 4_000, tall),
                LyricLine(4_000, 6_000, LyricVoice("last")),
            )), positionMs = 2_500, playing = false)
            fun row(index: Int, height: Int = 252): android.view.View {
                val width = 390
                view.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
                view.layout(0, 0, width, height)
                return checkNotNull(view.findViewHolderForAdapterPosition(index)).itemView
            }
            val group = row(1)
            assertTrue("Expected a wrapped group taller than 144px, got ${group.height}", group.height > 144)
            assertEquals((view.height - group.height).coerceIn(0, 8), group.top)
            assertEquals(group.top.toFloat(), view.focusTopPx, 1f)
            assertEquals(group.bottom.toFloat(), view.focusBottomPx, 1f)
            assertEquals(8, row(1, height = group.height + 20).top)
            assertEquals(4, row(1, height = group.height + 4).top)
            assertEquals(0, row(1, height = 120).top)
            assertEquals(0f, view.focusTopPx, 0f)
            view.syncPlayback(4_500, playing = false, discontinuity = true)
            val short = row(2)
            assertEquals(72f, short.top + short.height * .5f, 1f)
            assertEquals(short.bottom.toFloat(), view.focusBottomPx, 1f)
        }
    }

    @Test fun draggingRestoresActualOrPendingPositionAndCommitsOnlyTheFinalCoordinates() {
        val view = LyricHost(RuntimeEnvironment.getApplication(), DefaultLyricInkTheme)
        val song = NativeLyricsView.prepareSong(LyricSong(timing = "Line",
            lines = listOf(LyricLine(0, 8_000, LyricVoice("line")))))
        val commands = mutableListOf<Long>()
        val seek = LyricSeek { commands += it }
        var clockReads = 0
        val clock = object : StandalonePlayerClock {
            override fun positionMs(): Long { clockReads++; return 700L }
            override fun durationMs() = 10_000L
        }
        val preview = NativeLyricsView::class.java.getDeclaredField("seekPreview").apply { isAccessible = true }
        fun drag(target: Long?) {
            seek.dragPositionMs = target
            view.updateDrag(target, seek, clock, playing = false)
        }
        try {
            view.install(song, 7L, { 500L }, false)
            drag(2_000L)
            assertTrue(view.isScrubbing)
            assertEquals(2_000L, preview.get(view))
            assertNull(seek.framePosition { error("Cannot sample playback during a drag") })
            drag(null)
            assertFalse(view.isScrubbing)
            assertNull(preview.get(view))
            assertEquals(1, clockReads)
            assertTrue(commands.isEmpty())
            drag(3_000L)
            val request = seek.request(3_100L, 700L, 0L)
            drag(null)
            assertSame(request, view.previewedRequest)
            assertEquals(3_100L, preview.get(view))
            assertFalse(view.isScrubbing)
            drag(4_000L)
            drag(null)
            assertEquals(3_100L, preview.get(view))
            assertEquals(1, clockReads)
            assertEquals(listOf(3_100L), commands)
            view.install(song, 8L, { 0L }, false)
            assertNull(preview.get(view))
            assertNull(view.previewedRequest)
        } finally {
            view.release()
        }
    }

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
