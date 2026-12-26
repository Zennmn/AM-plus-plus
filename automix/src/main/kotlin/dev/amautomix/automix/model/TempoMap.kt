package dev.amautomix.automix.model

import dev.amautomix.automix.native.NativeBeatSpan
import dev.amautomix.automix.native.candidateMeanBpm as nativeCandidateMeanBpm

/**
 * Tempo lookup helper. And-Mix samples tempo per candidate (candidateTempos) and averages the
 * fully-contained tempo spans for meanTempoMultiplier (candidateMeanBpms).
 *
 * When the caller supplies the real flexml `videoEvents` ([TransitionInfo.flexEvents]) we use
 * target-style event tempo spans (TahoeFlexEvent.tempoSpans: consecutive non-short events in
 * full event-ordinal space) and NativeTempo.candidateMeanBpm. Without flex events we keep the
 * reduced bar-span/tempo-segment fallback for legacy fixtures, and keep the old duration-weighted
 * meanBpm for callers that still need a region mean.
 */
object TempoMap {
    const val DEFAULT_BPM: Double = 120.0
    private const val EPS: Double = 1e-9

    fun meanBpm(info: TransitionInfo, startSec: Double, endSec: Double): Double {
        if (!startSec.isFinite() || !endSec.isFinite() || endSec <= startSec) {
            return fallbackBpm(info)
        }
        var weighted = 0.0
        var weight = 0.0
        for (segment in info.tempoSegments) {
            if (!(segment.bpm > 0.0) || !segment.bpm.isFinite()) continue
            val overlapStart = maxOf(segment.startTime, startSec)
            val overlapEnd = minOf(segment.endTime, endSec)
            val overlap = overlapEnd - overlapStart
            if (overlap <= 0.0) continue
            weighted += segment.bpm * overlap
            weight += overlap
        }
        if (weight > 0.0) return weighted / weight
        return fallbackBpm(info)
    }

    /**
     * 25G83/26B131 candidateMeanBpm: the unweighted mean of the BPMs of tempo spans **fully
     * contained** in the candidate, then fall back to the first song BPM.
     *
     * With real flex events the spans are TahoeFlexEvent.tempoSpans: every consecutive pair of
     * non-short events (scale != 0), with `beatIntervals` equal to the difference between their
     * **full event ordinals** (not bar count times beatsPerBar). Candidate containment mirrors
     * TahoeDuration.candidateMeanBpms: both span endpoints must be inside the candidate's first
     * and last event ordinals. The selected spans are averaged through
     * NativeTempoMath's `candidateMeanBpm`, which also rejects invalid spans exactly like C.
     *
     * Without flex events the reduced bar spans and tempo segments remain the fallback. If no
     * span is fully contained (or NativeTempo rejects one), fall back to [firstBpm].
     */
    fun candidateMeanBpm(info: TransitionInfo, startSec: Double, endSec: Double): Double {
        if (!startSec.isFinite() || !endSec.isFinite() || endSec <= startSec) return firstBpm(info)
        if (info.flexEvents.isNotEmpty()) {
            val nativeSpans = containedFlexSpans(info, startSec, endSec).map { it.toNativeBeatSpan() }
            val mean = nativeCandidateMeanBpm(nativeSpans)
            if (mean != null && mean > 0.0 && mean.isFinite()) return mean
            return firstBpm(info)
        }
        var sum = 0.0
        var count = 0
        val spans = barTempoSpans(info)
        if (spans.isNotEmpty()) {
            for (span in spans) {
                if (span.start < startSec - EPS || span.end > endSec + EPS) continue
                sum += span.bpm
                count++
            }
        } else {
            for (segment in info.tempoSegments) {
                if (!(segment.bpm > 0.0) || !segment.bpm.isFinite()) continue
                if (segment.startTime < startSec - EPS || segment.endTime > endSec + EPS) continue
                sum += segment.bpm
                count++
            }
        }
        return if (count > 0) sum / count else firstBpm(info)
    }

