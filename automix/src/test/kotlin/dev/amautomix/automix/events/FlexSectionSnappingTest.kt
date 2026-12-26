package dev.amautomix.automix.events

import dev.amautomix.automix.model.FlexMarker
import dev.amautomix.automix.model.Section
import dev.amautomix.automix.model.TransitionInfo
import dev.amautomix.automix.model.flexSectionIntervals
import dev.amautomix.automix.planner.SmartCrossFadePlanner
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Target TahoeFlexEvent phrase-grid section snapping on real flexml markers:
 * raw scale-3 markers snap onto the 4-bar phrase grid (1e-9 tie rule, strict dedupe),
 * sectionBoundary reflects the snapped bars, firstPhraseDownbeat runs on the snapped view,
 * FlexEvents and TransitionInfo.downbeatList agree, and raw markers stay available to Smart.
 */
class FlexSectionSnappingTest {
    private val tolerance = 1e-9

    /** One non-short marker per bar (2 s apart), raw scale-3 at [rawSections]. */
    private fun bars(
        count: Int,
        rawSections: Set<Int>,
        timeOverrides: Map<Int, Double> = emptyMap(),
    ): List<FlexMarker> = (0 until count).map { bar ->
        FlexMarker(
            time = timeOverrides[bar] ?: (bar * 2.0),
            scale = if (bar in rawSections) 3 else 1,
            amplitude = 0.9,
        )
    }

    /** Core27Check.verifyApplePhraseSectionSnapping real Harumeku raw stream (bars 0..92). */
    private fun harumekuMarkers(): List<FlexMarker> {
        val rawSectionBars = setOf(0, 9, 19, 27, 35, 43, 51, 60, 68, 76, 84, 91)
        val markers = ArrayList<FlexMarker>()
        for (bar in 0..92) {
            val barSec = if (bar == 0) 0.48 else 0.50 + bar * 2.0
            markers.add(FlexMarker(barSec, if (bar in rawSectionBars) 3 else 1, 0.9))
            for (beat in 1..3) markers.add(FlexMarker(barSec + beat * 0.5, 0, 0.5))
        }
        return markers
    }

    @Test
    fun harumekuRawSectionsSnapToPhraseGridAndFirstPhraseUsesSnappedBars() {
        val holders = harumekuMarkers()
        val info = TransitionInfo(flexEvents = holders)

        val downbeats = info.downbeatList
        assertEquals(93, downbeats.size)
        assertEquals((0 until 93).toList(), downbeats.map { it.barIndex })

        // Core27Check expected snapped section bars for raw [0, 9, 19, 27, 35, 43, 51, 60, 68, 76, 84, 91].
        val expected = listOf(3, 11, 19, 27, 35, 43, 51, 59, 67, 75, 83, 91)
        assertEquals(expected, downbeats.filter { it.sectionBoundary }.map { it.barIndex })
        assertFalse(downbeats[0].sectionBoundary)
        assertTrue(downbeats[3].sectionBoundary)
        assertFalse(downbeats[9].sectionBoundary)
        assertTrue(downbeats[11].sectionBoundary)
        assertFalse(downbeats[60].sectionBoundary)
        assertTrue(downbeats[59].sectionBoundary)

        // Raw scale-3 markers are preserved in flexEvents (Smart's raw scan input).
        assertEquals(12, info.flexEvents.count { it.scale == 3 })
        assertEquals(
            listOf(0.48, 18.5, 38.5, 54.5, 70.5, 86.5, 102.5, 120.5, 136.5, 152.5, 168.5, 182.5),
            info.flexEvents.filter { it.scale == 3 }.map { it.time },
        )

        // FlexEvents exposes the same snapped bars as TransitionInfo.downbeatList, while the
        // event stream keeps the raw marker scales.
        val seq = info.toFlexSequence()
        assertEquals(downbeats.map { it.time to it.sectionBoundary }, seq.downbeats.map { it.time to it.sectionBoundary })
        assertEquals(downbeats.map { it.barIndex to it.sectionBoundary }, seq.downbeats.map { it.nonShortOrdinal to it.sectionBoundary })
        assertEquals(expected, seq.downbeats.filter { it.sectionBoundary }.map { it.nonShortOrdinal })
        assertEquals(3, seq.events[0].scale)
        assertEquals(3, seq.events[36].scale)
        assertEquals(1, seq.events[12].scale)

        // firstPhraseDownbeat scans the snapped downbeats: raw boundaries [0, 9, 19, ...] select
        // the first 4-bar pair 19/27 -> anchor phase 3 -> first phrase bar is bar 3 (event 12).
        assertEquals(3, seq.firstPhraseDownbeatNonShort)
        assertEquals(12, seq.firstPhraseEventOrdinal)
        assertEquals(3, firstPhraseDownbeat(seq.downbeats)?.nonShortOrdinal)

        // Raw sections for Smart: intervals between consecutive raw scale-3 markers, no tail.
        assertEquals(11, flexSectionIntervals(info.flexEvents).size)
        assertEquals(0.48, flexSectionIntervals(info.flexEvents)[0].startTime, 0.0)
        assertEquals(18.5, flexSectionIntervals(info.flexEvents)[0].endTime, 0.0)
    }

