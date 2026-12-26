package dev.amautomix.automix.native

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/*
 * Oracle tests for NativeTempoMath.
 *
 * Values come from the native reference and its probe harnesses:
 *  - apple-schedule/tempo_relationship.c (the port target)
 *  - apple-schedule/smoke.c (native smoke assertions)
 *  - /tmp/tempo_oracle.c, /tmp/scaled_probe.c, /tmp/candidate_probe.c (C oracle runs against
 *    the reference object on 2026-12-23; outputs recorded below)
 *  - the lead's 120 s / 120 BPM candidate-range oracle: outgoing [24..40]...[44..60] and
 *    incoming [0..8], [0..16].
 */

private const val LAST_BAR = 60

/**
 * 120 s song at 120 BPM: 2 s per 4/4 bar, 61 downbeats (bars 0..60), beat points at 0.5 s.
 * Downbeat event ordinals are full event ordinals 4 * bar, matching candidate_probe.c.
 */
private fun songDownbeat(bar: Int): NativeDownbeat = NativeDownbeat(
    beat = NativeBeatPoint(ordinal = 4L * bar, seconds = 2.0 * bar),
    barIndex = bar.toLong(),
)

private fun songDownbeats(): List<NativeDownbeat> = (0..LAST_BAR).map(::songDownbeat)

private fun songBeats(): List<NativeBeatPoint> = (0..4 * LAST_BAR).map { ordinal ->
    NativeBeatPoint(ordinal = ordinal.toLong(), seconds = ordinal * 0.5)
}

private fun fullTrackStableRange(): List<NativeStableBeatRange> =
    listOf(NativeStableBeatRange(first = songDownbeat(0), lastBarIndex = LAST_BAR.toLong()))

/** Section boundaries every 8 bars: bars 0, 8, ..., 56 (candidate_probe.c). */
private fun songSections(): List<NativeDownbeat> = (0..56 step 8).map(::songDownbeat)

class NativeTempoRelationshipTest {
    @Test
    fun tightAndExpanded120to90AreIncompatible() {
        // ln(90 / 120) = 0.287682... is just above the expanded 0.287 threshold.
        assertEquals(NativeTempo.INCOMPATIBLE, tempoRelationship(120.0, false, 90.0, false, expanded = false))
        assertEquals(NativeTempo.INCOMPATIBLE, tempoRelationship(120.0, false, 90.0, false, expanded = true))
    }

    @Test
    fun oracleTagTableForBpmOperands() {
        // tempo_oracle.c: 120/120=1, 120/60=2, 120/142 tight=252 expanded=129,
        // 120/100 tight=252 expanded=129, 120/112 tight=129 expanded=129.
        assertEquals(1, tempoRelationship(120.0, false, 120.0, false, expanded = false))
        assertEquals(1, tempoRelationship(120.0, false, 120.0, false, expanded = true))
        assertEquals(2, tempoRelationship(120.0, false, 60.0, false, expanded = false))
        assertEquals(2, tempoRelationship(120.0, false, 60.0, false, expanded = true))
        assertEquals(252, tempoRelationship(120.0, false, 142.0, false, expanded = false))
        assertEquals(129, tempoRelationship(120.0, false, 142.0, false, expanded = true))
        assertEquals(252, tempoRelationship(120.0, false, 100.0, false, expanded = false))
        assertEquals(129, tempoRelationship(120.0, false, 100.0, false, expanded = true))
        assertEquals(129, tempoRelationship(120.0, false, 112.0, false, expanded = false))
        assertEquals(129, tempoRelationship(120.0, false, 112.0, false, expanded = true))
    }

    @Test
    fun nearestMultiplierOracle() {
        // tempo_oracle.c: nearest 120/60=2, 120/90=1, 120/142=1.
        assertEquals(2, nearestTempoMultiplier(120.0, 60.0))
        assertEquals(1, nearestTempoMultiplier(120.0, 90.0))
        assertEquals(1, nearestTempoMultiplier(120.0, 142.0))
        assertEquals(1, nearestTempoMultiplier(120.0, 120.0))
        assertEquals(0, nearestTempoMultiplier(120.0, 240.0))
    }

    @Test
    fun nearestMultiplierTieKeepsFirstTag() {
        // With an injected identity log, 120 vs 160 gives equal distances for HALF (80) and
        // SAME (160). C replaces the best only on a strictly smaller distance, so HALF wins.
        assertEquals(0, nearestTempoMultiplier(120.0, 160.0, naturalLog = { it }))
    }

