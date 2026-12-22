package dev.amenhancer.player

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import dev.amenhancer.player.contract.PlayerInsets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AudioQualityCardPlacementTest {
    @Test
    fun phoneCardAndScaledGlassShareTheSafeViewportCenter() {
        val viewport = audioQualityCardViewport(IntSize(390, 844), PlayerInsets(top = 47, bottom = 34), PlayerInsets(), 1f)
        val area = checkNotNull(audioQualityCardArea(viewport, 1f))
        val measuredCard = IntSize(312, 203)

        assertEquals(IntRect(39, 47, 351, 810), area)
        assertEquals(IntOffset(39, 327), audioQualityCardOrigin(area, measuredCard))
        assertEquals(Rect(39f, 327f, 351f, 530f), audioQualityGlassBounds(area, measuredCard, 1f))
        assertEquals(Rect(19.5f, 314.3125f, 370.5f, 542.6875f), audioQualityGlassBounds(area, measuredCard, 1.125f))
    }

    @Test
    fun tabletCardCentersAcrossBothPanesAtDeviceDensity() {
        val viewport = audioQualityCardViewport(IntSize(2200, 1600), PlayerInsets(top = 48, bottom = 48), PlayerInsets(), 2f)

        assertEquals(IntRect(788, 48, 1412, 1552), audioQualityCardArea(viewport, 2f))
    }

    @Test
    fun narrowLandscapeCentersInsideAsymmetricCutoutAndReservesTheSafeHeight() {
        val viewport = audioQualityCardViewport(IntSize(732, 320),
            PlayerInsets(top = 24, right = 12, bottom = 20), PlayerInsets(left = 52, top = 30, right = 45), 1f)

        assertEquals(IntRect(214, 30, 526, 300), audioQualityCardArea(viewport, 1f))
    }

    @Test
    fun narrowCardUsesTheAvailableWidthAndSkipsAnEmptyViewport() {
        val viewport = audioQualityCardViewport(IntSize(322, 300),
            PlayerInsets(left = 12, top = 20, right = 8, bottom = 16), PlayerInsets(top = 34, right = 26), 1f)

        assertEquals(IntRect(28, 34, 280, 284), audioQualityCardArea(viewport, 1f))
        assertNull(audioQualityCardArea(IntRect(28, 34, 28, 284), 1f))
    }
}
