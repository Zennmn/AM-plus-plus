package dev.amenhancer.player

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import dev.amenhancer.player.contract.PlayerInsets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AudioQualityCardPlacementTest {
    @Test
    fun phoneCardCentersAboveTheRail() {
        val viewport = audioQualityCardViewport(IntSize(390, 844), PlayerInsets(top = 47, bottom = 34), PlayerInsets(), 1f)

        assertEquals(IntRect(39, 47, 351, 530), audioQualityCardArea(viewport, Offset(195f, 540f), 1f))
    }

    @Test
    fun tabletCardUsesTheLeftPaneRailAtDeviceDensity() {
        val viewport = audioQualityCardViewport(IntSize(2200, 1600), PlayerInsets(top = 48, bottom = 48), PlayerInsets(), 2f)

        assertEquals(IntRect(128, 48, 752, 980), audioQualityCardArea(viewport, Offset(440f, 1000f), 2f))
    }

    @Test
    fun narrowLandscapeClampsToCutoutAndLimitsHeightAboveTheRail() {
        val viewport = audioQualityCardViewport(IntSize(732, 320),
            PlayerInsets(top = 24, right = 12, bottom = 20), PlayerInsets(left = 52, top = 30, right = 45), 1f)

        assertEquals(IntRect(359, 30, 671, 101), audioQualityCardArea(viewport, Offset(625f, 111f), 1f))
    }

    @Test
    fun fallbackFitsTheSafeViewportWhenTheRailCannotBeUsed() {
        val viewport = audioQualityCardViewport(IntSize(322, 300),
            PlayerInsets(left = 12, top = 20, right = 8, bottom = 16), PlayerInsets(top = 34, right = 26), 1f)

        assertEquals(IntRect(28, 34, 280, 284), audioQualityCardArea(viewport, null, 1f))
        assertNull(audioQualityCardArea(viewport, Offset(154f, 40f), 1f))
    }
}
