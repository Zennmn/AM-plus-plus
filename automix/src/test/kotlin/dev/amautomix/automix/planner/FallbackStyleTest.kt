package dev.amautomix.automix.planner

import dev.amautomix.automix.catalog.StyleCatalog
import dev.amautomix.automix.model.Beat
import dev.amautomix.automix.model.Downbeat
import dev.amautomix.automix.model.LoudnessSample
import dev.amautomix.automix.model.Phrase
import dev.amautomix.automix.model.Section
import dev.amautomix.automix.model.StableRange
import dev.amautomix.automix.model.TempoSegment
import dev.amautomix.automix.model.TransitionInfo
import kotlin.math.sqrt
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * A1 fallback strategy, pinned to the And-Mix vectors:
 *  - smoke.c:234-241 (fallback gain ramps 171 / 262 -> [169,171] tag 0 and [0,2] tag 64, mid
 *    values sqrt(0.5), the 1.0 s outgoing case rejected);
 *  - smoke.c:572-585 (dead air regions from the 20 s tail / 4 s head loudness maps);
 *  - smoke.c:586-595 (gapless ramps 19.7..20 and 0..0.3, plus the short 0.125 s region clamps);
 *  - TahoeDuration.fallbackRegions (both durations >= 2 s; outgoing [D-2, D], incoming [0,2]).
 */
class FallbackStyleTest {
    private val tolerance = 1e-12
    private val half = sqrt(0.5)

    @Test
    fun fallbackDurationPrefersTheObservedAssetDuration() {
        // TahoeDuration.fallbackSeconds JNI: expected = catalog seconds, actual = upstream seconds
        assertEquals(171.084625, FallbackStyle.fallbackDuration(171.0, 171.084625, true), tolerance)
        assertEquals(171.0, FallbackStyle.fallbackDuration(171.0, 171.084625, false), tolerance)
        assertEquals(171.0, FallbackStyle.fallbackDuration(171.0, 0.0, true), tolerance)
        assertEquals(171.0, FallbackStyle.fallbackDuration(171.0, Double.NaN, true), tolerance)
    }

    @Test
    fun fallbackRegionsRequireTwoSecondsOnBothTracks() {
        val regions = FallbackStyle.fallbackRegions(171.0, 262.0)!!
        assertEquals(169.0, regions.outgoing.start, tolerance)
        assertEquals(171.0, regions.outgoing.end, tolerance)
        assertEquals(0.0, regions.incoming.start, tolerance)
        assertEquals(2.0, regions.incoming.end, tolerance)

        // exactly 2 s still qualifies
        val edge = FallbackStyle.fallbackRegions(2.0, 2.0)!!
        assertEquals(0.0, edge.outgoing.start, tolerance)
        assertEquals(2.0, edge.outgoing.end, tolerance)

        assertNull(FallbackStyle.fallbackRegions(1.0, 262.0)) // smoke.c:242
        assertNull(FallbackStyle.fallbackRegions(171.0, 1.0))
        assertNull(FallbackStyle.fallbackRegions(Double.NaN, 262.0))
    }

