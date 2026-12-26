package dev.amautomix.automix.planner

import dev.amautomix.automix.catalog.RelativeTime
import dev.amautomix.automix.model.LoudnessSample
import dev.amautomix.automix.scheduler.RateSchedule
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * A1 fallback strategy, ported from the And-Mix reference:
 *
 *  - dedicated Fallback Cross-Fade candidate: TahoeDuration.fallbackRegions (both durations >= 2 s;
 *    outgoing [D - 2, D], incoming [0, 2]), gain ramps from am_apple_fallback_gain_ramps
 *    (fallback_style.c:165; gain defaults outgoing 1 -> 0 tag 0, incoming 0 -> 1 tag 64 — pinned by
 *    smoke.c:234-241: mid values are sqrt(0.5) and the tags are 0 / 64);
 *  - duration operand: am_apple_fallback_duration (see [fallbackDuration]);
 *  - dead-air regions: am_apple_dead_air_regions (tempo_relationship.c:83; smoke.c:572-585);
 *  - gapless gain ramps: am_apple_gapless_gain_ramps (fallback_style.c:179; smoke.c:586-595);
 *  - complexity mask / executability: TahoeTransitionComplexity.allowedMask + TahoeDuration
 *    .fallbackExecutable (only allowedComplexities == 1 runs the fallback pass).
 *
 * Gain curve tags are the Apple automation tags: 0 = ease-in 0.5 (1 - sqrt(1 - u)),
 * 64 = ease-out 0.5 (sqrt(u)); endpoint semantics follow the lifted Apple routine
 * (time >= endTime -> endValue, time <= startTime -> startValue).
 */

/** One fallback gain ramp (AmAppleAutomationRamp), times in song seconds. */
data class FallbackGainRamp(
    val startValue: Double,
    val endValue: Double,
    val startTime: Double,
    val endTime: Double,
    val curveTag: Int
) {
    /** am_apple_automation_ramp_value for the fallback tags; unknown tags fall back to linear. */
    fun value(time: Double): Double {
        if (!(time < endTime)) return endValue
        if (!(startTime < time)) return startValue
        val u = (time - startTime) / (endTime - startTime)
        val shaped = when (curveTag and 0xFF) {
            0 -> 1.0 - sqrt(1.0 - u)
            64 -> sqrt(u)
            else -> u
        }
        return startValue + shaped * (endValue - startValue)
    }
}

data class TimeSpan(val start: Double, val end: Double)

/** Outgoing/incoming song-time regions of one fallback (or dead-air) candidate. */
data class FallbackRegions(val outgoing: TimeSpan, val incoming: TimeSpan)

/** Dense song-time region pair where both tracks have no audible content (dead air). */
data class DeadAirRegions(val outgoing: TimeSpan, val incoming: TimeSpan)

/** The native fallback candidate for one pair. */
data class FallbackPlan(
    val outgoingSeconds: Double,
    val incomingSeconds: Double,
    val regions: FallbackRegions,
    /** am_apple_fallback_gain_ramps: [outgoing (1 -> 0, tag 0), incoming (0 -> 1, tag 64)]. */
    val crossfadeGains: List<FallbackGainRamp>,
    /** am_apple_dead_air_regions, when loudness samples were provided. */
    val deadAir: DeadAirRegions? = null,
    /** am_apple_gapless_gain_ramps over [deadAir], when dead air exists. */
    val gaplessGains: List<FallbackGainRamp>? = null
)

object FallbackStyle {
    /** Minimum track duration for the dedicated fallback (TahoeDuration.fallbackRegions). */
    const val MIN_FALLBACK_SECONDS: Double = 2.0

    /** Outgoing look-back window of the fallback regions. */
    const val FALLBACK_WINDOW_SECONDS: Double = 2.0