    @Test
    fun periodInputsAndMixedUnits() {
        // tempo_oracle.c period row: (0.5per,0.25per)=0; (120,0.5per)=1; (0.5per,120)=1;
        // (120,0.25per)=0; (120,0.55per) tight=129 expanded=129.
        assertEquals(0, tempoRelationship(0.5, true, 0.25, true, expanded = false))
        assertEquals(1, tempoRelationship(120.0, false, 0.5, true, expanded = false))
        assertEquals(1, tempoRelationship(0.5, true, 120.0, false, expanded = false))
        assertEquals(0, tempoRelationship(120.0, false, 0.25, true, expanded = false))
        assertEquals(129, tempoRelationship(120.0, false, 0.55, true, expanded = false))
        assertEquals(129, tempoRelationship(120.0, false, 0.55, true, expanded = true))
    }

    @Test
    fun smokeFixtureValues() {
        // smoke.c lines 244-249.
        assertEquals(0, tempoRelationship(120.0, false, 240.0, false, expanded = false))
        assertEquals(2, tempoRelationship(120.0, false, 1.0, true, expanded = false))
        assertEquals(1, tempoRelationship(0.5, true, 120.0, false, expanded = false))
        assertEquals(252, tempoRelationship(120.0, false, 145.0, false, expanded = false))
        assertEquals(129, tempoRelationship(120.0, false, 145.0, false, expanded = true))
    }

    @Test
    fun invalidOperandsAndNullLogAreIncompatible() {
        assertEquals(252, tempoRelationship(0.0, false, 120.0, false, expanded = false))
        assertEquals(252, tempoRelationship(120.0, false, 0.0, false, expanded = false))
        assertEquals(252, tempoRelationship(-120.0, false, 120.0, false, expanded = false))
        assertEquals(252, tempoRelationship(120.0, false, Double.NaN, false, expanded = false))
        assertEquals(252, tempoRelationship(Double.POSITIVE_INFINITY, false, 120.0, false, expanded = false))
        assertEquals(252, tempoRelationship(120.0, false, 120.0, false, false, naturalLog = null))
        // nearest_tempo_multiplier also returns 0xFC before its nearest-only early return
        // when an operand is invalid.
        assertEquals(252, nearestTempoMultiplier(120.0, 0.0))
        assertEquals(252, nearestTempoMultiplier(120.0, Double.NaN))
        assertEquals(252, nearestTempoMultiplier(-1.0, 120.0))
        assertEquals(252, nearestTempoMultiplier(120.0, 120.0, naturalLog = null))
    }
}

class NativeCandidateBarsTest {
    @Test
    fun candidateBarsMatchesNativeOracle() {
        // tempo_oracle.c bars(8,8,1): ratio=1, match8=1, bar_count=8, bar_score unset.
        val same = candidateBars(8L, 8L, 1)
        assertEquals(1.0, same.scaledRatio, 0.0)
        assertTrue(same.hasRatio)
        assertTrue(same.matchingEightBars)
        assertEquals(8.0, same.barCount, 0.0)
        assertTrue(same.hasBarCount)
        assertFalse(same.hasBarScore)
        assertEquals(0.0, same.barScore, 0.0)

        // bars(8,16,0): 16 / 2 = 8, ratio 1.0, matching.
        val half = candidateBars(8L, 16L, 0)
        assertEquals(1.0, half.scaledRatio, 0.0)
        assertEquals(8.0, half.barCount, 0.0)
        assertTrue(half.matchingEightBars)

        // bars(8,8,2): 8 * 2 = 16, ratio 2.0, matching.
        val doubled = candidateBars(8L, 8L, 2)
        assertEquals(2.0, doubled.scaledRatio, 0.0)
        assertEquals(16.0, doubled.barCount, 0.0)
        assertTrue(doubled.matchingEightBars)

        // bars(8,4,0): 4 / 2 = 2, ratio 0.25, not matching.
        val quarter = candidateBars(8L, 4L, 0)
        assertEquals(0.25, quarter.scaledRatio, 0.0)
        assertEquals(2.0, quarter.barCount, 0.0)
        assertFalse(quarter.matchingEightBars)

        // bars(8,7,0): 7 / 2 = 3 (integer division), ratio 0.375, not matching.
        val truncating = candidateBars(8L, 7L, 0)
        assertEquals(0.375, truncating.scaledRatio, 0.0)
        assertEquals(3.0, truncating.barCount, 0.0)
        assertFalse(truncating.matchingEightBars)
    }

