package dev.amautomix.automix.planner

import dev.amautomix.automix.catalog.Automation
import dev.amautomix.automix.catalog.Curve
import dev.amautomix.automix.catalog.Instruction
import dev.amautomix.automix.catalog.Placement
import dev.amautomix.automix.catalog.RelativeTime
import dev.amautomix.automix.catalog.ScalarSpec
import dev.amautomix.automix.catalog.StyleCatalog
import dev.amautomix.automix.catalog.StyleDef
import dev.amautomix.automix.model.Beat
import dev.amautomix.automix.model.Downbeat
import dev.amautomix.automix.model.Phrase
import dev.amautomix.automix.model.Section
import dev.amautomix.automix.model.StableRange
import dev.amautomix.automix.model.TempoSegment
import dev.amautomix.automix.model.TransitionInfo
import java.io.File
import kotlin.math.ln
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

class ScheduleAdmissionTest {
    private val tolerance = 1e-9

    private fun tsRate(
        startValue: Double,
        endValue: Double,
        startTime: RelativeTime = RelativeTime(0.0, 0.0),
        endTime: RelativeTime = RelativeTime(1.0, 0.0),
        curve: Curve = Curve.LINEAR
    ): Automation = Automation(
        parameterId = "ts_rate",
        startTime = startTime,
        endTime = endTime,
        startValue = ScalarSpec(startValue, null),
        endValue = ScalarSpec(endValue, null),
        curve = curve
    )

    private fun timeStretch(vararg automations: Automation): Instruction = Instruction(
        name = "TIME_STRETCHING",
        placement = Placement(RelativeTime(0.0, 0.0), RelativeTime(1.0, 0.0)),
        automations = automations.toList()
    )

    private fun styleWithTimeStretch(
        id: Int,
        outgoing: List<Instruction>,
        incoming: List<Instruction>
    ): StyleDef = StyleDef(
        id = id,
        name = "style-" + id,
        durationBars = 8,
        outgoing = outgoing,
        incoming = incoming
    )

    /** Fixture matching the shipped 8/9/12 TIME_STRETCHING shape (1->2 out, 2->1 in). */
    private fun linearRampStyle(
        id: Int = 8,
        outEnd: Double = 2.0,
        inStart: Double = 2.0,
        inEnd: Double = 1.0
    ): StyleDef = styleWithTimeStretch(
        id,
        listOf(timeStretch(tsRate(1.0, outEnd))),
        listOf(timeStretch(tsRate(inStart, inEnd)))
    )

    /**
     * Eight bars at 120 BPM: downbeats every 2 s and four events per bar. The event
     * ordinals mirror the target full event stream (bar events replace the shared beat).
     */
    private fun songView(bars: Int, barSeconds: Double = 2.0, beatsPerBar: Int = 4): ScheduleAdmission.SongView =
        ScheduleAdmission.SongView(
            downbeatTimes = (0..bars).map { it * barSeconds },
            eventOrdinals = (0..bars).map { (it * beatsPerBar).toLong() }
        )

    private fun singletonSong(span: Double, beats: Int = 4): ScheduleAdmission.SongView =
        ScheduleAdmission.SongView(listOf(0.0, span), listOf(0L, beats.toLong()))

