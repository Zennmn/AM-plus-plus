package dev.amautomix.automix.model

import dev.amautomix.automix.model.Downbeat
import dev.amautomix.automix.model.TempoMap
import dev.amautomix.automix.model.TempoSegment
import dev.amautomix.automix.model.TransitionInfo
import dev.amautomix.automix.native.NativeBeatSpan
import dev.amautomix.automix.native.candidateMeanBpm as nativeCandidateMeanBpm
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class TempoMapTest {
    private val variable = TransitionInfo(
        downbeats = listOf(
            Downbeat(0.0, 0),
            Downbeat(2.0, 1),
            Downbeat(4.0, 2),
            Downbeat(5.5, 3),
            Downbeat(7.0, 4),
        ),
        averageTempo = 130.0,
        beatsPerBar = 4,
        tempoSegments = listOf(TempoSegment(0.0, 7.0, 130.0)),
    )

    /**
     * Real flexml event stream with variable tempo, deliberately not matching a constant
     * beats-per-bar grid: span 0 = 4 beats in 2.0 s (120 BPM), span 1 = 3 beats in 1.8 s
     * (100 BPM), span 2 = 4 beats in 1.6 s (150 BPM). Event ordinals are 0..11.
     */
    private val realFlex = TransitionInfo(
        flexEvents = listOf(
            FlexMarker(0.0, 3), FlexMarker(0.5, 0), FlexMarker(1.0, 0), FlexMarker(1.5, 0),
            FlexMarker(2.0, 1),
            FlexMarker(2.6, 0), FlexMarker(3.2, 0),
            FlexMarker(3.8, 1),
            FlexMarker(4.2, 0), FlexMarker(4.6, 0), FlexMarker(5.0, 0),
            FlexMarker(5.4, 1),
        ),
        averageTempo = 111.0,
        beatsPerBar = 4,
        tempoSegments = listOf(TempoSegment(0.0, 5.4, 111.0)),
    )

    @Test
    fun candidateMeanBpmAveragesOnlyFullyContainedBarSpans() {
        // Bar spans: 0..2 = 120, 2..4 = 120, 4..5.5 = 160, 5.5..7 = 114.285...
        assertEquals((120.0 + 120.0 + 160.0) / 3.0, TempoMap.candidateMeanBpm(variable, 0.0, 5.5), 1e-9)
        assertEquals((120.0 + 160.0) / 2.0, TempoMap.candidateMeanBpm(variable, 2.0, 5.5), 1e-9)
        assertEquals(160.0, TempoMap.candidateMeanBpm(variable, 4.0, 5.5), 1e-9)
        // No complete span inside the candidate: target falls back to the first BPM, not the
        // overlapping bar's 120 value or the song average 130.
        assertEquals(120.0, TempoMap.candidateMeanBpm(variable, 0.5, 1.5), 1e-9)
    }

    @Test
    fun realFlexVariableTempoAveragesNonShortEventSpans() {
        // Consecutive non-short (scale != 0) events at ordinals 0, 4, 7, 11:
        // spans 0..2 s = 120 BPM, 2..3.8 s = 100 BPM, 3.8..5.4 s = 150 BPM.
        // The middle span has 3 beat intervals; a bar-grid fallback using beatsPerBar = 4
        // would wrongly compute 133.33 BPM instead of 100.
        assertEquals(110.0, TempoMap.candidateMeanBpm(realFlex, 0.0, 3.8), 1e-9)
        assertEquals(125.0, TempoMap.candidateMeanBpm(realFlex, 2.0, 5.4), 1e-9)
        assertEquals(150.0, TempoMap.candidateMeanBpm(realFlex, 3.8, 5.4), 1e-9)
        assertEquals((120.0 + 100.0 + 150.0) / 3.0, TempoMap.candidateMeanBpm(realFlex, 0.0, 5.4), 1e-9)

        // The mean must flow through NativeTempo.candidateMeanBpm over NativeBeatSpan values
        // whose beatIntervals are full event-ordinal differences.
        val nativeMean = nativeCandidateMeanBpm(
            listOf(NativeBeatSpan(0.0, 2.0, 4L), NativeBeatSpan(2.0, 3.8, 3L))
        )
        assertEquals(nativeMean!!, TempoMap.candidateMeanBpm(realFlex, 0.0, 3.8), 1e-12)

        // Without a stable-range map, start/first BPM also come from real flex event spans.
        assertEquals(120.0, TempoMap.candidateBpm(realFlex, 0.0), 1e-9)
        assertEquals(100.0, TempoMap.candidateBpm(realFlex, 2.0), 1e-9)
        assertEquals(100.0, TempoMap.candidateBpm(realFlex, 2.5), 1e-9)
        assertEquals(150.0, TempoMap.candidateBpm(realFlex, 4.0), 1e-9)
        assertEquals(120.0, TempoMap.firstBpm(realFlex), 1e-9)
    }

    @Test
    fun realFlexNoCompleteSpanFallsBackToFirstBpm() {
        // Candidate 2.0..3.5 cuts the middle span (ends at 3.8) and excludes the first span
        // (starts at 0), so no complete event span exists.
        assertEquals(120.0, TempoMap.candidateMeanBpm(realFlex, 2.0, 3.5), 1e-9)
        assertEquals(120.0, TempoMap.candidateMeanBpm(realFlex, 3.5, 3.8), 1e-9)

        // A tempo segment fully inside the window must not be used as a mean substitute:
        // the real flex path falls back to firstBpm, not the legacy tempoSegments loop.
        val withInnerSegment = realFlex.copy(
            tempoSegments = listOf(TempoSegment(2.0, 3.5, 170.0)),
        )
        assertEquals(120.0, TempoMap.candidateMeanBpm(withInnerSegment, 2.0, 3.5), 1e-9)

        // Fewer than two non-short flex events means no spans at all: fall back to the
        // raw tempo segment / average path without using bar spans.
        val oneBar = TransitionInfo(
            flexEvents = listOf(FlexMarker(0.0, 1), FlexMarker(0.5, 0)),
            averageTempo = 95.0,
            tempoSegments = listOf(TempoSegment(0.0, 1.0, 95.0)),
        )
        assertEquals(95.0, TempoMap.firstBpm(oneBar), 1e-9)
        assertEquals(95.0, TempoMap.candidateMeanBpm(oneBar, 0.0, 1.0), 1e-9)
        assertEquals(95.0, TempoMap.candidateBpm(oneBar, 0.0), 1e-9)
    }

    @Test
    fun realFlexInvalidSelectedSpanFallsBackThroughNativeRejection() {
        // Two non-short events share a time: the first span has zero elapsed time.
        // NativeTempo.candidateMeanBpm rejects the selected list, so TempoMap falls back
        // to firstBpm (the first valid event span, 1 beat over 1 s = 60 BPM).
        val coincident = TransitionInfo(
            flexEvents = listOf(
                FlexMarker(0.0, 1),
                FlexMarker(0.0, 1),
                FlexMarker(1.0, 1),
            ),
            averageTempo = 88.0,
            tempoSegments = listOf(TempoSegment(0.0, 1.0, 88.0)),
        )
        assertEquals(60.0, TempoMap.firstBpm(coincident), 1e-9)
        assertEquals(60.0, TempoMap.candidateMeanBpm(coincident, 0.0, 1.0), 1e-9)
    }

    @Test
    fun stableRangeBpmWinsWhenTheTempoMapIsPublished() {
        // The bridge publishes beatStabilityMap 1:1 with tempoSegments; target candidateTempos
        // resolves the stable range containing the candidate anchor, not the local bar span.
        val tabulated = variable.copy(
            beatStabilityMap = listOf(StableRange(0.0, 7.0)),
            tempoSegments = listOf(TempoSegment(0.0, 7.0, 130.0)),
        )
        assertEquals(130.0, TempoMap.candidateBpm(tabulated, 4.5), 1e-9)
        assertEquals(130.0, TempoMap.firstBpm(tabulated), 1e-9)
        // Candidate mean still averages the fully-contained bar spans.
        assertEquals((120.0 + 160.0) / 2.0, TempoMap.candidateMeanBpm(tabulated, 2.0, 5.5), 1e-9)
    }

    @Test
    fun realFlexStableRangeStillWinsForCandidateAndFirstBpm() {
        // Candidate/start lookups keep the stable-range override (137 BPM) even though the
        // flex event span at 4.0 s is 150 BPM; candidateMeanBpm still uses event spans.
        val tabulated = realFlex.copy(
            beatStabilityMap = listOf(StableRange(0.0, 5.4)),
            tempoSegments = listOf(TempoSegment(0.0, 5.4, 137.0)),
        )
        assertEquals(137.0, TempoMap.candidateBpm(tabulated, 4.0), 1e-9)
        assertEquals(137.0, TempoMap.firstBpm(tabulated), 1e-9)
        assertEquals(110.0, TempoMap.candidateMeanBpm(tabulated, 0.0, 3.8), 1e-9)
    }

    @Test
    fun candidateBpmUsesTheBarSpanAtTheCandidateStart() {
        assertEquals(120.0, TempoMap.candidateBpm(variable, 0.0), 1e-9)
        assertEquals(120.0, TempoMap.candidateBpm(variable, 2.5), 1e-9)
        assertEquals(160.0, TempoMap.candidateBpm(variable, 4.5), 1e-9)
        assertEquals(120.0, TempoMap.firstBpm(variable), 1e-9)
    }

    @Test
    fun legacyNoFlexKeepsBarAndTempoSegmentFallbacks() {
        val noBarGrid = TransitionInfo(
            averageTempo = 115.0,
            tempoSegments = listOf(TempoSegment(0.0, 5.0, 128.0)),
        )
        assertEquals(128.0, TempoMap.firstBpm(noBarGrid), 1e-9)
        assertEquals(128.0, TempoMap.candidateBpm(noBarGrid, 1.0), 1e-9)
        assertEquals(128.0, TempoMap.candidateMeanBpm(noBarGrid, 0.0, 5.0), 1e-9)

        val bare = TransitionInfo(averageTempo = 115.0)
        assertEquals(115.0, TempoMap.firstBpm(bare), 1e-9)
        assertEquals(115.0, TempoMap.candidateMeanBpm(bare, 0.0, 1.0), 1e-9)
        assertEquals(0.0, TempoMap.candidateBpm(bare, 0.0), 1e-9)
    }
}