    // Complexity bits (TahoeTransitionComplexity): Fallback=0, DeadAir=1, Smart=2, Beat=3.
    const val COMPLEXITY_FALLBACK: Int = 1
    const val COMPLEXITY_DEAD_AIR: Int = 2
    const val COMPLEXITY_SMART: Int = 4
    const val COMPLEXITY_BEAT: Int = 8
    const val ALL_ALGORITHMS: Int = 0xF
    const val FALLBACK_ONLY: Int = COMPLEXITY_FALLBACK
    const val BEAT_OR_FALLBACK: Int = COMPLEXITY_BEAT or COMPLEXITY_FALLBACK

    /**
     * am_apple_fallback_duration: choose the duration operand for the dedicated Fallback
     * Cross-Fade candidate. The routine itself is Apple assembly (not in the C reference); this is
     * the direct reading of the TahoeDuration.fallbackSeconds JNI wrapper: use the observed asset
     * duration when it is known and positive, otherwise the catalog (expected) duration.
     */
    fun fallbackDuration(expectedSeconds: Double, actualSeconds: Double, hasActual: Boolean): Double =
        if (hasActual && actualSeconds.isFinite() && actualSeconds > 0.0) actualSeconds else expectedSeconds

    /**
     * TahoeDuration.fallbackRegions (be818-be91c / bedfc-bee04): both durations must be at least
     * 2 s; outgoing [D - 2, D], incoming [0, 2] (the incoming styling region is 2 s, not the song).
     */
    fun fallbackRegions(outgoingSeconds: Double, incomingSeconds: Double): FallbackRegions? {
        if (!(outgoingSeconds >= MIN_FALLBACK_SECONDS && incomingSeconds >= MIN_FALLBACK_SECONDS)) return null
        if (!outgoingSeconds.isFinite() || !incomingSeconds.isFinite()) return null
        return FallbackRegions(
            outgoing = TimeSpan(outgoingSeconds - FALLBACK_WINDOW_SECONDS, outgoingSeconds),
            incoming = TimeSpan(0.0, FALLBACK_WINDOW_SECONDS)
        )
    }

    /**
     * am_apple_fallback_gain_ramps: the fallback candidate's two gain ramps built over
     * [fallbackRegions]. Outgoing fades 1 -> 0 with curve tag 0 over the last 2 s; incoming fades
     * 0 -> 1 with curve tag 64 over its first 2 s (smoke.c:234-241).
     */
    fun fallbackGainRamps(outgoingSeconds: Double, incomingSeconds: Double): List<FallbackGainRamp>? {
        val regions = fallbackRegions(outgoingSeconds, incomingSeconds) ?: return null
        return listOf(
            FallbackGainRamp(
                startValue = 1.0,
                endValue = 0.0,
                startTime = regions.outgoing.start,
                endTime = regions.outgoing.end,
                curveTag = 0
            ),
            FallbackGainRamp(
                startValue = 0.0,
                endValue = 1.0,
                startTime = regions.incoming.start,
                endTime = regions.incoming.end,
                curveTag = 64
            )
        )
    }

    /** TahoeDuration.fallbackGain: evaluates one fallback ramp (track 0 outgoing, 1 incoming). */
    fun fallbackGain(outgoingSeconds: Double, incomingSeconds: Double, track: Int, time: Double): Double? {
        if (track !in 0..1) return null
        val ramps = fallbackGainRamps(outgoingSeconds, incomingSeconds) ?: return null
        return ramps[track].value(time)
    }