    private fun makeSong(durationSeconds: Double = 120.0, bpm: Double = 120.0): TransitionInfo {
        val barSeconds = 60.0 / bpm * 4.0
        val barCount = (durationSeconds / barSeconds).toInt()
        val downbeats = (0..barCount).map { index ->
            Downbeat(time = index * barSeconds, barIndex = index, sectionBoundary = index % 8 == 0)
        }
        val sections = (0..barCount step 8).map { index ->
            Section(index * barSeconds, minOf((index + 8) * barSeconds, durationSeconds), index / 8)
        }
        return TransitionInfo(
            beats = (0 until (durationSeconds / (barSeconds / 4)).toInt()).map { index ->
                Beat(time = index * (barSeconds / 4), index = index)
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

    private fun danceInput(): PlannerInput = PlannerInput(
        outgoing = makeSong(),
        incoming = makeSong(),
        outgoingGenres = setOf(17),
        incomingGenres = setOf(17),
        tonalityTag = 1
    )

    /** The shipped style asset, byte-identical to the target transition_styles_27.json. */
    private fun shippedCatalog(): StyleCatalog? = StyleCatalog.loadFromClasspath()

    @Test
    fun numericAdmissionMirrorsTargetScalingAndFamilyEquality() {
        val filtered = StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE
        val hipHop = StrategyFamily.BEAT_MATCHED_HIPHOP

        // Filtered families: beta34 requires scaledInBars == outBars.
        assertTrue(ScheduleAdmission.numericAdmits(filtered, 8, 8, 1))
        assertTrue(ScheduleAdmission.numericAdmits(filtered, 8, 4, 2)) // double: 4*2 == 8
        assertFalse(ScheduleAdmission.numericAdmits(filtered, 8, 4, 1)) // 4 != 8
        assertFalse(ScheduleAdmission.numericAdmits(filtered, 8, 8, 0)) // half: 4 != 8
        assertFalse(ScheduleAdmission.numericAdmits(filtered, 4, 8, 1)) // scaledInBars > outBars
        assertFalse(ScheduleAdmission.numericAdmits(filtered, 0, 8, 1))
        assertFalse(ScheduleAdmission.numericAdmits(filtered, 8, 8, 3)) // invalid relationship

        // HipHop/Pop: scaledInBars <= outBars and ratio >= 1e-4 are enough.
        assertTrue(ScheduleAdmission.numericAdmits(hipHop, 8, 4, 1))
        assertTrue(ScheduleAdmission.numericAdmits(hipHop, 8, 4, 0)) // half: 2 <= 8
        assertFalse(ScheduleAdmission.numericAdmits(hipHop, 4, 8, 1))
        assertFalse(ScheduleAdmission.numericAdmits(hipHop, 4, 8, 2)) // double: 16 > 4
    }

    @Test
    fun downbeatSongTimesUsesCandidateEndpointsAndInteriorDownbeats() {
        val song = songView(2)
        assertEquals(
            listOf(0.0, 2.0, 4.0),
            ScheduleAdmission.downbeatSongTimes(Candidate(0, 2, 0.0, 4.0), song.downbeatTimes)
        )
        // Candidate endpoints need not coincide with a downbeat: the last point becomes the end.
        assertEquals(
            listOf(1.0, 2.0, 4.0),
            ScheduleAdmission.downbeatSongTimes(Candidate(0, 2, 1.0, 4.0), song.downbeatTimes)
        )
        assertTrue(
            ScheduleAdmission.downbeatSongTimes(Candidate(0, 0, 1.0, 1.0), song.downbeatTimes).isEmpty()
        )
    }

    @Test
    fun alignedScheduleHandlesEqualAndUnequalLaneSpans() {
        val song = songView(8)
        val eightBars = Candidate(0, 8, 0.0, 16.0)
        val fourBars = Candidate(0, 4, 0.0, 8.0)
        val style = linearRampStyle()

        val equal = ScheduleAdmission.alignedBeatSchedule27(
            eightBars, eightBars,
            ScheduleAdmission.resolveLaneRamps(style, true, 0.0, 16.0, 32L),
            ScheduleAdmission.resolveLaneRamps(style, false, 0.0, 16.0, 32L),
            song.downbeatTimes, song.downbeatTimes
        )
        assertNotNull(equal)
        // Equal lane spans -> outExitRate 1, so the clock runs 1:1 for 16 s.
        assertEquals(16.0, equal!!.durationSeconds, tolerance)
        assertEquals(16.0, equal.outgoing.last().songEnd, tolerance)
        assertEquals(16.0, equal.incoming.last().songEnd, tolerance)
        assertTrue(equal.outgoing.all { it.rate > 0.0 })
        assertTrue(equal.incoming.all { it.rate > 0.0 })

        // Double relationship: 8 outgoing bars vs 4 incoming bars, scaled to 8.
        val relationship = ScheduleAdmission.scheduleRecipe(
            family = StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE,
            style = style,
            outgoing = eightBars,
            incoming = fourBars,
            relationshipIndex = 2,
            outgoingSong = song,
            incomingSong = song
        )
        assertEquals(ScheduleAdmission.Outcome.ADMITTED, relationship.outcome)
        assertEquals(8, relationship.scaledIncomingBars)
        // outExitRate = 16 s / 8 s = 2; clock ramp 1->2 across 16 s.
        val schedule = relationship.schedule!!
        assertEquals(16.0 * ln(2.0), schedule.durationSeconds, tolerance)
        assertEquals(0.0, schedule.outgoing.first().transitionStart, tolerance)
        assertEquals(schedule.durationSeconds, schedule.outgoing.last().transitionEnd, tolerance)
        assertEquals(0.0, schedule.incoming.first().transitionStart, tolerance)
        assertEquals(schedule.durationSeconds, schedule.incoming.last().transitionEnd, tolerance)
        // The final step may end a fraction before the ramp endpoint because the 0.2 s boundary
        // ends at the region end; allow one small step's rate rounding.
        assertEquals(2.0, schedule.outgoing.last().rate, 0.02)
        assertEquals(0.5, schedule.incoming.first().rate, 0.02)
        assertEquals(1.0, schedule.incoming.last().rate, 0.02)
    }

    @Test
    fun rampEndpointCurveAndWindowMismatchesAreRejected() {
        val song = songView(8)
        val candidate = Candidate(0, 8, 0.0, 16.0)
        fun admit(style: StyleDef): ScheduleAdmission.Result = ScheduleAdmission.scheduleRecipe(
            family = StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE,
            style = style,
            outgoing = candidate,
            incoming = candidate,
            relationshipIndex = 1,
            outgoingSong = song,
            incomingSong = song
        )

        val wrongEndpoint = admit(linearRampStyle(outEnd = 1.0))
        assertEquals(ScheduleAdmission.Outcome.REJECTED, wrongEndpoint.outcome)
        assertEquals(ScheduleAdmission.Failure.RATE_ENDPOINT_MISMATCH, wrongEndpoint.failure)
        assertNull(wrongEndpoint.schedule)

        val wrongIncomingEndpoint = admit(linearRampStyle(inStart = 1.0, inEnd = 2.0))
        assertEquals(ScheduleAdmission.Outcome.REJECTED, wrongIncomingEndpoint.outcome)
        assertEquals(ScheduleAdmission.Failure.RATE_ENDPOINT_MISMATCH, wrongIncomingEndpoint.failure)

        val nonLinear = admit(
            styleWithTimeStretch(
                8,
                listOf(timeStretch(tsRate(1.0, 2.0, curve = Curve.EASE_IN_2))),
                listOf(timeStretch(tsRate(2.0, 1.0)))
            )
        )
        assertEquals(ScheduleAdmission.Outcome.REJECTED, nonLinear.outcome)
        assertEquals(ScheduleAdmission.Failure.RATE_CURVE_NOT_LINEAR, nonLinear.failure)

        val noRamp = admit(StyleDef(id = 8, name = "no-ramp", durationBars = 8))
        assertEquals(ScheduleAdmission.Outcome.REJECTED, noRamp.outcome)
        assertEquals(ScheduleAdmission.Failure.MISSING_TIME_STRETCH_RAMP, noRamp.failure)

        // Outgoing ramp covers only [0, 0.5] while incoming covers [0, 1]: normalized windows differ.
        val misaligned = admit(
            styleWithTimeStretch(
                8,
                listOf(timeStretch(tsRate(1.0, 2.0, endTime = RelativeTime(0.5, 0.0)))),
                listOf(timeStretch(tsRate(2.0, 1.0)))
            )
        )
        assertEquals(ScheduleAdmission.Outcome.REJECTED, misaligned.outcome)
        assertEquals(ScheduleAdmission.Failure.RATE_WINDOW_MISALIGNED, misaligned.failure)
    }

    @Test
    fun alignedScheduleRejectsRegionsOutsideStepRange() {
        val style = linearRampStyle()
        val filtered = StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE

        // Equal spans -> 1:1 clock. A 300 s region needs 1500 steps, over the 1024 capacity.
        val longSong = singletonSong(300.0)
        val longCandidate = Candidate(0, 1, 0.0, 300.0)
        val tooLong = ScheduleAdmission.scheduleRecipe(
            filtered, style, longCandidate, longCandidate, 1, longSong, longSong
        )
        assertEquals(ScheduleAdmission.Outcome.REJECTED, tooLong.outcome)
        assertEquals(ScheduleAdmission.Failure.SCHEDULE_DURATION_OUT_OF_RANGE, tooLong.failure)

        // A 0.1 s region is shorter than a single 0.2 s preferred step.
        val shortSong = singletonSong(0.1)
        val shortCandidate = Candidate(0, 1, 0.0, 0.1)
        val tooShort = ScheduleAdmission.scheduleRecipe(
            filtered, style, shortCandidate, shortCandidate, 1, shortSong, shortSong
        )
        assertEquals(ScheduleAdmission.Outcome.REJECTED, tooShort.outcome)
        assertEquals(ScheduleAdmission.Failure.SCHEDULE_DURATION_OUT_OF_RANGE, tooShort.failure)
    }

    @Test
    fun missingStyleDefinitionFallsBackToNumericOnly() {
        val song = songView(8)
        val eightBars = Candidate(0, 8, 0.0, 16.0)
        val fourBars = Candidate(0, 4, 0.0, 8.0)

        val undecided = ScheduleAdmission.scheduleRecipe(
            family = StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE,
            style = null,
            outgoing = eightBars,
            incoming = eightBars,
            relationshipIndex = 1,
            outgoingSong = song,
            incomingSong = song
        )
        assertEquals(ScheduleAdmission.Outcome.UNDECIDED, undecided.outcome)
        assertEquals(ScheduleAdmission.Failure.STYLE_DATA_MISSING, undecided.failure)
        assertTrue(undecided.admits)

        // Numeric failures must still reject without a style definition.
        val unequal = ScheduleAdmission.scheduleRecipe(
            family = StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE,
            style = null,
            outgoing = eightBars,
            incoming = fourBars,
            relationshipIndex = 1,
            outgoingSong = song,
            incomingSong = song
        )
        assertEquals(ScheduleAdmission.Outcome.REJECTED, unequal.outcome)
        assertEquals(ScheduleAdmission.Failure.NUMERIC_BARS, unequal.failure)
    }

    @Test
    fun shippedCatalogCarriesTheTargetRateRamps() {
        val catalog = shippedCatalog()
        assumeTrue(catalog != null, "app/src/main/assets/automix/TransitionStyles.json not found")
        val loaded = catalog!!
        for (styleId in listOf(8, 9, 12)) {
            val style = loaded.byId(styleId)!!
            val outgoing = ScheduleAdmission.resolveLaneRamps(style, true, 0.0, 16.0, 32L)
            val outRate = outgoing.single { it.instructionName == "TIME_STRETCHING" && it.parameterId == "ts_rate" }
            assertEquals(1.0, outRate.startValue)
            assertEquals(2.0, outRate.endValue)
            assertEquals(Curve.LINEAR, outRate.curve)
            assertEquals(0.0, outRate.startSec, tolerance)
            assertEquals(16.0, outRate.endSec, tolerance)

            val incoming = ScheduleAdmission.resolveLaneRamps(style, false, 0.0, 16.0, 32L)
            val inRate = incoming.single { it.instructionName == "TIME_STRETCHING" && it.parameterId == "ts_rate" }
            assertEquals(2.0, inRate.startValue)
            assertEquals(1.0, inRate.endValue)
            assertEquals(Curve.LINEAR, inRate.curve)
            assertEquals(0.0, inRate.startSec, tolerance)
            assertEquals(16.0, inRate.endSec, tolerance)
        }
    }

    @Test
    fun plannerAdmitsShippedRampsAndRejectsABrokenShippedEndpoint() {
        val catalog = shippedCatalog()
        assumeTrue(catalog != null, "app/src/main/assets/automix/TransitionStyles.json not found")
        val loaded = catalog!!
        val input = danceInput()

        val withRampsWinners = AutoMixPlanner(loaded).evaluate(input)
        val withRamps = withRampsWinners.map { it.styleId }.toSet()
        val numericOnly = AutoMixPlanner(StyleCatalog.EMPTY).evaluate(input)
            .map { it.styleId }.toSet()
        // The shipped 8/9/12/17/19 ramps all schedule for this fixture, so ramp admission
        // does not drop styles that the previous numeric-only planner admitted.
        assertTrue(withRamps.isNotEmpty())
        assertEquals(numericOnly, withRamps)

        // The winner carries the exact ScheduleAdmission result (ramps + aligned schedule) so
        // the bridge can build its rate lane from it instead of rebuilding a 0.5 s grid.
        val nine = withRampsWinners.first { it.styleId == 9 }
        val admission = nine.scheduleAdmission
        assertNotNull(admission)
        assertEquals(ScheduleAdmission.Outcome.ADMITTED, admission!!.outcome)
        val schedule = admission.schedule
        assertNotNull(schedule)
        schedule!!
        assertTrue(schedule.outgoing.isNotEmpty())
        assertTrue(schedule.incoming.isNotEmpty())
        assertEquals(nine.outgoing.startSec, schedule.outgoing.first().songStart, tolerance)
        assertEquals(nine.outgoing.endSec, schedule.outgoing.last().songEnd, tolerance)
        assertEquals(nine.incoming.startSec, schedule.incoming.first().songStart, tolerance)
        assertEquals(nine.incoming.endSec, schedule.incoming.last().songEnd, tolerance)
        val outRate = admission.outgoingRamps.single {
            it.instructionName == "TIME_STRETCHING" && it.parameterId == "ts_rate"
        }
        val inRate = admission.incomingRamps.single {
            it.instructionName == "TIME_STRETCHING" && it.parameterId == "ts_rate"
        }
        assertEquals(1.0, outRate.startValue)
        assertEquals(2.0, outRate.endValue)
        assertEquals(2.0, inRate.startValue)
        assertEquals(1.0, inRate.endValue)
        // alignedBeatSchedule27 validates the catalog 1->2 / 2->1 ramps, then drives the actual
        // clock with outExitRate = outSpan / inSpan (TahoeStepSchedule.java:190-207). For this
        // equal-span fixture both lanes therefore run at 1x; the ratio case is covered by the
        // schedule admission unit tests above.
        val outExitRate = (nine.outgoing.endSec - nine.outgoing.startSec) /
            (nine.incoming.endSec - nine.incoming.startSec)
        assertEquals(1.0, schedule.outgoing.first().rate, 1e-6)
        assertEquals(outExitRate, schedule.outgoing.last().rate, 1e-6)
        assertEquals(1.0 / outExitRate, schedule.incoming.first().rate, 1e-6)
        assertEquals(1.0, schedule.incoming.last().rate, 1e-6)

        // With an empty catalog the ramp/schedule half is undecided; the numeric-only result is
        // kept and no schedule may be fabricated.
        val numericNine = AutoMixPlanner(StyleCatalog.EMPTY).evaluate(input).first { it.styleId == 9 }
        val numericAdmission = numericNine.scheduleAdmission!!
        assertEquals(ScheduleAdmission.Outcome.UNDECIDED, numericAdmission.outcome)
        assertNull(numericAdmission.schedule)

        val styleEight = loaded.byId(8)!!
        val brokenOutgoing = styleEight.outgoing.map { instruction ->
            if (instruction.name == "TIME_STRETCHING") {
                instruction.copy(
                    automations = instruction.automations.map { automation ->
                        if (automation.parameterId == "ts_rate") {
                            automation.copy(endValue = ScalarSpec(1.0, null))
                        } else {
                            automation
                        }
                    }
                )
            } else {
                instruction
            }
        }
        val brokenCatalog = StyleCatalog.of(
            loaded.all().values.map { def ->
                if (def.id == 8) def.copy(outgoing = brokenOutgoing) else def
            }
        )
        val brokenWinners = AutoMixPlanner(brokenCatalog).evaluate(input)
        assertFalse(brokenWinners.any { it.styleId == 8 })
        assertTrue(brokenWinners.any { it.styleId == 9 })
    }
}
