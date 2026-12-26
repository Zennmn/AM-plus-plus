package dev.amautomix.automix.events

import dev.amautomix.automix.model.Downbeat
import dev.amautomix.automix.model.TempoSegment
import dev.amautomix.automix.model.TransitionInfo
import dev.amautomix.automix.model.firstPhraseBar
import dev.amautomix.automix.model.snapSectionsToPhraseGrid

/**
 * Target TahoeFlexEvent view of a TransitionInfo.
 *
 * The target host supplies one `videoEvents` stream with scale 0 beats, scale 1 bars, scale 2
 * segment markers and scale 3 section markers. When real flexml markers are present
 * ([TransitionInfo.flexEvents]) their raw scales are kept in [FlexSequence.events], while
 * [FlexSequence.downbeats] is the target `TahoeFlexEvent.downbeats` view: raw scale-3 markers
 * are snapped onto the four-bar phrase grid and only the snapped bars carry sectionBoundary.
 * The raw marker list stays untouched for Smart's incomingRhythmicStart scan. Without real
 * markers the event list is reconstructed by merging unique times: a time with a downbeat
 * becomes scale 1 (or 3 when sectionBoundary), otherwise a scale 0 beat. At a shared
 * beat/downbeat time only the downbeat event is kept.
 *
 * eventOrdinal is the index in the full event stream; nonShortOrdinal is the index among
 * scale != 0 events. barIndex is the order of the non-short event, matching the target
 * candidate grid's bar ordinal. This mapping is annotated wherever it is an approximation of
 * the host's private videoEvents data.
 */
data class FlexEvent(
    val time: Double,
    val scale: Int,
    val eventOrdinal: Int,
    val nonShortOrdinal: Int,
)

/**
 * One non-short downbeat. [sectionBoundary] is the target phrase-grid snapped flag when the
 * sequence came from real flex markers; [FlexEvent.scale] still holds the raw marker scale.
 */
data class FlexDownbeat(
    val eventOrdinal: Int,
    val nonShortOrdinal: Int,
    val time: Double,
    val barIndex: Int,
    val sectionBoundary: Boolean,
)

data class FlexBeatPoint(val ordinal: Int, val seconds: Double)

data class FlexStableRange(
    val firstEventOrdinal: Int,
    val firstNonShortOrdinal: Int,
    val start: Double,
    val lastNonShortOrdinal: Int,
)

data class FlexTempoSegment(
    val firstBeat: Int,
    val endBeatExclusive: Int,
    val bpm: Double,
)

data class FlexSequence(
    val events: List<FlexEvent>,
    val downbeats: List<FlexDownbeat>,
    val beatPoints: List<FlexBeatPoint>,
    val stableRanges: List<FlexStableRange>,
    val tempoSegments: List<FlexTempoSegment>,
    /** Target firstPhraseDownbeat.barIndex/nonShortOrdinal, or -1 when no phrase anchor exists. */
    val firstPhraseDownbeatNonShort: Int,
    val firstPhraseEventOrdinal: Int,
)

private const val EPS = 1e-9

