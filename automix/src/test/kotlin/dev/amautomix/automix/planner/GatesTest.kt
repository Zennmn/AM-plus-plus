package dev.amautomix.automix.planner

import dev.amautomix.automix.model.TransitionInfo
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class GatesTest {
    private val tempo = NaturalLogTempoCompatibility()
    private val tolerance = 1e-12

    @Test
    fun tightGateAcceptsEqualTempos() {
        assertTrue(tempo.isCompatible(120.0, 120.0, 1.0, TempoGateMode.TIGHT))
        assertTrue(tempo.isCompatible(120.0, 110.0, 1.0, TempoGateMode.TIGHT))
        assertFalse(tempo.isCompatible(120.0, 100.0, 1.0, TempoGateMode.TIGHT))
    }

    @Test
    fun naturalLogMetricMatchesIosBehaviour() {
        // 107 -> 131 BPM: ln(131/107)=0.2024 (expanded ok, tight not);
        // log2 would be 0.2920 > 0.287 and wrongly reject.
        assertFalse(tempo.isCompatible(107.0, 131.0, 1.0, TempoGateMode.TIGHT))
        assertTrue(tempo.isCompatible(107.0, 131.0, 1.0, TempoGateMode.EXPANDED))
        assertEquals(0x81, tempo.relationshipTag(107.0, 131.0, TempoGateMode.EXPANDED))
        // 120 vs 60 is an exact octave match (k=2), so it is compatible under the folding rule.
        assertEquals(2, tempo.relationshipTag(120.0, 60.0, TempoGateMode.TIGHT))
        assertEquals(NaturalLogTempoCompatibility.INCOMPATIBLE_TAG, tempo.relationshipTag(120.0, 85.0, TempoGateMode.EXPANDED))
        // Octave folding: 120 vs 60 with mult 2 is exact, bare k=2 on exact match.
        assertEquals(2, tempo.relationshipTag(120.0, 60.0, TempoGateMode.EXPANDED))
    }

    @Test
    fun expandedGateUsesScaledTempo() {
        assertFalse(tempo.isCompatible(120.0, 60.0, 1.0, TempoGateMode.TIGHT))
        assertTrue(tempo.isCompatible(120.0, 60.0, 2.0, TempoGateMode.EXPANDED))
        assertFalse(tempo.isCompatible(120.0, 50.0, 1.0, TempoGateMode.EXPANDED))
    }

    @Test
    fun filteredFamilyAllowsMixedPopPairOnly() {
        assertTrue(
            StrategyFamily.matches(
                StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE,
                setOf(14),
                setOf(17)
            )
        )
        assertFalse(
            StrategyFamily.matches(
                StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE,
                setOf(14),
                setOf(14)
            )
        )
        assertTrue(
            StrategyFamily.matches(StrategyFamily.BEAT_MATCHED_POP, setOf(14), setOf(14))
        )
    }

    @Test
    fun deniedGenresBlockFilteredFamily() {
        assertFalse(
            StrategyFamily.matches(
                StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE,
                setOf(3),
                setOf(17)
            )
        )
        assertFalse(
            StrategyFamily.matches(
                StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE,
                emptySet(),
                setOf(17)
            )
        )
    }

    @Test
    fun tonalityGateRequiresPositiveTag() {
        assertTrue(TonalityGate.REQUIRE_POSITIVE.isCompatible(1))
        assertFalse(TonalityGate.REQUIRE_POSITIVE.isCompatible(0))
        assertFalse(TonalityGate.REQUIRE_POSITIVE.isCompatible(-4))
    }

    @Test
    fun defaultLoudnessAndStabilityAreEmptyImplementations() {
        assertNull(
            LoudnessProvider.NONE.trailingLoudnessRatio(TransitionInfo(), 0.0, 1.0, false)
        )
        assertTrue(StabilityFilter.ALLOW_ALL.isUsable(TransitionInfo(), 0.0, 1.0))
    }

    @Test
    fun songTimingBounds() {
        // TahoeSongTimingBounds.fromPlanningDuration: preferred = (100 - 30) * 0.5 = 35
        val longSong = SongTimingBounds.fromPlanningDuration(100.0)
        assertEquals(65.0, longSong.minimumOutgoingStart, tolerance)
        assertEquals(40.0, longSong.minimumOutgoingEnd, tolerance)
        assertEquals(35.0, longSong.maximumIncomingEnd, tolerance)

        // D < 60: preferred = min(D, 2.0) = 2
        val shortSong = SongTimingBounds.fromPlanningDuration(30.0)
        assertEquals(28.0, shortSong.minimumOutgoingStart, tolerance)
        assertEquals(0.0, shortSong.minimumOutgoingEnd, tolerance)
        assertEquals(2.0, shortSong.maximumIncomingEnd, tolerance)

        val unknown = SongTimingBounds.fromPlanningDuration(0.0)
        assertEquals(0.0, unknown.minimumOutgoingStart, tolerance)
    }
}
