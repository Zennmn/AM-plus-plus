package dev.amautomix.automix.planner

import dev.amautomix.automix.catalog.Curve
import dev.amautomix.automix.catalog.StyleDef
import dev.amautomix.automix.scheduler.LaneExpander
import dev.amautomix.automix.scheduler.PlaybackEndState
import dev.amautomix.automix.scheduler.ResolvedRamp
import dev.amautomix.automix.scheduler.StepSchedule
import java.util.TreeSet
import kotlin.math.abs
import kotlin.math.ln

/** Beat-domain admission and independent song-to-transition clocks for Core 27. */
object ScheduleAdmission {
    private const val DEFAULT_STEP_SECONDS = 0.2
    private const val SCHEDULE_CAPACITY = 1024
    private const val EPSILON = 1e-9

    /** Why a schedule admission stopped; usable as planner/test evidence. */
    enum class Failure {
        NONE,
        NUMERIC_BARS,
        STYLE_DATA_MISSING,
        EVENT_SPAN_MISSING,
        MISSING_TIME_STRETCH_RAMP,
        RATE_ENDPOINT_MISMATCH,
        RATE_CURVE_NOT_LINEAR,
        INVALID_LANE_SPAN,
        RATE_WINDOW_MISALIGNED,
        SCHEDULE_DURATION_OUT_OF_RANGE,
        INVALID_STEP_SCHEDULE
    }

    /**
     * ADMITTED: the target schedule was built.
     * REJECTED: target `scheduleRecipe` would return null.
     * UNDECIDED: data needed for ramp/schedule checks is absent; the caller keeps the
     * numeric gate result (existing behaviour).
     */
    enum class Outcome { ADMITTED, REJECTED, UNDECIDED }

    /** One lane's downbeat/event view needed by the target schedule admission. */
    data class SongView(
        val downbeatTimes: List<Double>,
        val eventOrdinals: List<Long>
    ) {
        /**
         * Target `Candidate.lastBeat() - Candidate.firstBeat()`: full event ordinal span
         * between the candidate's first and last downbeats. Null when the candidate's
         * downbeat indices are outside this view.
         */
        fun beatSpan(candidate: Candidate): Long? {
            val first = candidate.firstBeat?.toLong() ?: eventOrdinals.getOrNull(candidate.firstIndex) ?: return null
            val last = candidate.lastBeat?.toLong() ?: eventOrdinals.getOrNull(candidate.lastIndex) ?: return null
            return last - first
        }
    }

    /** Result of one schedule admission decision. */
    data class Result(
        val outcome: Outcome,
        val failure: Failure = Failure.NONE,
        val outgoingBars: Int = 0,
        val incomingBars: Int = 0,
        val scaledIncomingBars: Int = 0,
        val outgoingRamps: List<ResolvedRamp> = emptyList(),
        val incomingRamps: List<ResolvedRamp> = emptyList(),
        val schedule: AlignedSchedule? = null
    ) {
        /** True unless target's scheduleRecipe would reject the candidate. */
        val admits: Boolean get() = outcome != Outcome.REJECTED
    }

    /** One constant-rate step of the shared schedule, matching TahoeDuration.ScheduleStep. */
    data class Step(
        val songStart: Double,
        val songEnd: Double,
        val stretchedStart: Double,
        val stretchedEnd: Double,
        val transitionStart: Double,
        val transitionEnd: Double
    ) {
        val rate: Double
            get() {
                val stretched = stretchedEnd - stretchedStart
                return if (stretched > 0.0) (songEnd - songStart) / stretched else 0.0
            }
    }

    /** Host model of TahoeDuration.ScheduleProbe's two lanes. */
    data class AlignedSchedule(
        val outgoing: List<Step>,
        val incoming: List<Step>,
        val durationSeconds: Double
    )