    @Test
    fun flexibleBarCountAndRatioFlagsMatchC() {
        // bars(0,8,1): no ratio (outgoing 0), but the raw incoming bar count is still set.
        val zeroOutgoing = candidateBars(0L, 8L, 1)
        assertFalse(zeroOutgoing.hasRatio)
        assertEquals(0.0, zeroOutgoing.scaledRatio, 0.0)
        assertEquals(8.0, zeroOutgoing.barCount, 0.0)
        assertTrue(zeroOutgoing.hasBarCount)
        assertFalse(zeroOutgoing.matchingEightBars)

        // smoke.c bars(8,1,HALF): 1 / 2 = 0; no ratio, not matching, zero count supplied.
        val zeroIncoming = candidateBars(8L, 1L, 0)
        assertFalse(zeroIncoming.hasRatio)
        assertEquals(0.0, zeroIncoming.barCount, 0.0)
        assertTrue(zeroIncoming.hasBarCount)
        assertFalse(zeroIncoming.matchingEightBars)

        // smoke.c bars(8,17,HALF): 17 / 2 = 8, ratio 1.0, eight-bar match.
        val smokeHalf = candidateBars(8L, 17L, 0)
        assertTrue(smokeHalf.hasRatio)
        assertEquals(1.0, smokeHalf.scaledRatio, 0.0)
        assertEquals(8.0, smokeHalf.barCount, 0.0)
        assertTrue(smokeHalf.matchingEightBars)

        // smoke.c bars(7,7,SAME): ratio 1.0 but not an eight-bar match.
        val smokeSeven = candidateBars(7L, 7L, 1)
        assertTrue(smokeSeven.hasRatio)
        assertEquals(1.0, smokeSeven.scaledRatio, 0.0)
        assertFalse(smokeSeven.matchingEightBars)

        // smoke.c bars(8,5,DOUBLE): 5 * 2 = 10, ratio 1.25, matching.
        val smokeDouble = candidateBars(8L, 5L, 2)
        assertTrue(smokeDouble.hasRatio)
        assertEquals(1.25, smokeDouble.scaledRatio, 0.0)
        assertEquals(10.0, smokeDouble.barCount, 0.0)
        assertTrue(smokeDouble.matchingEightBars)
    }

    @Test
    fun invalidRelationshipsAndOverflowReturnAllZeroResult() {
        assertEquals(NativeBarCompatibility(), candidateBars(8L, 8L, 3))
        assertEquals(NativeBarCompatibility(), candidateBars(8L, 8L, -1))
        assertEquals(NativeBarCompatibility(), candidateBars(-1L, 8L, 1))
        assertEquals(NativeBarCompatibility(), candidateBars(8L, -1L, 1))
        // DOUBLE rejects incoming > LLONG_MAX / 2 instead of overflowing.
        assertEquals(NativeBarCompatibility(), candidateBars(8L, Long.MAX_VALUE / 2L + 1L, 2))
        // The largest accepted value doubles to Long.MAX_VALUE - 1.
        val largest = candidateBars(8L, Long.MAX_VALUE / 2L, 2)
        assertEquals((Long.MAX_VALUE - 1L).toDouble(), largest.barCount, 0.0)
    }
}

class NativeCandidateRangeTest {
    @Test
    fun outgoingEndDownbeatsUsePhraseGridAndEarliestLimit() {
        // candidate_probe.c: earliest=75.0, phrase bar 0 -> ends at bars 40,44,48,52,56,60.
        val ends = outgoingEndDownbeats(
            firstPhraseBar = 0L,
            downbeats = songDownbeats(),
            earliest = 75.0,
        )!!
        assertEquals(listOf(40L, 44L, 48L, 52L, 56L, 60L), ends.map { it.barIndex })
        assertEquals(listOf(80.0, 88.0, 96.0, 104.0, 112.0, 120.0), ends.map { it.beat.seconds })
        assertEquals(listOf(160L, 176L, 192L, 208L, 224L, 240L), ends.map { it.beat.ordinal })
    }

    @Test
    fun outgoingEndDownbeatsFollowPhrasePhase() {
        // Phrase bar 1: bars > 1 on the same 4-bar phase, time >= 75 s. Bar 37 is at 74 s.
        val ends = outgoingEndDownbeats(1L, songDownbeats(), earliest = 75.0)!!
        assertEquals(listOf(41L, 45L, 49L, 53L, 57L), ends.map { it.barIndex })
    }

