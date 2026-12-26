package dev.amautomix.automix.planner

import dev.amautomix.automix.catalog.Curve
import dev.amautomix.automix.catalog.StyleCatalog
import dev.amautomix.automix.model.Beat
import dev.amautomix.automix.model.Downbeat
import dev.amautomix.automix.model.LoudnessSample
import dev.amautomix.automix.model.Phrase
import dev.amautomix.automix.model.Section
import dev.amautomix.automix.model.StableRange
import dev.amautomix.automix.model.TempoSegment
import dev.amautomix.automix.model.TransitionInfo
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

/**
 * Style-planner parity for the remaining reachable styles against the target 26B131
 * (And-Mix beta33/34) sources:
 *
 *  - BeatMatched families: Dance 17/19, Filtered 8/9/12, HipHop 15/18, Pop 16/20
 *    (TahoePlanner27.java:50-67);
 *  - Smart 3/33/4/44 (TahoeSmartCrossFade.scoreCandidates);
 *  - lower policy DeadAir 0 / Fallback 1 (TahoeTransitionStrategy.OUTER_ORDER);
 *  - catalog-only 2/5/6/7/10/11/13/14/22 are never selected by any planner surface.
 *
 * 26B131 planner evidence:
 *  - base scores: TahoePlanner27.java:489 (9 -> 50, 8/12 -> 20, else 100; 17/19 branches
 *    482-486);
 *  - matched bars: TahoePlanner27.java:384-393 (HipHop/Pop ratio >= 0.75, else min(bars,4));
 *  - shifts: TahoePlanner27.java:359-375 (15 out+1/in+1, 16 in+1, 20 out+2, 12 span, 18 none);
 *  - schedule admission: TahoePlanner27.java:419-441 and beta34 decomp 326-354;
 *  - catalog rate ramps: TransitionStyles.json (byte-identical to transition_styles_27.json).
 */
class StylePlannerParityTest {
    private val tolerance = 1e-9

    private fun shippedCatalog(): StyleCatalog? = StyleCatalog.loadFromClasspath()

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

    private fun pairInput(genre: Int): PlannerInput = PlannerInput(
        outgoing = makeSong(),
        incoming = makeSong(),
        outgoingGenres = setOf(genre),
        incomingGenres = setOf(genre),
        tonalityTag = 1
    )

