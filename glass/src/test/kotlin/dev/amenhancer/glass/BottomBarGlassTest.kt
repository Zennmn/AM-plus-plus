package dev.amenhancer.glass

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BottomBarGlassTest {
    @Test fun usesTheSameTranslucentSurfaceForAllCapsules() {
        assertEquals(Color.White.copy(alpha = 0.5f), BottomBarGlass.surface(isLight = true))
        assertEquals(Color(0xFF1C1C1E).copy(alpha = 0.5f), BottomBarGlass.surface(isLight = false))
    }

    @Test fun usesShallowStrongRefractionAndScalesThePressedSource() {
        assertEquals(BottomBarGlass.Refraction(16f, 32f), BottomBarGlass.refraction(64f, 1f, 0f))
        assertEquals(BottomBarGlass.Refraction(4f, 8f), BottomBarGlass.refraction(64f, 0.25f, 0f))
        assertEquals(BottomBarGlass.Refraction(6f, 12f), BottomBarGlass.refraction(12f, 1f, 0f))
        assertNull(BottomBarGlass.refraction(64f, 0f, 0f))
        assertNull(BottomBarGlass.refraction(0f, 1f, 0f))
    }

    @Test fun blendsBackToTheFullPlayerOptics() {
        assertEquals(BottomBarGlass.Refraction(20f, 28f), BottomBarGlass.refraction(64f, 1f, 0.5f))
        assertEquals(BottomBarGlass.Refraction(24f, 24f), BottomBarGlass.refraction(64f, 1f, 1f))
    }
}