    @Test
    fun outgoingEndDownbeatsEarliestIsInclusiveAndCapacityFails() {
        val atLimit = outgoingEndDownbeats(0L, songDownbeats(), earliest = 80.0)!!
        assertEquals(6, atLimit.size) // bar 40 is exactly at 80.0 s
        val justAfter = outgoingEndDownbeats(0L, songDownbeats(), earliest = 80.0001)!!
        assertEquals(listOf(44L, 48L, 52L, 56L, 60L), justAfter.map { it.barIndex })
        assertNull(outgoingEndDownbeats(0L, songDownbeats(), earliest = 80.0, capacity = 5))
        assertEquals(6, outgoingEndDownbeats(0L, songDownbeats(), earliest = 80.0, capacity = 6)!!.size)
        // A null phrase pointer or a phrase bar absent from the grid succeeds with no ends.
        assertTrue(outgoingEndDownbeats(null, songDownbeats(), earliest = 0.0)!!.isEmpty())
        assertTrue(outgoingEndDownbeats(61L, songDownbeats(), earliest = 0.0)!!.isEmpty())
    }

    @Test
    fun incomingEndDownbeatsStopAt45SecondsAndDropFirstSection() {
        // candidate_probe.c: latest=45.0, minimum_bars=16. Bar 24 is at 48 s and filtered;
        // bar 0 is the first surviving section and is dropped (< 16) -> bars 8 and 16.
        val ends = incomingEndDownbeats(songSections(), latest = 45.0, minimumBars = 16L)!!
        assertEquals(listOf(8L, 16L), ends.map { it.barIndex })
        assertEquals(listOf(16.0, 32.0), ends.map { it.beat.seconds })
        assertEquals(listOf(32L, 64L), ends.map { it.beat.ordinal })
    }

    @Test
    fun incomingEndDownbeatsLatestIsInclusiveAndOnlyFirstSectionIsChecked() {
        // Bar 24 is exactly 48 s -> included at latest=48.0.
        val inclusive = incomingEndDownbeats(songSections(), latest = 48.0, minimumBars = 16L)!!
        assertEquals(listOf(8L, 16L, 24L), inclusive.map { it.barIndex })
        // minimumBars=0 keeps bar 0.
        val keepFirst = incomingEndDownbeats(songSections(), latest = 45.0, minimumBars = 0L)!!
        assertEquals(listOf(0L, 8L, 16L), keepFirst.map { it.barIndex })
        // Only the first surviving section is checked against minimumBars; bar 6 survives
        // even though it is below 8.
        val sections = listOf(4, 6, 8, 10).map(::songDownbeat)
        val quirk = incomingEndDownbeats(sections, latest = 100.0, minimumBars = 8L)!!
        assertEquals(listOf(6L, 8L, 10L), quirk.map { it.barIndex })
        assertTrue(incomingEndDownbeats(songSections(), latest = -1.0, minimumBars = 16L)!!.isEmpty())
        assertNull(incomingEndDownbeats(songSections(), latest = 45.0, minimumBars = 16L, capacity = 1))
    }

    @Test
    fun nominalRangeUsesLookbackThresholdOnBarOrdinals() {
        val end = songDownbeat(40)
        val nominal = candidateNominalRange(end, 16L, songDownbeats())!!
        assertEquals(24L, nominal.start.barIndex)
        assertEquals(40L, nominal.end.barIndex)
        assertEquals(48.0, nominal.start.beat.seconds, 0.0)
        // Lookback longer than the track starts at bar 0.
        assertEquals(0L, candidateNominalRange(end, 100L, songDownbeats())!!.start.barIndex)
        // Zero lookback keeps the end as the start.
        val zero = candidateNominalRange(end, 0L, songDownbeats())!!
        assertEquals(40L, zero.start.barIndex)
        assertEquals(40L, zero.end.barIndex)
        // Negative bar or lookback -> native failure.
        assertNull(candidateNominalRange(NativeDownbeat(NativeBeatPoint(0L, 0.0), -1L), 16L, songDownbeats()))
        assertNull(candidateNominalRange(end, -1L, songDownbeats()))
        // No downbeat at or above the threshold -> the start stays the end.
        val noMatch = candidateNominalRange(end, 16L, emptyList())!!
        assertEquals(40L, noMatch.start.barIndex)
        assertEquals(40L, noMatch.end.barIndex)
    }