    @Test
    fun familyStyleSetsGenreGatesAndCatalogOnlyReachabilityMatchTarget() {
        val catalog = shippedCatalog()
        assumeTrue(catalog != null, "app/src/main/assets/automix/TransitionStyles.json not found")
        val loaded = catalog!!

        // Target TahoePlanner27.StrategyFamily.styleIds: 17/19, 8/9/12, 15/18, 16/20.
        assertEquals(setOf(8, 9, 12, 15, 16, 17, 18, 19, 20),
            StrategyFamily.values().flatMap { it.styleIds }.toSet())
        assertEquals(listOf(17, 19), StrategyFamily.BEAT_MATCHED_DANCE.styleIds)
        assertEquals(listOf(8, 9, 12), StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE.styleIds)
        assertEquals(listOf(15, 18), StrategyFamily.BEAT_MATCHED_HIPHOP.styleIds)
        assertEquals(listOf(16, 20), StrategyFamily.BEAT_MATCHED_POP.styleIds)
        assertFalse(StrategyFamily.BEAT_MATCHED_DANCE.usesLastSection)
        assertFalse(StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE.usesLastSection)
        assertTrue(StrategyFamily.BEAT_MATCHED_HIPHOP.usesLastSection)
        assertTrue(StrategyFamily.BEAT_MATCHED_POP.usesLastSection)

        // Genre gates: Dance {17}, Filtered allowed/denied sets, HipHop {15,18}, Pop {14}.
        assertTrue(StrategyFamily.matches(StrategyFamily.BEAT_MATCHED_DANCE, setOf(17), setOf(17)))
        assertFalse(StrategyFamily.matches(StrategyFamily.BEAT_MATCHED_DANCE, setOf(15), setOf(17)))
        assertTrue(StrategyFamily.matches(StrategyFamily.BEAT_MATCHED_HIPHOP, setOf(15), setOf(15)))
        assertTrue(StrategyFamily.matches(StrategyFamily.BEAT_MATCHED_HIPHOP, setOf(18), setOf(18)))
        assertFalse(StrategyFamily.matches(StrategyFamily.BEAT_MATCHED_HIPHOP, setOf(15), setOf(17)))
        assertTrue(StrategyFamily.matches(StrategyFamily.BEAT_MATCHED_POP, setOf(14), setOf(14)))
        // Genre 17 pair is also a filtered-crossfade pair (allowed genre, not denied, not pop).
        assertTrue(StrategyFamily.matches(
            StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE, setOf(17), setOf(17)
        ))
        // Both-Pop belongs exclusively to BeatMatchedPop (Filtered's Incompatible genre filter [14]).
        assertFalse(StrategyFamily.matches(
            StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE, setOf(14), setOf(14)
        ))
        assertTrue(StrategyFamily.matches(
            StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE, setOf(14), setOf(17)
        ))
        // Denied genre (3) blocks the filtered family even when an allowed genre is present.
        assertFalse(StrategyFamily.matches(
            StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE, setOf(3), setOf(17)
        ))

        // Smart can only return 3 / 33 / 4 / 44.
        val smartStyles = SmartCrossFadePlanner.scoreCandidates(
            SmartCrossFadeRegions(0.0, 5.0, 0.0, 5.0), 0, 10.0, true
        ).map { it.style }.toSet()
        assertEquals(setOf(3, 33, 4, 44), smartStyles)

        // Catalog-only styles exist in the shipped JSON but are reachable from no selector.
        val unreachable = setOf(2, 5, 6, 7, 10, 11, 13, 14, 22)
        for (style in unreachable) assertNotNull(loaded.byId(style), "catalog style " + style)
        val beatStyles = StrategyFamily.values().flatMap { it.styleIds }.toSet()
        assertTrue(beatStyles.intersect(unreachable).isEmpty())
        assertTrue(smartStyles.intersect(unreachable).isEmpty())

        // Exhaustive genre matrix through the real planner + shipped catalog: CORE27 winners stay
        // within the BeatMatched style set; CORE26 only produces 8/9/12.
        val genreSets = listOf(
            setOf(17), setOf(14), setOf(15), setOf(18), setOf(8), setOf(15, 18),
            setOf(17, 14), setOf(15, 14), setOf(18, 14), setOf(3), setOf(100007), setOf(9)
        )
        val planner27 = AutoMixPlanner(loaded)
        val planner26 = AutoMixPlanner(loaded, core = PlannerCore.CORE26)
        for (lead in genreSets) for (follow in genreSets) {
            val input = PlannerInput(
                outgoing = makeSong(), incoming = makeSong(),
                outgoingGenres = lead, incomingGenres = follow, tonalityTag = 1
            )
            val winners27 = planner27.evaluate(input)
            assertTrue(
                winners27.all { it.styleId in beatStyles },
                "CORE27 leaked a catalog-only style for " + lead + " / " + follow + ": " +
                    winners27.map { it.styleId }
            )
            val winners26 = planner26.evaluate(input)
            assertTrue(winners26.all { it.styleId in setOf(8, 9, 12) })
        }
    }

