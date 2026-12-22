package dev.amenhancer.player

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.unit.dp
import dev.amenhancer.module.i18n.ModuleText.*
import dev.amenhancer.player.contract.*
import dev.amenhancer.player.contract.PlayerAudioQualityState.Variant
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

class PlayerUiTest {
    @Test fun coverSwipeLeavesVerticalAndDiagonalTiesForTheSheet() {
        assertEquals(SliderAxis.Waiting, coverSwipeAxis(Offset(-8f, 2f), 8f))
        assertEquals(SliderAxis.Vertical, coverSwipeAxis(Offset(16f, 25f), 8f))
        assertEquals(SliderAxis.Vertical, coverSwipeAxis(Offset(-15f, 15f), 8f))
        assertEquals(SliderAxis.Horizontal, coverSwipeAxis(Offset(-16f, 15f), 8f))
    }

    @Test fun portraitInsetsMoveOnlyTheFooterAndHiddenFadeReachesPhysicalBottom() {
        for (height in listOf(540.dp, 840.dp)) {
            val base = PortraitGeometry(390.dp, height, measuredFooter = 270.dp)
            val inset = PortraitGeometry(390.dp, height, 32.dp, measuredFooter = 302.dp)
            assertEquals(base.bottom + 32.dp, inset.bottom)
            val recovered = (base.controlGap - inset.controlGap).value * 2f
            assertEquals(base.footer.value + 32f - recovered, inset.footer.value, .001f)
            assertEquals(base.progressTop.value - 32f + recovered, inset.progressTop.value, .001f)
            val viewport = (height - inset.detailY).value
            val top = (inset.progressTop - inset.detailY).value
            assertEquals(viewport - inset.footer.value, controlsFadeRange(viewport, 0f, 0f, top).endInclusive, .001f)
            assertEquals(viewport, controlsFadeRange(viewport, .6f, 0f, top).start, .001f)
        }
    }

    @Test fun routesByOrientationAndShortSideIncludingBoundaries() {
        assertEquals(PlayerLayout.Portrait, playerLayout(412f, 844f, true))
        assertEquals(PlayerLayout.Portrait, playerLayout(700f, 700f, true))
        assertEquals(PlayerLayout.Narrow, playerLayout(1200f, 599.9f, true))
        assertEquals(PlayerLayout.Tablet, playerLayout(1200f, 600f, true))
        assertEquals(PlayerLayout.Narrow, playerLayout(1200f, 600f, false))
        assertNull(playerLayout(0f, 600f, true))
        assertNull(playerLayout(600f, Float.NaN, true))
    }

    @Test fun missingLyricsCenterTheTabletButNeverBlockAnExplicitQueue() {
        val page = PlayerPageState()
        assertNull(page.visibleDetail(false, true, true))
        assertEquals(PlayerDetail.Lyrics, page.visibleDetail(true, true, true))
        val missing = page.copy(lyrics = LyricsAvailability.Missing)
        assertNull(missing.visibleDetail(true, true, true))
        val queued = missing.selectDetail(PlayerDetail.Queue, true)
        assertEquals(PlayerDetail.Queue, queued.visibleDetail(true, true, true))
        assertNull(queued.visibleDetail(true, true, false))
        val closed = page.selectDetail(null, true)
        assertNull(closed.visibleDetail(true, true, true))
        val pending = page.copy(lyrics = LyricsAvailability.Pending)
        val centered = tabletLyricsCentered(LyricsAvailability.Pending, tabletLyricsCentered(LyricsAvailability.Missing, false))
        assertNull(pending.visibleDetail(true, true, true, centered))
        assertEquals(PlayerDetail.Queue, pending.selectDetail(PlayerDetail.Queue, true).visibleDetail(true, true, true, centered))
        assertEquals(PlayerDetail.Lyrics, pending.visibleDetail(true, true, true,
            tabletLyricsCentered(LyricsAvailability.Pending, tabletLyricsCentered(LyricsAvailability.Available, true))))
        assertEquals(.1464466f, tabletPaneEasing.transform(.25f), .0001f)
        assertEquals(.8535534f, tabletPaneEasing.transform(.75f), .0001f)
    }

    @Test fun miniRectanglesRespectHostOriginDensityAndSurfaceLimit() {
        assertEquals(Rect(42f, 1214f, 698f, 1300f),
            playerMiniBounds(Rect(10f, 0f, 730f, 1400f), 1300f, 2f))
        assertEquals(Rect(240f, 596f, 960f, 660f),
            playerMiniBounds(Rect(0f, 0f, 1200f, 700f), 660f, 1f))
        assertEquals(Rect(24f, 266f, 616f, 330f),
            playerMiniBounds(Rect(0f, 0f, 640f, 360f), 330f, 1f))
        assertEquals(Rect.Zero, playerMiniBounds(Rect.Zero, 0f, 1f))
    }

