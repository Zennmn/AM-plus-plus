package dev.amenhancer.glass

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GlassBarCollapseLayoutTest {
    private val width = 328f
    private val height = 56f
    private val diameter = GlassBarCollapsePolicy.CONTROL_DP.toFloat()
    private val tabs = 5

    private fun frame(progress: Float, detach: Boolean = true) =
        GlassBarCollapseLayout.controls(width, height, 1f, tabs, progress, detachedSearch = detach)

    @Test fun theMovingFaceStartsAtTheSameCenterAsTheExpandedSearchTab() {
        val inset = 4f
        val original = GlassTabGeometry(width, inset, 0f, tabs)
        val expanded = frame(0f)
        val first = frame(0.0001f)
        assertFalse(expanded.searchSeparated)
        assertTrue(first.searchSeparated)
        assertEquals(width, expanded.capsuleWidth, 0f)
        assertEquals(original.tabWidth, first.searchWidth, 0.01f)
        assertEquals(inset + (tabs - 0.5f) * original.tabWidth,
            first.searchLeft(width, rtl = false) + first.searchWidth / 2f, 0.01f)
        assertEquals(original.tabWidth,
            GlassTabGeometry(first.restingTabsWidth, inset, 0f, tabs).tabWidth, 0.01f)
        assertEquals(height / 2f, first.searchTop + first.searchHeight / 2f, 0.01f)
    }

    @Test fun detachingSearchKeepsItsWeightedTabSlotStableUntilItRejoins() {
        val inset = 4f
        for (progress in listOf(-0.02f, -0.005f, 0f, 0.0001f, 0.001f, 0.05f, 0.2f, 0.45f, 0.8f, 1f)) {
            val state = frame(progress)
            val geometry = GlassTabGeometry(state.restingTabsWidth, inset, 0f, tabs)
            val expectedWidth = (state.restingTabsWidth - 2f * inset) / tabs
            assertEquals("keep all five weighted slots while search owns its separate face (p=$progress)",
                expectedWidth, geometry.tabWidth, 0.001f)
            assertTrue(geometry.indexAt((tabs - 0.5f) * expectedWidth + inset, true) == tabs - 1)
        }
        assertEquals("returning through zero rejoins search without changing row width",
            width, frame(0f).restingTabsWidth, 0f)
    }

    @Test fun searchRemainsTheSameFaceAcrossTheExpandSpringZeroCrossings() {
        assertFalse(GlassBarCollapsePolicy.searchInMotion(0f))
        assertTrue(GlassBarCollapsePolicy.searchInMotion(0.0001f))
        assertTrue(GlassBarCollapsePolicy.searchInMotion(-GlassBarCollapseSprings.ExpandOvershoot))
        assertTrue(GlassBarCollapsePolicy.searchInMotion(-GlassBarCollapsePolicy.SPRING_OVERSHOOT_LIMIT + 0.001f))
        assertTrue(GlassBarCollapsePolicy.searchInMotion(-GlassBarCollapsePolicy.SPRING_OVERSHOOT_LIMIT))
        assertFalse(GlassBarCollapsePolicy.searchInMotion(Float.NaN))
        for (p in listOf(-0.2f, -0.09f, -0.02f, -0.005f, 0.001f, 0.02f, 0.2f, 0.8f, 1f)) {
            assertTrue(frame(p).searchSeparated)
        }
    }

    @Test fun searchMovesDownAndOutWithoutFadingAndKeepsTheCollapsedBaseline() {
        var previous = frame(0f)
        var labelAlpha = 1f
        for (step in 1..100) {
            val p = step / 100f
            val current = frame(p)
            assertTrue(current.searchSeparated)
            assertTrue(current.searchLeft(width, rtl = false) > previous.searchLeft(width, rtl = false))
            assertTrue(current.searchTop + current.searchHeight / 2f > previous.searchTop + previous.searchHeight / 2f)
            assertTrue(GlassBarCollapsePolicy.searchLabelAlpha(p) <= labelAlpha)
            assertEquals(current.top + current.height, current.searchTop + current.searchHeight, 0.001f)
            previous = current
            labelAlpha = GlassBarCollapsePolicy.searchLabelAlpha(p)
        }
        assertEquals(diameter, previous.searchWidth, 0f)
        assertEquals(diameter, previous.searchHeight, 0f)
        assertEquals(height - diameter, previous.searchTop, 0f)
        assertEquals(0f, labelAlpha, 0f)
    }

    @Test fun onlyNearbyFacesShareTheFusionMaterialAndTheReboundRemainsHorizontal() {
        assertEquals(0f, frame(0f).fusionBlendPx, 0f)
        val joined = (1..99).map { frame(it / 100f) }
            .filter { state -> state.fusionBlendPx > 0f &&
                state.searchLeft(width, rtl = false) > state.capsuleWidth }
        assertTrue("nearby faces deform before they touch", joined.isNotEmpty())
        val detached = (1..100).map { frame(it / 100f) }.first { !it.sharedSurface && it.searchSeparated }
        assertTrue(detached.searchLeft(width, rtl = false) > detached.capsuleWidth)
        for (step in 0..100) {
            val state = frame(step / 100f)
            val realGap = state.searchLeft(width, false) - state.capsuleWidth
            assertEquals(state.searchSeparated &&
                (realGap <= 0f || state.fusionBlendPx > 0f), state.sharedSurface)
            if (realGap >= 12f) assertEquals(0f, state.fusionBlendPx, 0f)
        }
        assertTrue(frame(0.75f).searchSeparated)
        assertEquals(0f, frame(0.75f).fusionBlendPx, 0f)
        assertEquals(0f, frame(1f).fusionBlendPx, 0f)
        val collapsePeak = 1f + GlassBarCollapseSprings.CollapseOvershoot
        assertEquals(frame(collapsePeak).capsuleWidth, frame(collapsePeak).searchWidth, 0.001f)
        val expandPeak = -GlassBarCollapseSprings.ExpandOvershoot
        val expanded = frame(0f)
        val expanding = frame(expandPeak)
        assertEquals(expanding.capsuleWidth - width,
            expanding.searchWidth - expanded.searchWidth, 0.001f)
        assertEquals(height, expanding.height, 0f)
        assertEquals(height, expanding.searchHeight, 0f)
        assertEquals(0f, expanding.searchTop, 0f)
    }

    @Test fun theOtherTabsAreInTheirExpandedCellsBeforeSearchOverlapsThem() {
        for (density in listOf(1f, 2.75f)) {
            for (count in listOf(3, 4, 5)) {
                val rowWidth = width * density
                val inset = 4f * density
                val expanded = GlassTabGeometry(rowWidth, inset, 0f, count)
                for (step in 1..1000) {
                    val state = GlassBarCollapseLayout.controls(rowWidth, height * density,
                        density, count, step / 1000f, detachedSearch = true)
                    val cells = GlassTabGeometry(state.restingTabsWidth, inset, 0f, count)
                    val occupiedRight = inset + (count - 1) * cells.tabWidth
                    assertTrue("the other tabs must fit inside the main capsule",
                        occupiedRight <= state.restingCapsuleWidth - inset + 0.001f)
                    if (state.searchLeft(rowWidth, false) <= state.capsuleWidth) {
                        assertEquals("fusion cannot finish while the other tabs still move",
                            expanded.tabWidth, cells.tabWidth, 0.001f)
                    }
                }
            }
        }
    }

    @Test fun returningThroughZeroNeverInflatesEitherFaceVertically() {
        for (p in listOf(-0.2f, -0.09f, -0.025f, -0.001f, 0f, 0.001f, 0.15f, 0.5f, 1f, 1.05f)) {
            val state = frame(p)
            assertTrue(state.height in diameter..height)
            assertEquals(state.height, state.searchHeight, 0f)
            assertEquals(height, state.searchTop + state.searchHeight, 0.001f)
        }
    }

    @Test fun theJoinedGlassReachesTheExpandedEdgeBeforeTheFinalFrame() {
        for (density in listOf(1f, 2.75f)) {
            val rowWidth = width * density
            for (p in listOf(-0.025f, -0.001f, 0f, 0.001f, 0.025f, 0.05f, 0.10f)) {
                val state = GlassBarCollapseLayout.controls(rowWidth, height * density,
                    density, tabs, p, detachedSearch = true)
                val ltrEdge = state.searchLeft(rowWidth, false) + state.searchWidth + state.searchSurfaceOutsetPx
                val rtlEdge = state.searchLeft(rowWidth, true) - state.searchSurfaceOutsetPx
                assertEquals("the outer glass edge must not wait for p=0", rowWidth, ltrEdge, 0.001f)
                assertEquals(0f, rtlEdge, 0.001f)
                assertEquals("the original tab face retains its inset", 4f * density * (1f - p.coerceIn(0f, 1f)),
                    state.searchEndInsetPx, 0.001f)
                assertTrue(state.height <= height * density)
            }
            for (p in listOf(0.18f, 0.22f, 0.24f, 0.3f, 0.75f, 1f, 1.04f)) {
                val state = GlassBarCollapseLayout.controls(rowWidth, height * density,
                    density, tabs, p, detachedSearch = true)
                assertEquals("the accepted separation contour stays unchanged", 0f, state.searchSurfaceOutsetPx, 0f)
            }
            val samples = (10..18).map { step ->
                GlassBarCollapseLayout.controls(rowWidth, height * density, density, tabs,
                    step / 100f, detachedSearch = true).searchSurfaceOutsetPx
            }
            assertTrue(samples.zipWithNext().all { (earlier, later) -> earlier >= later })
        }
    }

    @Test fun geometryAndHitBoundsMirrorTogetherAndUnqualifiedMenusKeepTheirOriginalTravel() {
        for (p in listOf(-0.025f, 0f, 0.25f, 0.5f, 1f, 1.03f)) {
            val split = frame(p)
            assertEquals(width - split.searchWidth, split.searchLeft(width, false) + split.searchLeft(width, true), 0f)
            assertEquals(width - split.capsuleWidth, split.capsuleLeft(width, false) + split.capsuleLeft(width, true), 0f)
            val unsplit = frame(p, detach = false)
            assertFalse(unsplit.searchSeparated)
            assertEquals(0f, unsplit.fusionBlendPx, 0f)
            assertEquals(GlassBarCollapsePolicy.capsuleWidth(width, diameter, p, maxExpandReboundPx = 8f),
                unsplit.capsuleWidth, 0f)
        }
        assertEquals(frame(1.03f).capsuleWidth, frame(1.03f).searchWidth, 0.001f)
    }
}