    /** `TahoeStepSchedule.downbeatSongTimes`: candidate endpoints plus interior downbeats. */
    fun downbeatSongTimes(candidate: Candidate, downbeatTimes: List<Double>): List<Double> {
        val start = candidate.startSec
        val end = candidate.endSec
        if (!(end > start) || !start.isFinite() || !end.isFinite()) return emptyList()
        val times = ArrayList<Double>()
        times.add(start)
        for (time in downbeatTimes) {
            if (!(time > start + EPSILON && time < end - EPSILON)) continue
            if (time - times[times.size - 1] <= EPSILON) continue
            times.add(time)
        }
        if (end - times[times.size - 1] <= EPSILON) {
            times[times.size - 1] = end
        } else {
            times.add(end)
        }
        return times.toList()
    }

    /**
     * Numeric-only admission for fixtures lacking style data or event ordinals:
     * non-HipHop/Pop families require scaledInBars == outBars; HipHop/Pop only require
     * scaledInBars <= outBars and scaledInBars / outBars >= 1e-4.
     */
    fun numericAdmits(
        family: StrategyFamily,
        outgoingBars: Int,
        incomingBars: Int,
        relationshipIndex: Int
    ): Boolean {
        if (relationshipIndex !in 0..2) return false
        val scaledInBars = scaledIncomingBars(incomingBars, relationshipIndex)
        if (outgoingBars <= 0) return false
        if (scaledInBars.toDouble() / outgoingBars < 1e-4) return false
        if (scaledInBars > outgoingBars) return false
        val looseFamily = family == StrategyFamily.BEAT_MATCHED_HIPHOP ||
            family == StrategyFamily.BEAT_MATCHED_POP
        return looseFamily || scaledInBars == outgoingBars
    }

    /**
     * TahoePlanner27.resolveLane: region tempo rounded to a half BPM, then the
     * half-tempo delay-beat rule above 120 BPM, then
     * TahoeStyleCatalog27.resolveLaneRamps (LaneExpander.resolveRamps).
     */
    fun resolveLaneRamps(
        style: StyleDef,
        outgoing: Boolean,
        regionStartSec: Double,
        regionEndSec: Double,
        beatSpan: Long
    ): List<ResolvedRamp> {
        val beatCount = beatSpan.toDouble()
        val bpm = Math.rint(120.0 * beatCount / (regionEndSec - regionStartSec)) * 0.5
        val delayBeat = 60.0 / (if (bpm > 120.0) bpm * 0.5 else bpm)
        return LaneExpander.resolveRamps(style, outgoing, regionStartSec, regionEndSec, bpm, delayBeat, clampToRegion = true)
    }

    /**
     * TahoeStepSchedule.alignedBeatSchedule27, or null when the target would fail to
     * build the shared schedule.
     */
    fun alignedBeatSchedule27(
        outgoing: Candidate,
        incoming: Candidate,
        outgoingRamps: List<ResolvedRamp>,
        incomingRamps: List<ResolvedRamp>,
        outgoingDownbeats: List<Double>,
        incomingDownbeats: List<Double>,
        outgoingPrevious: PlaybackEndState? = null,
        incomingPrevious: PlaybackEndState? = null,
        scaleRatio: Double = 1.0,
    ): AlignedSchedule? = aligned(
        outgoing, incoming, outgoingRamps, incomingRamps,
        outgoingDownbeats, incomingDownbeats, outgoingPrevious, incomingPrevious, scaleRatio
    ).schedule

