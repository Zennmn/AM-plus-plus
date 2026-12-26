package dev.amautomix.automix.render

import dev.amautomix.automix.scheduler.AutomationPoint
import dev.amautomix.automix.scheduler.LaneExpander
import dev.amautomix.automix.scheduler.LaneTrack

/**
 * Pure-data renderer: resolves the selected style's instructions for both
 * lanes and emits transition-relative parameter automation, including the
 * dual-lane mix envelope.
 *
 * Simplifications (see README):
 *  - song-local automation times are mapped to transition seconds by normalized
 *    region progress, not by the native downbeat time map;
 *  - default outgoing gain is 1.0 and default incoming gain 0.0 when a style has
 *    no explicit out_gain ramp.
 */
class PureDataRenderer : Renderer {
    override fun render(request: RenderRequest): RenderProgram {
        val duration = sanitizeTransitionSeconds(request)
        val outgoingBpm = sanitizeBpm(request.outgoingBpm)
        val incomingBpm = sanitizeBpm(request.incomingBpm)
        val outgoingDynamic = sanitizeDynamicBeatLength(
            request.outgoingDynamicBeatLengthSec,
            outgoingBpm
        )
        val incomingDynamic = sanitizeDynamicBeatLength(
            request.incomingDynamicBeatLengthSec,
            incomingBpm
        )
        val outgoingClock = LaneClock(
            request.outgoingRegion.startSec,
            request.outgoingRegion.endSec,
            duration
        )
        val incomingClock = LaneClock(
            request.incomingRegion.startSec,
            request.incomingRegion.endSec,
            duration
        )

        val outgoingRamps = LaneExpander.resolveRamps(
            style = request.style,
            outgoingLane = true,
            regionStartSec = request.outgoingRegion.startSec,
            regionEndSec = request.outgoingRegion.endSec,
            bpm = outgoingBpm,
            dynamicBeatLengthSec = outgoingDynamic
        )
        val incomingRamps = LaneExpander.resolveRamps(
            style = request.style,
            outgoingLane = false,
            regionStartSec = request.incomingRegion.startSec,
            regionEndSec = request.incomingRegion.endSec,
            bpm = incomingBpm,
            dynamicBeatLengthSec = incomingDynamic
        )

        val outgoingTracks = LaneExpander
            .tracks(outgoingRamps, request.samplePeriodSeconds)
            .map { shiftTrack(it, outgoingClock) }
        val incomingTracks = LaneExpander
            .tracks(incomingRamps, request.samplePeriodSeconds)
            .map { shiftTrack(it, incomingClock) }

        val outgoing = LaneProgram(Lane.OUTGOING, outgoingTracks)
        val incoming = LaneProgram(Lane.INCOMING, incomingTracks)
        val mix = dualLaneMix(outgoing, incoming, duration, request.samplePeriodSeconds)
        return RenderProgram(request.style.id, duration, outgoing, incoming, mix)
    }

    private fun dualLaneMix(
        outgoing: LaneProgram,
        incoming: LaneProgram,
        durationSeconds: Double,
        periodSeconds: Double
    ): List<DualLaneMixPoint> {
        val outgoingGain = outgoing.gainTrack()
        val incomingGain = incoming.gainTrack()
        val step = if (periodSeconds.isFinite() && periodSeconds > 0.0) {
            periodSeconds
        } else {
            LaneExpander.DEFAULT_SAMPLE_PERIOD_SECONDS
        }
        val result = ArrayList<DualLaneMixPoint>()
        var time = 0.0
        while (time < durationSeconds - 1e-12) {
            result.add(
                DualLaneMixPoint(
                    timeSec = time,
                    outgoingGain = outgoingGain?.valueAt(time) ?: 1.0,
                    incomingGain = incomingGain?.valueAt(time) ?: 0.0
                )
            )
            time += step
        }
        result.add(
            DualLaneMixPoint(
                timeSec = durationSeconds,
                outgoingGain = outgoingGain?.valueAt(durationSeconds) ?: 1.0,
                incomingGain = incomingGain?.valueAt(durationSeconds) ?: 0.0
            )
        )
        return result
    }

    private fun shiftTrack(track: LaneTrack, clock: LaneClock): LaneTrack =
        track.copy(
            points = track.points.map { point ->
                AutomationPoint(clock.toTransitionSeconds(point.timeSec), point.value)
            }.sortedBy { it.timeSec }
        )

    private fun sanitizeTransitionSeconds(request: RenderRequest): Double {
        if (request.transitionSeconds.isFinite() && request.transitionSeconds > 0.0) {
            return request.transitionSeconds
        }
        val outgoingLength = request.outgoingRegion.durationSeconds
        val incomingLength = request.incomingRegion.durationSeconds
        return maxOf(outgoingLength, incomingLength).coerceAtLeast(0.0)
    }

    private fun sanitizeBpm(rawBpm: Double): Double =
        if (rawBpm.isFinite() && rawBpm > 20.0 && rawBpm < 300.0) rawBpm else 120.0

    private fun sanitizeDynamicBeatLength(raw: Double, bpm: Double): Double =
        if (raw.isFinite() && raw > 0.05) raw else 60.0 / bpm
}

/**
 * Maps song-local seconds to the shared transition clock by normalized region
 * progress. A separate outgoing/incoming clock is used per lane, so regions of
 * different length both span the transition duration.
 */
data class LaneClock(
    val songStartSec: Double,
    val songEndSec: Double,
    val transitionSeconds: Double
) {
    fun toTransitionSeconds(songSec: Double): Double {
        val span = songEndSec - songStartSec
        return if (span > 0.0 && transitionSeconds.isFinite()) {
            (songSec - songStartSec) / span * transitionSeconds
        } else {
            songSec - songStartSec
        }
    }

    fun toSongSeconds(transitionSec: Double): Double {
        val span = songEndSec - songStartSec
        return if (span > 0.0 && transitionSeconds.isFinite() && transitionSeconds != 0.0) {
            songStartSec + transitionSec / transitionSeconds * span
        } else {
            songStartSec + transitionSec
        }
    }
}
