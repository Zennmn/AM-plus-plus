package dev.amenhancer.player

import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.ui.geometry.Rect
import dev.amenhancer.player.contract.PlayerSheetStatus
import dev.amenhancer.player.contract.StandalonePlayerChromeGeometry
import dev.amenhancer.player.sheet.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

internal val geometry = StandalonePlayerChromeGeometry(
    hostBounds = Rect(10f, 20f, 410f, 820f),
    collapsedMiniBounds = Rect(22f, 690f, 398f, 742f),
    collapsedSheetTop = 660f,
    expandedSheetTop = 20f,
)

internal class TestFrameClock : MonotonicFrameClock {
    private var now = 0L
    override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R {
        yield()
        now += 16_666_667L
        return onFrame(now)
    }
}

internal suspend fun awaitSettled(state: PlayerSheetState) {
    repeat(300) {
        if (!state.transitioning) return
        yield()
    }
    error("Sheet did not settle")
}

class PlayerSheetTest {
    @Test fun motionPublishesDragSettleAndOnlyOneRestingFrameAfterRelease() = runBlocking(TestFrameClock()) {
        val frames = mutableListOf<Pair<Float, PlayerSheetStatus>>()
        val state = PlayerSheetState(this, geometry, initiallyExpanded = true,
            onFrame = { p, status -> frames += p to status })
        state.beginDrag()
        state.dragBy(320f)
        state.endDrag(1200f)
        assertEquals(1f to PlayerSheetStatus.DRAGGING, frames.first())
        assertEquals(.5f to PlayerSheetStatus.DRAGGING, frames[1])
        assertEquals(.5f to PlayerSheetStatus.SETTLING, frames[2])
        awaitSettled(state)
        assertTrue(frames.any { it.first > 0 && it.first < .5f && it.second == PlayerSheetStatus.SETTLING })
        assertEquals(0f to PlayerSheetStatus.COLLAPSED, frames.last())
        assertEquals(1, frames.count { it.second == PlayerSheetStatus.COLLAPSED })
        state.expand()
        repeat(5) { yield() }
        state.collapse()
        awaitSettled(state)
        assertFalse(frames.any { it.second == PlayerSheetStatus.EXPANDED })
        assertEquals(0f to PlayerSheetStatus.COLLAPSED, frames.last())
    }

    @Test fun expandedGeometryTracksTheLatestSlotAndSheetTravelIndependently() = runBlocking(TestFrameClock()) {
        val state = PlayerSheetState(this, geometry, initiallyExpanded = true)
        val slot = Rect(89f, 740f, 380f, 796f)
        state.updateGeometry(StandalonePlayerChromeGeometry(geometry.hostBounds, slot, 732f, 24f))
        assertEquals(24f, state.sheetTopPx, 0f)
        state.collapse()
        awaitSettled(state)
        assertEquals(732f, state.sheetTopPx, 0f)
        assertEquals(slot, state.frame.bounds)
    }

    @Test fun closingDragKeepsFullSizeAndReleasesAtFinger() = runBlocking(TestFrameClock()) {
        val state = PlayerSheetState(this, geometry, initiallyExpanded = true)
        state.beginDrag()
        state.dragBy(320f)
        assertEquals(.5f, state.p, 0f)
        assertEquals(340f, state.sheetTopPx, 0f)
        assertEquals(1f, state.morphProgress, 0f)
        val start = state.frame
        assertEquals(geometry.hostBounds.size, start.bounds.size)
        assertEquals(state.sheetTopPx, start.bounds.top, 0f)
        state.endDrag(1400f)
        assertEquals(start, state.frame)
        assertEquals(PlayerSheetStatus.SETTLING, state.status)
        awaitSettled(state)
        assertEquals(PlayerSheetStatus.COLLAPSED, state.status)
        assertEquals(geometry.miniMaterialBounds, state.frame.bounds)
        assertEquals(660f, state.sheetTopPx, 0f)
    }

    @Test fun releaseTopIsIndependentOfSizeAndMayOvershoot() {
        val start = playerClosingDragFrame(geometry.hostBounds, .5f, 640f)
        val target = geometry.miniMaterialBounds
        val release = playerReleaseFrame(start, target, false, .25f, target.top + 2f)
        assertEquals(.25f, release.morphProgress, 0f)
        assertEquals(692f, release.bounds.top, 0f)
        assertEquals(239f, release.bounds.height, 0f)
        val returning = playerReleaseFrame(start, geometry.hostBounds, true, .3f, 130f)
        assertEquals(1f, returning.morphProgress, 0f)
        assertEquals(start.bounds.size, returning.bounds.size)
    }

