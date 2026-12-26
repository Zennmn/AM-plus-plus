package dev.amautomix.automix.scheduler

import dev.amautomix.automix.catalog.RelativeTime
import dev.amautomix.automix.catalog.StyleDef
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln

/**
 * Stepped time-stretch schedule, ported from And-Mix's apple-schedule reference
 * (stage2/apple-schedule/step_boundaries.c, step_schedule.c, dual_schedule.c,
 * tempo_relationship.c, fallback_style.c and the smoke.c vectors).
 *
 * Everything here is pure JVM: it is the 25G83/27.2.1 "sound clock" machinery that turns a
 * candidate region + the beat-matched rates into per-lane rate ramps, grid boundaries and
 * time-stretching steps. In the 27.2.1 styles the rate ramp itself is linear (curve tag 128,
 * AppleAutomationRamp.LINEAR), so the stretch of a song interval is the closed-form integral
 * of 1/rate; mapPoint / mapSongPoint are its inverse and forward functions.
 *
 * Not wired into playback yet: AutoMixController still drives two ExoPlayer decks through
 * PlaybackParameters. The bridge uses [ratePlacement] + [resolveStyleRateRamp] for the rate
 * window (replacing the earlier outgoing-only ts_rate anchor read).
 */

/** A linear rate ramp over a song-time window (am_apple_resolve_rate_ramp, curve tag 128). */
data class RateRamp(
    val startRate: Double,
    val endRate: Double,
    val songStart: Double,
    val songEnd: Double
) {
    /** am_apple_automation_ramp_value for the linear tag: end at/after the end, start at/before it. */
    fun rateAt(song: Double): Double {
        if (!(songEnd > songStart)) return if (song >= songEnd) endRate else startRate
        return when {
            song <= songStart -> startRate
            song >= songEnd -> endRate
            else -> startRate + (endRate - startRate) * (song - songStart) / (songEnd - songStart)
        }
    }
}

data class RatePlacement(
    val effectStart: RelativeTime,
    val effectEnd: RelativeTime,
    val rateStart: RelativeTime,
    val rateEnd: RelativeTime,
    /** The style's ts_rate endpoint values (e.g. 1->2 outgoing, 2->1 incoming); null on old fixtures. */
    val rateStartValue: Double? = null,
    val rateEndValue: Double? = null,
)

data class ClockOrigin(val song: Double, val stretchedSong: Double, val transition: Double)

data class PlaybackPoint(val song: Double, val stretchedSong: Double, val transition: Double)

data class TimeStretchingStep(
    val songStart: Double,
    val songEnd: Double,
    val stretchedStart: Double,
    val stretchedEnd: Double,
    val transitionStart: Double,
    val transitionEnd: Double
)

data class TransitionRates(
    val outgoingStart: Double,
    val outgoingEnd: Double,
    val incomingStart: Double,
    val incomingEnd: Double
)

data class BeatMatchedLane(
    val regionStart: Double,
    val regionEnd: Double,
    val beatIntervals: Double,
    val origin: ClockOrigin,
    val anchors: List<Double>
)

data class StyleRatePlacements(val outgoing: RatePlacement?, val incoming: RatePlacement?)

data class Style8LaneTiming(
    val regionStart: Double,
    val regionEnd: Double,
    val beatIntervals: Double,
    val songOrigin: Double,
    val transitionOrigin: Double,
    val previous: PlaybackEndState? = null
)

/** The previous lane state: song position and the matching stretched position. */
data class PlaybackEndState(val song: Double, val stretchedSong: Double)

data class Style8Boundaries(
    val outgoingOnly: Double,
    val common: List<Double>,
    val incomingOnly: Double
)

data class LaneSelection(val transitionStart: Double, val transitionEnd: Double, val rate: Double)

object RateSchedule {
    private const val EPSILON = 1e-12

    // ---- style rate ramp resolution (am_apple_resolve_style_rate_ramp) ----

