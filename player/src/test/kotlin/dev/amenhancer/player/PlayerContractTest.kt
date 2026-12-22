package dev.amenhancer.player

import dev.amenhancer.player.background.BackgroundTier
import dev.amenhancer.player.background.backgroundTier
import dev.amenhancer.player.contract.LyricsAvailability
import dev.amenhancer.player.contract.PlayerArtworkState
import dev.amenhancer.player.contract.PlayerBackHandler
import dev.amenhancer.player.contract.PlayerCapabilities
import dev.amenhancer.player.contract.PlayerDetail
import dev.amenhancer.player.contract.PlayerOverlay
import dev.amenhancer.player.contract.PlayerPageState
import dev.amenhancer.player.contract.PlayerQueueItem
import dev.amenhancer.player.contract.PlayerQueueSnapshot
import dev.amenhancer.player.contract.PlayerSheetStatus
import dev.amenhancer.player.contract.StandalonePlayerState
import dev.amenhancer.player.sheet.PlayerSheetState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class PlayerContractTest {
    @Test fun onlyTheDisplayedCurrentQueueItemHasTitleNavigation() {
        val lead = PlayerQueueItem(11L, "same song", "Lead", "Artist", explicit = true)
        val follow = lead.copy(queueId = 33L, title = "Follow", explicit = false)
        val state = StandalonePlayerState(mediaId = lead.mediaId, title = lead.title, explicit = lead.explicit,
            queue = PlayerQueueSnapshot(currentQueueId = lead.queueId, upNext = listOf(lead, follow)),
            capabilities = PlayerCapabilities(canNavigateTitle = true))
        assertTrue(state.explicit)
        assertEquals(lead.queueId, state.titleNavigationTarget(lead.queueId))
        assertNull(state.titleNavigationTarget(follow.queueId))
        val promoted = state.copy(queue = state.queue.copy(currentQueueId = follow.queueId),
            title = follow.title, explicit = follow.explicit)
        assertFalse(promoted.explicit)
        assertNull(promoted.titleNavigationTarget(lead.queueId))
        assertEquals(follow.queueId, promoted.titleNavigationTarget(follow.queueId))
        assertNull(promoted.copy(capabilities = PlayerCapabilities()).titleNavigationTarget(follow.queueId))
    }

    @Test fun predictiveBackFromCoverLyricsOrQueueCanCancelAndCommitsOnce() = runBlocking(TestFrameClock()) {
        for (detail in listOf(null, PlayerDetail.Lyrics, PlayerDetail.Queue)) {
            val targets = mutableListOf<Boolean>()
            val motion = PlayerSheetState(this, geometry, initiallyExpanded = true) { targets += it }
            val selectedPage = PlayerPageState().selectDetail(detail, keepControls = true)
            var page = selectedPage
            val handler = PlayerBackHandler({ page }, motion) { page = page.copy(overlay = null) }

            assertTrue(handler.startPredictiveBack())
            handler.updatePredictiveBack(.4f)
            assertEquals(.6f, motion.p, .0001f)
            handler.cancelPredictiveBack()
            awaitSettled(motion)
            assertEquals(PlayerSheetStatus.EXPANDED, motion.status)
            assertEquals(selectedPage, page)

            assertTrue(handler.startPredictiveBack())
            handler.updatePredictiveBack(.5f)
            assertTrue(handler.commitPredictiveBack())
            assertFalse(handler.commitPredictiveBack())
            handler.cancelPredictiveBack()
            awaitSettled(motion)
            assertEquals(PlayerSheetStatus.COLLAPSED, motion.status)
            assertFalse(handler.startPredictiveBack())
            assertFalse(handler.handleBack())
            assertEquals(selectedPage, page)
            assertEquals(listOf(false), targets)
        }
    }

    @Test fun predictiveBackClosesAnOverlayOpenedDuringTheGesture() = runBlocking(TestFrameClock()) {
        val motion = PlayerSheetState(this, geometry, initiallyExpanded = true)
        val queue = PlayerPageState(PlayerDetail.Queue, detailVisible = true)
        var page = queue
        val handler = PlayerBackHandler({ page }, motion) { page = page.copy(overlay = null) }
        assertTrue(handler.startPredictiveBack())
        handler.updatePredictiveBack(.4f)
        page = queue.copy(overlay = PlayerOverlay.QualityDetails)
        assertTrue(handler.commitPredictiveBack())
        awaitSettled(motion)
        assertEquals(PlayerSheetStatus.EXPANDED, motion.status)
        assertEquals(queue, page)
    }

    @Test fun lyricsMenuUsesBackBeforeTheSheetAndPreventsPredictiveMotion() = runBlocking(TestFrameClock()) {
        val motion = PlayerSheetState(this, geometry, initiallyExpanded = true)
        val page = PlayerPageState(PlayerDetail.Lyrics, detailVisible = true)
        var menuOpen = true
        val handler = PlayerBackHandler({ page }, motion, lyricsMenuOpen = { menuOpen }, closeLyricsMenu = { menuOpen = false }) {
            error("No quality overlay is open")
        }
        assertFalse(handler.startPredictiveBack())
        handler.updatePredictiveBack(.5f)
        assertEquals(1f, motion.p, 0f)
        assertTrue(handler.handleBack())
        assertFalse(menuOpen)
        assertEquals(PlayerSheetStatus.EXPANDED, motion.status)
        assertTrue(handler.handleBack())
        awaitSettled(motion)
        assertEquals(PlayerSheetStatus.COLLAPSED, motion.status)
    }

    @Test fun detailAndControlsCanShareAPaneOrReplaceEachOther() {
        val song = PlayerPageState(lyrics = LyricsAvailability.Missing)
        val queue = song.selectDetail(PlayerDetail.Queue, keepControls = false)
        assertTrue(queue.detailVisible)
        assertTrue(queue.controlsVisible)
        val split = queue.selectDetail(PlayerDetail.Lyrics, keepControls = true)
        assertTrue(split.controlsVisible && split.detailVisible)
        assertEquals(LyricsAvailability.Missing, split.lyrics)
        assertEquals(song, split.selectDetail(null, keepControls = false))
    }

    @Test fun backClosesOverlayThenSheetAndFinallyDefersToHost() = runBlocking(TestFrameClock()) {
        val targets = mutableListOf<Boolean>()
        val motion = PlayerSheetState(this, geometry, initiallyExpanded = true) { targets += it }
        var page = PlayerPageState(PlayerDetail.Queue, detailVisible = true, overlay = PlayerOverlay.QualityDetails)
        val handler = PlayerBackHandler({ page }, motion) { page = page.copy(overlay = null) }
        assertFalse(handler.startPredictiveBack())
        assertTrue(handler.handleBack())
        assertNull(page.overlay)
        assertEquals(PlayerSheetStatus.EXPANDED, motion.status)

        val queue = page
        assertTrue(handler.handleBack())
        awaitSettled(motion)
        assertEquals(PlayerSheetStatus.COLLAPSED, motion.status)
        assertEquals(queue, page)
        page = PlayerPageState(PlayerDetail.Lyrics, detailVisible = true, overlay = PlayerOverlay.QualityDetails)
        assertFalse(handler.handleBack())
        motion.updateGeometry(geometry.copy(miniVisible = false))
        assertEquals(PlayerSheetStatus.HIDDEN, motion.status)
        assertFalse(handler.handleBack())
        assertNotNull(page.overlay)
        assertTrue(page.detailVisible)
        motion.updateGeometry(geometry)
        assertEquals(listOf(false), targets)
        motion.expand()
        motion.expand()
        page = page.copy(overlay = null)
        assertEquals(PlayerSheetStatus.SETTLING, motion.status)
        assertTrue(handler.startPredictiveBack())
        handler.cancelPredictiveBack()
        awaitSettled(motion)
        assertEquals(listOf(false, true), targets)
    }

    @Test fun queueSelectionRequiresPermissionAndAnActualHostId() {
        val item = PlayerQueueItem(Long.MAX_VALUE, "song", "title", "artist")
        val history = item.copy(queueId = null)
        val queue = PlayerQueueSnapshot(history = listOf(history), upNext = listOf(item),
            totalItemCount = 140, isTruncated = true, canSkipToQueueItem = true)
        assertFalse(queue.canPlay(history))
        assertTrue(queue.canPlay(item))
        assertFalse(queue.copy(canSkipToQueueItem = false).canPlay(item))
    }

    @Test fun artworkRejectsLateResultsEvenForRepeatedSongs() {
        val current = PlayerArtworkState(42, "song", "cover", generation = 4)
        assertTrue(current.matches(current.copy(backgroundColor = 0)))
        assertFalse(current.matches(current.copy(generation = 3)))
        assertFalse(current.matches(current.copy(queueId = 41)))
        assertFalse(current.matches(current.copy(artworkKey = "other")))
    }

    @Test fun backgroundUsesPlatformBoundaries() {
        assertEquals(BackgroundTier.Bitmap, backgroundTier(26))
        assertEquals(BackgroundTier.Bitmap, backgroundTier(30))
        assertEquals(BackgroundTier.Blur, backgroundTier(31))
        assertEquals(BackgroundTier.Blur, backgroundTier(32))
        assertEquals(BackgroundTier.Mesh, backgroundTier(33))
        assertEquals(BackgroundTier.Mesh, backgroundTier(37))
    }
}