    @Test
    fun fallbackGainRampsMatchTheSmokeVector() {
        val ramps = FallbackStyle.fallbackGainRamps(171.0, 262.0)!!
        assertEquals(2, ramps.size)
        val outgoing = ramps[0]
        assertEquals(169.0, outgoing.startTime, tolerance)
        assertEquals(171.0, outgoing.endTime, tolerance)
        assertEquals(1.0, outgoing.startValue, tolerance)
        assertEquals(0.0, outgoing.endValue, tolerance)
        assertEquals(0, outgoing.curveTag)
        val incoming = ramps[1]
        assertEquals(0.0, incoming.startTime, tolerance)
        assertEquals(2.0, incoming.endTime, tolerance)
        assertEquals(0.0, incoming.startValue, tolerance)
        assertEquals(1.0, incoming.endValue, tolerance)
        assertEquals(64, incoming.curveTag)
        // smoke.c:238-241: the mid-point of both ramps is sqrt(0.5)
        assertEquals(half, outgoing.value(170.0), tolerance)
        assertEquals(half, incoming.value(1.0), tolerance)
        // endpoint convention of the lifted ramp routine
        assertEquals(1.0, outgoing.value(169.0), tolerance)
        assertEquals(0.0, outgoing.value(171.0), tolerance)
        assertEquals(0.0, incoming.value(0.0), tolerance)
        assertEquals(1.0, incoming.value(2.0), tolerance)
        // TahoeDuration.fallbackGain wrapper
        assertEquals(half, FallbackStyle.fallbackGain(171.0, 262.0, 0, 170.0)!!, tolerance)
        assertEquals(half, FallbackStyle.fallbackGain(171.0, 262.0, 1, 1.0)!!, tolerance)
        assertNull(FallbackStyle.fallbackGain(171.0, 262.0, 2, 1.0))
        assertNull(FallbackStyle.fallbackGain(1.0, 262.0, 0, 0.5))
    }

    @Test
    fun gainRampCurveTagsAndUnknownTags() {
        val ramp = FallbackGainRamp(1.0, 0.0, 0.0, 2.0, 0)
        assertEquals(1.0, ramp.value(0.0), tolerance)
        // tag 0 shapes the progress as 1 - sqrt(1 - u); with a 1 -> 0 value the result is sqrt(0.5)
        assertEquals(sqrt(0.5), ramp.value(1.0), tolerance)
        // an unknown tag is linear
        val linear = FallbackGainRamp(0.0, 1.0, 10.0, 14.0, 128)
        assertEquals(0.25, linear.value(11.0), tolerance)
        assertEquals(0.0, linear.value(9.0), tolerance)
        assertEquals(1.0, linear.value(15.0), tolerance)
    }

    @Test
    fun deadAirRegionsMatchTheSmokeVectors() {
        val tail = listOf(
            LoudnessSample(-10.0, 9.0),
            LoudnessSample(-20.0, 10.0),
            LoudnessSample(-25.0, 17.0),
            LoudnessSample(-30.0, 18.0),
            LoudnessSample(-60.0, 19.0)
        )
        val head = listOf(
            LoudnessSample(-70.0, 0.0),
            LoudnessSample(-51.0, 1.0),
            LoudnessSample(-50.0, 2.0),
            LoudnessSample(-25.0, 3.0)
        )
        val regions = FallbackStyle.deadAirRegions(tail, 20.0, head, 4.0)!!
        assertEquals(17.0, regions.outgoing.start, tolerance)
        assertEquals(19.0, regions.outgoing.end, tolerance)
        assertEquals(2.0, regions.incoming.start, tolerance)
        assertEquals(4.0, regions.incoming.end, tolerance)

        // the outgoing map must end within 2 s of the outgoing duration
        assertNull(FallbackStyle.deadAirRegions(tail, 21.0, head, 4.0))

        // quiet outgoing tail + no incoming map: outgoing starts at its earliest in-window sample
        val quiet = FallbackStyle.deadAirRegions(tail.drop(3), 20.0, emptyList(), 20.0)!!
        assertEquals(18.0, quiet.outgoing.start, tolerance)
        assertEquals(20.0, quiet.outgoing.end, tolerance)
        assertEquals(0.0, quiet.incoming.start, tolerance)
        assertEquals(2.0, quiet.incoming.end, tolerance)
    }