    /**
     * Extracts the per-lane rate anchors from a 27.2.1 style: the TIME_STRETCHING instruction
     * placement is the "effect" window, and its ts_rate automation anchors (relative to that
     * placement) are the rate window. And-Mix generates the 25G83 equivalent as
     * rate_styles.generated.h (fallback_style.c:143-163).
     */
    fun ratePlacement(style: StyleDef?, outgoing: Boolean): RatePlacement? {
        if (style == null) return null
        val instructions = if (outgoing) style.outgoing else style.incoming
        val instruction = instructions.firstOrNull { it.name == "TIME_STRETCHING" } ?: return null
        val automation = instruction.automations.firstOrNull { it.parameterId == "ts_rate" } ?: return null
        return RatePlacement(
            effectStart = instruction.placement.start,
            effectEnd = instruction.placement.end,
            rateStart = automation.startTime,
            rateEnd = automation.endTime,
            rateStartValue = automation.startValue.defaultValue,
            rateEndValue = automation.endValue.defaultValue,
        )
    }

    /**
     * am_apple_resolve_rate_ramp: resolve the two relative anchors into the region (or the
     * placement window), clamp to it and collapse a reversed window onto its midpoint.
     * Returns null for non-finite input or non-positive rates.
     */
    fun resolveRateRamp(
        regionStart: Double,
        regionEnd: Double,
        placementSpan: Double,
        first: RelativeTime,
        last: RelativeTime,
        firstRate: Double,
        lastRate: Double
    ): RateRamp? {
        if (!regionStart.isFinite() || !regionEnd.isFinite() || regionEnd < regionStart) return null
        if (!placementSpan.isFinite() || placementSpan < 0.0) return null
        if (!first.relative.isFinite() || !first.offsetSeconds.isFinite()) return null
        if (!last.relative.isFinite() || !last.offsetSeconds.isFinite()) return null
        if (!(firstRate > 0.0) || !(lastRate > 0.0) || !firstRate.isFinite() || !lastRate.isFinite()) return null
        fun resolve(point: RelativeTime): Double {
            val absolute = regionStart + placementSpan * point.relative + point.offsetSeconds
            return when {
                absolute < regionStart -> regionStart
                regionEnd < absolute -> regionEnd
                else -> absolute
            }
        }
        var begin = resolve(first)
        var end = resolve(last)
        if (!begin.isFinite() || !end.isFinite()) return null
        if (end < begin) {
            begin += (end - begin) * 0.5
            end = begin
        }
        return RateRamp(firstRate, lastRate, begin, end)
    }

    /**
     * am_apple_resolve_style_rate_ramp: two stages — the TIME_STRETCHING placement inside the
     * candidate region, then the ts_rate anchors inside that window.
     */
    fun resolveStyleRateRamp(
        placement: RatePlacement,
        regionStart: Double,
        regionEnd: Double,
        startRate: Double,
        endRate: Double
    ): RateRamp? {
        val outer = resolveRateRamp(
            regionStart, regionEnd, regionEnd - regionStart,
            placement.effectStart, placement.effectEnd, 1.0, 1.0
        ) ?: return null
        return resolveRateRamp(
            outer.songStart, outer.songEnd, outer.songEnd - outer.songStart,
            placement.rateStart, placement.rateEnd, startRate, endRate
        )
    }

    // ---- beat-matched rates (am_apple_beat_matched_rates) ----

    /**
     * Ratio = multiplier * incomingIntervals / outgoingIntervals; the outgoing ends at
     * outSpan / adjustedSpan and the incoming starts on a linear ramp from adjustedSpan/outSpan
     * up to 1 across [incomingStart - adjustedSpan, incomingEnd], sampled at incomingStart.
     */
    fun beatMatchedRates(
        outgoingStart: Double,
        outgoingEnd: Double,
        incomingStart: Double,
        incomingEnd: Double,
        outgoingIntervals: Double,
        incomingIntervals: Double,
        relationshipIndex: Int
    ): TransitionRates? {
        val multipliers = doubleArrayOf(0.5, 1.0, 2.0)
        if (relationshipIndex !in 0..2) return null
        if (!(outgoingIntervals > 0.0) || !(incomingIntervals > 0.0)) return null
        val outSpan = outgoingEnd - outgoingStart
        val inSpan = incomingEnd - incomingStart
        if (!outSpan.isFinite() || !(outSpan > 0.0)) return null
        if (!inSpan.isFinite() || !(inSpan > 0.0)) return null
        val ratio = multipliers[relationshipIndex] * incomingIntervals / outgoingIntervals
        if (!(ratio > 0.0) || !ratio.isFinite()) return null
        val adjustedSpan = inSpan / ratio
        val outgoingEndRate = outSpan / adjustedSpan
        val incomingInitial = adjustedSpan / outSpan
        val rampStart = incomingStart - adjustedSpan
        if (!outgoingEndRate.isFinite() || !(outgoingEndRate > 0.0)) return null
        if (!incomingInitial.isFinite() || !(incomingInitial > 0.0) || !rampStart.isFinite()) return null
        val incomingStartRate = rateSample(incomingInitial, 1.0, rampStart, incomingEnd, incomingStart)
        return TransitionRates(1.0, outgoingEndRate, incomingStartRate, 1.0)
    }

