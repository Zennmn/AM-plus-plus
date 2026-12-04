package dev.amenhancer.glass

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GlassTabAbsorptionTest {
    private fun motion(p: Float, active: Int, density: Float = 1f, count: Int = 5): List<GlassTabMotion> {
        val controls = GlassBarCollapseLayout.controls(328f * density, 56f * density,
            density, count, p, detachedSearch = true)
        return GlassTabAbsorption.motions(controls, density, count, active, p)
    }

    @Test fun ordinaryTabsFollowExactlyTheSameTrackForEveryOtherActiveSelection() {
        for (density in listOf(1f, 2.75f)) {
            for (index in 0..3) {
                for (step in -5..105) {
                    val p = step / 100f
                    val tracks = (0..3).filter { it != index }.map { active -> motion(p, active, density)[index] }
                    tracks.drop(1).forEach { alternative ->
                        assertEquals("changing active must not attract an ordinary tab",
                            tracks.first().centerX, alternative.centerX, 0f)
                    }
                }
            }
        }
    }

    @Test fun ordinaryTabsAdvanceRightAsLabelsFadeAndOnlyTheBarPullsTheirCellsBack() {
        for (active in 0..3) {
            for (index in 0..3) {
                if (index != active) {
                    val expanded = motion(0f, active)[index].centerX
                    val moving = motion(0.20f, active)[index].centerX
                    assertTrue("before contraction reaches its cell the icon advances right", moving > expanded)
                }
            }
            for (step in 0..100) {
                val p = step / 100f
                val controls = GlassBarCollapseLayout.controls(328f, 56f, 1f, 5, p,
                    detachedSearch = true)
                val cells = GlassTabGeometry(controls.restingTabsWidth, 4f, 0f, 5)
                val glyphs = motion(p, active)
                val ordinary = (0..3).filter { it != active }
                for (first in ordinary) {
                    for (second in ordinary) {
                        assertEquals("ordinary tracks retain the spacing supplied by the background",
                            (second - first) * cells.tabWidth,
                            glyphs[second].centerX - glyphs[first].centerX, 0.001f)
                    }
                }
            }
        }
    }

    @Test fun theActiveTrackIsContinuousAndEndsAtTheCompactCenter() {
        for (active in 0..3) {
            var previous = motion(0f, active)[active].centerX
            for (step in 0..1000) {
                val p = step / 1000f
                val glyphs = motion(p, active)
                assertEquals(4, glyphs.size)
                assertTrue("active must never jump to a replacement face", abs(glyphs[active].centerX - previous) < 1f)
                previous = glyphs[active].centerX
            }
            motion(0f, active).forEachIndexed { index, glyph ->
                assertEquals(4f + (index + 0.5f) * 64f, glyph.centerX, 0.001f)
            }
            val compact = motion(1f, active)
            assertEquals(GlassBarCollapsePolicy.CONTROL_DP / 2f, compact[active].centerX, 0.001f)
            compact.forEachIndexed { index, glyph ->
                if (index != active) {
                    assertTrue("covered tabs retain their own positions instead of collapsing to active",
                        abs(glyph.centerX - compact[active].centerX) > 1f)
                }
            }
        }
    }

    @Test fun expansionReversesEachIndependentTrackWithoutDraggingNeighbours() {
        val sequence = listOf(0f, 0.12f, 0.28f, 0.49f, 0.67f, 0.44f, 0.19f, 0f)
        for (active in 0..3) {
            val forward = sequence.associateWith { motion(it, active) }
            for (p in sequence.reversed()) {
                val current = motion(p, active)
                val scaled = motion(p, active, density = 2.75f)
                val width = GlassBarCollapseLayout.controls(328f, 56f, 1f, 5, p,
                    detachedSearch = true).capsuleWidth
                current.forEachIndexed { index, glyph ->
                    if (index == active) {
                        assertTrue(glyph.centerX in 0f..width)
                    }
                    assertEquals(glyph.centerX * 2.75f, scaled[index].centerX, 0.001f)
                    assertEquals(forward.getValue(p)[index], glyph)
                }
            }
        }
        for (count in listOf(3, 4, 5)) {
            assertEquals(count - 1, motion(0.5f, active = 0, count = count).size)
        }
    }
}