    /**
     * Full target admission for one candidate pair. Mirrors
     * TahoePlanner27.scheduleRecipe: numeric gate, lane ramp resolution, ramp
     * compatibility, then aligned schedule construction.
     */
    fun scheduleRecipe(
        family: StrategyFamily,
        style: StyleDef?,
        outgoing: Candidate,
        incoming: Candidate,
        relationshipIndex: Int,
        outgoingSong: SongView,
        incomingSong: SongView,
        outgoingPrevious: PlaybackEndState? = null,
        incomingPrevious: PlaybackEndState? = null
    ): Result {
        val outgoingDownbeats = downbeatSongTimes(outgoing, outgoingSong.downbeatTimes)
        val incomingDownbeats = downbeatSongTimes(incoming, incomingSong.downbeatTimes)
        val outgoingBars = outgoingDownbeats.size - 1
        val incomingBars = incomingDownbeats.size - 1
        val scaledInBars = scaledIncomingBars(incomingBars, relationshipIndex)
        val outgoingSpan = outgoingSong.beatSpan(outgoing)
        val incomingSpan = incomingSong.beatSpan(incoming)
        val scale = if (outgoingSpan != null && incomingSpan != null && outgoingSpan > 0) {
            Math.scalb(incomingSpan.toDouble() / outgoingSpan, relationshipIndex - 1)
        } else null
        if (outgoingSpan != null && outgoingSpan <= 0) return Result(Outcome.REJECTED, Failure.INVALID_LANE_SPAN)
        val partial = family.usesLastSection || style?.id == 8
        val numericOk = if (scale == null || style == null) {
            numericAdmits(family, outgoingBars, incomingBars, relationshipIndex)
        } else {
            relationshipIndex in 0..2 && scale > 0 && scale <= 1 + EPSILON && (partial || abs(scale - 1) <= EPSILON)
        }
        if (!numericOk) return Result(Outcome.REJECTED, Failure.NUMERIC_BARS, outgoingBars, incomingBars, scaledInBars)
        if (style == null) {
            return Result(
                outcome = Outcome.UNDECIDED,
                failure = Failure.STYLE_DATA_MISSING,
                outgoingBars = outgoingBars,
                incomingBars = incomingBars,
                scaledIncomingBars = scaledInBars
            )
        }
        if (scale == null || outgoingSpan == null) {
            return Result(Outcome.UNDECIDED, Failure.EVENT_SPAN_MISSING, outgoingBars, incomingBars, scaledInBars)
        }
        val bpm = Math.rint(120.0 * outgoingSpan / outgoing.durationSeconds) * 0.5
        if (!bpm.isFinite() || bpm <= 0) return Result(Outcome.REJECTED, Failure.INVALID_LANE_SPAN)
        val delay = 60.0 / (if (bpm > 120.0) bpm * 0.5 else bpm)
        val outgoingRamps = LaneExpander.resolveRamps(style, true, outgoing.startSec, outgoing.endSec, bpm, delay, true)
        val incomingRamps = LaneExpander.resolveRamps(style, false, incoming.startSec, incoming.endSec, bpm, delay, true)
        val alignment = aligned(
            outgoing, incoming, outgoingRamps, incomingRamps,
            outgoingDownbeats, incomingDownbeats, outgoingPrevious, incomingPrevious, scale
        )
        val schedule = alignment.schedule
        if (schedule == null) {
            return Result(
                outcome = Outcome.REJECTED,
                failure = alignment.failure,
                outgoingBars = outgoingBars,
                incomingBars = incomingBars,
                scaledIncomingBars = scaledInBars,
                outgoingRamps = outgoingRamps,
                incomingRamps = incomingRamps
            )
        }
        return Result(
            outcome = Outcome.ADMITTED,
            failure = Failure.NONE,
            outgoingBars = outgoingBars,
            incomingBars = incomingBars,
            scaledIncomingBars = scaledInBars,
            outgoingRamps = outgoingRamps,
            incomingRamps = incomingRamps,
            schedule = schedule
        )
    }

    private fun scaledIncomingBars(incomingBars: Int, relationshipIndex: Int): Int = when (relationshipIndex) {
        0 -> incomingBars / 2
        2 -> incomingBars * 2
        else -> incomingBars
    }

    private data class AlignResult(val schedule: AlignedSchedule?, val failure: Failure)

