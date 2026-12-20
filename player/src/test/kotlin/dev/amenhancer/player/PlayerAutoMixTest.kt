package dev.amenhancer.player

import android.graphics.Canvas
import androidx.compose.ui.unit.IntSize
import dev.amenhancer.module.automix.AutoMixProgressMorph.Phase
import dev.amenhancer.module.automix.AutoMixProgressMorph.Stamp
import dev.amenhancer.module.hook.AutoMixVisualSample
import dev.amenhancer.player.background.BackgroundFrames
import dev.amenhancer.player.background.BackgroundRenderer
import org.junit.Assert.*
import org.junit.Test

class PlayerAutoMixTest {
    private val sample = AutoMixVisualSample(Stamp(1, Phase.Active, 100), lead = .875f, follow = .125f,
        durationMs = 8_000, leadDurationMs = 240_000, followDurationMs = 160_000)

    @Test fun deckClockChangesAtMetadataDominanceAndUsesBothRealDurations() {
        val before = sample.copy(progress = .51f)
        val after = sample.copy(progress = .52f)
        assertTrue(before.metadataProgress() < .5f)
        assertTrue(after.metadataProgress() > .5f)
        assertEquals(210_000L to 240_000L, before.railTime())
        assertEquals(20_000L to 160_000L, after.railTime())
        assertEquals(1f, sample.copy(progress = .54f).metadataProgress(), 0f)
    }

    @Test fun backgroundStartsAtPivotAndFitsTheRemainingPlan() {
        assertEquals(0f, sample.copy(progress = .5f).backgroundProgress(), 0f)
        assertEquals(0f, sample.copy(progress = .4f).metadataProgress(), 0f)
        assertTrue(sample.copy(progress = .75f).backgroundProgress() in 0.7f..0.99f)
        assertEquals(1f, sample.copy(progress = 1f).backgroundProgress(), 0f)
        assertEquals(1f, sample.copy(progress = .8f, durationMs = 20_000).backgroundProgress(), .0001f)
        assertEquals(1f, sample.copy(progress = 1f, durationMs = 400).metadataProgress(), 0f)
    }

    @Test fun railYieldsToPressPreviewAndSeekAcknowledgement() {
        assertTrue(showMixRail(false, null, null))
        assertFalse(showMixRail(true, null, null))
        assertFalse(showMixRail(false, 0f, null))
        assertFalse(showMixRail(false, null, 0L))
        assertEquals(.8f, sliderFraction(20f, 100, 0f, 0f, true), .0001f)
    }

    @Test fun badgeFinishesOneCycleOnlyForCompletedMix() {
        assertEquals(3_500L, mixBadgeHold(Phase.Complete, 0))
        assertEquals(100L, mixBadgeHold(Phase.Complete, 3400))
        assertEquals(0L, mixBadgeHold(Phase.Complete, 3600))
        assertEquals(0L, mixBadgeHold(Phase.Abort, 500))
        assertEquals(0L, mixBadgeHold(Phase.Idle, 0))
    }

    @Test fun stagedBackgroundIsPromotedOrDetachedExactlyOnce() {
        class Layer : BackgroundRenderer {
            var releases = 0
            var input: BackgroundRenderer? = null
            override fun setAutoMix(next: BackgroundRenderer?, progress: Float) { input = next }
            override fun discardLayer() { releases++ }
            override fun draw(canvas: Canvas, size: IntSize, nanos: Long, pinch: Float, opacity: Float,
                retainFrame: Boolean) = Unit
        }
        val frames = BackgroundFrames()
        val first = Layer()
        val cancelled = Layer()
        val promoted = Layer()
        frames.install(first, false, 1f)
        frames.stage(cancelled)
        first.setAutoMix(cancelled, .4f)
        frames.finishMix(false)
        assertNull(first.input)
        assertSame(first, frames.current)
        assertEquals(1, cancelled.releases)
        frames.stage(promoted)
        frames.finishMix(true)
        assertSame(promoted, frames.current)
        assertNull(frames.outgoing)
        assertNull(frames.incoming)
        assertEquals(1, first.releases)
        frames.clear()
        frames.clear()
        assertEquals(1, promoted.releases)
    }
}