    /** am_apple_automation_ramp_value, linear tag: end at/after the end, start at/before it. */
    fun rateSample(startValue: Double, endValue: Double, startTime: Double, endTime: Double, time: Double): Double {
        if (!(time < endTime)) return endValue
        if (!(startTime < time)) return startValue
        val u = (time - startTime) / (endTime - startTime)
        return startValue + (endValue - startValue) * u
    }

    // ---- boundary generation (am_apple_generate_boundaries) ----

    /**
     * Fills the grid between the anchors: a point is only inserted while two whole steps still
     * fit before the anchor; the final anchor is always kept. Returns null for invalid input and
     * an empty list when the anchors are empty or closer than one step.
     */
    fun generateBoundaries(anchors: List<Double>, preferredStep: Double): List<Double>? {
        if (!preferredStep.isFinite() || preferredStep <= 0.0) return null
        if (!(preferredStep + preferredStep).isFinite()) return null
        for (index in anchors.indices) {
            val value = anchors[index]
            if (!value.isFinite()) return null
            if (index > 0 && value <= anchors[index - 1]) return null
        }
        if (anchors.isEmpty()) return emptyList()
        var previous = anchors[0]
        val end = anchors.last()
        val span = end - previous
        if (!span.isFinite()) return null
        if (span < preferredStep) return emptyList()

        val output = ArrayList<Double>()
        output.add(previous)
        val twoSteps = preferredStep + preferredStep
        for (index in anchors.indices) {
            val anchor = anchors[index]
            var remaining = anchor - previous
            while (twoSteps <= remaining) {
                previous += preferredStep
                output.add(previous)
                remaining = anchor - previous
            }
            if (index + 1 == anchors.size) {
                if (previous != anchor) {
                    previous = anchor
                    output.add(previous)
                }
            } else if (remaining >= preferredStep) {
                previous = anchor
                output.add(previous)
            }
        }
        return output
    }

    /** am_apple_prepare_lane_anchors: sort ascending and drop duplicates. Null when non-finite. */
    fun prepareLaneAnchors(preferred: List<Double>): List<Double>? {
        val sorted = ArrayList<Double>(4)
        for (time in preferred) {
            if (!time.isFinite()) return null
            var index = 0
            while (index < sorted.size && sorted[index] < time) index++
            if (index < sorted.size && sorted[index] == time) continue
            sorted.add(index, time)
        }
        return sorted
    }

    // ---- clock mapping ----

    /**
     * am_apple_prepare_clock_origin: the stretched origin inherits the previous lane state's
     * song/stretched offset (smoke.c uses prior {song 12, stretched 11.5} -> 15 + (11.5 - 12)).
     */
    fun prepareClockOrigin(song: Double, transition: Double, previous: PlaybackEndState?): ClockOrigin {
        val stretchedSong = if (previous == null) {
            song
        } else {
            song + (previous.stretchedSong - previous.song)
        }
        return ClockOrigin(song, stretchedSong, transition)
    }

    /** Forward map: stretched time consumed from the origin up to [song]. */
    fun stretchedAtSong(origin: ClockOrigin, ramp: RateRamp, song: Double): Double {
        if (!(song > origin.song)) return origin.stretchedSong + (song - origin.song)
        var a = origin.song
        var consumed = 0.0
        val edges = edgesOf(ramp, origin.song)
        for (edge in edges) {
            val b = edge
            if (b <= a) continue
            if (song <= b) return origin.stretchedSong + consumed + segmentSpan(ramp, a, song)
            consumed += segmentSpan(ramp, a, b)
            a = b
        }
        return origin.stretchedSong + consumed + (song - a) / ramp.rateAt(a)
    }

