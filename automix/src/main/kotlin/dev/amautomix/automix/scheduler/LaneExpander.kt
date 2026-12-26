package dev.amautomix.automix.scheduler

import dev.amautomix.automix.catalog.Curve
import dev.amautomix.automix.catalog.StyleDef

/**
 * One instruction automation resolved to absolute song seconds and concrete
 * values. Mirrors And-Mix TahoeStyleCatalog27.ResolvedRamp.
 */
data class ResolvedRamp(
    val instructionName: String,
    val parameterId: String,
    val startSec: Double,
    val endSec: Double,
    val startValue: Double,
    val endValue: Double,
    val curve: Curve
) {
    fun sample(songSec: Double): Double {
        if (endSec <= startSec) {
            return if (songSec >= startSec) endValue else startValue
        }
        if (songSec <= startSec) return startValue
        if (songSec >= endSec) return endValue
        val u = (songSec - startSec) / (endSec - startSec)
        return startValue + (endValue - startValue) * curve.apply(u)
    }
}

/** One sampled automation point in song-local seconds. */
data class AutomationPoint(
    val timeSec: Double,
    val value: Double
)

/** A resolved parameter track for one lane. */
data class LaneTrack(
    val instructionName: String,
    val parameterId: String,
    val points: List<AutomationPoint>
) {
    val startSec: Double get() = points.firstOrNull()?.timeSec ?: 0.0
    val endSec: Double get() = points.lastOrNull()?.timeSec ?: startSec

    fun valueAt(songSec: Double): Double {
        if (points.isEmpty()) return 0.0
        if (songSec <= points.first().timeSec) return points.first().value
        if (songSec >= points.last().timeSec) return points.last().value
        for (index in 1 until points.size) {
            val right = points[index]
            if (songSec <= right.timeSec) {
                val left = points[index - 1]
                val span = right.timeSec - left.timeSec
                if (span <= 0.0) return right.value
                val fraction = (songSec - left.timeSec) / span
                return left.value + (right.value - left.value) * fraction
            }
        }
        return points.last().value
    }
}

/**
 * Expands TransitionStyles instructions into per-lane time/value series.
 *
 * Placement (automix-impl.md Stage 5):
 *   relative == 1 -> end + offset
 *   otherwise     -> start + (end - start) * relative + offset
 *
 * Automations resolve their start/end times against the placement interval,
 * then their scalar values against bpm / dynamic beat length.
 */
object LaneExpander {
    const val DEFAULT_SAMPLE_PERIOD_SECONDS: Double = 0.02

    fun resolveRamps(
        style: StyleDef,
        outgoingLane: Boolean,
        regionStartSec: Double,
        regionEndSec: Double,
        bpm: Double,
        dynamicBeatLengthSec: Double,
        clampToRegion: Boolean = false,
    ): List<ResolvedRamp> {
        if (!regionStartSec.isFinite() || !regionEndSec.isFinite()) return emptyList()
        if (regionEndSec < regionStartSec) return emptyList()
        val result = ArrayList<ResolvedRamp>()
        for (instruction in style.lane(outgoingLane)) {
            var placementStart = instruction.placement.resolveStart(regionStartSec, regionEndSec)
            var placementEnd = instruction.placement.resolveEnd(regionStartSec, regionEndSec)
            if (clampToRegion) {
                placementStart = placementStart.coerceIn(regionStartSec, regionEndSec)
                placementEnd = placementEnd.coerceIn(placementStart, regionEndSec)
            }
            for (automation in instruction.automations) {
                var startSec = automation.startTime.resolve(placementStart, placementEnd)
                var endSec = automation.endTime.resolve(placementStart, placementEnd)
                if (clampToRegion) {
                    startSec = startSec.coerceIn(placementStart, placementEnd)
                    endSec = endSec.coerceIn(placementStart, placementEnd)
                }
                if (endSec < startSec) {
                    val midpoint = startSec + (endSec - startSec) * 0.5
                    startSec = midpoint
                    endSec = midpoint
                }
                val startValue = automation.startValue.resolve(bpm, dynamicBeatLengthSec)
                val endValue = automation.endValue.resolve(bpm, dynamicBeatLengthSec)
                if (!startSec.isFinite() || !endSec.isFinite() ||
                    !startValue.isFinite() || !endValue.isFinite()
                ) {
                    continue
                }
                result.add(
                    ResolvedRamp(
                        instructionName = instruction.name,
                        parameterId = automation.parameterId,
                        startSec = startSec,
                        endSec = endSec,
                        startValue = startValue,
                        endValue = endValue,
                        curve = automation.curve
                    )
                )
            }
        }
        return result
    }