    @Test
    fun intervalsStableUsesInclusiveOrdinalsMeanAndTolerance() {
        val region = NativeTimeRange(2.0, 6.0) // bars 1..3, ordinals 4..12
        assertTrue(candidateIntervalsStable(region, 4L, 12L, songBeats()))
        // Beat 11 shifted by 0.02 s: both adjacent periods deviate by 0.02 <= 0.031.
        val near = songBeats().map { if (it.ordinal == 11L) it.copy(seconds = it.seconds + 0.02) else it }
        assertTrue(candidateIntervalsStable(region, 4L, 12L, near))
        // Beat 11 shifted by 0.04 s: both adjacent periods deviate by 0.04 > 0.031.
        val far = songBeats().map { if (it.ordinal == 11L) it.copy(seconds = it.seconds + 0.04) else it }
        assertFalse(candidateIntervalsStable(region, 4L, 12L, far))
        // Invalid bounds or region return false.
        assertFalse(candidateIntervalsStable(region, 12L, 12L, songBeats()))
        assertFalse(candidateIntervalsStable(region, -1L, 12L, songBeats()))
        assertFalse(candidateIntervalsStable(NativeTimeRange(6.0, 6.0), 4L, 12L, songBeats()))
        // Fewer than two beats in range is accepted (the C loop never fails).
        assertTrue(candidateIntervalsStable(region, 4L, 12L, emptyList()))
    }

    @Test
    fun stableSuffixMatchesNativeSmokeFixture() {
        val downbeats = listOf(
            NativeDownbeat(NativeBeatPoint(0L, 0.0), 0L),
            NativeDownbeat(NativeBeatPoint(4L, 2.0), 1L),
            NativeDownbeat(NativeBeatPoint(8L, 4.0), 2L),
            NativeDownbeat(NativeBeatPoint(12L, 6.0), 3L),
        )
        val stable = listOf(NativeStableBeatRange(downbeats[1], 3L))
        val beats = (0..12).map { i -> NativeBeatPoint(i.toLong(), i * 0.5) }
        val nominal = candidateNominalRange(downbeats[3], 3L, downbeats)!!
        assertEquals(0L, nominal.start.barIndex)
        val suffix = candidateStableSuffix(nominal, stable, beats)!!
        assertEquals(1L, suffix.start.barIndex) // pulled forward to the stable range's first downbeat
        assertEquals(3L, suffix.end.barIndex)
        assertEquals(4L, suffix.start.beat.ordinal)
        assertEquals(12L, suffix.end.beat.ordinal)

        // No stable range contains the end -> null.
        assertNull(candidateStableSuffix(nominal, listOf(NativeStableBeatRange(downbeats[1], 2L)), beats))

        // Start stays nominal when the stable range begins before the nominal start.
        val shortNominal = candidateNominalRange(downbeats[3], 1L, downbeats)!!
        assertEquals(2L, shortNominal.start.barIndex)
        assertEquals(2L, candidateStableSuffix(shortNominal, stable, beats)!!.start.barIndex)

        // The first matching range decides: its interval failure returns null rather than
        // trying a later range that could have passed.
        val perturbed = beats.map { if (it.ordinal == 5L) it.copy(seconds = it.seconds + 0.04) else it }
        val ranges = listOf(
            NativeStableBeatRange(downbeats[1], 3L),
            NativeStableBeatRange(downbeats[2], 3L),
        )
        // Beat ordinal 5 is inside [4..12] (first range) but outside [8..12] (second).
        assertNull(candidateStableSuffix(nominal, ranges, perturbed))
    }