    @Test
    fun core27StyleWindowsScoresShiftsAndAdmissionForStyles15To20() {
        val catalog = shippedCatalog()
        assumeTrue(catalog != null, "app/src/main/assets/automix/TransitionStyles.json not found")
        val planner = AutoMixPlanner(catalog!!)

        // --- HipHop family (genres 15/15): styles 15 and 18 on the last-section grids ---
        val hipHop = planner.evaluate(pairInput(15)).associateBy { it.styleId }
        // Style 18 (no shift): outgoing [56,60] -> 112..120 s; incoming prepared [4,8] -> 8..16 s.
        val h18 = hipHop.getValue(18)
        assertEquals(112.0, h18.outgoing.startSec, tolerance)
        assertEquals(120.0, h18.outgoing.endSec, tolerance)
        assertEquals(8.0, h18.incoming.startSec, tolerance)
        assertEquals(16.0, h18.incoming.endSec, tolerance)
        assertEquals(100.104, h18.score, tolerance) // 100 + 0.001 * (120 - 16)
        assertEquals(4, h18.recipeBars)
        assertEquals(4, h18.matchedBars)
        // Style 15 (out +1, in +1): the end-60 candidate would shift past the last downbeat, so
        // the winning outgoing candidate is end 56 -> trimmed [52,56] shifted to [53,57]
        // (106..114 s); incoming prepared [4,8] shifted to [5,9] (10..18 s).
        val h15 = hipHop.getValue(15)
        assertEquals(106.0, h15.outgoing.startSec, tolerance)
        assertEquals(114.0, h15.outgoing.endSec, tolerance)
        assertEquals(10.0, h15.incoming.startSec, tolerance)
        assertEquals(18.0, h15.incoming.endSec, tolerance)
        assertEquals(100.096, h15.score, tolerance)
        assertEquals(4, h15.matchedBars)

        // --- Pop family (both Pop -> Pop only, no Filtered): styles 16 and 20 ---
        val pop = planner.evaluate(pairInput(14)).associateBy { it.styleId }
        assertEquals(setOf(16, 20), pop.keys)
        // Style 16 (in +1): outgoing [56,60] 112..120; incoming [4,8] shifted [5,9] 10..18.
        val p16 = pop.getValue(16)
        assertEquals(112.0, p16.outgoing.startSec, tolerance)
        assertEquals(120.0, p16.outgoing.endSec, tolerance)
        assertEquals(10.0, p16.incoming.startSec, tolerance)
        assertEquals(18.0, p16.incoming.endSec, tolerance)
        assertEquals(100.102, p16.score, tolerance)
        // Style 20 (out +2, in 0): [52,56] shifted [54,58] 108..116; incoming [4,8] 8..16.
        val p20 = pop.getValue(20)
        assertEquals(108.0, p20.outgoing.startSec, tolerance)
        assertEquals(116.0, p20.outgoing.endSec, tolerance)
        assertEquals(8.0, p20.incoming.startSec, tolerance)
        assertEquals(16.0, p20.incoming.endSec, tolerance)
        assertEquals(100.100, p20.score, tolerance)

        // --- Dance family (17/19) + Filtered (8/9/12) for a genre-17 pair ---
        val dance = planner.evaluate(pairInput(17)).associateBy { it.styleId }
        // Style 17 (recipe 16): schedule equality keeps the 16-bar incoming [0,16] 0..32 s;
        // outgoing trimmed to last 16 bars [44,60] 88..120 s; score 75 * 1 + 0.001 * 88.
        val d17 = dance.getValue(17)
        assertEquals(88.0, d17.outgoing.startSec, tolerance)
        assertEquals(120.0, d17.outgoing.endSec, tolerance)
        assertEquals(0.0, d17.incoming.startSec, tolerance)
        assertEquals(32.0, d17.incoming.endSec, tolerance)
        assertEquals(75.088, d17.score, tolerance)
        assertEquals(16, d17.recipeBars)
        assertEquals(16, d17.matchedBars)
        // Style 19 (recipe 8): outgoing trimmed to [52,60] 104..120, incoming [0,8] 0..16.
        val d19 = dance.getValue(19)
        assertEquals(104.0, d19.outgoing.startSec, tolerance)
        assertEquals(120.0, d19.outgoing.endSec, tolerance)
        assertEquals(0.0, d19.incoming.startSec, tolerance)
        assertEquals(16.0, d19.incoming.endSec, tolerance)
        assertEquals(17.104, d19.score, tolerance)
        assertEquals(8, d19.recipeBars)
        assertEquals(8, d19.matchedBars)
        // Filtered 8/9 keep 8-bar recipes; style 12 fails the tight-before gate at 120/120.
        assertEquals(setOf(8, 9), dance.keys.filter { it in setOf(8, 9, 12) }.toSet())
        assertEquals(20.104, dance.getValue(8).score, tolerance)
        assertEquals(50.104, dance.getValue(9).score, tolerance)

        // Every CORE27 winner carries the admitted target schedule; equal lane spans run at 1x so
        // the wall-clock duration equals the outgoing song span (alignedBeatSchedule27 clock).
        for (winner in hipHop.values + pop.values + dance.values) {
            val admission = winner.scheduleAdmission
            assertNotNull(admission, "style " + winner.styleId + " should carry admission")
            assertEquals(ScheduleAdmission.Outcome.ADMITTED, admission!!.outcome,
                "style " + winner.styleId + ": " + admission.failure)
            val schedule = admission.schedule!!
            val outgoingSpan = winner.outgoing.endSec - winner.outgoing.startSec
            assertEquals(outgoingSpan, schedule.durationSeconds, 1e-6)
            assertTrue(schedule.outgoing.all { it.rate > 0.0 })
            assertTrue(schedule.incoming.all { it.rate > 0.0 })
            assertEquals(1.0, schedule.outgoing.first().rate, 1e-6)
            assertEquals(1.0, schedule.outgoing.last().rate, 1e-6)
        }
    }

