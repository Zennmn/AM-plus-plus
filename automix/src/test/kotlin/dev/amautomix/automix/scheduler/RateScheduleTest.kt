package dev.amautomix.automix.scheduler

import dev.amautomix.automix.catalog.Automation
import dev.amautomix.automix.catalog.Curve
import dev.amautomix.automix.catalog.Instruction
import dev.amautomix.automix.catalog.Placement
import dev.amautomix.automix.catalog.RelativeTime
import dev.amautomix.automix.catalog.ScalarSpec
import dev.amautomix.automix.catalog.StyleDef
import kotlin.math.abs
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Pins the stepped time-stretch schedule to the And-Mix apple-schedule smoke vectors
 * (stage2/apple-schedule/smoke.c: lines 157-191, 255-330) and to the 27.2.1 style anchors.
 */
class RateScheduleTest {
    private val tolerance = 1e-9

    private fun placement(
        effectStart: Double,
        effectEnd: Double,
        rateStart: Double = 0.0,
        rateEnd: Double = 1.0
    ) = RatePlacement(
        RelativeTime(effectStart, 0.0),
        RelativeTime(effectEnd, 0.0),
        RelativeTime(rateStart, 0.0),
        RelativeTime(rateEnd, 0.0)
    )

    private fun styleWithTsRate(
        effectStart: Double = 0.0,
        effectEnd: Double = 1.0,
        rateStart: Double = 0.0,
        rateEnd: Double = 1.0
    ): StyleDef {
        val automation = Automation(
            parameterId = "ts_rate",
            startTime = RelativeTime(rateStart, 0.0),
            endTime = RelativeTime(rateEnd, 0.0),
            startValue = ScalarSpec(1.0, null),
            endValue = ScalarSpec(2.0, null),
            curve = Curve.LINEAR
        )
        val instruction = Instruction(
            name = "TIME_STRETCHING",
            placement = Placement(RelativeTime(effectStart, 0.0), RelativeTime(effectEnd, 0.0)),
            automations = listOf(automation)
        )
        return StyleDef(
            id = 7,
            name = "test",
            durationBars = null,
            offset = null,
            outgoing = listOf(instruction),
            incoming = listOf(instruction)
        )
    }

    /** smoke.c: am_apple_prepare_lane_anchors sorts and drops duplicates. */
    @Test
    fun laneAnchorsAreSortedAndDeduplicated() {
        assertEquals(listOf(0.0, 0.5, 1.0), RateSchedule.prepareLaneAnchors(listOf(0.0, 0.5, 1.0, 1.0)))
        assertEquals(listOf(0.0, 0.5, 1.0), RateSchedule.prepareLaneAnchors(listOf(1.0, 0.0, 0.5)))
        assertNull(RateSchedule.prepareLaneAnchors(listOf(0.0, Double.NaN, 1.0)))
    }

    /** smoke.c: {4,8} step 1.0 -> 5 boundaries; the 0.0->0.5 comment example. */
    @Test
    fun boundariesFollowTheTwoStepLookaheadRule() {
        assertEquals(listOf(4.0, 5.0, 6.0, 7.0, 8.0), RateSchedule.generateBoundaries(listOf(4.0, 8.0), 1.0))
        // "0.0 -> 0.5 becomes 0.0, 0.2, 0.5 (not 0.0, 0.2, 0.4, 0.5)"
        assertEquals(listOf(0.0, 0.2, 0.5), RateSchedule.generateBoundaries(listOf(0.0, 0.5), 0.2))
        // "0.0 -> 0.4 becomes 0.0, 0.2, 0.4"
        assertEquals(listOf(0.0, 0.2, 0.4), RateSchedule.generateBoundaries(listOf(0.0, 0.4), 0.2))
        assertTrue(RateSchedule.generateBoundaries(emptyList(), 0.5)!!.isEmpty())
        assertTrue(RateSchedule.generateBoundaries(listOf(0.0, 0.1), 0.5)!!.isEmpty())
        assertNull(RateSchedule.generateBoundaries(listOf(0.0, 1.0), 0.0))
        assertNull(RateSchedule.generateBoundaries(listOf(0.0, 1.0, 1.0), 0.5))
    }

