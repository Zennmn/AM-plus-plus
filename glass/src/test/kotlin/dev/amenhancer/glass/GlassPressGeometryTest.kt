package dev.amenhancer.glass

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.runtime.BroadcastFrameClock
import com.kyant.backdrop.catalog.utils.InteractiveHighlight
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class GlassPressGeometryTest {
    @Test fun takeoverDuringHeldPressDoesNotWaitForCancelledFrameCallbacks() {
        val clock = BroadcastFrameClock()
        runBlocking(clock) {
            val highlight = InteractiveHighlight(this, flexLongSizeDp = { 320f })
            highlight.pressAt(Offset(10f, 30f))
            repeat(4) { yield() }
            clock.sendFrame(1L)
            yield()
            clock.sendFrame(80_000_000L)
            yield()
            assertTrue(highlight.pressProgress > 0f)
            highlight.resetPress()
            assertEquals(0f, highlight.pressProgress, 0f)
            assertEquals(Offset.Zero, highlight.offset)
            assertNull(highlight.sampleGlow(Size(320f, 52f)))
        }
    }

    @Test fun takeoverResetsLensAndCancelsThePendingReleaseBeforeTheNextFrame() {
        val clock = BroadcastFrameClock()
        val scope = CoroutineScope(Dispatchers.Unconfined + clock)
        try {
            val highlight = InteractiveHighlight(scope, flexLongSizeDp = { 320f })
            val input = NativeButtonInput()
            input.onReset = highlight::resetPress
            highlight.pressAt(Offset(42f, 26f))
            clock.sendFrame(0L)
            clock.sendFrame(80_000_000L)
            assertTrue(highlight.pressProgress > 0f)
            highlight.moveTo(Offset(48f, 18f))
            input.scaleX = 1.06f
            input.scaleY = 1.04f
            input.translation = Offset(2f, -3f)
            val body = Rect(0f, 0f, 320f, 52f)
            assertNotEquals(body, input.materialBounds(body, 0, 1f))
            highlight.releasePress()
            input.resetPress()
            assertEquals(body, input.materialBounds(body, 0, 1f))
            assertEquals(0f, highlight.pressProgress, 0f)
            assertEquals(Offset.Zero, highlight.offset)
            assertNull(highlight.sampleGlow(Size(320f, 52f)))
            clock.sendFrame(100_000_000L)
            assertFalse(highlight.isInteracting)
            assertEquals(0f, highlight.pressProgress, 0f)
        } finally { scope.cancel() }
    }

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