    @Test
    fun gaplessGainRampsMatchTheSmokeVectors() {
        val regions = FallbackStyle.deadAirRegions(
            listOf(
                LoudnessSample(-10.0, 9.0),
                LoudnessSample(-20.0, 10.0),
                LoudnessSample(-25.0, 17.0),
                LoudnessSample(-30.0, 18.0),
                LoudnessSample(-60.0, 19.0)
            ),
            20.0,
            listOf(
                LoudnessSample(-70.0, 0.0),
                LoudnessSample(-51.0, 1.0),
                LoudnessSample(-50.0, 2.0),
                LoudnessSample(-25.0, 3.0)
            ),
            4.0
        )!!
        assertEquals(17.0, regions.outgoing.start, tolerance)
        // smoke.c:586-593 uses the second successful dead_air call: out [18,20], in [0,2]
        val gapless = FallbackStyle.gaplessGainRamps(DeadAirRegions(TimeSpan(18.0, 20.0), TimeSpan(0.0, 2.0)))!!
        assertEquals(19.7, gapless[0].startTime, tolerance)
        assertEquals(20.0, gapless[0].endTime, tolerance)
        assertEquals(1.0, gapless[0].startValue, tolerance)
        assertEquals(0.0, gapless[0].endValue, tolerance)
        assertEquals(0, gapless[0].curveTag)
        assertEquals(0.0, gapless[1].startTime, tolerance)
        assertEquals(0.3, gapless[1].endTime, tolerance)
        assertEquals(1.0, gapless[1].startValue, tolerance)
        assertEquals(1.0, gapless[1].endValue, tolerance)
        assertEquals(64, gapless[1].curveTag)

        // short region: the anchors clamp to the dead-air region (smoke.c:594-595)
        val short = FallbackStyle.gaplessGainRamps(DeadAirRegions(TimeSpan(1.0, 1.125), TimeSpan(2.0, 2.125)))!!
        assertEquals(1.0, short[0].startTime, tolerance)
        assertEquals(1.125, short[0].endTime, tolerance)
        assertEquals(2.0, short[1].startTime, tolerance)
        assertEquals(2.125, short[1].endTime, tolerance)
    }

    @Test
    fun complexityMaskDecidesWhenTheFallbackPassMayRun() {
        // TahoeTransitionComplexity.allowedMask (0x27ecbe844 / 0x27ecbdf64)
        assertEquals(FallbackStyle.ALL_ALGORITHMS, FallbackStyle.allowedMask(false, 0, 0))
        assertEquals(FallbackStyle.FALLBACK_ONLY, FallbackStyle.allowedMask(true, 0, 2))
        assertEquals(FallbackStyle.FALLBACK_ONLY, FallbackStyle.allowedMask(true, 0, 0))
        assertEquals(FallbackStyle.BEAT_OR_FALLBACK, FallbackStyle.allowedMask(true, 1, 2))
        assertEquals(FallbackStyle.FALLBACK_ONLY, FallbackStyle.allowedMask(true, 1, 0))
        assertEquals(FallbackStyle.ALL_ALGORITHMS, FallbackStyle.allowedMask(true, 2, 2))
        assertEquals(FallbackStyle.FALLBACK_ONLY, FallbackStyle.allowedMask(true, 2, 0))
        // TahoeDuration.fallbackExecutable: only mask == 1 runs the fallback pass
        assertTrue(FallbackStyle.fallbackExecutable(1))
        assertTrue(!FallbackStyle.fallbackExecutable(9))
        assertTrue(!FallbackStyle.fallbackExecutable(FallbackStyle.ALL_ALGORITHMS))
    }

