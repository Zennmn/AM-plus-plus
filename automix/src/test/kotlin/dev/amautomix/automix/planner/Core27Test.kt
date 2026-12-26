package dev.amautomix.automix.planner

import dev.amautomix.automix.bridge.AppleAudioAnalysis
import dev.amautomix.automix.bridge.AppleFlexEvent
import dev.amautomix.automix.bridge.CupertinoAutoMixBridge
import dev.amautomix.automix.bridge.CupertinoAutoMixSource
import dev.amautomix.automix.bridge.CupertinoTrack
import dev.amautomix.automix.bridge.autoMixRateLaneTransitionSec
import dev.amautomix.automix.catalog.StyleCatalog
import dev.amautomix.automix.model.FlexMarker
import dev.amautomix.automix.model.LoudnessSample
import dev.amautomix.automix.model.StableRange
import dev.amautomix.automix.model.TransitionInfo
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class Core27Test {
    private val catalog = checkNotNull(StyleCatalog.loadFromClasspath())

    private fun tree(id: Int) = checkNotNull(GenreTree.build(listOf(34, id), mapOf(id to 34)))

    private fun track(
        genre: Int, bars: Int, sections: Set<Int>, duration: Long = 200_000,
        bar: Double = 2.0, origin: Double = 0.0, levels: List<LoudnessSample> = emptyList(),
    ): CupertinoTrack {
        val events = (0..bars * 4).map { beat ->
            val scale = when {
                beat % 4 != 0 -> 0
                beat / 4 in sections -> 3
                else -> 1
            }
            AppleFlexEvent(origin + beat * bar / 4, scale)
        }
        return CupertinoTrack(
            apple = AppleAudioAnalysis(240 / bar, flexEvents = events, key = "D minor", vocalMapKnown = true),
            durationMs = duration, genreTree = tree(genre), localLoudness = levels,
        )
    }

    @Test
    fun orderedTreeControlsAllFamiliesAndRejectsDisconnectedCycles() {
        assertNull(GenreTree.build(listOf(34, -1), mapOf(-1 to 34)))
        assertNull(GenreTree.build(listOf(34, 14), emptyMap()))
        assertNull(GenreTree.build(listOf(34, 14), mapOf(14 to 99)))
        assertNull(GenreTree.build(listOf(34, 14, 17), mapOf(14 to 17, 17 to 14)))
        val ids = listOf(34, 5, 17, 14, 18)
        val siblings = ids.drop(1).associateWith { 34 }
        val denied = GenreTree.build(ids, siblings)!!
        val descendant = GenreTree.build(ids, siblings + (17 to 5))!!
        assertEquals(5, descendant.mainId)
        assertEquals(setOf(34), descendant.ancestorIds)
        assertEquals(setOf(17), descendant.descendantIds)
        assertEquals(setOf(5, 17, 14, 18), descendant.significantIds)
        for (family in StrategyFamily.entries) assertFalse(StrategyFamily.matches(family, denied, descendant))
        assertTrue(StrategyFamily.matches(StrategyFamily.BEAT_MATCHED_DANCE, descendant, tree(17)))
        assertTrue(StrategyFamily.matches(StrategyFamily.BEAT_MATCHED_HIPHOP, descendant, tree(15)))
        assertTrue(StrategyFamily.matches(StrategyFamily.BEAT_MATCHED_POP, descendant, tree(14)))
        assertFalse(StrategyFamily.matches(StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE, descendant, tree(14)))
        assertTrue(StrategyFamily.matches(StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE, descendant, tree(18)))
        assertTrue(GenreTree.build(listOf(34, 17, 5), mapOf(17 to 34, 5 to 34))!!.allowed)
    }

    @Test
    fun missingTreeSkipsOnlyBeatMatchingAndExplicitOptOutAlwaysWins() {
        val a = track(999, 96, setOf(0, 8, 80, 96))
        val b = track(999, 40, setOf(0, 8, 16))
        fun plan(right: CupertinoTrack) = CupertinoAutoMixBridge.planWithFallback(a, right, catalog)
        val declined = plan(b)!!
        assertEquals(PlannerCore.CORE27, declined.core)
        assertEquals(CupertinoAutoMixSource.FallbackCrossfade, declined.source)
        val offline = b.copy(genreTree = null, genreIds = setOf(14))
        val fallback = plan(offline)!!
        assertEquals(PlannerCore.CORE27, fallback.core)
        assertEquals(CupertinoAutoMixSource.FallbackCrossfade, fallback.source)
        val legacy = CupertinoAutoMixBridge.planWithFallback(a, b, catalog, core = PlannerCore.CORE26)!!
        assertEquals(PlannerCore.CORE26, legacy.core)
        assertEquals(CupertinoAutoMixSource.BeatMatched, legacy.source)
        assertNull(plan(b.copy(supportsSmartTransitions = false)))
        assertNull(plan(b.copy(genreTree = null, supportsSmartTransitions = false)))
        val denied = b.copy(genreTree = tree(5))
        assertNull(plan(denied))
        assertNull(CupertinoAutoMixBridge.fallbackPlan(a, denied, catalog, allowLateStart = true))
        val hipHop = a.copy(genreTree = tree(18))
        val right = b.copy(genreTree = tree(18))
        val blocked = right.copy(apple = right.apple!!.copy(acousticness = 0.85))
        assertEquals(CupertinoAutoMixSource.FallbackCrossfade,
            CupertinoAutoMixBridge.planWithFallback(hipHop, blocked, catalog)!!.source)
        assertEquals(CupertinoAutoMixSource.BeatMatched, CupertinoAutoMixBridge.planWithFallback(hipHop, right, catalog)!!.source)
    }

    @Test
    fun style12UsesTheFullShiftedWindowAndExplicitCore26HonoursItsRateCap() {
        val a = track(14, 76, setOf(2, 74), 173948, 2.244375, 130.42 - 58 * 2.244375)
        fun follow(bars: Int) = track(18, bars, setOf(0, 16), 246587, 1.831875, 8.53 - 4 * 1.831875,
            listOf(LoudnessSample(-9.56861264, 20.0), LoudnessSample(-10.0, 50.0)))
        val decision = CupertinoAutoMixBridge.planWithFallback(a, follow(40), catalog,
            currentOutgoingPositionMs = 118500, maxTempoStretchRatio = 1.18)!!
        assertEquals(12, decision.styleId)
        assertEquals(8530L, decision.plan.incomingStartMs)
        assertEquals(37840L, decision.incomingEndMs)
        assertEquals(19.26571528, decision.score, 1e-7)
        assertNull(CupertinoAutoMixBridge.plan(a, follow(16), catalog, currentOutgoingPositionMs = 118500))
        val capped = CupertinoAutoMixBridge.planWithFallback(a, follow(40),
            catalog, core = PlannerCore.CORE26, maxTempoStretchRatio = 1.18)!!
        assertEquals(PlannerCore.CORE26, capped.core)
        assertTrue(capped.fallback)
    }

    @Test
    fun popUsesShiftedLoudnessAndRejectsQuietOutgoing() {
        fun level(t: Int, db: Int) = LoudnessSample(db.toDouble(), t.toDouble())
        fun lead(bars: Int, db: Int) = track(14, bars, setOf(0, 8, 80, 96),
            levels = listOf(level(184, db), level(186, db), level(188, -14), level(190, -14), level(192, -14), level(196, -14)))
        val b = track(14, 40, setOf(0, 8), levels = listOf(level(10, -8), level(20, -10)))
        fun plan(a: CupertinoTrack) = CupertinoAutoMixBridge.plan(a, b, catalog, currentOutgoingPositionMs = 171500)
        val p16 = plan(lead(96, -14))!!
        assertEquals(16, p16.styleId)
        assertEquals(12000L, p16.plan.incomingStartMs)
        assertEquals(40.172, p16.score, 1e-9)
        assertNull(plan(lead(96, -17)))
        val p20 = plan(lead(98, -17))!!
        assertEquals(20, p20.styleId)
        assertEquals(10000L, p20.plan.incomingStartMs)
        assertEquals(40.178, p20.score, 1e-9)
    }

    @Test
    fun partialHipHopAlignsTheIncomingEndAndExposesTheActualTrigger() {
        val a = track(18, 96, setOf(0, 8, 80, 96))
        val b = track(18, 40, setOf(3), levels = listOf(LoudnessSample(-8.0, 2.0), LoudnessSample(-10.0, 8.0)))
        val decision = CupertinoAutoMixBridge.plan(a, b, catalog, currentOutgoingPositionMs = 171500)!!
        assertEquals(18, decision.styleId)
        assertTrue(decision.createStereoDsp(48000, outgoing = true) != null)
        assertEquals(60.186, decision.score, 1e-9)
        val plan = decision.plan
        assertEquals(2.0, plan.incomingDelaySec, 1e-9)
        assertEquals(186.0, plan.incomingTriggerSongSec, 1e-9)
        assertEquals(8000L, plan.durationMs)
        assertEquals(6000L, plan.incomingSpanMs)
        assertEquals(8.0, plan.incomingRateLane!!.steps.last().transitionEndSec, 1e-9)
        assertEquals(8.0, plan.outgoingRateLane!!.steps.last().transitionEndSec, 1e-9)
        assertTrue(plan.incomingRateLane.steps.all { kotlin.math.abs(it.rate - 1f) < 1e-6 })
    }

    @Test
    fun shorterIncomingWithTempoChangeEntersOnTheOutgoingRateCurve() {
        val a = track(18, 96, setOf(0, 8, 80, 96))
        val b = track(18, 40, setOf(3), bar = 1.8)
        val plan = CupertinoAutoMixBridge.plan(a, b, catalog, currentOutgoingPositionMs = 171500)!!.plan
        val first = plan.incomingRateLane!!.steps.first()
        val last = plan.outgoingRateLane!!.steps.last()
        assertEquals(0.9f, first.rate, 0.01f)
        assertEquals(1f / 0.9f, last.rate, 0.01f)
        assertTrue(first.transitionStartSec > 0.0)
        val trigger = plan.incomingTriggerSongSec
        assertTrue(trigger > 184.0 + plan.incomingDelaySec)
        val preRoll = plan.incomingDelaySec - 0.1
        assertEquals(preRoll, autoMixRateLaneTransitionSec(plan.outgoingRateLane,
            plan.outgoingSongAtTransitionSec(preRoll))!!, 1e-9)
        assertEquals(183.95, plan.outgoingSongAtTransitionSec(-0.05), 1e-9)
        assertEquals(first.transitionStartSec,
            autoMixRateLaneTransitionSec(plan.outgoingRateLane, trigger)!!, 1e-9)
        assertEquals(last.transitionEndSec, plan.incomingRateLane.steps.last().transitionEndSec, 1e-9)
    }

    @Test
    fun smartUsesTailSlopeAndAcceptsOnlyRisingIncomingTrends() {
        val a = track(999, 60, setOf(0, 8, 16, 24, 32, 40, 48, 56), 120000,
            levels = List(6000) { i -> LoudnessSample(if (i < 5800) -20.0 else -60.0, i * 0.02) })
        val b = track(999, 45, setOf(0, 8, 16, 24, 32, 40), 90000,
            levels = List(4500) { i -> LoudnessSample(if (i == 0) -28.0 else -10.0, i * 0.02) })
        fun plan(follow: CupertinoTrack) = CupertinoAutoMixBridge.planWithFallback(
            a, follow, catalog, currentOutgoingPositionMs = 0,
        )!!
        val smart = plan(b)
        val offline = plan(b.copy(genreTree = null))
        assertEquals(PlannerCore.CORE27, offline.core)
        assertEquals(CupertinoAutoMixSource.Smart, offline.source)
        assertEquals(smart.styleId, offline.styleId)
        assertEquals(PlannerCore.CORE27, smart.core)
        assertEquals(CupertinoAutoMixSource.Smart, smart.source)
        assertEquals(44, smart.styleId)
        assertEquals(10.115, smart.score, 1e-9)
        assertNull(smart.createStereoDsp(44100, outgoing = true))
        val flat = b.copy(localLoudness = b.localLoudness!!.map { it.copy(value = -20.0) })
        assertTrue(plan(flat).fallback)
    }

    @Test
    fun equalWeightsTieBreakByStyleAndTonalityBitsAreIndependent() {
        data class Item(override val styleId: Int, override val score: Double) : WeightedCandidate
        val low = Item(8, 1.0009)
        val high = Item(17, 1.0009)
        assertEquals(low, Selector.select(999, listOf(high, low)))
        assertEquals(high, Selector.select(1000, listOf(low, high)))
        val a = AppleAudioAnalysis(120.0, key = "D minor")
        assertEquals(1, CupertinoAutoMixBridge.tonalityBits(a, a.copy(key = "A minor")))
        assertEquals(3, CupertinoAutoMixBridge.tonalityBits(a, a))
        assertEquals(0, CupertinoAutoMixBridge.tonalityBits(a, a.copy(key = null, melodicness = 0.1)))
        val scorer = Scorer(core = PlannerCore.CORE27)
        assertEquals(0.0, scorer.score(17, false, 0.8, 0.16, 1))
        assertEquals(60.160, scorer.score(17, false, 0.8, 160.0, 2), 1e-9)
        assertEquals(0.0, scorer.score(9, false, 1.0, 0.0, 2))
    }

    @Test
    fun impliedDownbeatExtendsOnlyTheFinalStableRangeInsideDuration() {
        fun song(n: Int) = TransitionInfo(
            flexEvents = (0 until n).map { FlexMarker(it * 0.5, if (it % 4 == 0) 1 else 0) },
            beatStabilityMap = listOf(StableRange(0.0, 2.0)), expectedStereoDuration = 5.0,
        )
        val appended = song(8).withImpliedDownbeat()
        assertEquals(4.0, appended.flexEvents.last().time)
        assertEquals(4.0, appended.beatStabilityMap.single().endTime)
        val promoted = song(10).copy(flexEvents = song(10).flexEvents.mapIndexed { i, v -> if (i == 8) v.copy(scale = 0) else v })
        assertEquals(1, promoted.withImpliedDownbeat().flexEvents[8].scale)
        assertEquals(8, song(8).copy(expectedStereoDuration = 3.9).withImpliedDownbeat().flexEvents.size)
    }
}
