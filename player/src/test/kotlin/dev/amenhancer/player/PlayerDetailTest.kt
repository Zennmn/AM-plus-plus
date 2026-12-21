package dev.amenhancer.player

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.unit.Density
import dev.amenhancer.module.hook.*
import dev.amenhancer.module.model.LyricsInlinePronunciationAlignment
import dev.amenhancer.module.model.LyricsTypographyOverrides
import dev.amenhancer.player.contract.*
import io.github.zennmn.lyrickt.InlinePronunciationLayout
import org.junit.Assert.*
import org.junit.Test

class PlayerDetailTest {
    @Test fun tabletLyricsFadeUsesMirroredLinearStopsAtBothEdges() {
        assertEquals(listOf(0f, .15f, .85f, 1f), tabletLyricsFadeStops.map { it.first })
        assertEquals(listOf(0f, 1f, 1f, 0f), tabletLyricsFadeStops.map { it.second.alpha })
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
        assertNull(lyricSwipe(8f, 8))
        assertEquals(false, lyricSwipe(-9f, 8))
        assertEquals(true, lyricSwipe(9f, 8))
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
    }
}