    /** smoke.c: resolve_rate_ramp over region {32,40} (lines 255-262). */
    @Test
    fun rateRampResolutionClampsAndCollapsesReversedWindows() {
        val ramp = RateSchedule.resolveRateRamp(
            32.0, 40.0, 8.0,
            RelativeTime(0.25, 1.0), RelativeTime(1.0, 2.0), 1.25, 1.0
        )!!
        assertEquals(35.0, ramp.songStart, tolerance)
        assertEquals(40.0, ramp.songEnd, tolerance) // 32 + 8 + 2 = 42, clamped to the region end
        assertEquals(1.25, ramp.startRate, tolerance)
        assertEquals(1.0, ramp.endRate, tolerance)

        val reversed = RateSchedule.resolveRateRamp(
            32.0, 40.0, 8.0,
            RelativeTime(1.0, 0.0), RelativeTime(0.0, 0.0), 1.25, 1.0
        )!!
        assertEquals(36.0, reversed.songStart, tolerance) // midpoint of 40 and 32
        assertEquals(36.0, reversed.songEnd, tolerance)

        assertNull(RateSchedule.resolveRateRamp(32.0, 40.0, 8.0, RelativeTime(0.0, 0.0), RelativeTime(1.0, 0.0), 0.0, 1.0))
    }

    /** smoke.c: map_point(origin {10,2,5}, ramp 1->2 over {11,13}, t=7) -> song 12.2974. */
    @Test
    fun clockMappingMatchesTheSmokeVector() {
        val origin = ClockOrigin(10.0, 2.0, 5.0)
        val ramp = RateRamp(1.0, 2.0, 11.0, 13.0)
        val point = RateSchedule.mapPoint(origin, ramp, 7.0)
        assertEquals(12.2974, point.song, 1e-4)
        assertEquals(4.0, point.stretchedSong, tolerance)
        assertEquals(7.0, point.transition, tolerance)
        // forward map is the inverse
        val back = RateSchedule.mapSongPoint(origin, ramp, point.song)
        assertEquals(4.0, back.stretchedSong, 1e-9)
        assertEquals(7.0, back.transition, 1e-9)
    }

    /** smoke.c: evaluate_boundaries on {4,5,6,7,8} (lines 186-201). */
    @Test
    fun evaluateBoundariesHandlesPreOriginTimesAndPacksSteps() {
        val origin = ClockOrigin(10.0, 2.0, 5.0)
        val ramp = RateRamp(1.0, 2.0, 11.0, 13.0)
        val points = RateSchedule.evaluateBoundaries(origin, ramp, listOf(4.0, 5.0, 6.0, 7.0, 8.0))!!
        assertEquals(9.0, points[0].song, 1e-9) // before the origin transition: 1:1
        assertEquals(1.0, points[0].stretchedSong, 1e-9)
        assertEquals(11.0, points[2].song, 1e-9) // at song 11 the ramp has not started
        assertEquals(6.0, points[2].transition, 1e-9)

        val steps = RateSchedule.packSteps(points)
        assertEquals(4, steps.size)
        assertEquals(11.0, steps[2].songStart, 1e-9) // point at t=6 s
        assertEquals(12.2974, steps[2].songEnd, 1e-4) // point at t=7 s
        assertEquals(6.0, steps[2].transitionStart, 1e-9)
        assertEquals(7.0, steps[2].transitionEnd, 1e-9)
        // smoke.c: select_dual at 6.5 yields the outgoing rate 1.2974..1.2975
        val rate = RateSchedule.playbackRate(steps[2])
        assertTrue(rate > 1.2974 && rate < 1.2975, "rate " + rate)
        val (outgoing, incoming) = RateSchedule.selectDual(steps, steps, 6.5)
        assertNotNull(outgoing)
        assertNotNull(incoming)
        assertEquals(6.0, outgoing!!.transitionStart, 1e-9)
        assertEquals(7.0, outgoing.transitionEnd, 1e-9)
    }

    /** smoke.c: measure_stretched_span {9,14} with a constant 2x ramp is 3.0, without a ramp 5.0. */
    @Test
    fun stretchedSpanMatchesTheSmokeVector() {
        val origin = ClockOrigin(10.0, 2.0, 5.0)
        val ramp = RateRamp(2.0, 2.0, 10.0, 14.0)
        assertEquals(3.0, RateSchedule.measureStretchedSpan(9.0, 14.0, origin, ramp)!!, tolerance)
        assertEquals(5.0, RateSchedule.measureStretchedSpan(9.0, 14.0, origin, null)!!, tolerance)
    }