    /**
     * Target leadBpm: the first stable range's tempo segment BPM, or the analysis average when
     * absent. With real flex events and no stable-range map, the first valid event tempo span
     * (TahoeFlexEvent.tempoSpans) supplies the BPM before falling back to tempo segments.
     */
    fun firstBpm(info: TransitionInfo): Double {
        // TahoeFlexEvent's first stable range is the first tempo segment; its BPM is the
        // leadBpm fallback used before the per-candidate tempo map resolves an anchor.
        val ranges = info.beatStabilityMap
        if (ranges.isNotEmpty() && ranges.size == info.tempoSegments.size) {
            val segment = info.tempoSegments.firstOrNull()
            if (segment != null && segment.bpm > 0.0 && segment.bpm.isFinite()) return segment.bpm
        }
        fallbackTempoSpans(info).firstOrNull()?.let { return it.bpm }
        for (segment in info.tempoSegments) {
            if (segment.bpm > 0.0 && segment.bpm.isFinite()) return segment.bpm
        }
        return fallbackBpm(info)
    }

    private data class BpmSpan(val start: Double, val end: Double, val bpm: Double)

    /**
     * Target TahoeFlexEvent.tempoSpans over the real flex event stream. The pair endpoints are
     * consecutive non-short events (scale 1 bar, 2 segment, 3 raw section); scale 0 beats are
     * skipped. [firstEventOrdinal]/[endEventOrdinal] are indices in the full sorted event list,
     * matching the target loop indices, so their difference is the beat interval count.
     */
    private data class FlexTempoSpan(
        val firstEventOrdinal: Int,
        val endEventOrdinal: Int,
        val start: Double,
        val end: Double,
    ) {
        val beatIntervals: Int get() = endEventOrdinal - firstEventOrdinal

        val bpm: Double
            get() {
                val elapsed = end - start
                if (!(elapsed > 0.0) || !elapsed.isFinite() || beatIntervals <= 0) return 0.0
                val value = 60.0 * beatIntervals.toDouble() / elapsed
                return if (value > 0.0 && value.isFinite()) value else 0.0
            }

        // Keep invalid elapsed/ordinal values in the native span so NativeTempo.candidateMeanBpm
        // rejects the candidate exactly like am_apple_candidate_mean_bpm.
        fun toNativeBeatSpan(): NativeBeatSpan =
            NativeBeatSpan(start, end, beatIntervals.toLong())
    }

    private fun orderedFlexEvents(info: TransitionInfo): List<FlexMarker> =
        if (info.flexEvents.isEmpty()) emptyList() else info.flexEvents.sortedBy { it.time }

    private fun flexTempoSpans(info: TransitionInfo): List<FlexTempoSpan> =
        flexTempoSpans(orderedFlexEvents(info))

    private fun flexTempoSpans(events: List<FlexMarker>): List<FlexTempoSpan> {
        if (events.isEmpty()) return emptyList()
        val spans = ArrayList<FlexTempoSpan>()
        var previousOrdinal = -1
        for ((ordinal, marker) in events.withIndex()) {
            // Same scale domain as FlexEvents: 0 is short, 1..3 are non-short events.
            if (marker.scale.coerceIn(0, 3) == 0) continue
            if (previousOrdinal >= 0) {
                val previous = events[previousOrdinal]
                spans.add(
                    FlexTempoSpan(
                        firstEventOrdinal = previousOrdinal,
                        endEventOrdinal = ordinal,
                        start = previous.time,
                        end = marker.time,
                    )
                )
            }
            previousOrdinal = ordinal
        }
        return spans
    }

    /**
     * TahoeDuration.candidateMeanBpms containment: include only spans whose first and last
     * events both lie inside the candidate. Candidate endpoints map to full event ordinals
     * like candidate.firstBeat/lastBeat; target breaks on the first span past the candidate end.
     */
    private fun containedFlexSpans(
        info: TransitionInfo,
        startSec: Double,
        endSec: Double,
    ): List<FlexTempoSpan> {
        val events = orderedFlexEvents(info)
        val spans = flexTempoSpans(events)
        if (spans.isEmpty()) return emptyList()
        val firstOrdinal = events.indexOfFirst { it.time >= startSec - EPS }
        val lastOrdinal = events.indexOfLast { it.time <= endSec + EPS }
        if (firstOrdinal < 0 || lastOrdinal < firstOrdinal) return emptyList()
        val selected = ArrayList<FlexTempoSpan>()
        for (span in spans) {
            if (span.firstEventOrdinal < firstOrdinal) continue
            if (span.endEventOrdinal > lastOrdinal) break
            selected.add(span)
        }
        return selected
    }