    /**
     * Inverse map: the song position whose stretched distance from the origin equals
     * [stretched] - origin.stretchedSong. Closed form per segment (linear-in-song rate):
     * within the window the stretch is W/(r1-r0) * ln(rate/r0), so rate = r0 * exp(...).
     */
    fun songAtStretched(origin: ClockOrigin, ramp: RateRamp, stretched: Double): Double {
        val target = stretched - origin.stretchedSong
        if (target <= 0.0) return origin.song + target
        var a = origin.song
        var consumed = 0.0
        val nodes = ArrayList<Double>()
        nodes.add(origin.song)
        nodes.addAll(edgesOf(ramp, origin.song))
        for (index in 1 until nodes.size) {
            val previous = nodes[index - 1]
            val node = nodes[index]
            val span = segmentSpan(ramp, previous, node)
            if (target <= consumed + span) {
                val remaining = target - consumed
                if (isLinearSegment(ramp, previous, node)) {
                    val rateA = ramp.rateAt(previous)
                    val rateB = ramp.rateAt(node)
                    if (abs(rateB - rateA) < EPSILON) return previous + remaining * rateA
                    val rate = rateA * exp(remaining * (rateB - rateA) / (node - previous))
                    return previous + (rate - rateA) * (node - previous) / (rateB - rateA)
                }
                return previous + remaining * ramp.rateAt(previous)
            }
            consumed += span
            a = node
        }
        return a + (target - consumed) * ramp.rateAt(a)
    }

    private fun edgesOf(ramp: RateRamp, from: Double): List<Double> {
        val edges = java.util.TreeSet<Double>()
        if (ramp.songStart > from) edges.add(ramp.songStart)
        if (ramp.songEnd > from) edges.add(ramp.songEnd)
        return edges.toList()
    }

    private fun isLinearSegment(ramp: RateRamp, a: Double, b: Double): Boolean =
        ramp.songEnd > ramp.songStart && a >= ramp.songStart - EPSILON && b <= ramp.songEnd + EPSILON

    private fun segmentSpan(ramp: RateRamp, a: Double, b: Double): Double {
        if (!(b > a)) return 0.0
        if (isLinearSegment(ramp, a, b)) {
            val rateA = ramp.rateAt(a)
            val rateB = ramp.rateAt(b)
            if (abs(rateB - rateA) < EPSILON) return (b - a) / rateA
            return (b - a) / (rateB - rateA) * ln(rateB / rateA)
        }
        return (b - a) / ramp.rateAt(a)
    }

    // ---- playback points / steps ----

    /** am_apple_map_point: transition time -> playback point (stretched advances 1:1). */
    fun mapPoint(origin: ClockOrigin, ramp: RateRamp, transitionTime: Double): PlaybackPoint {
        val stretched = origin.stretchedSong + (transitionTime - origin.transition)
        val song = songAtStretched(origin, ramp, stretched)
        return PlaybackPoint(song, stretched, transitionTime)
    }

    /** am_apple_map_song_point: song time -> playback point. */
    fun mapSongPoint(origin: ClockOrigin, ramp: RateRamp, song: Double): PlaybackPoint {
        val stretched = stretchedAtSong(origin, ramp, song)
        val transition = origin.transition + (stretched - origin.stretchedSong)
        return PlaybackPoint(song, stretched, transition)
    }

    /**
     * am_apple_measure_stretched_span: stretched duration of a song range. Endpoints before the
     * origin song run 1:1 (the native pre-origin branch); a null ramp means no stretching.
     */
    fun measureStretchedSpan(
        rangeStart: Double,
        rangeEnd: Double,
        origin: ClockOrigin,
        ramp: RateRamp?
    ): Double? {
        if (!rangeStart.isFinite() || !rangeEnd.isFinite() || rangeEnd < rangeStart) return null
        if (!origin.song.isFinite() || !origin.stretchedSong.isFinite()) return null
        fun stretchedAt(song: Double): Double =
            if (ramp != null && song >= origin.song) stretchedAtSong(origin, ramp, song)
            else origin.stretchedSong + (song - origin.song)
        val span = stretchedAt(rangeEnd) - stretchedAt(rangeStart)
        return if (span.isFinite() && span >= 0.0) span else null
    }

