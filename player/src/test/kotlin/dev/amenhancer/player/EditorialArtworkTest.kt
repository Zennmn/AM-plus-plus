package dev.amenhancer.player

import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import dev.amenhancer.module.hook.PlaybackEditorialArtwork
import dev.amenhancer.player.contract.PlayerDetail
import dev.amenhancer.player.contract.PlayerSheetStatus
import dev.amenhancer.player.contract.StandalonePlayerChromeGeometry
import dev.amenhancer.player.sheet.ArtworkFrame
import dev.amenhancer.player.sheet.PlayerSheetState
import dev.amenhancer.player.sheet.playerArtworkOpacity
import dev.amenhancer.player.sheet.playerContainerAnchoredArtworkRect
import dev.amenhancer.player.sheet.playerContainerRect
import dev.amenhancer.player.sheet.playerContentAlpha
import dev.amenhancer.player.sheet.playerPortraitCardTarget
import dev.amenhancer.player.sheet.playerPortraitCornerRadius
import dev.amenhancer.player.sheet.playerPortraitMotionFrame
import dev.amenhancer.player.sheet.playerPortraitReveal
import dev.amenhancer.player.sheet.playerReleaseFrame
import kotlinx.coroutines.runBlocking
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
            detail: PlayerDetail? = null,
        ) = editorialArtworkTarget(status, transitioning, visible, focused, video, mixing, PlayerLayout.Portrait, detail)
        val paused = EditorialArtworkTarget.Paused
        val released = EditorialArtworkTarget.Released
        assertEquals(paused, target(PlayerSheetStatus.COLLAPSED))
        assertEquals(paused, target(PlayerSheetStatus.SETTLING, transitioning = true))
        assertEquals(paused, target(transitioning = true))
        assertEquals(paused, target(focused = false))
        assertEquals(paused, target(detail = PlayerDetail.Lyrics))
        assertEquals(paused, target(detail = PlayerDetail.Queue))
        assertEquals(EditorialArtworkTarget.Playing, target())
        assertEquals(released, target(visible = false))
        assertEquals(released, target(PlayerSheetStatus.COLLAPSED, video = true))
        assertEquals(released, target(mixing = true))
    }

    @Test fun wideLayoutsKeepTheSquarePlayingBesideBothDetailPages() {
        val host = Rect(0f, 0f, 2400f, 1350f)
        val geometry = StandalonePlayerChromeGeometry(host, Rect(0f, 1000f, 800f, 1100f), 1000f, 0f, density = 2f)
        val artwork = PlaybackEditorialArtwork("https://example.test/tall.m3u8", "https://example.test/square.m3u8")
        for ((dualPane, layout) in listOf(true to PlayerLayout.Tablet, false to PlayerLayout.Narrow)) {
            assertEquals(layout, geometry.playerLayout(dualPane))
            assertEquals(artwork.squareUrl, artwork.source(24, layout == PlayerLayout.Portrait)?.url)
            for (detail in listOf(null, PlayerDetail.Lyrics, PlayerDetail.Queue)) {
                assertEquals(EditorialArtworkTarget.Playing, editorialArtworkTarget(PlayerSheetStatus.EXPANDED,
                    transitioning = false, visible = true, focused = true, isVideo = false, mixing = false, layout, detail))
            }
        }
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
        assertEquals(0f, playerPortraitReveal(.02f), 0f)
        assertEquals(.5f, playerPortraitReveal(.1f), .001f)
        assertEquals(1f, playerPortraitReveal(.18f), 0f)
        for (i in 0..18) {
            val p = i / 100f
            val reveal = playerPortraitReveal(p)
            assertEquals(1f, reveal + playerArtworkOpacity(0f, reveal), .001f)
            assertEquals(0f, playerContentAlpha(p), 0f)
        }
    }

    @Test fun portraitAndStaticCardFollowTheMeasuredMiniSlotInBothDirections() {
        val host = Rect(25f, 30f, 425f, 830f)
        val bar = Rect(90f, 750f, 360f, 798f)
        val mini = Rect(104f, 760f, 132f, 788f)
        val computed = Rect(60f, 130f, 390f, 460f)
        var previous = host
        for (step in 100 downTo 0) {
            val frame = playerPortraitMotionFrame(bar, host, step / 100f)
            val p = frame.morphProgress
            val offset = Offset(0f, frame.bounds.top - playerContainerRect(bar, host, p).top)
            val portrait = playerContainerAnchoredArtworkRect(mini, host, bar, host, p).translate(offset)
            val target = playerPortraitCardTarget(host, computed, 0f, p)
            val still = playerContainerAnchoredArtworkRect(mini, target, bar, host, p).translate(offset)
            assertEquals(portrait.topLeft, still.topLeft)
            assertEquals(portrait.width, still.width, .001f)
            assertTrue(portrait.width <= previous.width + .001f && portrait.top >= previous.top)
            if (step == 90) {
                assertEquals(host.width, portrait.width, .001f)
                assertEquals(host.top + 72f, portrait.top, .001f)
            }
            if (step == 0) {
                assertEquals(mini, portrait)
                assertEquals(mini, still)
                assertEquals(1f, playerArtworkOpacity(0f, playerPortraitReveal(p)), 0f)
            }
            previous = portrait
        }
        val release = playerPortraitMotionFrame(bar, host, .1f)
        assertEquals(release, playerReleaseFrame(release, bar, false, 1f, release.bounds.top))
        assertEquals(bar, playerReleaseFrame(release, bar, false, 0f, bar.top).bounds)
        assertEquals(3f, playerPortraitCornerRadius(9f, 16f, 1f, 3f), 0f)
        assertEquals(computed, playerPortraitCardTarget(host, computed, 1f, 1f))
    }

    @Test fun portraitClosingDragClipsThePageAndReturnsToTheNativeEndpoint() = runBlocking {
        val host = Rect(25f, 30f, 425f, 830f)
        val bar = Rect(90f, 750f, 360f, 798f)
        val mini = Rect(104f, 760f, 132f, 788f)
        val geometry = StandalonePlayerChromeGeometry(host, bar, 750f, 30f, nativeArtwork = ArtworkFrame(mini, 9f))
        val sheet = PlayerSheetState(this, geometry, initiallyExpanded = true)
        sheet.artwork.portraitProgress = mutableFloatStateOf(0f)
        sheet.beginDrag()
        sheet.dragBy(72f)
        assertTrue(sheet.portraitTransition)
        assertEquals(host.translate(0f, 72f), sheet.pageBounds)
        sheet.dragBy(648f)
        assertEquals(mini, sheet.pageBounds)
        assertEquals(0f, sheet.portraitBarTranslationY, 0f)
        sheet.reset(false)
        assertFalse(sheet.portraitTransition)
        assertEquals(bar, sheet.pageBounds)
    }

    @Test fun portraitBandBlendsBeforeTheJoinAndFitsAboveTheTitle() {
        for (height in listOf(500f, 1_000f, 1_600f)) {
            val band = portraitArtworkBand(375f, height, 305f)
            assertEquals(500f, band.videoHeight, 0f)
            assertTrue(band.blurTop in 0f..band.opaqueTop)
            assertTrue(band.opaqueTop < band.videoHeight)
            assertTrue(band.opaqueTop <= 305f)
            assertTrue(band.blurEnd in band.opaqueTop..height)
        }
    }

    @Test fun portraitShrinksProportionallyIntoTheHeaderAsTheStillTakesOver() {
        val viewport = Size(400f, 900f)
        val header = Rect(34f, 80f, 102f, 148f)
        assertEquals(Rect(0f, 0f, 400f, 900f), portraitArtworkBounds(viewport, header, 0f))
        val midway = portraitArtworkBounds(viewport, header, .5f)
        assertEquals(17f, midway.left, 0f)
        assertEquals(viewport.height / viewport.width, midway.height / midway.width, .001f)
        val end = portraitArtworkBounds(viewport, header, 1f)
        assertEquals(header.topLeft, end.topLeft)
        assertEquals(header.width, end.width, 0f)
        assertEquals(0f, portraitCardAlpha(.5f), 0f)
        assertEquals(1f, portraitCardAlpha(1f), 0f)
    }

    @Test fun centerCropKeepsTallAndWideVideoProportions() {
        assertEquals(Size(1f, 4f / 3f), editorialCenterCrop(Size(300f, 300f), .75f))
        assertEquals(Size(2f, 1f), editorialCenterCrop(Size(300f, 400f), 1.5f))
        assertEquals(Size(1f, 1f), editorialCenterCrop(Size(300f, 400f), .75f))
    }
}