    @Test
    fun tieWithinSnapEpsilonGoesToLaterPhraseBar() {
        // Anchor bar 3 -> phrase grid bars 3, 7, 11, 15. Raw bar 5 is 0.4e-9 s before the exact
        // midpoint between grid bars 3 (6 s) and 7 (14 s). The target tie rule only picks the
        // earlier bar when it is closer by more than 1e-9 s, so this 0.8e-9 margin still goes
        // to the later bar (bar 7).
        val markers = bars(16, rawSections = setOf(3, 5), timeOverrides = mapOf(5 to 10.0 - 0.4e-9))
        val info = TransitionInfo(flexEvents = markers)

        val downbeats = info.downbeatList
        assertEquals(listOf(3, 7), downbeats.filter { it.sectionBoundary }.map { it.barIndex })
        assertFalse(downbeats[5].sectionBoundary)
        assertTrue(downbeats[7].sectionBoundary)
        assertEquals(
            downbeats.map { it.time to it.sectionBoundary },
            info.toFlexSequence().downbeats.map { it.time to it.sectionBoundary },
        )
        // The raw marker itself is still scale 3 in the raw list and event stream.
        assertEquals(3, info.flexEvents[5].scale)
        assertEquals(3, info.toFlexSequence().events[5].scale)
    }

    @Test
    fun tieOutsideSnapEpsilonGoesToEarlierPhraseBarAndStrictDedupeDropsDuplicate() {
        // Same grid fixture, raw bar 5 is 0.6e-9 s before the midpoint: the earlier grid bar 3 is
        // closer by 1.2e-9 > 1e-9, so the snap chooses bar 3. Bar 3 is already snapped from the
        // first raw marker, and the strict increasing dedupe drops the duplicate.
        val markers = bars(16, rawSections = setOf(3, 5), timeOverrides = mapOf(5 to 10.0 - 0.6e-9))
        val info = TransitionInfo(flexEvents = markers)

        val downbeats = info.downbeatList
        assertEquals(listOf(3), downbeats.filter { it.sectionBoundary }.map { it.barIndex })
        assertTrue(downbeats[3].sectionBoundary)
        assertFalse(downbeats[5].sectionBoundary)
        assertFalse(downbeats[7].sectionBoundary)
        // Two raw section markers exist; only one snapped boundary survives.
        assertEquals(2, info.flexEvents.count { it.scale == 3 })
        assertEquals(
            listOf(3),
            info.toFlexSequence().downbeats.filter { it.sectionBoundary }.map { it.nonShortOrdinal },
        )
    }

    @Test
    fun exactMidpointTieGoesToLaterPhraseBar() {
        // Raw bar 5 is exactly 4 s from grid bars 3 (6 s) and 7 (14 s); the target tie goes later.
        val markers = bars(16, rawSections = setOf(3, 5), timeOverrides = mapOf(5 to 10.0))
        val downbeats = TransitionInfo(flexEvents = markers).downbeatList
        assertEquals(listOf(3, 7), downbeats.filter { it.sectionBoundary }.map { it.barIndex })
    }