    /**
     * am_apple_dead_air_regions (tempo_relationship.c:83): the outgoing map must end within 2 s of
     * the outgoing duration; scan the last 10 s of the outgoing map backwards for the first sample
     * louder than -30 dB (the last sample of that window if all are quiet), and the first 10 s of
     * the incoming map for the first sample at or above -50 dB (0 when none). Both tracks then
     * contribute min(remaining) seconds.
     *
     * Samples are expected in ascending song time, as the reference assumes; incoming may be empty.
     */
    fun deadAirRegions(
        outgoing: List<LoudnessSample>,
        outgoingDuration: Double,
        incoming: List<LoudnessSample>,
        incomingDuration: Double
    ): DeadAirRegions? {
        if (outgoing.isEmpty()) return null
        if (!outgoingDuration.isFinite() || !incomingDuration.isFinite()) return null
        if (!(abs(outgoingDuration - outgoing.last().songTime) < 2.0)) return null

        val tailStart = if (outgoingDuration > 10.0) outgoingDuration - 10.0 else 0.0
        var outgoingStart: LoudnessSample? = null
        for (index in outgoing.indices.reversed()) {
            val sample = outgoing[index]
            if (!(sample.songTime >= tailStart && sample.songTime <= outgoingDuration)) continue
            outgoingStart = sample
            if (sample.value > -30.0) break
        }
        val start = outgoingStart ?: return null

        val headEnd = if (incomingDuration < 10.0) incomingDuration else 10.0
        var incomingStart = 0.0
        for (sample in incoming) {
            if (sample.songTime <= headEnd && sample.value >= -50.0) {
                incomingStart = sample.songTime
                break
            }
        }

        val outgoingRemaining = outgoingDuration - start.songTime
        val incomingRemaining = incomingDuration - incomingStart
        val length = minOf(incomingRemaining, outgoingRemaining)
        if (!(length >= 0.0)) return null
        return DeadAirRegions(
            outgoing = TimeSpan(start.songTime, start.songTime + length),
            incoming = TimeSpan(incomingStart, incomingStart + length)
        )
    }

    /**
     * am_apple_gapless_gain_ramps (fallback_style.c:179): the gapless gain pair is resolved over
     * each dead-air region with the generated defaults (smoke.c:586-595):
     *   outgoing: [relative 1.0, offset -0.3] .. [relative 1.0], 1 -> 0, tag 0
     *   incoming: [relative 0.0] .. [relative 0.0, offset +0.3], 1 -> 1, tag 64
     */
    fun gaplessGainRamps(regions: DeadAirRegions): List<FallbackGainRamp>? {
        val outgoingWindow = RateSchedule.resolveRateRamp(
            regions.outgoing.start, regions.outgoing.end, regions.outgoing.end - regions.outgoing.start,
            RelativeTime(1.0, -0.3), RelativeTime(1.0, 0.0), 1.0, 1.0
        ) ?: return null
        val incomingWindow = RateSchedule.resolveRateRamp(
            regions.incoming.start, regions.incoming.end, regions.incoming.end - regions.incoming.start,
            RelativeTime(0.0, 0.0), RelativeTime(0.0, 0.3), 1.0, 1.0
        ) ?: return null
        return listOf(
            FallbackGainRamp(
                startValue = 1.0,
                endValue = 0.0,
                startTime = outgoingWindow.songStart,
                endTime = outgoingWindow.songEnd,
                curveTag = 0
            ),
            FallbackGainRamp(
                startValue = 1.0,
                endValue = 1.0,
                startTime = incomingWindow.songStart,
                endTime = incomingWindow.songEnd,
                curveTag = 64
            )
        )
    }

    /**
     * TahoeTransitionComplexity.allowedMask (0x27ecbe844 / 0x27ecbdf64): non-spatial pairs allow
     * every algorithm; spatial pairs depend on the close-match / time-drift confidence.
     */
    fun allowedMask(spatial: Boolean, closeMatchConfidence: Int, timeDriftConfidence: Int): Int {
        if (!spatial) return ALL_ALGORITHMS
        if (closeMatchConfidence <= 0) return FALLBACK_ONLY
        if (closeMatchConfidence == 1) {
            return if (timeDriftConfidence == 2) BEAT_OR_FALLBACK else FALLBACK_ONLY
        }
        return if (timeDriftConfidence == 2) ALL_ALGORITHMS else FALLBACK_ONLY
    }

    /** TahoeDuration.fallbackExecutable: the fallback pass only runs when its mask is exactly 1. */
    fun fallbackExecutable(allowedComplexities: Int): Boolean = allowedComplexities == COMPLEXITY_FALLBACK
}
