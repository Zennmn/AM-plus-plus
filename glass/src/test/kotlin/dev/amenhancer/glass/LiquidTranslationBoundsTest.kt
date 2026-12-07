package dev.amenhancer.glass

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiquidTranslationBoundsTest {
    @Test fun keepsTheVisibleCircleRightEdgeAndTopFixedWhenOpening() {
        val viewport = IntRect(0, 0, 1024, 768)
        val touch = IntRect(930, 93, 978, 141)
        val menuSize = LiquidTranslationBounds.menuSize(1f, 3)
        assertEquals(IntSize(238, 152), menuSize)
        val bounds = checkNotNull(LiquidTranslationBounds.place(touch, viewport, 1f, menuSize))
        assertEquals(IntRect(933, 96, 975, 138), bounds.circle)
        assertEquals(IntRect(737, 96, 975, 248), bounds.menu)
        assertEquals(IntRect(705, 56, 1043, 314), bounds.envelope)
        assertTrue(bounds.touch.contains(IntOffset(968, 95)))
        assertFalse(bounds.touch.contains(IntOffset(800, 140)))
        assertTrue(bounds.menu.contains(IntOffset(800, 140)))
    }

    @Test fun fitsTheExpandedMenuToTheViewportAndRejectsAnOutOfBoundsCircle() {
        val viewport = IntRect(100, 40, 300, 230)
        val touch = IntRect(230, 101, 278, 149)
        val menuSize = LiquidTranslationBounds.menuSize(1f, 3)
        val bounds = checkNotNull(LiquidTranslationBounds.place(touch, viewport, 1f, menuSize))
        assertEquals(IntRect(100, 104, 275, 230), bounds.menu)
        assertTrue(bounds.envelope.left < viewport.left)
        assertTrue(bounds.envelope.bottom > viewport.bottom)
        assertNull(LiquidTranslationBounds.place(touch, IntRect(240, 40, 300, 230), 1f, menuSize))
    }

    @Test fun illuminatedTintLeavesRefractionVisibleAndRecedesAsMenuOpens() {
        val progress = listOf(0f, .25f, .5f, .75f, 1f)
        val active = progress.map { translationButtonTint(true, it).alpha }
        assertEquals(.84f, active.first(), .003f)
        assertEquals(.42f, active[2], .003f)
        assertEquals(0f, active.last(), 0f)
        assertTrue(active.zipWithNext().all { (a, b) -> a > b })
        assertTrue(progress.all { translationButtonTint(false, it) == Color.Transparent })
    }
}