    @Test
    fun buildCandidateRangesMatchesNativeSmokeFixture() {
        val downbeats = listOf(
            NativeDownbeat(NativeBeatPoint(0L, 0.0), 0L),
            NativeDownbeat(NativeBeatPoint(4L, 2.0), 1L),
            NativeDownbeat(NativeBeatPoint(8L, 4.0), 2L),
            NativeDownbeat(NativeBeatPoint(12L, 6.0), 3L),
        )
        val stable = listOf(NativeStableBeatRange(downbeats[1], 3L))
        val beats = (0..12).map { i -> NativeBeatPoint(i.toLong(), i * 0.5) }
        val ends = listOf(downbeats[3], downbeats[0], downbeats[2])

        val candidates = buildCandidateRanges(ends, 3L, downbeats, stable, beats)!!
        assertEquals(2, candidates.size)
        assertEquals(4L, candidates[0].start.beat.ordinal)
        assertEquals(12L, candidates[0].end.beat.ordinal)
        assertEquals(8L, candidates[1].end.beat.ordinal)
        // End bar 0 is outside the stable range and is skipped; both survivors start at bar 1.
        assertEquals(listOf(1L, 1L), candidates.map { it.start.barIndex })

        // Capacity overflow returns null (smoke.c passes capacity 1).
        assertNull(buildCandidateRanges(ends, 3L, downbeats, stable, beats, capacity = 1))

        // Perturb beat 11: the first window fails, the second (ordinals 4..8) survives.
        val perturbed = beats.map { if (it.ordinal == 11L) it.copy(seconds = it.seconds + 0.1) else it }
        val survivors = buildCandidateRanges(ends, 3L, downbeats, stable, perturbed)!!
        assertEquals(1, survivors.size)
        assertEquals(2L, survivors[0].end.barIndex)

        // Negative lookback fails; a negative end bar aborts the whole build.
        assertNull(buildCandidateRanges(ends, -1L, downbeats, stable, beats))
        val aborted = buildCandidateRanges(
            listOf(downbeats[2], NativeDownbeat(NativeBeatPoint(0L, 0.0), -1L)),
            3L,
            downbeats,
            stable,
            beats,
        )
        assertNull(aborted)
        assertTrue(buildCandidateRanges(emptyList(), 3L, downbeats, stable, beats)!!.isEmpty())
    }

    @Test
    fun candidateRangesFor120SecondsAt120BpmMatchOracle() {
        val downbeats = songDownbeats()
        val beats = songBeats()
        val stable = fullTrackStableRange()

        // Outgoing: earliest 75.0 s, phrase bar 0, lookback 16 -> six 16-bar windows.
        val outgoingEnds = outgoingEndDownbeats(
            firstPhraseBar = 0L,
            downbeats = downbeats,
            earliest = 75.0,
        )!!
        val outgoing = buildCandidateRanges(outgoingEnds, 16L, downbeats, stable, beats)!!
        assertEquals(
            listOf(24L to 40L, 28L to 44L, 32L to 48L, 36L to 52L, 40L to 56L, 44L to 60L),
            outgoing.map { it.start.barIndex to it.end.barIndex },
        )
        assertEquals(
            listOf(96L to 160L, 112L to 176L, 128L to 192L, 144L to 208L, 160L to 224L, 176L to 240L),
            outgoing.map { it.start.beat.ordinal to it.end.beat.ordinal },
        )

        // Incoming: latest 45.0 s, sections every 8 bars, minimumBars 16 -> [0..8], [0..16].
        val incomingEnds = incomingEndDownbeats(
            sections = songSections(),
            latest = 45.0,
            minimumBars = 16L,
        )!!
        val incoming = buildCandidateRanges(incomingEnds, 16L, downbeats, stable, beats)!!
        assertEquals(
            listOf(0L to 8L, 0L to 16L),
            incoming.map { it.start.barIndex to it.end.barIndex },
        )
        assertEquals(
            listOf(0L to 32L, 0L to 64L),
            incoming.map { it.start.beat.ordinal to it.end.beat.ordinal },
        )
    }

    @Test
    fun scaledIncomingBoundaryMatchesNativeProbe() {
        val boundaries = listOf(4L, 8L, 12L, 16L, 20L, 24L)
        // scaled_probe.c: rel=0 end=20 span=8 avail=100 -> target 4 -> index 0.
        assertEquals(0, scaledIncomingBoundary(0, 20L, 8L, 100L, boundaries))
        // rel=0 end=10 span=8 avail=6 -> doubled span 16 clamps to 6, target 4 -> index 0.
        assertEquals(0, scaledIncomingBoundary(0, 10L, 8L, 6L, boundaries))
        // rel=0 end=20 span=8 avail=0 -> scaled 0, target 20 -> index 4.
        assertEquals(4, scaledIncomingBoundary(0, 20L, 8L, 0L, boundaries))
        // rel=2 end=20 span=7 -> integer-halved span 3, target 17 -> not present.
        assertNull(scaledIncomingBoundary(2, 20L, 7L, 100L, boundaries))
        // rel=1 (SAME) and other relationships are rejected.
        assertNull(scaledIncomingBoundary(1, 20L, 7L, 100L, boundaries))
        assertNull(scaledIncomingBoundary(3, 20L, 7L, 100L, boundaries))
        // HALF requires non-negative available and rejects a doubling overflow.
        assertNull(scaledIncomingBoundary(0, 20L, 8L, -1L, boundaries))
        assertNull(scaledIncomingBoundary(0, 20L, Long.MAX_VALUE / 2L + 1L, Long.MAX_VALUE, boundaries))
        // DOUBLE ignores available and finds the exact target; first duplicate wins.
        val withTarget = listOf(4L, 17L, 17L, 20L)
        assertEquals(1, scaledIncomingBoundary(2, 20L, 7L, -1L, withTarget))
        // Invalid end/span operands.
        assertNull(scaledIncomingBoundary(0, -1L, 8L, 100L, boundaries))
        assertNull(scaledIncomingBoundary(0, 20L, -1L, 100L, boundaries))
        assertNull(scaledIncomingBoundary(0, 20L, 8L, 100L, emptyList()))
    }

