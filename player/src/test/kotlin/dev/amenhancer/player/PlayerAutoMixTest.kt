package dev.amenhancer.player

import android.graphics.Canvas
import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.Composition
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.geometry.Rect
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
import dev.amenhancer.player.contract.PlayerDetail
import dev.amenhancer.player.contract.PlayerSheetStatus
import dev.amenhancer.player.contract.StandalonePlayerChromeGeometry
import dev.amenhancer.player.sheet.PlayerSheetState
import dev.amenhancer.player.sheet.SheetArtwork
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CoroutineScope
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class AutoMixArtworkLifecycleTest {
    @Test fun artworkRetiresAfterAudioAndVisualCompletionInEitherOrder() {
        for (visualFinishesFirst in listOf(false, true)) {
            val mix = PlayerAutoMix(AutoMixVisualSample(Stamp(1, Phase.Active, 100), leadId = 11, followId = 33),
                null, null)
            val sheet = PlayerSheetState(CoroutineScope(EmptyCoroutineContext),
                StandalonePlayerChromeGeometry(Rect.Zero, Rect.Zero, 0f, 0f), initiallyExpanded = true)
            val artwork = SheetArtwork(sheet)
            val applier = object : AbstractApplier<Unit>(Unit) {
                override fun insertTopDown(index: Int, instance: Unit) = Unit
                override fun insertBottomUp(index: Int, instance: Unit) = Unit
                override fun remove(index: Int, count: Int) = Unit
                override fun move(from: Int, to: Int, count: Int) = Unit
                override fun onClear() = Unit
            }
            val recomposer = Recomposer(EmptyCoroutineContext)
            val composition = Composition(applier, recomposer)
            val alpha = mutableFloatStateOf(1f)
            val scene = PlayerLayout.Portrait to null
            fun render(live: PlayerAutoMix?, queueId: Long, finished: Boolean): AutoMixArtworkPresentation? {
                var result: AutoMixArtworkPresentation? = null
                composition.setContent {
                    val presentation = artwork.rememberArtworkMix(live, queueId, scene) { active ->
                        active?.let { AutoMixArtworkPresentation(false, null, alpha, null, finished) }
                    }
                    SideEffect { result = presentation }
                }
                return result
            }
            try {
                assertNotNull(render(mix, 11, finished = false))
                mix.sample = mix.sample.copy(stamp = Stamp(1, Phase.HandedOff, 150), handoffMs = 150)
                assertNotNull(render(mix, 33, finished = visualFinishesFirst))
                mix.sample = mix.sample.copy(stamp = Stamp(1, Phase.Complete, 300))
                if (!visualFinishesFirst) assertNotNull(render(null, 33, finished = false))
                assertNotNull(render(null, 33, finished = true))
                assertNull(render(null, 33, finished = false))
            } finally {
                composition.dispose()
                recomposer.cancel()
            }
        }
    }
}

class PlayerAutoMixTest {
    private val sample = AutoMixVisualSample(Stamp(1, Phase.Active, 100), lead = .875f, follow = .125f,
        durationMs = 8_000, leadDurationMs = 240_000, followDurationMs = 160_000)

    @Test fun artworkRoutesAllFourPortraitPairsAndKeepsWideCardsOnTheDissolve() {
        for (leadPortrait in listOf(false, true)) for (followPortrait in listOf(false, true)) {
            assertEquals(leadPortrait || followPortrait, usePortraitMix(true, leadPortrait, followPortrait))
            assertFalse(usePortraitMix(false, leadPortrait, followPortrait))
        }
        val portraitIn = mutableFloatStateOf(0f)
        val squareIn = mutableFloatStateOf(0f)
        fun blend(leadPortrait: Boolean) = AutoMixPortraitBlend(null, null, portraitIn, squareIn, leadPortrait,
            showLeadSquare = !leadPortrait, leadSquare = null, incomingSquare = null, keepDissolve = false,
            target = AutoMixPortraitTarget.Waiting)
        val fromPortrait = blend(true)
        val fromSquare = blend(false)
        assertEquals(0f, fromPortrait.squareAlpha(), 0f)
        assertEquals(1f, fromSquare.squareAlpha(), 0f)
        portraitIn.floatValue = .5f
        assertEquals(0f, fromPortrait.squareAlpha(), 0f)
        assertEquals(.5f, fromSquare.squareAlpha(), 0f)
        portraitIn.floatValue = 1f
        assertEquals(0f, fromSquare.squareAlpha(), 0f)
        portraitIn.floatValue = 0f
        squareIn.floatValue = .5f
        assertEquals(.5f, fromPortrait.squareAlpha(), 0f)
        squareIn.floatValue = 1f
        assertEquals(1f, fromPortrait.squareAlpha(), 0f)
    }