fun TransitionInfo.toFlexSequence(): FlexSequence {
    val events = ArrayList<FlexEvent>()
    val rawDownbeats = ArrayList<FlexDownbeat>()
    val beatPoints = ArrayList<FlexBeatPoint>()
    var nonShort = -1
    if (flexEvents.isNotEmpty()) {
        // Real Apple flexml-analysis videoEvents: map every marker directly, preserving raw
        // scales (scale 0 beat; 1 bar; 2 segment; 3 raw section marker). The snapped section
        // view is applied to the downbeat list below, like TahoeFlexEvent.downbeats(events).
        for ((eventOrdinal, marker) in flexEvents.sortedBy { it.time }.withIndex()) {
            val scale = marker.scale.coerceIn(0, 3)
            if (scale != 0) {
                nonShort++
                events.add(FlexEvent(marker.time, scale, eventOrdinal, nonShort))
                rawDownbeats.add(
                    FlexDownbeat(
                        eventOrdinal = eventOrdinal,
                        nonShortOrdinal = nonShort,
                        time = marker.time,
                        barIndex = nonShort,
                        sectionBoundary = scale == 3,
                    )
                )
            } else {
                events.add(FlexEvent(marker.time, 0, eventOrdinal, -1))
            }
            beatPoints.add(FlexBeatPoint(eventOrdinal, marker.time))
        }
    } else {
        // Reconstruction for callers without the flexml payload: merge unique beat/bar times.
        val bars = downbeatList.sortedBy { it.time }
        val barTimes = LinkedHashMap<Long, Downbeat>()
        for (bar in bars) {
            val key = (bar.time * 1_000_000.0).toLong()
            barTimes.putIfAbsent(key, bar)
        }
        val times = sortedSetOf<Long>()
        for (bar in bars) times.add((bar.time * 1_000_000.0).toLong())
        for (beat in beats) {
            val key = (beat.time * 1_000_000.0).toLong()
            if (!barTimes.containsKey(key)) times.add(key)
        }
        for ((eventOrdinal, key) in times.withIndex()) {
            val time = key / 1_000_000.0
            val bar = barTimes[key]
            if (bar != null) {
                nonShort++
                val scale = if (bar.sectionBoundary) 3 else 1
                events.add(FlexEvent(time, scale, eventOrdinal, nonShort))
                rawDownbeats.add(
                    FlexDownbeat(
                        eventOrdinal = eventOrdinal,
                        nonShortOrdinal = nonShort,
                        time = time,
                        barIndex = nonShort,
                        sectionBoundary = bar.sectionBoundary,
                    )
                )
            } else {
                events.add(FlexEvent(time, 0, eventOrdinal, -1))
            }
            beatPoints.add(FlexBeatPoint(eventOrdinal, time))
        }
    }

    // Target TahoeFlexEvent.downbeats(events): with real flex markers the raw scale-3 section
    // candidates are snapped onto the four-bar phrase grid and only the snapped bars carry
    // sectionBoundary. Without real flex markers the bridge/downbeat grid is already the
    // exposed view, so keep it untouched.
    val downbeats = if (flexEvents.isNotEmpty()) snapFlexDownbeats(rawDownbeats) else rawDownbeats
    // Target firstPhraseDownbeat runs over the snapped section-boundary downbeats.
    val firstPhrase = firstPhraseDownbeat(downbeats)
    val segments = tempoSegments.map { seg ->
        val firstOrdinal = eventOrdinalAtOrAfter(events, seg.startTime)
        val endOrdinal = eventOrdinalAtOrAfter(events, seg.endTime)
        FlexTempoSegment(firstOrdinal, endOrdinal, seg.bpm)
    }
    val stable = segments.mapNotNull { seg ->
        val first = seg.firstBeat
        val end = seg.endBeatExclusive
        if (first < 0 || end <= first || end >= events.size) return@mapNotNull null
        val firstNon = events[first].nonShortOrdinal
        val endNon = events[end].nonShortOrdinal
        if (firstNon < 0 || endNon < 0) return@mapNotNull null
        FlexStableRange(first, firstNon, events[first].time, endNon)
    }
    return FlexSequence(
        events = events,
        downbeats = downbeats,
        beatPoints = beatPoints,
        stableRanges = stable,
        tempoSegments = segments,
        firstPhraseDownbeatNonShort = firstPhrase?.nonShortOrdinal ?: -1,
        firstPhraseEventOrdinal = firstPhrase?.eventOrdinal ?: -1,
    )
}

private fun eventOrdinalAtOrAfter(events: List<FlexEvent>, time: Double): Int {
    val found = events.indexOfFirst { it.time >= time - EPS }
    return if (found >= 0) found else events.size
}

/**
 * Target TahoeFlexEvent.snapSectionsToPhraseGrid over real-flex downbeats. The snapping math is
 * shared with TransitionInfo.downbeatList (model.FlexSectionSnapping), so both views flag the
 * same bars. Event ordinals and the raw scales in [FlexSequence.events] stay untouched.
 */
private fun snapFlexDownbeats(downbeats: List<FlexDownbeat>): List<FlexDownbeat> {
    if (downbeats.isEmpty()) return downbeats
    val snapped = snapSectionsToPhraseGrid(
        downbeats.map { Downbeat(it.time, it.nonShortOrdinal, it.sectionBoundary) }
    )
    return downbeats.mapIndexed { index, bar ->
        bar.copy(sectionBoundary = snapped[index].sectionBoundary)
    }
}

/**
 * Target TahoeFlexEvent.firstPhraseDownbeat. For real flex markers callers pass the snapped
 * [FlexSequence.downbeats]; the shared bar helper implements the target scan over
 * [FlexDownbeat.nonShortOrdinal] (which equals [FlexDownbeat.barIndex]).
 */
fun firstPhraseDownbeat(downbeats: List<FlexDownbeat>): FlexDownbeat? {
    val bars = downbeats.map { Downbeat(it.time, it.nonShortOrdinal, it.sectionBoundary) }
    val first = firstPhraseBar(bars) ?: return null
    return downbeats.firstOrNull { it.nonShortOrdinal == first.barIndex }
}
