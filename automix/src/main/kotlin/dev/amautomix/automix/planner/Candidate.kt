package dev.amautomix.automix.planner

/**
 * A downbeat-aligned candidate region [firstIndex, lastIndex] in one song.
 * Indices are indices into TransitionInfo.downbeatList; times are song seconds.
 *
 * relationship is the playback-rate multiplier applied to the incoming lane
 * (0.5 = half-time, 1.0 = same tempo, 2.0 = double-time). It is filled in when
 * a pair is evaluated.
 */
data class Candidate(
    val firstIndex: Int,
    val lastIndex: Int,
    val startSec: Double,
    val endSec: Double,
    val relationship: Double = 1.0,
    val firstBeat: Int? = null,
    val lastBeat: Int? = null,
) {
    val bars: Int get() = (lastIndex - firstIndex).coerceAtLeast(0)

    val durationSeconds: Double get() = endSec - startSec

    fun withRelationship(multiplier: Double): Candidate = copy(relationship = multiplier)
}

/** A scored outgoing/incoming pair plus the style it was scored for. */
data class PlannedTransition(
    val family: StrategyFamily,
    override val styleId: Int,
    val styleName: String,
    override val score: Double,
    val outgoing: Candidate,
    val incoming: Candidate,
    val relationship: Double,
    val recipeBars: Int,
    val matchedBars: Int,
    val outgoingBpm: Double,
    val incomingBpm: Double,
    /**
     * CORE27's ScheduleAdmission result for this exact prepared pair (ramps + aligned 26B131
     * schedule). Null for CORE26 / fallback transitions and for fixtures without a style catalog.
     */
    val scheduleAdmission: ScheduleAdmission.Result? = null,
) : WeightedCandidate {
    val endpointDifference: Double get() = outgoing.endSec - incoming.endSec
}

/** Anything the weighted selector can order / draw from. */
interface WeightedCandidate {
    val styleId: Int get() = 0
    val score: Double
}