    /**
     * am_apple_evaluate_boundaries: map each boundary (transition time) to a playback point;
     * boundaries before the origin's transition advance 1:1.
     */
    fun evaluateBoundaries(origin: ClockOrigin, ramp: RateRamp, boundaries: List<Double>): List<PlaybackPoint>? {
        if (!origin.song.isFinite() || !origin.stretchedSong.isFinite() || !origin.transition.isFinite()) return null
        if (!ramp.startRate.isFinite() || !(ramp.startRate > 0.0)) return null
        if (!ramp.endRate.isFinite() || !(ramp.endRate > 0.0)) return null
        if (!ramp.songStart.isFinite() || !ramp.songEnd.isFinite() || ramp.songEnd < ramp.songStart) return null
        val points = ArrayList<PlaybackPoint>(boundaries.size)
        for (index in boundaries.indices) {
            val time = boundaries[index]
            if (!time.isFinite()) return null
            if (index > 0 && time <= boundaries[index - 1]) return null
            val point = if (time < origin.transition) {
                val stretched = origin.stretchedSong + (time - origin.transition)
                PlaybackPoint(origin.song + (stretched - origin.stretchedSong), stretched, time)
            } else {
                mapPoint(origin, ramp, time)
            }
            if (!point.song.isFinite() || !point.stretchedSong.isFinite()) return null
            points.add(point)
        }
        return points
    }

    /** am_apple_pack_steps: consecutive playback points become time-stretching steps. */
    fun packSteps(points: List<PlaybackPoint>): List<TimeStretchingStep> {
        if (points.size < 2) return emptyList()
        val steps = ArrayList<TimeStretchingStep>(points.size - 1)
        for (index in 1 until points.size) {
            val first = points[index - 1]
            val last = points[index]
            steps.add(
                TimeStretchingStep(
                    songStart = first.song,
                    songEnd = last.song,
                    stretchedStart = first.stretchedSong,
                    stretchedEnd = last.stretchedSong,
                    transitionStart = first.transition,
                    transitionEnd = last.transition
                )
            )
        }
        return steps
    }

    /** am_apple_playback_rate: song span over stretched span; zero when not positive. */
    fun playbackRate(step: TimeStretchingStep): Double {
        val stretched = step.stretchedEnd - step.stretchedStart
        if (!(stretched > 0.0) || !stretched.isFinite()) return 0.0
        val song = step.songEnd - step.songStart
        if (!(song >= 0.0) || !song.isFinite()) return 0.0
        return song / stretched
    }

    /** am_apple_select_dual: first step whose transition range contains [time]. */
    fun selectDual(
        outgoing: List<TimeStretchingStep>,
        incoming: List<TimeStretchingStep>,
        transitionTime: Double
    ): Pair<LaneSelection?, LaneSelection?> {
        fun pick(steps: List<TimeStretchingStep>): LaneSelection? {
            val step = steps.firstOrNull { it.transitionEnd > transitionTime } ?: return null
            if (transitionTime < step.transitionStart) return null
            return LaneSelection(step.transitionStart, step.transitionEnd, playbackRate(step))
        }
        return pick(outgoing) to pick(incoming)
    }

    // ---- lane / style 8 builders ----

    /** am_apple_build_beat_matched_steps: both lanes' steps for the chosen style's rate anchors. */
    fun buildBeatMatchedSteps(
        lanes: List<BeatMatchedLane>,
        relationshipIndex: Int,
        placements: StyleRatePlacements,
        preferredStep: Double
    ): Pair<List<TimeStretchingStep>, List<TimeStretchingStep>>? {
        if (lanes.size != 2) return null
        val rates = beatMatchedRates(
            lanes[0].regionStart, lanes[0].regionEnd,
            lanes[1].regionStart, lanes[1].regionEnd,
            lanes[0].beatIntervals, lanes[1].beatIntervals,
            relationshipIndex
        ) ?: return null
        val outgoing = buildLane(lanes[0], rates.outgoingStart, rates.outgoingEnd, placements.outgoing, preferredStep)
            ?: return null
        val incoming = buildLane(lanes[1], rates.incomingStart, rates.incomingEnd, placements.incoming, preferredStep)
            ?: return null
        return outgoing to incoming
    }