    /**
     * Piecewise evaluation matching Apple / And-Mix semantics: inside a ramp
     * interpolate, before the first ramp hold its start value, after the last
     * ended ramp hold its end value.
     */
    fun evaluateParameter(
        ramps: List<ResolvedRamp>,
        parameterId: String,
        songSec: Double,
        fallback: Double = 0.0
    ): Double {
        var first: ResolvedRamp? = null
        var active: ResolvedRamp? = null
        var lastEnded: ResolvedRamp? = null
        for (i in ramps.indices) {
            val ramp = ramps[i]
            if (ramp.parameterId != parameterId) continue
            if (first == null || ramp.startSec < first.startSec) first = ramp
            if (songSec >= ramp.startSec && songSec <= ramp.endSec) {
                active = ramp
            } else if (songSec > ramp.endSec) {
                if (lastEnded == null || ramp.endSec >= lastEnded.endSec) lastEnded = ramp
            }
        }
        val activeRamp = active
        if (activeRamp != null) return activeRamp.sample(songSec)
        val ended = lastEnded
        if (ended != null) return ended.endValue
        val head = first
        if (head != null) return head.startValue
        return fallback
    }

    /** Samples one parameter over [fromSec, toSec] with the given period. */
    fun sampleParameter(
        ramps: List<ResolvedRamp>,
        parameterId: String,
        fromSec: Double,
        toSec: Double,
        periodSec: Double = DEFAULT_SAMPLE_PERIOD_SECONDS
    ): List<AutomationPoint> {
        val start = if (fromSec.isFinite()) fromSec else 0.0
        val end = if (toSec.isFinite() && toSec >= start) toSec else start
        val step = if (periodSec.isFinite() && periodSec > 0.0) {
            periodSec
        } else {
            DEFAULT_SAMPLE_PERIOD_SECONDS
        }
        val result = ArrayList<AutomationPoint>()
        var time = start
        while (time < end - 1e-12) {
            result.add(AutomationPoint(time, evaluateParameter(ramps, parameterId, time)))
            time += step
        }
        if (result.isEmpty() || end - result[result.size - 1].timeSec > 1e-12) {
            result.add(AutomationPoint(end, evaluateParameter(ramps, parameterId, end)))
        }
        return result
    }

    /** Samples every parameter present in [ramps] over the ramp union. */
    fun tracks(
        ramps: List<ResolvedRamp>,
        periodSec: Double = DEFAULT_SAMPLE_PERIOD_SECONDS
    ): List<LaneTrack> {
        if (ramps.isEmpty()) return emptyList()
        val fromSec = ramps.minOf { it.startSec }
        val toSec = ramps.maxOf { it.endSec }
        return tracks(ramps, fromSec, toSec, periodSec)
    }

    fun tracks(
        ramps: List<ResolvedRamp>,
        fromSec: Double,
        toSec: Double,
        periodSec: Double = DEFAULT_SAMPLE_PERIOD_SECONDS
    ): List<LaneTrack> {
        if (ramps.isEmpty()) return emptyList()
        val firstByParameter = LinkedHashMap<String, ResolvedRamp>()
        for (ramp in ramps) {
            if (!firstByParameter.containsKey(ramp.parameterId)) {
                firstByParameter[ramp.parameterId] = ramp
            }
        }
        return firstByParameter.map { (parameterId, firstRamp) ->
            LaneTrack(
                instructionName = firstRamp.instructionName,
                parameterId = parameterId,
                points = sampleParameter(ramps, parameterId, fromSec, toSec, periodSec)
            )
        }
    }

    /** Finds the TIME_STRETCHING / ts_rate ramp used by the scheduler. */
    fun timeStretchRamp(ramps: List<ResolvedRamp>): ResolvedRamp? =
        ramps.firstOrNull {
            it.instructionName == "TIME_STRETCHING" && it.parameterId == "ts_rate"
        }
}