    @Test fun portraitKeepsVolumeAndToolbarBelowTransportOnCompactScreens() {
        for (width in listOf(360, 390, 412)) {
            for (height in listOf(420, 540, 599, 600, 760, 840)) {
                with(PortraitGeometry(width.dp, height.dp)) {
                    assertTrue(size > 0.dp)
                    assertTrue(artworkY + size <= titleTop)
                    assertTrue(titleTop + title <= height.dp - footer)
                    assertTrue(detailY < height.dp - footer)
                    assertEquals(68.dp, header)
                    assertTrue(volume >= 38.dp)
                    assertEquals(width.toFloat(), (controls + inset * 2).value, .001f)
                    assertEquals(footer.value, (progress + transport + volume + toolbar + bottom + controlGap * 2).value, .001f)
                }
            }
        }
        val normal = PortraitGeometry(390.dp, 860.dp)
        assertEquals(338.dp, normal.size)
        assertEquals(34.dp, normal.controlGap)
        val tighter = PortraitGeometry(390.dp, 805.dp, measuredTitle = 52.dp, measuredFooter = 320.dp)
        assertEquals(338.dp, tighter.size)
        assertTrue(tighter.controlGap > 8.dp && tighter.controlGap < 34.dp)
        val shortest = PortraitGeometry(390.dp, 625.dp, measuredTitle = 52.dp, measuredFooter = 320.dp)
        assertEquals(8.dp, shortest.controlGap)
        assertTrue(shortest.size < tighter.size)
        assertEquals(.838f, normal.controls / normal.width, .001f)
    }

    @Test fun progressKeysAndAnimatedTrackKeepTheRestingAnchorIndependent() {
        assertEquals(.55f, sliderKeyTarget(Key.DirectionRight, .5f, .05f, false, true)!!, .001f)
        assertEquals(.45f, sliderKeyTarget(Key.DirectionRight, .5f, .05f, true, true)!!, .001f)
        assertEquals(0f, sliderKeyTarget(Key.MoveHome, .5f, .05f, true, true))
        assertEquals(1f, sliderKeyTarget(Key.MoveEnd, .5f, .05f, false, true))
        assertEquals(8f, progressRailTop(23f, 7f, 1f), .001f)
        assertEquals(5.2f, progressRailTop(23f, 12f, 1.05f), .001f)
        assertEquals("Buffering", PLAYER_BUFFERING.text(locale = Locale.US))
        assertEquals("正在缓冲", PLAYER_BUFFERING.text(locale = Locale.SIMPLIFIED_CHINESE))
    }

    @Test fun tabletVolumeKeysAndSpringOriginFollowConfirmedVolumeSteps() {
        assertEquals(.6f, sliderKeyTarget(Key.DirectionLeft, .5f, .1f, true, false)!!, .001f)
        assertNull(sliderKeyTarget(Key.MoveEnd, .5f, .1f, false, false))
        assertEquals(.5f, sliderFraction(60f, 100, 10f, 10f, false, 10f), .001f)
        assertEquals(.5f, sliderFraction(40f, 100, 10f, 10f, true, 10f), .001f)
        assertNull(volumeEndpoint(-1, 2, 2, 12))
        assertNull(volumeEndpoint(12, 12, 2, 12))
        assertNull(volumeEndpoint(7, 8, 2, 12))
        assertEquals(false, volumeEndpoint(4, 2, 2, 12))
        assertEquals(true, volumeEndpoint(10, 12, 2, 12))
    }

    @Test fun timeLabelsClampOutOfRangePositionsAndUnknownDurations() {
        val en = Locale.US
        assertEquals("0:02", elapsedText(2000, en))
        assertEquals("-4:17", remainingText(2000, 259000, en))
        assertEquals("-0:00", remainingText(9999, 1, en))
        assertEquals("-0:01", remainingText(-10, 1000, en))
        assertEquals("-:--", remainingText(0, null, en))
        assertEquals("-:--", remainingText(0, 0, en))
        assertEquals("60:01", elapsedText(3601000, en))
    }

    @Test fun qualityTextUsesTheRequestedLocaleAndOnlyKnownFields() {
        val en = Locale.US
        val zh = Locale.SIMPLIFIED_CHINESE
        val q = PlayerAudioQualityState(Variant.Lossless, 16, 44100, "audio/x-alac", true)
        assertEquals("16-bit/44.1 kHz ALAC", q.description(en))
        assertEquals("24-bit/192 kHz FLAC", q.copy(bitDepth = 24, sampleRateHz = 192000,
            codecMimeType = "audio/flac").description(en))
        assertEquals("Hi-Res Lossless", Variant.HiResLossless.label(en))
        assertEquals(PLAYER_LOSSLESS.text(locale = zh), Variant.Lossless.label(zh))
        assertEquals(PLAYER_RATE.text("44.1", locale = zh),
            q.copy(bitDepth = null, codecMimeType = null).description(zh))
        assertEquals("", PlayerAudioQualityState(bitDepth = -1, sampleRateHz = 0).description(en))
    }

    @Test fun volumeDragFollowsTheConfirmedLevelWhenTheSystemCapsIt() {
        assertEquals(.82f, volumePreview(.82f, 8, 0, 10), .001f)
        assertEquals(.6f, volumePreview(.82f, 6, 0, 10), .001f)
        assertEquals(.8f, volumePreview(null, 8, 0, 10), .001f)
        assertEquals(1f, volumePreview(1.4f, 10, 0, 10), .001f)
    }

    @Test fun volumeUsesActualStreamStepsAndRejectsInvalidFractions() {
        for (level in 2..17) assertEquals(level, volumeLevel(volumeFraction(level, 2, 17), 2, 17))
        assertEquals(10, volumeLevel(.5f, 2, 17))
        assertEquals(2, volumeLevel(Float.NaN, 2, 17))
        assertEquals(2, volumeLevel(Float.POSITIVE_INFINITY, 2, 17))
        assertEquals(17, volumeLevel(2f, 2, 17))
        assertEquals(0f, volumeFraction(5, 5, 5), 0f)
        assertEquals(5, volumeLevel(.5f, 5, 5))
    }
}