    @Test
    fun hipHopPopMatchedBarRatioGateRequiresAtLeastThreeOfFourBars() {
        val catalog = shippedCatalog()
        assumeTrue(catalog != null, "app/src/main/assets/automix/TransitionStyles.json not found")
        val planner = AutoMixPlanner(catalog!!)
        val outgoing = makeSong()

        fun incomingWithBoundaryAt(bar: Int): TransitionInfo = makeSong().let { song ->
            song.copy(downbeats = song.downbeatList.map {
                it.copy(sectionBoundary = it.barIndex == bar)
            })
        }
        fun hipHopWinners(incomingBar: Int): List<PlannedTransition> = planner.evaluate(
            PlannerInput(
                outgoing = outgoing,
                incoming = incomingWithBoundaryAt(incomingBar),
                outgoingGenres = setOf(15),
                incomingGenres = setOf(15),
                tonalityTag = 1
            ),
            families = listOf(StrategyFamily.BEAT_MATCHED_HIPHOP)
        )

        // Incoming last-section candidate [0,2] = 2 bars -> matchedBars 2 / outgoing 4 = 0.5 < 0.75.
        // The loose schedule admission alone would accept scaledIn 2 <= out 4, so the matched-bar
        // gate is what rejects it (TahoePlanner27.java:386-390).
        assertTrue(ScheduleAdmission.numericAdmits(StrategyFamily.BEAT_MATCHED_HIPHOP, 4, 2, 1))
        assertTrue(hipHopWinners(2).isEmpty())

        // [0,3] = 3 bars -> 3/4 = 0.75 exactly passes both the gate and the loose admission.
        val three = hipHopWinners(3)
        assertEquals(setOf(15, 18), three.map { it.styleId }.toSet())
        assertTrue(three.all { it.matchedBars == 3 })
        // Style 15's incoming shift +1 moves [0,3] to [1,4]; style 18 keeps [0,3].
        val style15 = three.first { it.styleId == 15 }
        val style18 = three.first { it.styleId == 18 }
        assertEquals(3, style15.incoming.bars)
        assertEquals(3, style18.incoming.bars)
        // Style 15 shifts the outgoing window by +1 bar but keeps its 4-bar recipe length;
        // style 18 keeps the 4-bar outgoing and 3-bar incoming window unshifted.
        assertEquals(4, style15.outgoing.bars)
        assertEquals(4, style18.outgoing.bars)
    }

    @Test
    fun catalogRateRampsForStyles15To20MatchTargetWindows() {
        val catalog = shippedCatalog()
        assumeTrue(catalog != null, "app/src/main/assets/automix/TransitionStyles.json not found")
        val loaded = catalog!!

        // style id -> (recipe bars, outgoing ts_rate end fraction, incoming ts_rate end fraction,
        // planner family)
        val windows = mapOf(
            15 to Triple(4, 0.75, 0.75),
            16 to Triple(4, 0.5, 0.5),
            17 to Triple(16, 1.0, 1.0),
            18 to Triple(4, 1.0, 1.0),
            19 to Triple(8, 1.0, 1.0),
            20 to Triple(4, 1.0, 1.0)
        )
        fun familyOf(styleId: Int): StrategyFamily = when (styleId) {
            15, 18 -> StrategyFamily.BEAT_MATCHED_HIPHOP
            16, 20 -> StrategyFamily.BEAT_MATCHED_POP
            17, 19 -> StrategyFamily.BEAT_MATCHED_DANCE
            else -> StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE
        }
        for ((styleId, spec) in windows) {
            val (bars, outEndFraction, inEndFraction) = spec
            val style = loaded.byId(styleId)!!
            assertEquals(bars, RecipeBars.forStyle(styleId, loaded, PlannerCore.CORE27))
            val span = bars * 2.0 // 120 BPM: 2 s per 4/4 bar
            val beatSpan = bars * 4L
            val outRamps = ScheduleAdmission.resolveLaneRamps(style, true, 0.0, span, beatSpan)
            val outRate = outRamps.single {
                it.instructionName == "TIME_STRETCHING" && it.parameterId == "ts_rate"
            }
            assertEquals(1.0, outRate.startValue)
            assertEquals(2.0, outRate.endValue)
            assertEquals(Curve.LINEAR, outRate.curve)
            assertEquals(0.0, outRate.startSec, tolerance)
            assertEquals(outEndFraction * span, outRate.endSec, tolerance)

            val inRamps = ScheduleAdmission.resolveLaneRamps(style, false, 0.0, span, beatSpan)
            val inRate = inRamps.single {
                it.instructionName == "TIME_STRETCHING" && it.parameterId == "ts_rate"
            }
            assertEquals(2.0, inRate.startValue)
            assertEquals(1.0, inRate.endValue)
            assertEquals(Curve.LINEAR, inRate.curve)
            assertEquals(0.0, inRate.startSec, tolerance)
            assertEquals(inEndFraction * span, inRate.endSec, tolerance)

            // Style 15/16 finish the tempo ride before the region end; the aligned schedule keeps
            // the post-ramp steps at outExitRate.
            val outgoing = Candidate(0, bars, 0.0, span)
            val incoming = Candidate(0, bars, 0.0, span)
            val song = ScheduleAdmission.SongView(
                downbeatTimes = (0..bars).map { it * 2.0 },
                eventOrdinals = (0..bars).map { (it * 4).toLong() }
            )
            val admission = ScheduleAdmission.scheduleRecipe(
                family = familyOf(styleId),
                style = style,
                outgoing = outgoing,
                incoming = incoming,
                relationshipIndex = 1,
                outgoingSong = song,
                incomingSong = song
            )
            assertEquals(ScheduleAdmission.Outcome.ADMITTED, admission.outcome,
                "style " + styleId + ": " + admission.failure)
            val schedule = admission.schedule!!
            for (step in schedule.outgoing) {
                if (step.songStart >= outRate.endSec - 1e-9) {
                    assertEquals(1.0, step.rate, 1e-6, "style " + styleId + " post-ramp rate")
                }
            }
        }
    }

