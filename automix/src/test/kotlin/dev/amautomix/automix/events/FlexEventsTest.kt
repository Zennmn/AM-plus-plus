package dev.amautomix.automix.events

import dev.amautomix.automix.model.Beat
import dev.amautomix.automix.model.Downbeat
import dev.amautomix.automix.model.FlexMarker
import dev.amautomix.automix.model.Section
import dev.amautomix.automix.model.TempoSegment
import dev.amautomix.automix.model.TransitionInfo
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class FlexEventsTest {
    private fun song(duration: Double = 120.0, bpm: Double = 120.0): TransitionInfo {
        val barSeconds = 60.0 / bpm * 4.0
        val bars = (0..(duration / barSeconds).toInt()).map { i ->
            Downbeat(time = i * barSeconds, barIndex = i, sectionBoundary = i % 8 == 0)
        }
        val beats = (0 until (duration / (barSeconds / 4)).toInt()).map { i ->
            Beat(time = i * (barSeconds / 4), index = i)
        }
        val sections = (0..(duration / barSeconds).toInt() step 8).map { i ->
            Section(i * barSeconds, minOf((i + 8) * barSeconds, duration), i / 8)
        }
        return TransitionInfo(
            beats = beats,
            downbeats = bars,
            sections = sections,
            averageTempo = bpm,
            beatsPerBar = 4,
            expectedStereoDuration = duration,
            tempoSegments = listOf(TempoSegment(0.0, duration, bpm)),
        )
    }

    @Test
    fun mergesBeatsAndBarsIntoFullEventOrdinals() {
        val seq = song().toFlexSequence()
        // One event per unique time: bar0 (scale1), beats at 0.5/1/1.5, bar2 at event 4...
        assertEquals(241, seq.events.size)
        assertEquals(61, seq.downbeats.size)
        // bar 0 is a section boundary, so it is scale 3 (not scale 1).
        assertEquals(FlexEvent(0.0, 3, 0, 0), seq.events.first())
        assertEquals(FlexEvent(0.5, 0, 1, -1), seq.events[1])
        assertEquals(4, seq.downbeats[1].eventOrdinal)
        assertEquals(1, seq.downbeats[1].nonShortOrdinal)
        assertEquals(240, seq.downbeats.last().eventOrdinal)
        assertEquals(60, seq.downbeats.last().nonShortOrdinal)
    }

    @Test
    fun sectionBoundaryBecomesScaleThreeAndPhraseAnchorIsFirstFourBarPair() {
        val seq = song().toFlexSequence()
        // bars 0,8,16... are section boundaries (scale3), all other bars scale1.
        assertEquals(3, seq.downbeats[0].let { seq.events[it.eventOrdinal].scale })
        assertEquals(1, seq.downbeats[1].let { seq.events[it.eventOrdinal].scale })
        assertEquals(3, seq.downbeats[8].let { seq.events[it.eventOrdinal].scale })
        assertEquals(0, seq.firstPhraseDownbeatNonShort)
        assertEquals(0, seq.firstPhraseEventOrdinal)
    }

    @Test
    fun stableRangeCoversWholeSongForOneTempoSegment() {
        val seq = song().toFlexSequence()
        val stable = seq.stableRanges.single()
        assertEquals(0, stable.firstEventOrdinal)
        assertEquals(0, stable.firstNonShortOrdinal)
        assertEquals(60, stable.lastNonShortOrdinal)
        assertEquals(240, seq.tempoSegments.single().endBeatExclusive)
    }

    @Test
    fun realFlexMarkersBecomeTargetEventOrdinals() {
        val markers = listOf(
            FlexMarker(0.0, 3), FlexMarker(0.5, 0), FlexMarker(1.0, 0), FlexMarker(1.5, 0),
            FlexMarker(2.0, 1), FlexMarker(2.5, 0), FlexMarker(3.0, 0), FlexMarker(3.5, 0),
            FlexMarker(4.0, 3),
        )
        val seq = TransitionInfo(flexEvents = markers).toFlexSequence()
        assertEquals(9, seq.events.size)
        assertEquals(FlexEvent(0.0, 3, 0, 0), seq.events[0])
        assertEquals(FlexEvent(0.5, 0, 1, -1), seq.events[1])
        assertEquals(3, seq.downbeats.size)
        assertEquals(4, seq.downbeats[1].eventOrdinal)
        assertEquals(1, seq.downbeats[1].nonShortOrdinal)
        // The raw scale-3 marker at bar 2 (event 8) stays raw in the event stream, but the phrase
        // grid anchored at bar 0 contains only bar 0; the bar-2 candidate snaps onto bar 0 and is
        // dropped by the strict dedupe. Only bar 0 is a snapped section boundary.
        assertEquals(3, seq.events[8].scale)
        assertTrue(seq.downbeats[0].sectionBoundary)
        assertFalse(seq.downbeats[1].sectionBoundary)
        assertFalse(seq.downbeats[2].sectionBoundary)
        assertEquals(0, seq.firstPhraseDownbeatNonShort)
    }

    @Test
    fun beatAtBarTimeIsNotDuplicatedAsSeparateScaleZeroEvent() {
        val seq = song(duration = 8.0).toFlexSequence()
        assertEquals(1, seq.events.count { it.time == 0.0 })
        assertEquals(1, seq.events.count { it.time == 2.0 })
        assertNotNull(seq.events.firstOrNull { it.time == 0.0 && it.scale == 3 })
        assertNotNull(seq.events.firstOrNull { it.time == 2.0 && it.scale == 1 })
    }
}
