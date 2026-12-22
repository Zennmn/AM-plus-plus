package dev.amenhancer.player

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import dev.amenhancer.player.contract.PlayerDetail
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import dev.amenhancer.player.contract.PlayerSheetStatus
import dev.amenhancer.player.contract.StandalonePlayerChromeGeometry
import dev.amenhancer.player.sheet.ArtworkFrame
import dev.amenhancer.player.sheet.SheetArtwork
import dev.amenhancer.player.sheet.PlayerSheetState
import dev.amenhancer.player.sheet.containsPoint
import dev.amenhancer.player.sheet.playerArtworkContinuousCornerRadiusPx
import dev.amenhancer.player.sheet.playerArtworkOverlaySidePx
import dev.amenhancer.player.sheet.playerBackgroundActive
import dev.amenhancer.player.sheet.playerContainerCornerRadius
import dev.amenhancer.player.sheet.playerFullContentActive
import dev.amenhancer.player.sheet.playerMiniContentActive
import dev.amenhancer.player.sheet.shellCornerRadiusPx
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerRenderingTest {
    private val capsule = Rect(16f, 700f, 384f, 786f)
    private val shell = StandalonePlayerChromeGeometry(
        hostBounds = Rect(0f, 0f, 400f, 800f),
        collapsedMiniBounds = capsule,
        collapsedSheetTop = 640f,
        expandedSheetTop = 0f,
        miniContentBounds = capsule,
        miniMaterialBounds = capsule,
        miniTouchBounds = capsule,
        screenCornerRadiusPx = 28f,
    )

    private fun state(initiallyExpanded: Boolean = false) =
        PlayerSheetState(CoroutineScope(SupervisorJob()), shell, initiallyExpanded)

    @Test fun collapsedCapsuleRejectsTransparentRoundedCorners() {
        val state = state()
        assertEquals(PlayerSheetStatus.COLLAPSED, state.status)
        assertTrue(state.containsPoint(Offset(200f, 743f)))
        assertTrue(state.containsPoint(Offset(200f, 700f)))
        assertTrue(state.containsPoint(Offset(30f, 730f)))
        assertFalse(state.containsPoint(Offset(17f, 701f)))
        assertFalse(state.containsPoint(Offset(383f, 785f)))
        assertFalse(state.containsPoint(Offset(15f, 743f)))
    }

    @Test fun nativeArtworkIsAlreadyInHostCoordinatesAndSamplingStopsAtHandoff() {
        val state = state()
        val start = ArtworkFrame(Rect(42f, 716f, 96f, 770f), 8f)
        state.updateGeometry(shell.copy(nativeArtwork = start))
        val artwork = SheetArtwork(state)
        state.beginDrag()
        assertEquals(0f, state.morphProgress, 0f)
        assertTrue(artwork.sharing)
        assertEquals(start, artwork.startFrame)
        state.dragBy(-80f)
        assertEquals(start, artwork.startFrame)
        assertTrue(state.needsGlass)
        state.dragBy(-559f)
        assertFalse(state.needsGlass)
        state.dragBy(200f)
        assertTrue(state.needsGlass)
        assertEquals(start, artwork.startFrame)
    }

    @Test fun movingShellHitTestFollowsCurrentBoundsAndRadius() {
        val state = state()
        state.beginDrag()
        state.dragBy(-320f)
        assertEquals(PlayerSheetStatus.DRAGGING, state.status)
        assertEquals(35.5f, state.shellCornerRadiusPx(), .001f)
        assertTrue(state.containsPoint(Offset(200f, 500f)))
        assertFalse(state.containsPoint(Offset(9f, 351f)))
        assertTrue(state.containsPoint(Offset(44f, 386f)))
        assertFalse(state.containsPoint(Offset(200f, 349f)))
    }

    @Test fun closingDragUsesOnlyTheVisibleMovingShell() {
        val state = state(initiallyExpanded = true)
        assertEquals(PlayerSheetStatus.EXPANDED, state.status)
        assertEquals(0f, state.shellCornerRadiusPx(), .001f)
        assertTrue(state.containsPoint(Offset(1f, 1f)))
        assertFalse(state.needsGlass)
        assertTrue(state.containsPoint(Offset(28f, 28f)))
        state.beginDrag()
        state.dragBy(100f)
        assertFalse(state.containsPoint(Offset(200f, 50f)))
        assertTrue(state.containsPoint(Offset(200f, 150f)))
        assertEquals(28f, state.shellCornerRadiusPx(), .001f)
        assertFalse(state.containsPoint(Offset(1f, 101f)))
        assertFalse(state.containsPoint(Offset(200f, 850f)))
    }

    @Test fun zeroScreenRadiusAndHiddenStateNeverIntercept() {
        val square = state(initiallyExpanded = true)
        square.updateGeometry(shell.copy(screenCornerRadiusPx = 0f))
        assertTrue(square.containsPoint(Offset(1f, 1f)))
        val hidden = state()
        hidden.updateGeometry(shell.copy(miniVisible = false))
        assertEquals(PlayerSheetStatus.HIDDEN, hidden.status)
        assertFalse(hidden.containsPoint(Offset(200f, 743f)))
    }

    @Test fun shellCornerRadiusMorphsSmoothlyToBothEndpoints() {
        assertEquals(43f, playerContainerCornerRadius(43f, 28f, 0f), 0f)
        assertEquals(35.5f, playerContainerCornerRadius(43f, 28f, .5f), 0f)
        assertEquals(0f, playerContainerCornerRadius(43f, 28f, 1f), 0f)
        assertEquals(0f, playerContainerCornerRadius(43f, 28f, 2f), 0f)
        assertEquals(43f, playerContainerCornerRadius(43f, 28f, -1f), 0f)
        assertEquals(43f, playerContainerCornerRadius(43f, 28f, Float.NaN), 0f)
    }

    @Test fun fadedEndpointSubtreesAreInactive() {
        assertTrue(playerBackgroundActive(.01f))
        assertFalse(playerBackgroundActive(0f))
        assertTrue(playerMiniContentActive(.79f))
        assertFalse(playerMiniContentActive(.8f))
        assertFalse(playerFullContentActive(.3f))
        assertTrue(playerFullContentActive(.31f))
    }

    @Test fun fallbackMaterialAndForegroundFollowSystemTheme() {
        val light = playerFallbackMaterialColor(isDark = false)
        val dark = playerFallbackMaterialColor(isDark = true)
        assertTrue(light.red > .9f && light.green > .9f && light.blue > .9f)
        assertTrue(dark.red < .2f && dark.green < .2f && dark.blue < .2f)
        assertNotEquals(Color(0xFF242426), light)
        assertEquals(Color.Black, playerMiniForeground(null, isDark = false))
        assertEquals(Color.White, playerMiniForeground(null, isDark = true))
        assertEquals(Color.White, playerMiniForeground(Color.White, isDark = false))
    }

    @Test fun portraitMiniCompactsContentAsCollapseProgressGrows() {
        val expanded = portraitMiniLayout(0f, 0f)
        val horizontal = portraitMiniLayout(.5f, 0f)
        val content = portraitMiniLayout(0f, .75f)
        val collapsed = portraitMiniLayout(2f, 2f)
        assertEquals(40f, expanded.transportDp, 0f)
        assertEquals(1f, expanded.nextVisibility, 0f)
        assertEquals(0f, collapsed.nextVisibility, 0f)
        assertEquals(13, expanded.fontSize)
        assertTrue(horizontal.transportDp < expanded.transportDp)
        assertTrue(horizontal.startPaddingDp < expanded.startPaddingDp)
        assertTrue(content.textPaddingDp < expanded.textPaddingDp)
        assertEquals(12, collapsed.fontSize)
        assertEquals(28f, collapsed.transportDp, 0f)
        assertEquals(portraitMiniLayout(0f, 1f), collapsed)
        assertEquals(expanded, portraitMiniLayout(-2f, Float.NaN))
    }

    @Test fun backgroundStaysVisibleWhenUnfocusedAndOnlyPausesMotion() {
        for (status in listOf(PlayerSheetStatus.EXPANDED, PlayerSheetStatus.DRAGGING, PlayerSheetStatus.SETTLING)) {
            assertTrue(playerBackgroundVisible(hostVisible = true, status = status))
            assertFalse(playerBackgroundVisible(hostVisible = false, status = status))
        }
        assertFalse(playerBackgroundVisible(hostVisible = true, status = PlayerSheetStatus.COLLAPSED))
        assertFalse(playerBackgroundVisible(hostVisible = true, status = PlayerSheetStatus.HIDDEN))

        fun paused(transitioning: Boolean, focused: Boolean) =
            playerBackgroundPauseMotion(transitioning, focused, false, true, null, true)
        assertTrue(playerBackgroundPauseMotion(false, true, true, true, null, true))
        assertFalse(playerBackgroundPauseMotion(true, true, true, false, null, true))
        assertFalse(playerBackgroundPauseMotion(false, true, true, true, null, false))
        for (detail in PlayerDetail.entries) assertFalse(playerBackgroundPauseMotion(false, true, true, true, detail, true))
        assertFalse(paused(transitioning = false, focused = true))
        assertTrue(paused(transitioning = false, focused = false))
        assertTrue(paused(transitioning = true, focused = true))
        assertTrue(paused(transitioning = true, focused = false))
    }

    @Test fun sharedArtworkOverlayMatchesFullAnchorBaseSizeAndStaticContinuousRadius() {
        val tabletHost = Rect(0f, 0f, 2560f, 1600f)
        assertEquals(1600f, playerArtworkOverlaySidePx(null, tabletHost), 0f)
        val fullSlot = Size(560f, 560f)
        val side = playerArtworkOverlaySidePx(fullSlot, tabletHost)
        assertEquals(560f, side, 0f)

        val playing = ArtworkFrame(Rect(120f, 220f, 680f, 780f), radius = 24f, shadow = 36f)
        val paused = ArtworkFrame(Rect(190f, 290f, 610f, 710f), radius = 18f, shadow = 27f)
        assertEquals(24f, playerArtworkContinuousCornerRadiusPx(playing, side)!!, .001f)
        assertEquals(24f, playerArtworkContinuousCornerRadiusPx(paused, side)!!, .001f)
        // Shadow elevation normalized by scale matches the full anchor in both playing and paused poses.
        assertEquals(playing.shadow / (playing.bounds.width / fullSlot.width), playing.shadow / (playing.bounds.width / side), 0f)
        assertEquals(paused.shadow / (paused.bounds.width / fullSlot.width), paused.shadow / (paused.bounds.width / side), 0f)
    }
}