    @Test
    fun fallbackPlanSeparatesAssetFallbackRegionsFromCatalogDeadAirRegions() {
        val planner = AutoMixPlanner(StyleCatalog.EMPTY)
        val input = PlannerInput(
            outgoing = TransitionInfo(expectedStereoDuration = 200.0),
            incoming = TransitionInfo(expectedStereoDuration = 90.0)
        )
        // DeadAirRegions uses catalog durations (200 s / 90 s): loud sample at 199, then quiet at
        // 200 -> outgoing dead air [199,200]; incoming quiet at 0, loud at 1 -> [1,2].
        val outgoingLoudness = listOf(
            LoudnessSample(-20.0, 199.0),
            LoudnessSample(-40.0, 200.0)
        )
        val incomingLoudness = listOf(
            LoudnessSample(-60.0, 0.0),
            LoudnessSample(-20.0, 1.0)
        )
        // Fallback candidate uses the observed asset durations (180 s / 90 s): [178,180] / [0,2].
        val plan = planner.fallbackPlan(
            input = input,
            leadSeconds = 180.0,
            followSeconds = 90.0,
            outgoingLoudness = outgoingLoudness,
            incomingLoudness = incomingLoudness,
            deadAirLeadSeconds = 200.0,
            deadAirFollowSeconds = 90.0
        )!!
        assertEquals(178.0, plan.regions.outgoing.start, tolerance)
        assertEquals(180.0, plan.regions.outgoing.end, tolerance)
        assertEquals(0.0, plan.regions.incoming.start, tolerance)
        assertEquals(2.0, plan.regions.incoming.end, tolerance)
        val deadAir = plan.deadAir!!
        assertEquals(199.0, deadAir.outgoing.start, tolerance)
        assertEquals(200.0, deadAir.outgoing.end, tolerance)
        assertEquals(1.0, deadAir.incoming.start, tolerance)
        assertEquals(2.0, deadAir.incoming.end, tolerance)

        // Dead air is a pair property: both loudness maps are required.
        val oneSided = planner.fallbackPlan(
            input = input,
            leadSeconds = 180.0,
            followSeconds = 90.0,
            outgoingLoudness = outgoingLoudness,
            incomingLoudness = emptyList()
        )!!
        assertNull(oneSided.deadAir)
        assertNull(oneSided.gaplessGains)
        // ... and a 0.14 s dead-air region still yields gapless ramps (target has no 0.3 s floor).
        val shortDeadAir = planner.fallbackPlan(
            input = input,
            leadSeconds = 180.0,
            followSeconds = 90.0,
            outgoingLoudness = listOf(
                LoudnessSample(-20.0, 179.86),
                LoudnessSample(-60.0, 180.0)
            ),
            incomingLoudness = listOf(LoudnessSample(-20.0, 0.0))
        )!!
        assertNotNull(shortDeadAir.deadAir)
        assertEquals(179.86, shortDeadAir.deadAir!!.outgoing.start, tolerance)
        assertEquals(0.14, shortDeadAir.deadAir!!.outgoing.end - shortDeadAir.deadAir!!.outgoing.start, tolerance)
        assertNotNull(shortDeadAir.gaplessGains)
    }
}