    /** Port of TahoeStepSchedule.alignedBeatSchedule27 with an explicit failure reason. */
    private fun aligned(
        outgoing: Candidate,
        incoming: Candidate,
        outgoingRamps: List<ResolvedRamp>,
        incomingRamps: List<ResolvedRamp>,
        outgoingDownbeats: List<Double>,
        incomingDownbeats: List<Double>,
        outgoingPrevious: PlaybackEndState?,
        incomingPrevious: PlaybackEndState?,
        scale: Double,
    ): AlignResult {
        val outSpan = outgoing.endSec - outgoing.startSec
        val inSpan = incoming.endSec - incoming.startSec
        if (!(outSpan > 0.0) || !(inSpan > 0.0) ||
            !outSpan.isFinite() || !inSpan.isFinite()
        ) {
            return AlignResult(null, Failure.INVALID_LANE_SPAN)
        }
        val outRate = LaneExpander.timeStretchRamp(outgoingRamps)
        val inRate = LaneExpander.timeStretchRamp(incomingRamps)
        if (outRate == null || inRate == null) {
            return AlignResult(null, Failure.MISSING_TIME_STRETCH_RAMP)
        }
        val unity = outRate.startValue == 1.0 && outRate.endValue == 1.0 &&
            inRate.startValue == 1.0 && inRate.endValue == 1.0
        if (!unity && (outRate.startValue != 1.0 || outRate.endValue != 2.0 ||
            inRate.startValue != 2.0 || inRate.endValue != 1.0)
        ) {
            return AlignResult(null, Failure.RATE_ENDPOINT_MISMATCH)
        }
        if (outRate.curve != Curve.LINEAR || inRate.curve != Curve.LINEAR) {
            return AlignResult(null, Failure.RATE_CURVE_NOT_LINEAR)
        }
        val from = outRate.startSec
        val to = outRate.endSec
        if (!(from >= outgoing.startSec && to > from && to <= outgoing.endSec) ||
            !(inRate.startSec >= incoming.startSec && inRate.endSec > inRate.startSec && inRate.endSec <= incoming.endSec) ||
            abs((from - outgoing.startSec) / outSpan - (inRate.startSec - incoming.startSec) / inSpan) > 1e-6 ||
            abs((to - outgoing.startSec) / outSpan - (inRate.endSec - incoming.startSec) / inSpan) > 1e-6
        ) return AlignResult(null, Failure.RATE_WINDOW_MISALIGNED)

        val exit = if (unity) 1.0 else outSpan / (inSpan / scale)
        if (exit <= 0 || !exit.isFinite()) return AlignResult(null, Failure.INVALID_LANE_SPAN)
        val outClock = BeatRatePlan.of(listOf(
            ScheduleRateRamp(from, to, 1.0, exit),
            ScheduleRateRamp(to, outgoing.endSec, exit, exit),
        ))
        val inClock = BeatRatePlan.of(listOf(
            ScheduleRateRamp(inRate.startSec, inRate.endSec, 1.0 / exit, 1.0),
            ScheduleRateRamp(inRate.endSec, incoming.endSec, 1.0, 1.0),
        ))
        val duration = outClock.durationFor(outgoing.startSec, outgoing.endSec)
        val inDuration = inClock.durationFor(incoming.startSec, incoming.endSec)
        if (!duration.isFinite() || !inDuration.isFinite() || duration < DEFAULT_STEP_SECONDS ||
            inDuration < DEFAULT_STEP_SECONDS || duration / DEFAULT_STEP_SECONDS >= SCHEDULE_CAPACITY
        ) return AlignResult(null, Failure.SCHEDULE_DURATION_OUT_OF_RANGE)

        val delay = (duration - inDuration).takeIf { it > EPSILON } ?: 0.0
        val outGrid = sortedSetOf(0.0, delay, duration)
        val inGrid = sortedSetOf(delay, duration)
        for (beat in outgoingDownbeats) {
            if (beat > outgoing.startSec && beat < outgoing.endSec) outGrid.add(outClock.durationFor(outgoing.startSec, beat))
        }
        for (beat in incomingDownbeats) {
            if (beat <= incoming.startSec || beat >= incoming.endSec) continue
            val time = delay + inClock.durationFor(incoming.startSec, beat)
            if (time > delay && time < duration) {
                inGrid.add(time)
                outGrid.add(time)
            }
        }

        fun lane(
            region: Candidate, clock: BeatRatePlan, ramp: ResolvedRamp, anchors: MutableSet<Double>,
            start: Double, previous: PlaybackEndState?,
        ): List<Step>? {
            val origin = stretchedOrigin(region.startSec, previous)
            if (!origin.isFinite()) return null
            val rampStart = start + clock.durationFor(region.startSec, ramp.startSec)
            val rampEnd = start + clock.durationFor(region.startSec, ramp.endSec)
            anchors.add(rampStart)
            anchors.add(rampEnd)
            val grid = TreeSet(StepSchedule.boundaries(anchors.toList(), DEFAULT_STEP_SECONDS, tolerance = 0.0))
            grid.add(rampStart)
            grid.add(rampEnd)
            if (start == 0.0 && delay > 0) grid.add(delay)
            val steps = ArrayList<Step>(grid.size)
            var last = start
            var song = region.startSec
            for (time in grid) {
                if (time - last <= EPSILON) continue
                val next = if (abs(time - duration) <= EPSILON) region.endSec
                    else clock.songAtOutput(region.startSec, time - start)
                val step = Step(song, next, origin + (last - start), origin + (time - start), last, time)
                if (next <= song || !step.rate.isFinite() || step.rate <= 0) return null
                steps.add(step)
                song = next
                last = time
            }
            return steps.takeIf { abs(last - duration) <= EPSILON && steps.size <= SCHEDULE_CAPACITY }
        }
        val left = lane(outgoing, outClock, outRate, outGrid, 0.0, outgoingPrevious)
        val right = lane(incoming, inClock, inRate, inGrid, delay, incomingPrevious)
        if (left == null || right == null) return AlignResult(null, Failure.INVALID_STEP_SCHEDULE)
        return AlignResult(AlignedSchedule(left, right, duration), Failure.NONE)
    }