    private fun buildLane(
        lane: BeatMatchedLane,
        startRate: Double,
        endRate: Double,
        placement: RatePlacement?,
        preferredStep: Double
    ): List<TimeStretchingStep>? {
        if (placement == null) return null
        val ramp = resolveStyleRateRamp(placement, lane.regionStart, lane.regionEnd, startRate, endRate)
            ?: return null
        val boundaries = generateBoundaries(lane.anchors, preferredStep) ?: return null
        val points = evaluateBoundaries(lane.origin, ramp, boundaries) ?: return null
        return packSteps(points)
    }

    /**
     * am_apple_resolve_style8_boundaries: outgoing-only at 0, the three common boundaries
     * (outgoing span, midpoint, incoming start = max(0, outgoingSpan - incomingSpan)) and
     * incoming-only at the outgoing span.
     */
    fun resolveStyle8Boundaries(outgoingSpan: Double, incomingSpan: Double): Style8Boundaries? {
        if (!outgoingSpan.isFinite() || outgoingSpan < 0.0) return null
        if (!incomingSpan.isFinite() || incomingSpan < 0.0) return null
        val incomingStart = (outgoingSpan - incomingSpan).coerceAtLeast(0.0)
        val midpoint = incomingStart + (outgoingSpan - incomingStart) * 0.5
        return Style8Boundaries(
            outgoingOnly = 0.0,
            common = listOf(outgoingSpan, midpoint, incomingStart),
            incomingOnly = outgoingSpan
        )
    }

    /**
     * am_apple_resolve_style8_candidate_boundaries: measure each lane's stretched span on a
     * temporary clock whose song and stretched origins both equal the region start.
     */
    fun resolveStyle8CandidateBoundaries(
        regionStarts: List<Double>,
        regionEnds: List<Double>,
        incomingIntervals: List<Double>,
        relationshipIndex: Int,
        placements: StyleRatePlacements
    ): Style8Boundaries? {
        if (regionStarts.size != 2 || regionEnds.size != 2 || incomingIntervals.size != 2) return null
        val rates = beatMatchedRates(
            regionStarts[0], regionEnds[0], regionStarts[1], regionEnds[1],
            incomingIntervals[0], incomingIntervals[1], relationshipIndex
        ) ?: return null
        val starts = listOf(rates.outgoingStart, rates.incomingStart)
        val ends = listOf(rates.outgoingEnd, rates.incomingEnd)
        val placement = listOf(placements.outgoing, placements.incoming)
        val spans = DoubleArray(2)
        for (lane in 0..1) {
            val lanePlacement = placement[lane] ?: return null
            val ramp = resolveStyleRateRamp(
                lanePlacement, regionStarts[lane], regionEnds[lane], starts[lane], ends[lane]
            ) ?: return null
            val origin = ClockOrigin(regionStarts[lane], regionStarts[lane], 0.0)
            spans[lane] = measureStretchedSpan(regionStarts[lane], regionEnds[lane], origin, ramp) ?: return null
        }
        return resolveStyle8Boundaries(spans[0], spans[1])
    }

    /** am_apple_build_style8_steps: lane anchors from the style 8 boundary table. */
    fun buildStyle8Steps(
        timing: List<Style8LaneTiming>,
        boundaries: Style8Boundaries,
        relationshipIndex: Int,
        placements: StyleRatePlacements,
        preferredStep: Double
    ): Pair<List<TimeStretchingStep>, List<TimeStretchingStep>>? {
        if (timing.size != 2 || boundaries.common.size != 3) return null
        val outgoingRaw = listOf(boundaries.outgoingOnly) + boundaries.common
        val incomingRaw = boundaries.common + listOf(boundaries.incomingOnly)
        val outgoingAnchors = prepareLaneAnchors(outgoingRaw) ?: return null
        val incomingAnchors = prepareLaneAnchors(incomingRaw) ?: return null
        val lanes = listOf(
            BeatMatchedLane(
                timing[0].regionStart, timing[0].regionEnd, timing[0].beatIntervals,
                prepareClockOrigin(timing[0].songOrigin, timing[0].transitionOrigin, timing[0].previous),
                outgoingAnchors
            ),
            BeatMatchedLane(
                timing[1].regionStart, timing[1].regionEnd, timing[1].beatIntervals,
                prepareClockOrigin(timing[1].songOrigin, timing[1].transitionOrigin, timing[1].previous),
                incomingAnchors
            )
        )
        return buildBeatMatchedSteps(lanes, relationshipIndex, placements, preferredStep)
    }
}