    @Test
    fun plannerFallbackPlanComposesRegionsRampsAndGapless() {
        val planner = AutoMixPlanner(StyleCatalog.EMPTY)
        val input = PlannerInput(
            outgoing = TransitionInfo(expectedStereoDuration = 171.0),
            incoming = TransitionInfo(expectedStereoDuration = 262.0)
        )
        val plan = planner.fallbackPlan(input)!!
        assertEquals(171.0, plan.outgoingSeconds, tolerance)
        assertEquals(262.0, plan.incomingSeconds, tolerance)
        assertEquals(169.0, plan.regions.outgoing.start, tolerance)
        assertEquals(171.0, plan.regions.outgoing.end, tolerance)
        assertEquals(0.0, plan.regions.incoming.start, tolerance)
        assertEquals(2.0, plan.regions.incoming.end, tolerance)
        assertEquals(2, plan.crossfadeGains.size)
        assertNull(plan.deadAir)
        assertNull(plan.gaplessGains)

        // loudness curves drive the gapless variant
        val withLoudness = planner.fallbackPlan(
            input,
            outgoingLoudness = listOf(
                LoudnessSample(-40.0, 169.0),
                LoudnessSample(-35.0, 170.0),
                LoudnessSample(-40.0, 171.0)
            ),
            incomingLoudness = listOf(
                LoudnessSample(-60.0, 0.0),
                LoudnessSample(-45.0, 1.0),
                LoudnessSample(-30.0, 2.0)
            )
        )!!
        assertNotNull(withLoudness.deadAir)
        assertEquals(169.0, withLoudness.deadAir!!.outgoing.start, tolerance)
        assertEquals(171.0, withLoudness.deadAir!!.outgoing.end, tolerance)
        assertEquals(1.0, withLoudness.deadAir!!.incoming.start, tolerance)
        assertEquals(3.0, withLoudness.deadAir!!.incoming.end, tolerance)
        val gapless = withLoudness.gaplessGains!!
        assertEquals(170.7, gapless[0].startTime, tolerance) // 169 + 2 - 0.3
        assertEquals(171.0, gapless[0].endTime, tolerance)
        assertEquals(1.0, gapless[1].startTime, tolerance)
        assertEquals(1.3, gapless[1].endTime, tolerance)

        // a track shorter than 2 s has no fallback
        assertNull(
            planner.fallbackPlan(
                PlannerInput(
                    outgoing = TransitionInfo(expectedStereoDuration = 1.5),
                    incoming = TransitionInfo(expectedStereoDuration = 262.0)
                )
            )
        )
    }

    private fun song(durationSeconds: Double = 120.0, bpm: Double = 120.0): TransitionInfo {
        val barSeconds = 60.0 / bpm * 4.0
        val barCount = (durationSeconds / barSeconds).toInt()
        val downbeats = (0..barCount).map { index ->
            Downbeat(index * barSeconds, index, sectionBoundary = index % 8 == 0)
        }
        val sections = (0..barCount step 8).map { index ->
            Section(index * barSeconds, minOf((index + 8) * barSeconds, durationSeconds), index / 8)
        }
        return TransitionInfo(
            beats = (0 until (durationSeconds / (barSeconds / 4)).toInt()).map { index ->
                Beat(index * (barSeconds / 4), index)
            },
            downbeats = downbeats,
            phrases = listOf(Phrase(0.0, durationSeconds, 0)),
            sections = sections,
            averageTempo = bpm,
            beatsPerBar = 4,
            expectedStereoDuration = durationSeconds,
            tempoSegments = listOf(TempoSegment(0.0, durationSeconds, bpm)),
            beatStabilityMap = listOf(StableRange(0.0, durationSeconds))
        )
    }

    @Test
    fun planWithFallbackUsesTheFallbackOnlyWhenBeatMatchedDeclines() {
        val planner = AutoMixPlanner(StyleCatalog.EMPTY)
        // no genres: no beat-matched family matches -> the fallback candidate stands in
        val noMatch = PlannerInput(
            outgoing = song(),
            incoming = song(),
            outgoingGenres = emptySet(),
            incomingGenres = emptySet()
        )
        assertNull(planner.plan(noMatch))
        val result = planner.planWithFallback(noMatch)
        assertNull(result.transition)
        assertNotNull(result.fallback)
        assertEquals(118.0, result.fallback!!.regions.outgoing.start, tolerance)
        assertEquals(120.0, result.fallback!!.regions.outgoing.end, tolerance)
        assertEquals(0.0, result.fallback!!.regions.incoming.start, tolerance)
        assertEquals(2.0, result.fallback!!.regions.incoming.end, tolerance)

        // with a beat-matched winner the fallback is not used
        val matched = noMatch.copy(outgoingGenres = setOf(17), incomingGenres = setOf(17), tonalityTag = 1)
        val winner = planner.planWithFallback(matched)
        assertNotNull(winner.transition)
        assertNull(winner.fallback)
    }
}