    private fun stretchedOrigin(song: Double, previous: PlaybackEndState?): Double =
        if (previous == null) song else song + (previous.stretchedSong - previous.song)
}

/** Target TahoeDuration.RateRamp field order for the schedule clock. */
private data class ScheduleRateRamp(
    val start: Double,
    val end: Double,
    val startRate: Double,
    val endRate: Double
)

/**
 * Minimal port of TahoeBeatRatePlan (stage2/android/src/TahoeBeatRatePlan.java): only
 * the forward duration and inverse song mapping used by alignedBeatSchedule27.
 */
private class BeatRatePlan private constructor(
    private val start: DoubleArray,
    private val end: DoubleArray,
    private val from: DoubleArray,
    private val to: DoubleArray,
    private val stepped: Boolean
) {
    companion object {
        fun of(ramps: List<ScheduleRateRamp>): BeatRatePlan {
            val valid = ramps.filter {
                it.start.isFinite() && it.end.isFinite() &&
                    it.startRate.isFinite() && it.endRate.isFinite() &&
                    it.startRate > 0.0 && it.endRate > 0.0
            }.sortedBy { it.start }
            val n = valid.size
            val start = DoubleArray(n)
            val end = DoubleArray(n)
            val from = DoubleArray(n)
            val to = DoubleArray(n)
            for (index in 0 until n) {
                val ramp = valid[index]
                start[index] = ramp.start
                // Reversed endpoints collapse to their midpoint, matching the resolver.
                end[index] = if (ramp.end >= ramp.start) ramp.end else (ramp.start + ramp.end) / 2.0
                from[index] = ramp.startRate
                to[index] = ramp.endRate
            }
            val constantSteps = n > 0 && (0 until n).all { from[it] == to[it] }
            return BeatRatePlan(start, end, from, to, constantSteps)
        }
    }

    /** Instantaneous rate at a song position; unit outside every ramp window. */
    fun rateAtSong(song: Double): Double {
        if (!song.isFinite() || start.isEmpty()) return 1.0
        val index = segment(song)
        if (index < 0) return 1.0
        val span = end[index] - start[index]
        if (span <= 0.0) return to[index]
        val position = (song - start[index]) / span
        if (position <= 0.0) return from[index]
        if (position >= 1.0) return to[index]
        return from[index] + (to[index] - from[index]) * position
    }

    /** Output seconds consumed by the song span [fromSong, toSong]. */
    fun durationFor(fromSong: Double, toSong: Double): Double {
        if (!fromSong.isFinite() || !toSong.isFinite() || toSong <= fromSong) return 0.0
        if (start.isEmpty()) return toSong - fromSong
        var total = 0.0
        var cursor = fromSong
        var index = 0
        while (index < start.size && cursor < toSong) {
            if (end[index] > cursor) {
                if (start[index] > cursor) {
                    val gapEnd = minOf(start[index], toSong)
                    total += gapEnd - cursor
                    cursor = gapEnd
                    if (cursor >= toSong) break
                }
                val spanEnd = minOf(toSong, end[index])
                if (spanEnd > cursor) {
                    total += integral(cursor, spanEnd, index)
                    cursor = spanEnd
                }
            }
            index++
        }
        if (cursor < toSong) total += toSong - cursor
        return total
    }

    /** Song position after [outputSeconds] of playback starting at [songOrigin]. */
    fun songAtOutput(songOrigin: Double, outputSeconds: Double): Double {
        if (!songOrigin.isFinite() || !outputSeconds.isFinite() || outputSeconds <= 0.0) {
            return songOrigin
        }
        if (start.isEmpty()) return songOrigin + outputSeconds
        if (stepped) {
            var remaining = outputSeconds
            var cursor = songOrigin
            for (index in start.indices) {
                if (end[index] <= cursor) continue
                val spanStart = maxOf(cursor, start[index])
                if (spanStart > cursor) {
                    val gap = spanStart - cursor
                    if (remaining <= gap) return cursor + remaining
                    remaining -= gap
                    cursor = spanStart
                }
                val cost = (end[index] - cursor) / from[index]
                if (remaining <= cost) return cursor + remaining * from[index]
                remaining -= cost
                cursor = end[index]
            }
            return cursor + remaining
        }
        var remaining = outputSeconds
        var cursor = songOrigin
        for (index in start.indices) {
            val spanStart = maxOf(cursor, start[index])
            if (end[index] <= cursor) continue
            if (spanStart > cursor) {
                val gap = spanStart - cursor
                if (remaining <= gap) return cursor + remaining
                remaining -= gap
                cursor = spanStart
            }
            val spanEnd = end[index]
            if (spanEnd <= cursor) continue
            if (remaining <= durationFor(cursor, spanEnd)) {
                var low = cursor
                var high = spanEnd
                repeat(48) {
                    val mid = (low + high) / 2.0
                    if (durationFor(cursor, mid) < remaining) low = mid else high = mid
                }
                return (low + high) / 2.0
            }
            remaining -= integral(cursor, spanEnd, index)
            cursor = spanEnd
        }
        return cursor + remaining
    }

    private fun segment(song: Double): Int {
        var low = 0
        var high = start.size - 1
        var found = -1
        while (low <= high) {
            val mid = (low + high) ushr 1
            when {
                song < start[mid] -> high = mid - 1
                song > end[mid] || (song == end[mid] && mid < start.size - 1) -> low = mid + 1
                else -> {
                    found = mid
                    break
                }
            }
        }
        return found
    }

    /** Analytic integral of ds / rate over one linear-rate segment. */
    private fun integral(a: Double, b: Double, index: Int): Double {
        if (from[index] == to[index]) return (b - a) / from[index]
        val span = end[index] - start[index]
        if (span <= 0.0) return (b - a) / to[index]
        val beta = (to[index] - from[index]) / span
        val rateA = rateAtSong(a)
        val rateB = rateAtSong(b)
        if (abs(beta) < 1e-12 || rateA <= 0.0 || rateB <= 0.0) {
            val mean = (rateA + rateB) / 2.0
            return (b - a) / mean
        }
        return ln(rateB / rateA) / beta
    }
}