    @Test fun squareWaitsForFollowDeliveryAndLocksOutLatePortraitReadiness() {
        fun target(portrait: Boolean, ready: Boolean = false, square: Boolean = false,
                   failed: Boolean = false, expired: Boolean = false, outgoing: Boolean = true,
                   timedOut: Boolean = false, revealSquare: Boolean = false) =
            autoMixPortraitTarget(portrait, ready, failed, square, expired, timedOut, outgoing, revealSquare)
        assertEquals(AutoMixPortraitTarget.Waiting, target(false, square = true))
        assertEquals(AutoMixPortraitTarget.Waiting, target(false, expired = true))
        assertEquals(AutoMixPortraitTarget.Square, target(false, square = true, expired = true))
        assertEquals(AutoMixPortraitTarget.Waiting, target(false, outgoing = false))
        assertEquals(AutoMixPortraitTarget.Square, target(false, outgoing = false, square = true))
        assertEquals(AutoMixPortraitTarget.Square, target(true, outgoing = false, square = true))
        assertEquals(AutoMixPortraitTarget.Waiting, target(true, square = true, expired = true))
        assertEquals(AutoMixPortraitTarget.Waiting, target(true, timedOut = true))
        assertEquals(AutoMixPortraitTarget.Square, target(true, square = true, expired = true, timedOut = true))
        assertEquals(AutoMixPortraitTarget.Portrait, target(true, square = true, ready = true, timedOut = true))
        assertEquals(AutoMixPortraitTarget.Square, target(true, square = true, failed = true))
        assertEquals(AutoMixPortraitTarget.Portrait, target(true, expired = true, ready = true))
        assertEquals(AutoMixPortraitTarget.Square, target(true, ready = true, square = true, revealSquare = true))
    }

    @Test fun interruptedArtworkScopeDoesNotResumeOnReturnToThePlayer() {
        val active = sample.copy(leadId = 11, followId = 33)
        val handoff = active.copy(stamp = Stamp(1, Phase.HandedOff, 150), handoffMs = 150)
        fun scene(detail: PlayerDetail? = null, status: PlayerSheetStatus = PlayerSheetStatus.EXPANDED,
                  transitioning: Boolean = false, focused: Boolean = true, visible: Boolean = true, mv: Boolean = false) =
            artworkMixScene(PlayerLayout.Portrait, detail, status, transitioning, visible, focused, mv)
        val rest = scene()
        val interruptions = listOf(
            99L to rest,
            11L to rest,
            33L to scene(PlayerDetail.Lyrics),
            33L to scene(PlayerDetail.Queue),
            33L to scene(status = PlayerSheetStatus.DRAGGING),
            33L to scene(transitioning = true),
            33L to scene(focused = false),
            33L to scene(visible = false),
            33L to scene(mv = true),
        )
        for ((queue, interruption) in interruptions) {
            val mix = PlayerAutoMix(active, null, null)
            val scope = AutoMixArtworkScope(rest)
            assertTrue(scope.accepts(mix, 11, rest))
            assertTrue(scope.accepts(mix, 33, rest))
            scope.present(mix, 33, rest, accepted = true)
            mix.sample = handoff
            assertTrue(scope.accepts(mix, 11, rest))
            assertTrue(scope.accepts(mix, 33, rest))
            scope.present(mix, 33, rest, accepted = true)
            assertFalse(scope.accepts(mix, queue, interruption))
            scope.present(mix, queue, interruption, accepted = false)
            assertFalse(scope.accepts(mix, 33, rest))
            assertTrue(AutoMixArtworkScope(rest).accepts(mix, 33, rest))
        }
        assertFalse(AutoMixArtworkScope(scene(PlayerDetail.Lyrics)).accepts(PlayerAutoMix(handoff, null, null), 33, rest))
        val scope = AutoMixArtworkScope(rest)
        val ending = PlayerAutoMix(handoff, null, null)
        ending.sample = handoff.copy(stamp = Stamp(1, Phase.Complete, 300))
        assertTrue(scope.accepts(ending, 33, rest))
        ending.sample = handoff.copy(stamp = Stamp(1, Phase.Abort, 300))
        assertFalse(scope.accepts(ending, 33, rest))
    }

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
            override fun snapshotFade(
                current: BackgroundRenderer, currentWeight: Float, incoming: BackgroundRenderer?, incomingWeight: Float,
            ) = error("Unexpected interrupted fade")
        }
        val frames = BackgroundFrames()
        val first = Layer()
        val cancelled = Layer()
        val promoted = Layer()
        frames.install(first, false)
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
            override fun snapshotFade(
                current: BackgroundRenderer, currentWeight: Float, incoming: BackgroundRenderer?, incomingWeight: Float,
            ) = error("Unexpected interrupted fade")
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
            frames.install(prev, false)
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
            frames.applyArtwork(miss, queueId = 33L, hasSource = false, activeMixFollowId = null, visible = true)
            assertSame(thumb, frames.current)
            assertEquals(1, miss.releases)
            frames.applyArtwork(full, queueId = 33L, hasSource = true, activeMixFollowId = null, visible = true)
            assertSame(full, frames.current)
            assertNull(frames.outgoing)
            assertEquals(1, thumb.releases)

            // A subsequent track change resumes normal visible crossfading.
            frames.applyArtwork(nextTrack, queueId = 44L, hasSource = true, activeMixFollowId = null, visible = true)
            assertSame(nextTrack, frames.current)
            assertSame(full, frames.outgoing)
        }
    }
}