    @Test
    fun scaleTwoSegmentMarkersAreDownbeatsAndCanCarryTheSnappedBoundary() {
        // Target downbeats() keeps every non-short event, including scale-2 segment markers.
        // Anchor bar 0 -> phrase grid bars 0 and 4; raw section bars 0 and 2 snap to 0 and 4.
        // Bar 4 is a scale-2 event, so the snapped sectionBoundary lands on it while its raw
        // scale stays 2 in the event stream.
        val markers = listOf(
            FlexMarker(0.0, 3), FlexMarker(2.0, 1), FlexMarker(4.0, 3), FlexMarker(6.0, 1),
            FlexMarker(8.0, 2), FlexMarker(10.0, 1), FlexMarker(12.0, 1), FlexMarker(14.0, 1),
        )
        val info = TransitionInfo(flexEvents = markers)
        val downbeats = info.downbeatList
        assertEquals(8, downbeats.size)
        assertEquals(listOf(0, 4), downbeats.filter { it.sectionBoundary }.map { it.barIndex })
        assertFalse(downbeats[2].sectionBoundary)
        assertTrue(downbeats[4].sectionBoundary)
        assertEquals(2, info.flexEvents[4].scale)
        val seq = info.toFlexSequence()
        assertEquals(listOf(0, 4), seq.downbeats.filter { it.sectionBoundary }.map { it.nonShortOrdinal })
        assertEquals(2, seq.events[seq.downbeats[4].eventOrdinal].scale)
    }

    @Test
    fun noRawSectionBoundaryHasNoPhraseAnchor() {
        val info = TransitionInfo(flexEvents = bars(16, rawSections = emptySet()))
        val seq = info.toFlexSequence()

        assertTrue(info.downbeatList.none { it.sectionBoundary })
        assertTrue(seq.downbeats.none { it.sectionBoundary })
        assertEquals(-1, seq.firstPhraseDownbeatNonShort)
        assertEquals(-1, seq.firstPhraseEventOrdinal)
        assertNull(firstPhraseDownbeat(seq.downbeats))
    }

    @Test
    fun rawScaleThreeMarkersFormConsecutiveSectionsWithNoTail() {
        val markers = listOf(
            FlexMarker(0.0, 0),
            FlexMarker(1.0, 3),
            FlexMarker(2.0, 1),
            FlexMarker(5.0, 2),
            FlexMarker(8.0, 3),
            FlexMarker(12.0, 3),
        )
        assertEquals(
            listOf(Section(1.0, 8.0, 0), Section(8.0, 12.0, 1)),
            flexSectionIntervals(markers),
        )
        // One raw section marker has no interval (and the last marker adds no tail).
        assertEquals(emptyList<Section>(), flexSectionIntervals(markers.take(2)))
    }

    @Test
    fun smartIncomingRhythmicStartKeepsRawScaleThreeMarker() {
        // Raw section markers at bars 4 (8 s), 13 (26 s) and 25 (50 s). The first phrase pair
        // 13/25 anchors phase 1, so raw bar 4 snaps to phrase-grid bar 5 (10 s).
        val info = TransitionInfo(flexEvents = bars(26, rawSections = setOf(4, 13, 25)))
        val downbeats = info.downbeatList
        assertEquals(listOf(5, 13, 25), downbeats.filter { it.sectionBoundary }.map { it.barIndex })
        assertFalse(downbeats[4].sectionBoundary)
        assertTrue(downbeats[5].sectionBoundary)

        // Smart scans the raw flexEvents: first section marker is still at 8 s. The two preceding
        // non-beat events are bars 3 (6 s) and 2 (4 s); with a 4.5 s allowance the earlier one
        // (4 s) is returned. A snapped-only scan (first section at 10 s) would return 6 s.
        assertEquals(8.0, info.flexEvents.first { it.scale == 3 }.time, 0.0)
        assertEquals(
            listOf(Section(8.0, 26.0, 0), Section(26.0, 50.0, 1)),
            flexSectionIntervals(info.flexEvents),
        )
        assertEquals(
            4.0,
            SmartCrossFadePlanner.incomingRhythmicStart(info, 4.5),
            tolerance,
        )
    }
}
