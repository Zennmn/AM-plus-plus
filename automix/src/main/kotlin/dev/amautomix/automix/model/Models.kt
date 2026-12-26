package dev.amautomix.automix.model

/**
 * One detected beat in a song.
 *
 * iOS source: MusicKitTransitionInfoElement / FullSmartTransitionData beat array
 * (see automix-spec.md section 1). Only the fields the Kotlin decision layer
 * consumes are modelled here; times are song-local seconds.
 */
data class Beat(
    val time: Double,
    val index: Int = 0,
    val isDownbeat: Boolean = false
)

/**
 * Downbeat / bar boundary. [sectionBoundary] mirrors the native
 * Downbeat.sectionBoundary flag used by the lastSection candidate grid.
 */
data class Downbeat(
    val time: Double,
    val barIndex: Int = 0,
    val sectionBoundary: Boolean = false
)

/** Phrase boundary (verse / chorus level structure). */
data class Phrase(
    val startTime: Double,
    val endTime: Double,
    val index: Int = 0
) {
    val durationSeconds: Double get() = endTime - startTime
}

/** Coarse song section. Used by the lastSection candidate grid. */
data class Section(
    val startTime: Double,
    val endTime: Double,
    val index: Int = 0
) {
    val durationSeconds: Double get() = endTime - startTime
}

/** One constant-tempo region. */
data class TempoSegment(
    val startTime: Double,
    val endTime: Double,
    val bpm: Double
) {
    val durationSeconds: Double get() = endTime - startTime

    fun overlaps(startSec: Double, endSec: Double): Boolean =
        endTime > startSec && startTime < endSec
}

/**
 * A range in which the beat grid is considered stable. Mirrors the native
 * beatStabilityMap; only used through the injectable StabilityFilter.
 */
data class StableRange(
    val startTime: Double,
    val endTime: Double,
    val stability: Double = 1.0
) {
    val durationSeconds: Double get() = endTime - startTime

    fun contains(timeSec: Double): Boolean = timeSec >= startTime && timeSec <= endTime
}

/**
 * One event from Apple Music's flexml-analysis `videoEvents` stream.
 *
 * scale 0 = beat/sub-beat, 1 = bar, 2 = tempo segment, 3 = raw section. The target maps
 * a score of 200..899 with an even hundreds digit to [scale] and (score % 100) / 100 to
 * [amplitude]. This is the real event input the planner's event-ordinal logic expects;
 * when it is absent the bridge falls back to the beats/bars/structure reconstruction.
 */
data class FlexMarker(
    val time: Double,
    val scale: Int,
    val amplitude: Double = 0.0,
)
