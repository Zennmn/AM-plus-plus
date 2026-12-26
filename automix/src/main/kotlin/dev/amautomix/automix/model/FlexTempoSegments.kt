package dev.amautomix.automix.model

import kotlin.math.abs

/**
 * Target `TahoeDuration.tempoSegments` over real flexml videoEvents.
 *
 * Builds `TahoeFlexEvent.tempoSpans` = consecutive non-short events in full event-ordinal
 * space, then ports `am_apple_build_tempo_segments`:
 *  - a run is broken when the next duration differs from the run mean by more than
 *    0.040000001 s or the beat-interval count changes;
 *  - only runs of at least 5 spans become tempo segments;
 *  - segment BPM = `rint(120 * beatIntervals / meanDuration) * 0.5` (Apple's half-BPM
 *    quantization; 240.5 rounds to 240, 241.5 to 242).
 *
 * Returns null for malformed spans (mirroring the native failure), empty when fewer than five
 * spans exist (the target returns `List.of()`), and otherwise the target segments. The
 * capacity matches the target `spans.size() / 5`.
 */
fun flexTempoSegments(flexEvents: List<FlexMarker>): List<TempoSegment>? {
    val events = flexEvents.sortedBy { it.time }
    data class Span(
        val firstBeat: Int,
        val endBeat: Int,
        val start: Double,
        val end: Double,
    ) {
        val duration: Double get() = end - start
        val intervals: Int get() = endBeat - firstBeat
    }
    val spans = ArrayList<Span>()
    var previousOrdinal = -1
    for ((ordinal, marker) in events.withIndex()) {
        if (marker.scale.coerceIn(0, 3) == 0) continue
        if (previousOrdinal >= 0) {
            spans.add(Span(previousOrdinal, ordinal, events[previousOrdinal].time, marker.time))
        }
        previousOrdinal = ordinal
    }
    if (spans.size < 5) return emptyList()
    val capacity = spans.size / 5
    val result = ArrayList<TempoSegment>()
    var first = 0
    var durationSum = 0.0
    for (index in spans.indices) {
        val span = spans[index]
        val duration = span.duration
        if (span.firstBeat < 0 || span.endBeat <= span.firstBeat ||
            !(duration > 0.0) || !duration.isFinite()
        ) return null
        val runCount = index - first
        if (runCount != 0) {
            val intervals = spans[first].intervals
            val meanDuration = durationSum / runCount
            if (abs(duration - meanDuration) > 0.040000001 || span.intervals != intervals) {
                if (runCount >= 5) {
                    if (result.size == capacity) return null
                    val bpm = segmentBpm(meanDuration, intervals) ?: return null
                    result.add(TempoSegment(spans[first].start, spans[index - 1].end, bpm))
                }
                first = index
                durationSum = 0.0
            }
        }
        durationSum += duration
    }
    val runCount = spans.size - first
    if (runCount >= 5) {
        if (result.size == capacity) return null
        val intervals = spans[first].intervals
        val bpm = segmentBpm(durationSum / runCount, intervals) ?: return null
        result.add(TempoSegment(spans[first].start, spans.last().end, bpm))
    }
    return result
}

/** Target am_apple_segment_bpm: rint(120 * intervals / elapsed) * 0.5. */
private fun segmentBpm(elapsed: Double, intervals: Int): Double? {
    if (!(elapsed > 0.0) || !elapsed.isFinite() || intervals <= 0) return null
    val rounded = java.lang.Math.rint(120.0 * intervals.toDouble() / elapsed) * 0.5
    return if (rounded > 0.0 && rounded.isFinite()) rounded else null
}
