package dev.amenhancer.player

import android.graphics.Canvas
import androidx.compose.ui.unit.IntSize
import dev.amenhancer.module.automix.AutoMixProgressMorph.Phase
import dev.amenhancer.module.automix.AutoMixProgressMorph.Stamp
import dev.amenhancer.module.hook.AutoMixVisualSample
import dev.amenhancer.player.background.BackgroundFrames
import dev.amenhancer.player.background.BackgroundRenderer
import dev.amenhancer.player.background.BackgroundTier
import dev.amenhancer.player.background.drawBackgroundFrame
import dev.amenhancer.player.background.shouldPromoteAutoMix
import dev.amenhancer.player.contract.PlayerAutoMix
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

    @Test fun autoMixPromotionHandlesBothTrackSyncOrdersAndRejectsPreHandoffAbort() {
        val lead = sample.copy(leadId = 11, followId = 33)
        val completed = PlayerAutoMix(lead, null, null).apply {
            sample = AutoMixVisualSample(Stamp(1, Phase.Complete, 200))
        }
        val handedOff = PlayerAutoMix(lead.copy(stamp = Stamp(1, Phase.HandedOff, 150), handoffMs = 150), null, null)
        val aborted = PlayerAutoMix(lead, null, null).apply {
            sample = AutoMixVisualSample(Stamp(1, Phase.Abort, 200))
        }
        assertTrue(shouldPromoteAutoMix(completed, 11))
        assertTrue(shouldPromoteAutoMix(completed, 33))
        assertTrue(shouldPromoteAutoMix(handedOff, 33))
        assertFalse(shouldPromoteAutoMix(handedOff, 11))
        assertFalse(shouldPromoteAutoMix(aborted, 11))
        assertTrue(shouldPromoteAutoMix(aborted, 33))
        assertFalse(shouldPromoteAutoMix(handedOff, 99))
        assertFalse(shouldPromoteAutoMix(null, 33))
    }

    @Test fun autoMixEndFrameDrawsOnlyPromotedTrackAcrossMeshAndBitmapTiersAndSkipsRedundantFade() {
        class RecordingLayer : BackgroundRenderer {
            var releases = 0
            var draws = 0
            var lastOpacity = -1f
            var lastRetain = false
            var mixInput: BackgroundRenderer? = null
            var mixWeight = -1f
            override fun setAutoMix(next: BackgroundRenderer?, progress: Float) {
                mixInput = next
                mixWeight = progress
            }
            override fun discardLayer() { releases++ }
            override fun draw(canvas: Canvas, size: IntSize, nanos: Long, pinch: Float, opacity: Float,
                retainFrame: Boolean) {
                draws++
                lastOpacity = opacity
                lastRetain = retainFrame
            }
        }
        val canvas = Canvas()
        val viewport = IntSize(1080, 1920)
        for (tier in listOf(BackgroundTier.Mesh, BackgroundTier.Bitmap)) {
            val retain = tier == BackgroundTier.Mesh
            val frames = BackgroundFrames()
            val prev = RecordingLayer()
            val thumb = RecordingLayer()
            val full = RecordingLayer()
            val nextTrack = RecordingLayer()
            frames.install(prev, false, 1f)
            frames.stage(thumb)

            // Active AutoMix near completion.
            drawBackgroundFrame(frames, tier, canvas, viewport, 10L, 0f, 1f, 1f, retain, 1f) { fail("unexpected base") }
            assertEquals(1, prev.draws)
            if (tier == BackgroundTier.Mesh) {
                assertSame(thumb, prev.mixInput)
                assertEquals(1f, prev.mixWeight, 0f)
                assertEquals(0, thumb.draws)
            } else {
                assertEquals(1, thumb.draws)
                assertEquals(1f, thumb.lastOpacity, 0f)
            }

            // AutoMix ends before the same frame's Canvas draw (mixWeight = 0f, stale fadeMix = 0.3f).
            prev.draws = 0
            thumb.draws = 0
            frames.finishMix(true, followId = 33L)
            drawBackgroundFrame(frames, tier, canvas, viewport, 10L, 0f, .3f, .75f, retain, 0f) { fail("unexpected base") }
            assertEquals(0, prev.draws)
            assertEquals(1, prev.releases)
            assertEquals(1, thumb.draws)
            assertEquals(.75f, thumb.lastOpacity, 0f)
            assertEquals(retain, thumb.lastRetain)
            assertNull(frames.outgoing)

            // Settled missing source never overwrites the promoted thumbnail; real full cover upgrades without fade.
            val miss = RecordingLayer()
            frames.applyArtwork(miss, queueId = 33L, hasSource = false, activeMixFollowId = null, visible = true, mix = 1f)
            assertSame(thumb, frames.current)
            assertEquals(1, miss.releases)
            frames.applyArtwork(full, queueId = 33L, hasSource = true, activeMixFollowId = null, visible = true, mix = 1f)
            assertSame(full, frames.current)
            assertNull(frames.outgoing)
            assertEquals(1, thumb.releases)

            // A subsequent track change resumes normal visible crossfading.
            frames.applyArtwork(nextTrack, queueId = 44L, hasSource = true, activeMixFollowId = null, visible = true, mix = 1f)
            assertSame(nextTrack, frames.current)
            assertSame(full, frames.outgoing)
        }
    }
}
