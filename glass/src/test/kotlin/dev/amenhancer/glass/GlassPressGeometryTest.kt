package dev.amenhancer.glass

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import org.junit.Assert.*
import org.junit.Test

class GlassPressGeometryTest {
    @Test fun miniLensExcludesBleedBeforePressAndBottomAnchoredHint() {
        val input = NativeButtonInput()
        val bleed = GlassPolicy.MINI_GLASS_BLEED_DP * 3
        for (slot in listOf(Rect(48f, 2000f, 1032f, 2129f), Rect(48f, 2144f, 660f, 2273f),
            Rect(240f, 2308f, 1040f, 2476f))) {
            assertEquals(slot, input.materialBounds(slot.inflate(bleed.toFloat()), bleed, 1f))
        }
        input.scaleX = 1.1f
        input.scaleY = 1.2f
        input.translation = Offset(10f, -5f)
        val bounds = input.materialBounds(Rect(0f, 0f, 400f, 100f).inflate(bleed.toFloat()), bleed, .95f)
        assertEquals(418f, bounds.width, .001f)
        assertEquals(114f, bounds.height, .001f)
        assertEquals(209.5f, bounds.center.x, .001f)
        assertEquals(47.75f, bounds.center.y, .001f)
    }

    @Test fun unmeasuredLayersKeepIdentityInsteadOfNaNOrInfinity() {
        for (width in listOf(0f, Float.NaN, Float.POSITIVE_INFINITY, -1f)) {
            for (progress in listOf(0f, .5f, 1f)) {
                assertEquals(1f, GlassPressGeometry.panelScale(width, 16f, progress), 0f)
            }
        }
    }

    @Test fun initialLayoutResizePressAndReleaseAlwaysEndAtIdentity() {
        assertEquals(1f, GlassPressGeometry.panelScale(0f, 16f, 0f), 0f)
        for (width in listOf(1f, 700f, 900f)) {
            assertEquals(1f, GlassPressGeometry.panelScale(width, 16f, 0f), 0f)
            assertTrue(GlassPressGeometry.panelScale(width, 16f, 1f).isFinite())
            assertEquals(1f, GlassPressGeometry.panelScale(width, 16f, 0f), 0f)
        }
        assertEquals(1f + 16f / 700f, GlassPressGeometry.panelScale(700f, 16f, 1f), .00001f)
    }

    @Test fun invalidOrOvershootingAnimationSamplesCannotEraseThePanel() {
        assertEquals(1f, GlassPressGeometry.panelScale(700f, 16f, Float.NaN), 0f)
        assertEquals(1f, GlassPressGeometry.panelScale(700f, 16f, -.01f), 0f)
        assertEquals(GlassPressGeometry.panelScale(700f, 16f, 1f), GlassPressGeometry.panelScale(700f, 16f, 1.1f), 0f)
        assertEquals(1f, GlassPressGeometry.panelScale(700f, Float.POSITIVE_INFINITY, 1f), 0f)
    }
}
