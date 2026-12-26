package dev.amautomix.automix.render

import dev.amautomix.automix.catalog.StyleDef
import dev.amautomix.automix.scheduler.AutomationPoint
import dev.amautomix.automix.scheduler.LaneTrack

/** Which side of the transition a lane belongs to. */
enum class Lane {
    OUTGOING,
    INCOMING
}

/** A song-local time region, in seconds. */
data class TimeRegion(
    val startSec: Double,
    val endSec: Double
) {
    init {
        require(endSec >= startSec) {
            "TimeRegion end must be >= start (start=" + startSec + ", end=" + endSec + ")"
        }
    }

    val durationSeconds: Double get() = endSec - startSec
}

/** DSP parameter ids used by the SmartTransitions DSP graph. */
object DspParameter {
    const val OUT_GAIN = "out_gain"
    const val PLAYER_GAIN = "player_gain"
    const val TS_RATE = "ts_rate"
    const val LP_CUTOFF_FREQ = "lp_cutoff_freq"
    const val LP_RESO = "lp_reso"
    const val HP_CUTOFF_FREQ = "hp_cutoff_freq"
    const val SEND_MIXER_GAIN = "send_mixer_gain"
    const val FX_MIXER_WET = "fx_mixer_wet"
    const val FX_MIXER_DRY = "fx_mixer_dry"
    const val FX_DELAY_DRY_WET = "fx_delay_dry_wet"
    const val FX_DELAY_DELAY_TIME = "fx_delay_delay_time"
    const val FX_DELAY_FEEDBACK = "fx_delay_feedback"
    const val FX_DELAY_LP_CUTOFF_FREQUENCY = "fx_delay_lp_cutoff_frequency"
    const val FX_REVERB_DRY_WET = "fx_reverb_dry_wet"
    const val FX_REVERB_HIGH_FREQUENCY_DECAY_TIME = "fx_reverb_high_frequency_decay_time"
    const val FX_REVERB_LOW_FREQUENCY_DECAY_TIME = "fx_reverb_low_frequency_decay_time"
    const val FX_REVERB_MIN_DELAY_TIME = "fx_reverb_min_delay_time"
    const val FX_REVERB_MAX_DELAY_TIME = "fx_reverb_max_delay_time"
    const val FX_REVERB_RANDOMIZE_REFLECTIONS = "fx_reverb_randomize_reflections"
}

/** Input for one renderer run. Times are song-local seconds. */
data class RenderRequest(
    val style: StyleDef,
    val outgoingRegion: TimeRegion,
    val incomingRegion: TimeRegion,
    val outgoingBpm: Double,
    val incomingBpm: Double,
    val transitionSeconds: Double,
    val outgoingDynamicBeatLengthSec: Double = 0.0,
    val incomingDynamicBeatLengthSec: Double = 0.0,
    val samplePeriodSeconds: Double = 0.02
)

/**
 * Renderer boundary. The production implementation would bind these parameters
 * to a dual-lane audio graph (two players -> per-lane gain / time-stretch ->
 * filters / delay / reverb sends -> mixer). This module only depends on the
 * data model, never on Android.
 */
interface Renderer {
    fun render(request: RenderRequest): RenderProgram
}

/** One flat automation event in transition-relative seconds. */
data class AutomationEvent(
    val lane: Lane,
    val instructionName: String,
    val parameterId: String,
    val timeSec: Double,
    val value: Double
)

/** All parameter tracks for one lane, in transition-relative seconds. */
data class LaneProgram(
    val lane: Lane,
    val tracks: List<LaneTrack>
) {
    fun track(parameterId: String): LaneTrack? =
        tracks.firstOrNull { it.parameterId == parameterId }

    fun track(instructionName: String, parameterId: String): LaneTrack? =
        tracks.firstOrNull {
            it.instructionName == instructionName && it.parameterId == parameterId
        }

    fun timeStretchTrack(): LaneTrack? = track(DspParameter.TS_RATE)

    fun gainTrack(): LaneTrack? =
        track(DspParameter.OUT_GAIN) ?: track(DspParameter.PLAYER_GAIN)

    fun filterTracks(): List<LaneTrack> =
        tracks.filter {
            it.parameterId == DspParameter.LP_CUTOFF_FREQ ||
                it.parameterId == DspParameter.HP_CUTOFF_FREQ ||
                it.parameterId == DspParameter.LP_RESO
        }

    fun sendTracks(): List<LaneTrack> =
        tracks.filter {
            it.parameterId == DspParameter.SEND_MIXER_GAIN ||
                it.parameterId == DspParameter.FX_MIXER_WET ||
                it.parameterId == DspParameter.FX_MIXER_DRY
        }

    fun delayTracks(): List<LaneTrack> =
        tracks.filter { it.parameterId.startsWith("fx_delay_") || it.instructionName == "AUX_DELAY" }

    fun reverbTracks(): List<LaneTrack> =
        tracks.filter {
            it.parameterId.startsWith("fx_reverb_") || it.instructionName == "AUX_REVERB"
        }

    fun events(): List<AutomationEvent> =
        tracks.flatMap { laneTrack ->
            laneTrack.points.map { point ->
                AutomationEvent(
                    lane = lane,
                    instructionName = laneTrack.instructionName,
                    parameterId = laneTrack.parameterId,
                    timeSec = point.timeSec,
                    value = point.value
                )
            }
        }
}

/** A sampled point of the two-lane mix envelope. */
data class DualLaneMixPoint(
    val timeSec: Double,
    val outgoingGain: Double,
    val incomingGain: Double
)

/** Complete pure-data description of one transition render. */
data class RenderProgram(
    val styleId: Int,
    val durationSeconds: Double,
    val outgoing: LaneProgram,
    val incoming: LaneProgram,
    val dualLaneMix: List<DualLaneMixPoint>
) {
    fun lane(lane: Lane): LaneProgram =
        if (lane == Lane.OUTGOING) outgoing else incoming

    fun events(): List<AutomationEvent> = outgoing.events() + incoming.events()

    fun parameterTracks(parameterId: String): List<LaneTrack> =
        listOf(outgoing.track(parameterId), incoming.track(parameterId)).filterNotNull()
}