    /** First/point tempo spans for the non-mean lookups: real flex spans or legacy bar spans. */
    private fun fallbackTempoSpans(info: TransitionInfo): List<BpmSpan> =
        if (info.flexEvents.isNotEmpty()) {
            flexTempoSpans(info).mapNotNull { span ->
                val bpm = span.bpm
                if (bpm > 0.0 && bpm.isFinite()) BpmSpan(span.start, span.end, bpm) else null
            }
        } else {
            barTempoSpans(info)
        }

    /**
     * One span per consecutive pair of non-short (bar/section) events for the reduced model,
     * mirroring TahoeFlexEvent.tempoSpans. BPM = 60 * beatIntervals / elapsed; beatIntervals
     * comes from the downbeat bar distance times beats-per-bar. Target candidateMeanBpm
     * averages these spans (unweighted) for the spans fully inside the candidate.
     */
    private fun barTempoSpans(info: TransitionInfo): List<BpmSpan> {
        val downbeats = info.downbeatList
        if (downbeats.size < 2) return emptyList()
        val beatsPerBar = info.beatsPerBar.coerceAtLeast(1)
        val spans = ArrayList<BpmSpan>()
        for (index in 0 until downbeats.size - 1) {
            val first = downbeats[index]
            val second = downbeats[index + 1]
            val elapsed = second.time - first.time
            val bars = (second.barIndex - first.barIndex).coerceAtLeast(1)
            if (!(elapsed > 0.0) || !elapsed.isFinite()) continue
            val bpm = 60.0 * (bars * beatsPerBar) / elapsed
            if (bpm > 0.0 && bpm.isFinite()) spans.add(BpmSpan(first.time, second.time, bpm))
        }
        return spans
    }

    /**
     * BPM of the bar/flex tempo span covering a candidate's first beat. And-Mix's
     * TahoeDuration.candidateTempos resolves candidate BPM from the stable range that contains
     * the candidate anchor; when no stable-range map is published (legacy fixtures) we fall
     * back to the local bar span, or to the real flex event span when flex events exist.
     */
    fun candidateBpm(info: TransitionInfo, atSec: Double): Double {
        // Target TahoeDuration.candidateTempos pairs TahoeFlexEvent stable ranges with tempo
        // segments; candidateBpm returns the segment BPM of the stable range containing the
        // candidate anchor. Our bridge builds beatStabilityMap 1:1 from tempoSegments.
        val ranges = info.beatStabilityMap
        if (ranges.isNotEmpty() && ranges.size == info.tempoSegments.size) {
            val index = ranges.indexOfFirst {
                atSec >= it.startTime - EPS && atSec <= it.endTime + EPS
            }
            if (index >= 0) {
                val bpm = info.tempoSegments[index].bpm
                if (bpm > 0.0 && bpm.isFinite()) return bpm
            }
        }
        if (info.flexEvents.isNotEmpty()) {
            // Real flex events: use the event tempo span starting at the candidate anchor,
            // mirroring the half-open [firstBeat, endBeat) stable-range lookup.
            for (span in flexTempoSpans(info)) {
                if (!(span.bpm > 0.0) || !span.bpm.isFinite()) continue
                if (atSec >= span.start - EPS && atSec < span.end - EPS) return span.bpm
            }
        } else {
            // No stable-range map (unit fixtures/legacy callers): fall back to the local bar span
            // before the raw two-segment Apple average.
            for (span in barTempoSpans(info)) {
                if (atSec >= span.start - EPS && atSec < span.end + EPS) return span.bpm
            }
        }
        for (segment in info.tempoSegments) {
            if (!(segment.bpm > 0.0) || !segment.bpm.isFinite()) continue
            if (atSec >= segment.startTime - EPS && atSec < segment.endTime + EPS) return segment.bpm
        }
        return 0.0
    }

    fun fallbackBpm(info: TransitionInfo): Double =
        if (info.averageTempo > 0.0 && info.averageTempo.isFinite()) info.averageTempo else DEFAULT_BPM
}