    /** smoke.c: pack_steps / playback_rate on {7,31,40},{8.125,32,40.5},{9.125,33,41}. */
    @Test
    fun stepsAndRatesMatchTheSmokeVector() {
        val points = listOf(
            PlaybackPoint(7.0, 31.0, 40.0),
            PlaybackPoint(8.125, 32.0, 40.5),
            PlaybackPoint(9.125, 33.0, 41.0)
        )
        val steps = RateSchedule.packSteps(points)
        assertEquals(2, steps.size)
        assertEquals(1.125, RateSchedule.playbackRate(steps[0]), 1e-12)
        assertEquals(1.0, RateSchedule.playbackRate(steps[1]), 1e-12)
        // Apple returns zero when the stretched interval has no positive duration
        assertEquals(
            0.0,
            RateSchedule.playbackRate(TimeStretchingStep(1.0, 2.0, 3.0, 3.0, 0.0, 1.0)),
            1e-12
        )
        assertEquals(
            0.0,
            RateSchedule.playbackRate(TimeStretchingStep(2.0, 1.0, 3.0, 4.0, 0.0, 1.0)),
            1e-12
        )
    }

    /** smoke.c: beat_matched_rates on {15,19}/{1,3} with 4/4 intervals (line 263-267). */
    @Test
    fun beatMatchedRatesMatchTheSmokeVector() {
        val rates = RateSchedule.beatMatchedRates(15.0, 19.0, 1.0, 3.0, 4.0, 4.0, 1)!!
        assertEquals(1.0, rates.outgoingStart, tolerance)
        assertEquals(2.0, rates.outgoingEnd, tolerance)
        assertEquals(0.75, rates.incomingStart, tolerance)
        assertEquals(1.0, rates.incomingEnd, tolerance)
        // the incoming sample is the linear ramp at the region start: window [-1, 3], u = 0.5
        assertEquals(0.75, RateSchedule.rateSample(0.5, 1.0, -1.0, 3.0, 1.0), tolerance)
    }

    /** smoke.c: build_beat_matched_steps with style 7's full-region anchors (lines 268-283). */
    @Test
    fun beatMatchedStepsMatchTheSmokeVector() {
        val annotation = placement(0.0, 1.0)
        val placements = StyleRatePlacements(annotation, annotation)
        val lanes = listOf(
            BeatMatchedLane(15.0, 19.0, 4.0, ClockOrigin(15.0, 0.0, 0.0), listOf(0.0, 2.0)),
            BeatMatchedLane(1.0, 3.0, 4.0, ClockOrigin(1.0, 0.0, 0.0), listOf(0.0, 2.0))
        )
        val (outgoing, incoming) = RateSchedule.buildBeatMatchedSteps(lanes, 1, placements, 0.5)!!
        assertEquals(4, outgoing.size)
        assertEquals(4, incoming.size)
        assertEquals(15.0, outgoing.first().songStart, tolerance)
        assertEquals(0.0, outgoing.first().stretchedStart, tolerance)
        // smoke.c: select_dual at 0.75: outgoing speeds up, incoming slows, same transition start
        val (outSelection, inSelection) = RateSchedule.selectDual(outgoing, incoming, 0.75)
        assertNotNull(outSelection)
        assertNotNull(inSelection)
        assertTrue(outSelection!!.rate > 1.0)
        assertTrue(inSelection!!.rate < 1.0)
        assertEquals(outSelection.transitionStart, inSelection.transitionStart, tolerance)
    }

    /** smoke.c: style 8 boundary table + steps (lines 284-310). */
    @Test
    fun style8BoundariesAndStepsMatchTheSmokeVector() {
        val boundaries = RateSchedule.resolveStyle8Boundaries(2.0, 1.5)!!
        assertEquals(0.0, boundaries.outgoingOnly, tolerance)
        assertEquals(listOf(2.0, 1.25, 0.5), boundaries.common)
        assertEquals(2.0, boundaries.incomingOnly, tolerance)

        val annotation = placement(0.0, 1.0)
        val placements = StyleRatePlacements(annotation, annotation)
        val timing = listOf(
            Style8LaneTiming(15.0, 19.0, 4.0, 15.0, 0.0, PlaybackEndState(12.0, 11.5)),
            Style8LaneTiming(1.0, 3.0, 4.0, 1.0, 0.5, null)
        )
        val (outgoing, incoming) = RateSchedule.buildStyle8Steps(timing, boundaries, 1, placements, 0.5)!!
        assertEquals(3, outgoing.size)
        assertEquals(2, incoming.size)
        assertEquals(15.0, outgoing.first().songStart, tolerance)
        assertEquals(14.5, outgoing.first().stretchedStart, tolerance)
        assertEquals(0.5, incoming.first().transitionStart, tolerance)
        assertEquals(1.0, incoming.first().stretchedStart, tolerance)
    }