    @Test
    fun candidateMeanBpmMatchesNativeOracle() {
        // tempo_oracle.c spans {0,2,4}, {2,3,4}: 120 and 240 BPM -> mean 180.
        assertEquals(
            180.0,
            candidateMeanBpm(
                listOf(
                    NativeBeatSpan(0.0, 2.0, 4L),
                    NativeBeatSpan(2.0, 3.0, 4L),
                ),
            )!!,
            1e-12,
        )
        // smoke.c spans {64,66,4}, {80,84,3}: 120 and 45 BPM -> mean 82.5.
        assertEquals(
            82.5,
            candidateMeanBpm(
                listOf(
                    NativeBeatSpan(64.0, 66.0, 4L),
                    NativeBeatSpan(80.0, 84.0, 3L),
                ),
            )!!,
            1e-12,
        )
        assertEquals(120.0, candidateMeanBpm(listOf(NativeBeatSpan(0.0, 2.0, 4L)))!!, 1e-12)
        // Empty, zero elapsed, non-positive intervals, non-finite elapsed -> null.
        assertNull(candidateMeanBpm(emptyList()))
        assertNull(candidateMeanBpm(listOf(NativeBeatSpan(2.0, 2.0, 4L))))
        assertNull(candidateMeanBpm(listOf(NativeBeatSpan(0.0, 2.0, 0L))))
        assertNull(candidateMeanBpm(listOf(NativeBeatSpan(0.0, Double.POSITIVE_INFINITY, 4L))))
        assertNull(candidateMeanBpm(listOf(NativeBeatSpan(0.0, 2.0, 4L), NativeBeatSpan(3.0, 2.0, 4L))))
    }
}

class NativeStyleScoreTest {
    private val eightBars = NativeBarCompatibility(barCount = 8.0, hasBarCount = true)

    @Test
    fun candidateScoreMatchesNativeOracle() {
        // smoke.c: 10 * 1.0 * 0.75 = 7.5, plus 5.0 * 0.001 = 7.505.
        assertEquals(7.505, candidateScore(5.0, 10.0, doubleArrayOf(1.0, 0.75)), 1e-12)
        // A zero factor makes the product zero, so the overlap bonus is not added.
        assertEquals(0.0, candidateScore(5.0, 10.0, doubleArrayOf(1.0, 0.75, 0.0)), 0.0)
        // No factors: 1.0 + 2.0 * 0.001.
        assertEquals(1.002, candidateScore(2.0, 1.0, doubleArrayOf()), 1e-12)
        // Negative products are returned unchanged (no overlap bonus).
        assertEquals(-1.0, candidateScore(5.0, -1.0, doubleArrayOf(1.0)), 0.0)
        assertEquals(10.0, candidateScore(0.0, 10.0, doubleArrayOf()), 0.0)
    }

