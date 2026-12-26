package dev.amautomix.automix.planner

/**
 * Planner knobs. Defaults follow automix-impl.md / TahoePlanner27.
 *
 * maximumCandidateBars = 16 is the observed catalog maximum
 * (styles 12 and 17 have duration 16).
 */
data class PlannerConfig(
    val maximumCandidateBars: Int = 16,
    val minimumOutgoingStart: Double = 0.0,
    val maximumIncomingEnd: Double = Double.MAX_VALUE,
    val rateMultipliers: List<Double> = listOf(0.5, 1.0, 2.0),
    val minimumMatchedBarRatio: Double = 0.75,
    val minimumMatchedBars: Int = 8
)

/**
 * Song-time validity bounds derived from the planned duration.
 *
 * Exact port of And-Mix TahoeSongTimingBounds.fromPlanningDuration:
 *   preferred = D < 60 ? min(D, 2.0) : max(D - 30.0, 0.0) * 0.5
 *   minimumOutgoingStart = D - preferred
 *   minimumOutgoingEnd   = D - min(D, 60.0)
 *   maximumIncomingEnd   = min(preferred, 60.0)
 */
data class SongTimingBounds(
    val minimumOutgoingStart: Double,
    val minimumOutgoingEnd: Double,
    val maximumIncomingEnd: Double
) {
    companion object {
        fun fromPlanningDuration(durationSeconds: Double, incomingCap: Double = 60.0): SongTimingBounds {
            if (!durationSeconds.isFinite() || durationSeconds <= 0.0) {
                return SongTimingBounds(0.0, 0.0, Double.MAX_VALUE)
            }
            val preferred = if (durationSeconds < 60.0) {
                minOf(durationSeconds, 2.0)
            } else {
                maxOf(durationSeconds - 30.0, 0.0) * 0.5
            }
            return SongTimingBounds(
                minimumOutgoingStart = durationSeconds - preferred,
                minimumOutgoingEnd = durationSeconds - minOf(durationSeconds, 60.0),
                maximumIncomingEnd = minOf(preferred, incomingCap)
            )
        }
    }
}