    @Test fun reversalAndPredictiveCancelRestoreTheOpenSheet() = runBlocking(TestFrameClock()) {
        val state = PlayerSheetState(this, geometry)
        state.beginDrag()
        state.dragBy(-320f)
        assertEquals(.5f, state.morphProgress, 0f)
        state.endDrag(-600f)
        awaitSettled(state)
        state.startPredictiveBack()
        state.updatePredictiveBack(.75f)
        assertEquals(.25f, state.p, 0f)
        assertEquals(1f, state.morphProgress, 0f)
        state.cancelPredictiveBack()
        awaitSettled(state)
        assertEquals(PlayerSheetStatus.EXPANDED, state.status)
        state.startPredictiveBack()
        state.updatePredictiveBack(.4f)
        state.commitPredictiveBack()
        yield()
        val interrupted = state.frame
        state.expand()
        assertEquals(interrupted, state.frame)
        awaitSettled(state)
        assertEquals(geometry.hostBounds, state.frame.bounds)
    }

    @Test fun unusableAnchorsAndMissingTouchRegionHideTheMini() = runBlocking {
        val state = PlayerSheetState(this, geometry.copy(collapsedSheetTop = 20f))
        assertEquals(PlayerSheetStatus.HIDDEN, state.status)
        state.updateGeometry(geometry.copy(miniTouchBounds = Rect.Zero))
        assertEquals(PlayerSheetStatus.HIDDEN, state.status)
        state.updateGeometry(geometry.copy(miniVisible = false))
        assertEquals(PlayerSheetStatus.HIDDEN, state.status)
        state.updateGeometry(geometry)
        assertEquals(PlayerSheetStatus.COLLAPSED, state.status)
    }

    @Test fun layoutChangeRetargetsReleaseWithoutEndingAtThePositionEndpoint() = runBlocking(TestFrameClock()) {
        val state = PlayerSheetState(this, geometry, initiallyExpanded = true)
        state.beginDrag()
        state.dragBy(640f)
        state.endDrag(0f)
        assertEquals(0f, state.p, 0f)
        assertEquals(1f, state.morphProgress, 0f)
        repeat(5) { yield() }
        assertEquals(PlayerSheetStatus.SETTLING, state.status)
        val before = state.frame
        val resized = geometry.copy(
            collapsedSheetTop = 620f,
            miniMaterialBounds = Rect(36f, 650f, 384f, 702f),
        )
        state.updateGeometry(resized)
        assertEquals(before, state.frame)
        awaitSettled(state)
        assertEquals(620f, state.sheetTopPx, 0f)
        assertEquals(resized.miniMaterialBounds, state.frame.bounds)
    }

    @Test fun flingUsesExpansionAxisAndResolvesZeroVelocityByLastMovement() {
        assertEquals(-2f, playerFlingVelocity(1280f, 640f), 0f)
        assertTrue(playerDragOpens(-1f, 8f, false))
        assertFalse(playerDragOpens(1f, -8f, true))
        assertTrue(playerDragOpens(0f, -2f, false))
        assertFalse(playerDragOpens(0f, 2f, true))
        assertTrue(playerDragOpens(0f, 0f, true))
    }

    @Test fun handoffWindowsUseMorphProgress() {
        assertEquals(0f, playerContentAlpha(.3f), 0f)
        assertEquals(1f, playerContentAlpha(.9f), 0f)
        assertEquals(0f, playerMiniContentAlpha(.8f), 0f)
        assertTrue(playerBackgroundAlpha(.9f) < 1f)
        assertEquals(1f, playerBackgroundAlpha(.99f), 0f)
    }

    @Test fun horizontalVelocityWinsOverDistanceAtThreshold() {
        assertEquals(0, miniPlayerSwipeDirection(49f, 100, 499f))
        assertEquals(-1, miniPlayerSwipeDirection(50f, 100, 0f))
        assertEquals(1, miniPlayerSwipeDirection(70f, 100, -500f))
        assertEquals(-1, miniPlayerSwipeDirection(-5f, 100, 500f))
        assertEquals(0, miniPlayerSwipeDirection(5f, 0, 700f))
    }
}