    @Test
    fun style8ScoreMatchesNativeOracle() {
        // tempo_oracle.c: bar_count=8 base is 10.
        assertEquals(10.0, style8Score(0.0, 1, false, eightBars, 0.0, false), 1e-12)
        // vocals + loudness 0.5 + overlap 2.5: 10 * 0.75 * (8/8) * 0.5 + 0.0025 = 3.7525.
        assertEquals(3.7525, style8Score(2.5, 128, true, eightBars, 0.5, true), 1e-12)
        // bar_score takes precedence over bar_count; ratio is the last fallback.
        assertEquals(
            7.5,
            style8Score(0.0, 1, false, NativeBarCompatibility(barScore = 0.75, hasBarScore = true), 0.0, false),
            1e-12,
        )
        assertEquals(
            5.0,
            style8Score(0.0, 1, false, NativeBarCompatibility(scaledRatio = 0.5, hasRatio = true), 0.0, false),
            1e-12,
        )
        assertEquals(
            7.5,
            style8Score(
                0.0,
                1,
                false,
                NativeBarCompatibility(
                    barCount = 4.0,
                    hasBarCount = true,
                    barScore = 0.75,
                    hasBarScore = true,
                ),
                0.0,
                false,
            ),
            1e-12,
        )
        // A supplied zero bar count blocks the ratio fallback and yields a zero product.
        val zeroCount = NativeBarCompatibility(
            barCount = 0.0,
            hasBarCount = true,
            scaledRatio = 0.5,
            hasRatio = true,
        )
        assertEquals(0.0, style8Score(4.0, 1, false, zeroCount, 0.0, false), 0.0)
        // Incompatible speed tag (low byte > 251) zeroes the product.
        assertEquals(0.0, style8Score(4.0, 252, false, eightBars, 0.0, false), 0.0)

        // smoke.c bars(8,10,SAME) -> bar_count 10, Style 8 factor 10/8 = 1.25.
        val tenBars = candidateBars(8L, 10L, 1)
        assertEquals(10.0, tenBars.barCount, 0.0)
        assertEquals(4.6875, style8Score(0.0, 251, true, tenBars, 0.5, true), 1e-12)
        assertEquals(9.375, style8Score(0.0, 251, true, tenBars, 0.5, false), 1e-12)
        assertEquals(0.0, style8Score(5.0, 252, true, tenBars, 0.5, true), 0.0)
    }

    @Test
    fun style9ScoreMatchesNativeOracle() {
        // tempo_oracle.c: ok=15, matched7=0, vocals+loud=5.629, crossing=0, elig0=0,
        // badspeed=0, negbars=0.
        assertEquals(15.0, style9Score(0.0, 1, true, 8L, false, false, 0.0, false), 1e-12)
        assertEquals(0.0, style9Score(4.0, 1, true, 7L, false, false, 0.0, false), 0.0)
        assertEquals(5.629, style9Score(4.0, 1, true, 8L, false, true, 0.5, true), 1e-12)
        assertEquals(0.0, style9Score(4.0, 1, true, 8L, true, false, 0.0, false), 0.0)
        assertEquals(0.0, style9Score(4.0, 1, false, 8L, false, false, 0.0, false), 0.0)
        assertEquals(0.0, style9Score(4.0, 252, true, 8L, false, false, 0.0, false), 0.0)
        assertEquals(0.0, style9Score(4.0, 1, true, -1L, false, false, 0.0, false), 0.0)
        // Only the low byte of the speed tag is inspected.
        assertEquals(15.0, style9Score(0.0, 0x1FB, true, 8L, false, false, 0.0, false), 1e-12)
        assertEquals(0.0, style9Score(4.0, 0x1FC, true, 8L, false, false, 0.0, false), 0.0)
    }

    @Test
    fun style12ScoreMatchesNativeOracle() {
        // tempo_oracle.c: 252/128=10.004, 128/252=0, 128/128=0, 252/252=0, matched7=0,
        // vocals+loud=3.752, masked=10.
        assertEquals(10.004, style12Score(4.0, 252, 128, 8L, false, 0.0, false), 1e-12)
        assertEquals(0.0, style12Score(4.0, 128, 252, 8L, false, 0.0, false), 0.0)
        assertEquals(0.0, style12Score(4.0, 128, 128, 8L, false, 0.0, false), 0.0)
        assertEquals(0.0, style12Score(4.0, 252, 252, 8L, false, 0.0, false), 0.0)
        assertEquals(0.0, style12Score(4.0, 252, 128, 7L, false, 0.0, false), 0.0)
        assertEquals(3.752, style12Score(2.0, 252, 128, 8L, true, 0.5, true), 1e-12)
        // & 0xff masking: 0x1FC -> 252 and 0x100 -> 0.
        assertEquals(10.0, style12Score(0.0, 0x1FC, 0x100, 8L, false, 0.0, false), 1e-12)
        // Before must be strictly greater than 251; after strictly less than 252.
        assertEquals(0.0, style12Score(4.0, 251, 128, 8L, false, 0.0, false), 0.0)
        assertEquals(10.004, style12Score(4.0, 252, 251, 8L, false, 0.0, false), 1e-12)
    }
}