    /** smoke.c: style 8 candidate boundaries from the captured 181.55.. regions (lines 311-325). */
    @Test
    fun style8CandidateBoundariesMatchTheCapturedSpans() {
        val annotation = placement(0.0, 1.0)
        val placements = StyleRatePlacements(annotation, annotation)
        val starts = listOf(181.55, 16.34)
        val ends = listOf(205.86, 37.67)
        val boundaries = RateSchedule.resolveStyle8CandidateBoundaries(
            starts, ends, listOf(64.0, 64.0), 1, placements
        )!!
        val rates = RateSchedule.beatMatchedRates(
            181.55, 205.86, 16.34, 37.67, 64.0, 64.0, 1
        )!!
        val expectedOutSpan = (205.86 - 181.55) * kotlin.math.ln(rates.outgoingEnd) / (rates.outgoingEnd - 1.0)
        val expectedInSpan = (37.67 - 16.34) * kotlin.math.ln(1.0 / rates.incomingStart) / (1.0 - rates.incomingStart)
        assertEquals(1.1397093295827474, rates.outgoingEnd, 1e-12)
        assertEquals(0.9387083504730563, rates.incomingStart, 1e-12)
        assertEquals(expectedOutSpan, boundaries.common[0], 1e-9)
        assertEquals(expectedOutSpan - expectedInSpan, boundaries.common[2], 1e-9)
    }

    /**
     * Per-style rate anchors from the 27.2.1 style JSON: TIME_STRETCHING placement then ts_rate
     * anchors. smoke.c lines 305-317: style 10 (placement 0.75..1) -> {38,40}, style 11
     * (placement 0.5..1) -> {36,40}, unknown style -> null.
     */
    @Test
    fun styleRateRampsFollowTheStyleAnchors() {
        val style10 = RateSchedule.resolveStyleRateRamp(placement(0.75, 1.0), 32.0, 40.0, 1.25, 1.0)!!
        assertEquals(38.0, style10.songStart, tolerance)
        assertEquals(40.0, style10.songEnd, tolerance)
        val style11 = RateSchedule.resolveStyleRateRamp(placement(0.5, 1.0), 32.0, 40.0, 1.25, 1.0)!!
        assertEquals(36.0, style11.songStart, tolerance)
        assertEquals(40.0, style11.songEnd, tolerance)
        // reachable 27.2.1 styles place TIME_STRETCHING over the whole region
        val style8 = RateSchedule.resolveStyleRateRamp(placement(0.0, 1.0), 10.0, 30.0, 1.0, 2.0)!!
        assertEquals(10.0, style8.songStart, tolerance)
        assertEquals(30.0, style8.songEnd, tolerance)
        assertEquals(1.5, style8.rateAt(20.0), tolerance)
        assertNull(RateSchedule.resolveStyleRateRamp(placement(0.75, 1.0), 32.0, 40.0, 0.0, 1.0))
    }

    @Test
    fun ratePlacementReadsTimeStretchingFromTheStyle() {
        val style = styleWithTsRate(effectStart = 0.75, effectEnd = 1.0, rateStart = 0.0, rateEnd = 0.75)
        val outgoing = RateSchedule.ratePlacement(style, outgoing = true)!!
        assertEquals(0.75, outgoing.effectStart.relative, tolerance)
        assertEquals(1.0, outgoing.effectEnd.relative, tolerance)
        assertEquals(0.0, outgoing.rateStart.relative, tolerance)
        assertEquals(0.75, outgoing.rateEnd.relative, tolerance)
        assertEquals(1.0, outgoing.rateStartValue ?: Double.NaN, tolerance)
        assertEquals(2.0, outgoing.rateEndValue ?: Double.NaN, tolerance)
        assertNull(RateSchedule.ratePlacement(null, outgoing = true))
        assertNull(RateSchedule.ratePlacement(style.copy(outgoing = emptyList()), outgoing = true))
    }
}
