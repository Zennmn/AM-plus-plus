package dev.amenhancer.player

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import dev.amenhancer.module.hook.PlaybackEditorialArtwork
import dev.amenhancer.player.contract.PlayerSheetStatus
import dev.amenhancer.player.sheet.playerContentAlpha
import dev.amenhancer.player.sheet.playerSharedArtworkAlpha
import org.junit.Assert.*
import org.junit.Test

class EditorialArtworkTest {
    @Test fun orientationChoosesTheAvailableVariantAndKeepsQueueIdentity() {
        val covers = PlaybackEditorialArtwork("tall.m3u8", "square.mp4")
        assertEquals(EditorialArtworkSource(4, "tall.m3u8", true), covers.source(4, portraitLayout = true))
        assertEquals(EditorialArtworkSource(4, "square.mp4", false), covers.source(4, portraitLayout = false))
        assertEquals(EditorialArtworkSource(4, "tall.m3u8", false),
            covers.copy(squareUrl = null).source(4, portraitLayout = false))
        assertEquals(EditorialArtworkSource(4, "square.mp4", false),
            covers.copy(tallUrl = null).source(4, portraitLayout = true))
        assertNotEquals(covers.source(4, true), covers.source(5, true))
    }

    @Test fun collapsedAndMovingSheetsWarmWhileBackgroundVideoAndDissolveRelease() {
        fun target(
            status: PlayerSheetStatus = PlayerSheetStatus.EXPANDED, transitioning: Boolean = false,
            visible: Boolean = true, focused: Boolean = true, video: Boolean = false, mixing: Boolean = false,
            detailVisible: Boolean = false,
        ) = editorialArtworkTarget(status, transitioning, visible, focused, video, mixing, detailVisible)
        val paused = EditorialArtworkTarget.Paused
        val released = EditorialArtworkTarget.Released
        assertEquals(paused, target(PlayerSheetStatus.COLLAPSED))
        assertEquals(paused, target(PlayerSheetStatus.SETTLING, transitioning = true))
        assertEquals(paused, target(transitioning = true))
        assertEquals(paused, target(focused = false))
        assertEquals(paused, target(detailVisible = true))
        assertEquals(EditorialArtworkTarget.Playing, target())
        assertEquals(released, target(visible = false))
        assertEquals(released, target(PlayerSheetStatus.COLLAPSED, video = true))
        assertEquals(released, target(mixing = true))
    }

    @Test fun onePreparationIsQueuedAndAnAlreadyRevealedSourceSurvivesOutputChanges() {
        val source = EditorialArtworkSource(20, "cover.m3u8", true)
        val visit = EditorialArtworkVisit(source)
        assertFalse(visit.requestPrepare(allowed = false))
        assertTrue(visit.requestPrepare(allowed = true))
        assertFalse(visit.requestPrepare(allowed = true))
        visit.beginPrepare()
        assertFalse(visit.revealed)
        visit.firstFrame()
        assertTrue(visit.outputReady)
        visit.detachOutput()
        assertFalse(visit.outputReady)
        assertTrue(visit.revealed)
        visit.firstFrame()
        assertTrue(visit.outputReady)
        assertFalse(EditorialArtworkVisit(source.copy(queueId = 21)).revealed)
    }

    @Test fun portraitPreviewTakesOverFromTheSharedSquareBeforeTheSheetSettles() {
        assertEquals(1f, playerSharedArtworkAlpha(0f, portraitHandoff = true), 0f)
        val preview = playerContentAlpha(.75f)
        assertTrue(preview > 0f)
        assertEquals(1f - preview, playerSharedArtworkAlpha(.75f, portraitHandoff = true), .001f)
        assertEquals(0f, playerSharedArtworkAlpha(.95f, portraitHandoff = true), 0f)
        assertEquals(1f, playerSharedArtworkAlpha(.95f, portraitHandoff = false), 0f)
    }

    @Test fun portraitBandBlendsBeforeTheJoinAndFitsAboveTheTitle() {
        for (height in listOf(500f, 1_000f, 1_600f)) {
            val band = portraitArtworkBand(375f, height, 305f)
            assertEquals(500f, band.videoHeight, 0f)
            assertTrue(band.blurTop in 0f..band.opaqueTop)
            assertTrue(band.opaqueTop < band.videoHeight)
            assertTrue(band.opaqueTop <= 305f)
        }
    }

    @Test fun portraitShrinksProportionallyAndClipsToTheHeaderBeforeTheStillTakesOver() {
        val viewport = Size(400f, 900f)
        val header = Rect(34f, 80f, 102f, 148f)
        assertEquals(Rect(0f, 0f, 400f, 900f), portraitArtworkBounds(viewport, header, 0f))
        val midway = portraitArtworkBounds(viewport, header, .5f)
        assertEquals(17f, midway.left, 0f)
        assertEquals(viewport.height / viewport.width, midway.height / midway.width, .001f)
        assertTrue(portraitArtworkClipHeight(midway, header, .5f) in header.height..midway.height)
        val end = portraitArtworkBounds(viewport, header, 1f)
        assertEquals(header.topLeft, end.topLeft)
        assertEquals(header.width, end.width, 0f)
        assertEquals(header.height, portraitArtworkClipHeight(end, header, 1f), 0f)
        assertEquals(0f, portraitCardAlpha(.5f), 0f)
        assertEquals(1f, portraitCardAlpha(1f), 0f)
    }

    @Test fun centerCropKeepsTallAndWideVideoProportions() {
        assertEquals(Size(1f, 4f / 3f), editorialCenterCrop(Size(300f, 300f), .75f))
        assertEquals(Size(2f, 1f), editorialCenterCrop(Size(300f, 400f), 1.5f))
        assertEquals(Size(1f, 1f), editorialCenterCrop(Size(300f, 400f), .75f))
    }
}
