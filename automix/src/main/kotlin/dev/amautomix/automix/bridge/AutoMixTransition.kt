package dev.amautomix.automix.bridge

import dev.amautomix.automix.dsp.AutoMixEffectSettings
import dev.amautomix.automix.dsp.AutoMixFilterSettings
import dev.amautomix.automix.dsp.AutoMixFilterState

import dev.amautomix.automix.render.DualLaneMixPoint
import dev.amautomix.automix.scheduler.LaneExpander
import dev.amautomix.automix.scheduler.LaneTrack
import dev.amautomix.automix.scheduler.ResolvedRamp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

data class SmartAutoMixPlan(
    val outgoingStartMs: Long,
    val incomingStartMs: Long,
    /** Transition duration: wall-clock target schedule duration when admitted, else outgoing song span. */
    val durationMs: Long,
    /**
     * The incoming lane's own song-time region length (incomingEnd - incomingStart), 0 when the
     * plan has no separate incoming region (legacy planner / fallback). The style automation is
     * anchored in each lane's song-time region (TahoeDsp27 evaluates its ramps at song seconds),
     * so the incoming lane's envelope must be sampled at its own content progress instead of the
     * outgoing's transition duration when the two region spans differ.
     */
    val incomingSpanMs: Long = 0L,
    val outgoingEndRate: Float,
    val incomingStartRate: Float,
    val confidence: Double,
    /**
     * The iOS 27.2.1 style that planned this pair; null when the MeloX planner produced it. The A1
     * fallback candidate carries the non-beat-matched catalog style whose gain ramps it matches
     * (1 constant-power cross-fade, 0 Gapless).
     */
    val styleId: Int? = null,
    val styleName: String? = null,
    /**
     * The two-lane gain automation (see autoMixStyleGainsAt): the chosen style's envelope, or the
     * A1 fallback/dead-air ramps when the beat-matched families declined.
     */
    val styleGains: AutoMixStyleGains? = null,
    /** The style's LOW_PASS / HI_PASS automation, when it has one (see autoMixFilterAt). */
    val styleFilters: AutoMixStyleFilters? = null,
    /** The style's ts_rate ramp window in transition progress (0..1); a full ramp by default. */
    val rateRampStart: Float = 0f,
    val rateRampEnd: Float = 1f,
    /** The style's SEND_MIXER / AUX_DELAY chain, when that lane uses a delay (see autoMixEffectAt). */
    val styleEffects: AutoMixStyleEffects? = null,
    /**
     * True for a BeatMatched plan whose RECEIVE_MIXER out_gain runs in the audio thread: CORE26
     * follows TahoeLaneDsp (end-key gain, per-frame ramp) and CORE27 follows TahoeDsp27 (midpoint
     * gain held across the 64-frame sub-block), including pre-buffered incoming audio. The
     * controller leaves both deck volumes at 1 instead of applying the style gains itself.
     * Smart/fallback plans keep their gain envelope on the controller/deck volume.
     */
    val outGainInDsp: Boolean = false,
    /**
     * True for a BeatMatched plan whose filter automation runs in the audio thread: CORE26 uses the
     * target TahoeLaneDsp timeline and CORE27 uses TahoeDsp27. Both cores also evaluate
     * RECEIVE_MIXER out_gain in the audio thread (see [outGainInDsp]); Smart/fallback keep the
     * controller's 20 ms filter writes and gain envelope.
     */
    val filtersInDsp: Boolean = false,
    /**
     * CORE26 TahoeLaneDsp gain semantics: evaluate out_gain at the sub-block end and ramp linearly
     * per frame from the previous value. CORE27 TahoeDsp27 holds the midpoint out_gain constant
     * across its 64-frame sub-block.
     */
    val gainRampPerFrame: Boolean = false,
    /**
     * Native per-lane rate schedule (target alignedBeatSchedule27 step table when admitted, else
     * the RateSchedule 0.5 s fallback). When present the controller samples it at each deck's
     * content position; null keeps the progress-driven linear ramp above (legacy planner plans /
     * styles without ts_rate).
     */
    val outgoingRateLane: AutoMixRateLane? = null,
    val incomingRateLane: AutoMixRateLane? = null,
    /**
     * The outgoing lane's own song-time region length. 0 keeps the old behavior of using
     * [durationMs] (legacy/fallback plans). For a target alignedBeatSchedule27 transition,
     * [durationMs] is the wall-clock transition duration while this remains the song span used
     * for style gain/filter progress.
     */
    val outgoingSpanMs: Long = 0L,
) {
    /** Wall time from the first outgoing step to the audible incoming entrance. */
    val incomingDelaySec: Double
        get() = incomingRateLane?.steps?.firstOrNull()?.transitionStartSec?.takeIf { it.isFinite() } ?: 0.0

    /** Outgoing song position at the incoming entrance, before subtracting any pre-roll. */
    val incomingTriggerSongSec: Double
        get() = outgoingSongAtTransitionSec(incomingDelaySec)

    /** Pre-roll can cross a rate step or start before the first outgoing step (unity rate). */
    fun outgoingSongAtTransitionSec(time: Double): Double {
        val step = outgoingRateLane?.steps?.firstOrNull { it.transitionEndSec >= time }
            ?: return outgoingStartMs / 1000.0 + time
        if (time < step.transitionStartSec) return step.songStartSec + time - step.transitionStartSec
        val fraction = (time - step.transitionStartSec) / (step.transitionEndSec - step.transitionStartSec)
        return step.songStartSec + (step.songEndSec - step.songStartSec) * fraction
    }
}

/**
 * One song-time step of the native rate schedule (RateSchedule.packSteps / playbackRate).
 * [transitionStartSec]/[transitionEndSec] are filled for steps taken from target
 * alignedBeatSchedule27 (wall-clock transition seconds); NaN on the legacy 0.5 s rate-lane
 * fallback, where progress keeps using the linear ramp formula.
 */
data class AutoMixRateStep(
    val songStartSec: Double,
    val songEndSec: Double,
    val rate: Float,
    val transitionStartSec: Double = Double.NaN,
    val transitionEndSec: Double = Double.NaN,
)

/**
 * One lane of the native rate schedule: the resolved style ramp window in song time
 * (startRate before [songStartSec], endRate after [songEndSec], linear between) plus its step
 * table. Target CORE27 lanes carry alignedBeatSchedule27 steps (0.2 s preferred boundaries and
 * transition bounds); the CORE26/fallback lane uses the 0.5 s RateSchedule grid.
 */
data class AutoMixRateLane(
    val songStartSec: Double,
    val songEndSec: Double,
    val startRate: Double,
    val endRate: Double,
    val steps: List<AutoMixRateStep> = emptyList(),
) {
    /** The continuous ramp law (RateRamp.rateAt, curve tag 128 = linear). */
    fun rateAt(songSec: Double): Float {
        val value = if (!(songEndSec > songStartSec)) {
            if (songSec >= songEndSec) endRate else startRate
        } else when {
            songSec <= songStartSec -> startRate
            songSec >= songEndSec -> endRate
            else -> startRate + (endRate - startRate) * (songSec - songStartSec) / (songEndSec - songStartSec)
        }
        return value.toFloat()
    }
}

/**
 * The chosen style's two-lane gain envelope in transition-relative seconds. [usesOutgoing] /
 * [usesIncoming] say whether that lane actually carried an out_gain ramp in the style: lanes without
 * one keep the controller's crossfade curve instead of a made-up default.
 */
data class AutoMixStyleGains(
    val points: List<DualLaneMixPoint>,
    val usesOutgoing: Boolean,
    val usesIncoming: Boolean,
)

/**
 * Samples the style gain envelope at [progress] (0..1) and falls back per lane to the controller's
 * own crossfade gains when the style has no ramp for that lane.
 */
/** One lane's filter automation from the chosen style; times are transition-relative seconds. */
data class AutoMixLaneFilter(
    val lowPassHz: LaneTrack? = null,
    val lowPassResonance: LaneTrack? = null,
    val highPassHz: LaneTrack? = null,
    /** hp_reso: the dB resonance of the main high-pass (TahoeDsp27.resonanceQ). */
    val highPassResonance: LaneTrack? = null,
    /** REMIX_FX filter A/B: on (0..1), type (0 = low-pass, 1 = high-pass), cutoff (Hz), resonance (0..1). */
    val remixFilterAOn: LaneTrack? = null,
    val remixFilterAType: LaneTrack? = null,
    val remixFilterACutoff: LaneTrack? = null,
    val remixFilterAResonance: LaneTrack? = null,
    val remixFilterBOn: LaneTrack? = null,
    val remixFilterBType: LaneTrack? = null,
    val remixFilterBCutoff: LaneTrack? = null,
    val remixFilterBResonance: LaneTrack? = null,
) {
    val isEmpty: Boolean
        get() = lowPassHz == null && lowPassResonance == null && highPassHz == null &&
            highPassResonance == null &&
            remixFilterAOn == null && remixFilterAType == null && remixFilterACutoff == null &&
            remixFilterAResonance == null && remixFilterBOn == null && remixFilterBType == null &&
            remixFilterBCutoff == null && remixFilterBResonance == null
}

/** Both lanes' filter automation for one transition. */
data class AutoMixStyleFilters(
    val durationSeconds: Double,
    val outgoing: AutoMixLaneFilter,
    val incoming: AutoMixLaneFilter,
    /**
     * Absolute song-time ramps for the audio thread. The target TahoeDsp27 evaluates filter
     * ramps at each 64-frame sub-block's song time; the sampled [LaneTrack]s above are 20 ms
     * approximations used by the controller/legacy path. Empty for fixtures built from tracks
     * alone, in which case the schedule falls back to [autoMixFilterAt].
     */
    val outgoingRamps: List<ResolvedRamp> = emptyList(),
    val incomingRamps: List<ResolvedRamp> = emptyList(),
)

/**
 * Samples a lane's filter tracks at [progress] (0..1); null when the style leaves that lane's
 * filters alone (the deck keeps its bypassed DSPGraph defaults).
 */
fun autoMixFilterAt(
    progress: Float,
    filters: AutoMixStyleFilters,
    lane: AutoMixLaneFilter,
): AutoMixFilterSettings? {
    if (lane.isEmpty) return null
    val t = progress.coerceIn(0f, 1f) * filters.durationSeconds
    fun value(track: LaneTrack?, fallback: Float): Float = track?.valueAt(t)?.toFloat() ?: fallback
    fun remixCutoff(on: LaneTrack?, cutoff: LaneTrack?): Float {
        if (on != null && value(on, 0f) < 0.5f) return 0f
        return value(cutoff, 0f)
    }
    return AutoMixFilterSettings(
        lowPassHz = value(lane.lowPassHz, AutoMixFilterState.DEFAULT_LOW_PASS_HZ),
        lowPassResonance = value(lane.lowPassResonance, 0f),
        highPassHz = value(lane.highPassHz, AutoMixFilterState.DEFAULT_HIGH_PASS_HZ),
        highPassResonance = value(lane.highPassResonance, 0f),
        remixFilterAHz = remixCutoff(lane.remixFilterAOn, lane.remixFilterACutoff),
        remixFilterAType = value(lane.remixFilterAType, 0f).let { kotlin.math.round(it).toInt() }.coerceIn(0, 2),
        remixFilterAResonance = value(lane.remixFilterAResonance, 0f),
        remixFilterBHz = remixCutoff(lane.remixFilterBOn, lane.remixFilterBCutoff),
        remixFilterBType = value(lane.remixFilterBType, 0f).let { kotlin.math.round(it).toInt() }.coerceIn(0, 2),
        remixFilterBResonance = value(lane.remixFilterBResonance, 0f),
        // Target TahoeDsp27 hasHp/hasLp = hasInstruction("HI_PASS"/"LOW_PASS"): a lane track
        // exists for every catalog filter instruction, so the track presence is the target flag.
        lowPassEnabled = lane.lowPassHz != null,
        highPassEnabled = lane.highPassHz != null,
    )
}

/**
 * Samples the main lane filters and AURemixFX Filter A/B directly from absolute song-time
 * ramps, mirroring TahoeDsp27.configure at a 64-frame sub-block's song time (TahoeDsp27 L239-297).
 * Unlike [autoMixFilterAt] this uses the exact automation curves instead of the 20 ms sampled
 * [LaneTrack]s, and evaluates at the absolute song time the audio thread is processing (so a
 * pre-buffered incoming lane gets the filter value for its own song position, not progress 0).
 */
fun autoMixFilterSettingsAtSongTime(
    ramps: List<ResolvedRamp>,
    songSec: Double,
): AutoMixFilterSettings {
    if (ramps.isEmpty() || !songSec.isFinite()) return AutoMixFilterSettings()
    fun eval(parameterId: String, fallback: Float): Float =
        LaneExpander.evaluateParameter(ramps, parameterId, songSec, fallback.toDouble()).toFloat()
    val hasHp = ramps.any { it.instructionName == "HI_PASS" }
    val hasLp = ramps.any { it.instructionName == "LOW_PASS" }
    val hasRemixFx = ramps.any { it.instructionName == "REMIX_FX" }
    fun remixOn(parameterId: String): Boolean = hasRemixFx && eval(parameterId, 0f) >= 0.5f
    fun remixCutoff(on: Boolean, cutoffId: String): Float = if (on) eval(cutoffId, 20_000f) else 0f
    val remixAOn = remixOn("remixfx_filter_a_on")
    val remixBOn = remixOn("remixfx_filter_b_on")
    return AutoMixFilterSettings(
        lowPassHz = eval("lp_cutoff_freq", AutoMixFilterState.DEFAULT_LOW_PASS_HZ),
        lowPassResonance = eval("lp_reso", 0f),
        highPassHz = eval("hp_cutoff_freq", AutoMixFilterState.DEFAULT_HIGH_PASS_HZ),
        highPassResonance = eval("hp_reso", 0f),
        remixFilterAHz = remixCutoff(remixAOn, "remixfx_filter_a_cutoff"),
        // Target configureRemixFilter casts clamp(rawType, 0, 2) with a truncating (int) cast.
        remixFilterAType = eval("remixfx_filter_a_type", 0f).coerceIn(0f, 2f).toInt(),
        remixFilterAResonance = eval("remixfx_filter_a_resonance", 0f),
        remixFilterBHz = remixCutoff(remixBOn, "remixfx_filter_b_cutoff"),
        remixFilterBType = eval("remixfx_filter_b_type", 0f).coerceIn(0f, 2f).toInt(),
        remixFilterBResonance = eval("remixfx_filter_b_resonance", 0f),
        lowPassEnabled = hasLp,
        highPassEnabled = hasHp,
    )
}

/**
 * One lane's send/delay automation from the chosen style; times are transition-relative seconds.
 * Tracks the style does not mention stay null and take the DSPGraph defaults.
 */
data class AutoMixLaneEffect(
    val dryGain: LaneTrack? = null,
    val wetGain: LaneTrack? = null,
    val sendGain: LaneTrack? = null,
    val delayDryWet: LaneTrack? = null,
    val delayTime: LaneTrack? = null,
    val delayFeedback: LaneTrack? = null,
    val delayLowPassHz: LaneTrack? = null,
    /** REMIX_FX reverb: on (0..1), send, dry, wet, decay seconds. */
    val reverbOn: LaneTrack? = null,
    val reverbSend: LaneTrack? = null,
    val reverbDry: LaneTrack? = null,
    val reverbWet: LaneTrack? = null,
    val reverbTime: LaneTrack? = null,
    /** REMIX_FX flanger: on (0..1), LFO Hz, depth/center/mix (0..1), feedback (0..1). */
    val flangerOn: LaneTrack? = null,
    val flangerRate: LaneTrack? = null,
    val flangerDepth: LaneTrack? = null,
    val flangerFeedback: LaneTrack? = null,
    val flangerCenter: LaneTrack? = null,
    val flangerMix: LaneTrack? = null,
    /** REMIX_FX gater: on, rate (Hz), depth (0..1). */
    val gaterOn: LaneTrack? = null,
    val gaterRate: LaneTrack? = null,
    val gaterDepth: LaneTrack? = null,
    /** remixfx_gater_noise_level / _cutoff (0..1 each; Java evaluates missing ones as 0.5). */
    val gaterNoiseLevel: LaneTrack? = null,
    val gaterNoiseCutoff: LaneTrack? = null,
    /** REMIX_FX repeater: on, rate (1..5), mix (0..1); beatsPerMinute resolves the loop length. */
    val repeaterOn: LaneTrack? = null,
    val repeaterRate: LaneTrack? = null,
    val repeaterMix: LaneTrack? = null,
    val beatsPerMinute: LaneTrack? = null,
    /**
     * REMIX_FX TapeDelay (remixfx_delay_on / _rate / _feedback / _level): after the flanger and
     * before the remix reverb. No 27.2.1 style currently carries these parameters.
     */
    val tapeDelayOn: LaneTrack? = null,
    val tapeDelayRate: LaneTrack? = null,
    val tapeDelayFeedback: LaneTrack? = null,
    val tapeDelayLevel: LaneTrack? = null,
    /**
     * AUFilter peak EQ (FILTER instruction): Fcf1 centre Hz, Fcg1 gain dB, Fbw1 bandwidth octaves.
     * No 27.2.1 style currently carries them; the app's TenBandEqualizerProcessor is a user EQ,
     * not this lane node.
     */
    val peakEqHz: LaneTrack? = null,
    val peakEqGainDb: LaneTrack? = null,
    val peakEqBandwidthOctaves: LaneTrack? = null,
    /** INPUT_GAIN player_gain: the lane input gain (Gain1, before AURemixFX). */
    val playerGain: LaneTrack? = null,
    /** remixfx_lfo_phase_sync: while > 0.5 the gater and flanger LFOs restart on the rising edge. */
    val lfoPhaseSync: LaneTrack? = null,
    /** AUX_REVERB in the wet branch: dry/wet (0..100 in the style) and decay seconds. */
    val auxReverbDryWet: LaneTrack? = null,
    /** fx_reverb_low_frequency_decay_time (RVlf). */
    val auxReverbSeconds: LaneTrack? = null,
    /** fx_reverb_high_frequency_decay_time (RVhf). */
    val auxReverbHighDecaySeconds: LaneTrack? = null,
    /** fx_reverb_min_delay_time / fx_reverb_max_delay_time (RVmi / RVma). */
    val auxReverbMinDelaySeconds: LaneTrack? = null,
    val auxReverbMaxDelaySeconds: LaneTrack? = null,
    /** fx_reverb_randomize_reflections (RVrr). */
    val auxReverbRandomize: LaneTrack? = null,
    /** fx_reverb_gain (RVga, dB). */
    val auxReverbGainDb: LaneTrack? = null,
    /**
     * Target TahoeDsp27 L111 hasRemixFx: true when this lane carries the REMIX_FX instruction.
     * Null when unknown (direct LaneEffect fixtures), in which case the DSP infers it from the
     * mapped remix dots. The bridge sets true/false from the LaneProgram instruction names, so
     * an incoming REMIX_FX lane with only bpm/filters stays a non-empty REMIX lane.
     */
    val remixFx: Boolean? = null,
) {
    val isEmpty: Boolean
        get() = dryGain == null && wetGain == null && sendGain == null && delayDryWet == null &&
            delayTime == null && delayFeedback == null && delayLowPassHz == null &&
            reverbOn == null && reverbSend == null && reverbDry == null && reverbWet == null &&
            reverbTime == null && flangerOn == null && flangerRate == null && flangerDepth == null &&
            flangerFeedback == null && flangerCenter == null && flangerMix == null &&
            gaterOn == null && gaterRate == null && gaterDepth == null && gaterNoiseLevel == null && gaterNoiseCutoff == null && repeaterOn == null &&
            repeaterRate == null && repeaterMix == null && beatsPerMinute == null &&
            tapeDelayOn == null && tapeDelayRate == null && tapeDelayFeedback == null &&
            tapeDelayLevel == null &&
            peakEqHz == null && peakEqGainDb == null && peakEqBandwidthOctaves == null &&
            playerGain == null && lfoPhaseSync == null &&
            auxReverbDryWet == null && auxReverbSeconds == null &&
            auxReverbHighDecaySeconds == null && auxReverbMinDelaySeconds == null &&
            auxReverbMaxDelaySeconds == null && auxReverbRandomize == null &&
            auxReverbGainDb == null && remixFx != true

    /** The dry/wet percentages in the style JSON (0..100) are scaled to 0..1 here. */
    val hasDelay: Boolean get() = delayDryWet != null || delayTime != null || delayFeedback != null

    val hasReverb: Boolean get() = reverbOn != null || reverbSend != null || reverbWet != null

    /**
     * Target TahoeDsp27 hasWetBranch = hasAuxDelay || hasAuxReverb || hasParam("fx_mixer_wet"):
     * any AUX_DELAY / AUX_REVERB parameter or the fx_mixer_wet track opens the wet branch even
     * while its current gain is 0.
     */
    val hasWetBranch: Boolean
        get() = wetGain != null || delayDryWet != null || delayTime != null ||
            delayFeedback != null || delayLowPassHz != null ||
            auxReverbDryWet != null || auxReverbSeconds != null ||
            auxReverbHighDecaySeconds != null || auxReverbMinDelaySeconds != null ||
            auxReverbMaxDelaySeconds != null || auxReverbRandomize != null ||
            auxReverbGainDb != null
}

/** Both lanes' send/delay automation for one transition. */
data class AutoMixStyleEffects(
    val durationSeconds: Double,
    val outgoing: AutoMixLaneEffect,
    val incoming: AutoMixLaneEffect,
)

/**
 * Samples a lane's send/delay chain at [progress] (0..1); null when the style leaves the lane's
 * dry/wet chain alone (the DSPGraph defaults apply: full dry, muted wet).
 */
fun autoMixEffectAt(
    progress: Float,
    effects: AutoMixStyleEffects,
    lane: AutoMixLaneEffect,
): AutoMixEffectSettings? {
    if (lane.isEmpty) return null
    val t = progress.coerceIn(0f, 1f) * effects.durationSeconds
    fun value(track: LaneTrack?, fallback: Float): Float = track?.valueAt(t)?.toFloat() ?: fallback
    // TahoeDsp27.clamp(v, lo, hi): non-finite falls back to lo; max(lo, min(hi, v)) so a lower
    // bound above hi (aux maxDelay = minDelay + .001 > 1) still yields the lower bound, like Java.
    fun clampTarget(v: Float, lo: Float, hi: Float): Float =
        if (!v.isFinite()) lo else maxOf(lo, minOf(hi, v))
    // AUReverb2 needs maximumDelay > minimumDelay; the engine's ranges overlap at 0.0001..1.
    val auxMinDelay = clampTarget(value(lane.auxReverbMinDelaySeconds, 0.008f), 0.0001f, 1f)
    // TahoeDsp27 L360: clamp(raw, minDelay + 0.001, 1.0) (non-finite -> the lower bound).
    val auxMaxDelay = clampTarget(
        value(lane.auxReverbMaxDelaySeconds, 0.05f), auxMinDelay + 0.001f, 1f
    )
    return AutoMixEffectSettings(
        dryGain = value(lane.dryGain, 1f),
        wetGain = value(lane.wetGain, 0f),
        sendGain = value(lane.sendGain, 1f),
        // Every fallback below is the 27.2.1 DSPGraph default (DSPGraph.dspg) / TahoeDsp27 eval
        // fallback, not zero: DLdw 0, DLdt 1, DLfb 50, DLlf 2500, RXvw 1, RXvt 1, RXfr 1, RXfm 1,
        // RXff 0, RXfd 0, RXfc 0, RXgr 1, RXgd 1, RXpr 1, RXpm 1, RVdw 0, RVlf 1, RVhf .5, RVmi
        // .008, RVma .05, RVga 0. The clamp ranges follow TahoeDsp27.processSubBlock: AUX delay
        // (L351-356) target 0.01..2.2 s, feedback 0..0.92, LP 100..sr*0.45 (sr clamp applied in the
        // DSP); RXvt 0.2..20 (L328), RXff/RXfd/RXfc -0.85..0.85/0..1/0..1, RVlf/RVhf 0.1..20
        // (L363-364), RVmi/RVma 0.0001..1 (L359-360), RVga -24..24 (L366). RVrr
        // (fx_reverb_randomize_reflections) is NOT clamped: target L361 treats it as the boolean
        // threshold >= 0.5 with a fixed seed 1, not as a seed/index.
        delayDryWet = clampTarget(value(lane.delayDryWet, 0f) / 100f, 0f, 1f),
        delaySeconds = clampTarget(value(lane.delayTime, 1f), 0.01f, 2.2f),
        delayFeedback = clampTarget(value(lane.delayFeedback, 50f) / 100f, 0f, 0.92f),
        delayLowPassHz = clampTarget(value(lane.delayLowPassHz, 2500f), 100f, 22050f),
        reverbOn = value(lane.reverbOn, 0f) >= 0.5f,
        reverbSend = clampTarget(value(lane.reverbSend, 0f), 0f, 1f),
        reverbDry = clampTarget(value(lane.reverbDry, 1f), 0f, 1f),
        reverbWet = clampTarget(value(lane.reverbWet, 1f), 0f, 1f),
        reverbSeconds = clampTarget(value(lane.reverbTime, 1f), 0.2f, 20f),
        flangerOn = value(lane.flangerOn, 0f) >= 0.5f,
        flangerRate = clampTarget(value(lane.flangerRate, 1f), 0f, 15f),
        flangerDepth = clampTarget(value(lane.flangerDepth, 0f), 0f, 1f),
        flangerFeedback = clampTarget(value(lane.flangerFeedback, 0f), -0.85f, 0.85f),
        flangerCenter = clampTarget(value(lane.flangerCenter, 0f), 0f, 1f),
        flangerMix = clampTarget(value(lane.flangerMix, 1f), 0f, 1f),
        gaterOn = value(lane.gaterOn, 0f) >= 0.5f,
        gaterRateHz = clampTarget(value(lane.gaterRate, 1f), 0f, 15f),
        gaterDepth = clampTarget(value(lane.gaterDepth, 1f), 0f, 1f),
        // TahoeDsp27 eval fallback for the two noise parameters is 0.5 when the style omits them.
        gaterNoiseLevel = clampTarget(value(lane.gaterNoiseLevel, 0.5f), 0f, 1f),
        gaterNoiseCutoff = clampTarget(value(lane.gaterNoiseCutoff, 0.5f), 0f, 1f),
        repeaterOn = value(lane.repeaterOn, 0f) >= 0.5f,
        repeaterRate = clampTarget(value(lane.repeaterRate, 1f), 0f, 7f),
        repeaterMix = clampTarget(value(lane.repeaterMix, 1f), 0f, 1f),
        // TahoeDsp27 L282: remixfx_beats_per_minute clamps 30..260, shared by gater/flanger/repeater.
        beatsPerMinute = clampTarget(value(lane.beatsPerMinute, 120f), 30f, 260f),
        // TahoeDsp27 L322-325: on >= 0.5, rate 0..23, feedback 0..0.90, level 0..1.
        tapeDelayOn = value(lane.tapeDelayOn, 0f) >= 0.5f,
        tapeDelayRate = clampTarget(value(lane.tapeDelayRate, 10f), 0f, 23f),
        tapeDelayFeedback = clampTarget(value(lane.tapeDelayFeedback, 0f), 0f, 0.90f),
        tapeDelayLevel = clampTarget(value(lane.tapeDelayLevel, 0f), 0f, 1f),
        // TahoeDsp27 L239-244: Fcf1 2500 Hz, Fcg1 0 dB, Fbw1 2 octaves when the style omits them.
        peakEqHz = value(lane.peakEqHz, 2500f),
        peakEqGainDb = value(lane.peakEqGainDb, 0f),
        peakEqBandwidthOctaves = value(lane.peakEqBandwidthOctaves, 2f),
        auxReverbDryWet = clampTarget(value(lane.auxReverbDryWet, 0f) / 100f, 0f, 1f),
        auxReverbSeconds = clampTarget(value(lane.auxReverbSeconds, 1f), 0.1f, 20f),
        auxReverbHighDecay = clampTarget(value(lane.auxReverbHighDecaySeconds, 0.5f), 0.1f, 20f),
        auxReverbMinDelay = auxMinDelay,
        auxReverbMaxDelay = auxMaxDelay,
        // TahoeDsp27 L361: raw eval, mapped to the boolean randomize threshold in AutoMixEffects.
        auxReverbRandomize = value(lane.auxReverbRandomize, 1f),
        // TahoeDsp27 L366: clamp(-24, 24), default 0.0 dB (not 1).
        auxReverbGainDb = clampTarget(value(lane.auxReverbGainDb, 0f), -24f, 24f),
        inputGain = value(lane.playerGain, 1f).coerceIn(0f, 1f),
        lfoPhaseSync = value(lane.lfoPhaseSync, 0f) >= 0.5f,
        wetBranchEnabled = lane.hasWetBranch,
        remixFxEnabled = lane.remixFx,
    )
}

/**
 * One lane's own progress through its style region, from its deck's content position. The style
 * automation is authored relative to the lane's song-time region (TahoeDsp27 samples its ramps at
 * song seconds), so the outgoing lane runs over [outgoingStart, outgoingEnd] and the incoming over
 * [incomingStart, incomingEnd]. With equal spans this is the transition progress; a zero span
 * (legacy planner or a fallback without a separate incoming region) keeps [fallbackProgress].
 */
fun autoMixLaneProgress(
    positionMs: Long,
    startMs: Long,
    spanMs: Long,
    fallbackProgress: Float,
): Float {
    if (spanMs <= 0L) return fallbackProgress.coerceIn(0f, 1f)
    return ((positionMs - startMs).toFloat() / spanMs.toFloat()).coerceIn(0f, 1f)
}

fun autoMixStyleGainsAt(
    progress: Float,
    baseOutgoing: Float,
    baseIncoming: Float,
    gains: AutoMixStyleGains?,
): Pair<Float, Float> = autoMixStyleGainsAt(progress, progress, baseOutgoing, baseIncoming, gains)

/**
 * Samples the style's two-lane gain envelope with one progress per lane: the outgoing lane at
 * [outgoingProgress], the incoming lane at [incomingProgress]. A lane whose song-time region is
 * shorter than the outgoing region (e.g. styles 16/20, where the incoming region is trimmed to its
 * beat span) then reaches its final gain earlier, as it does natively, instead of being stretched
 * to the outgoing's transition duration.
 */
fun autoMixStyleGainsAt(
    outgoingProgress: Float,
    incomingProgress: Float,
    baseOutgoing: Float,
    baseIncoming: Float,
    gains: AutoMixStyleGains?,
): Pair<Float, Float> {
    if (gains == null || gains.points.size < 2) return baseOutgoing to baseIncoming
    val first = gains.points.first()
    val last = gains.points.last()
    val span = last.timeSec - first.timeSec
    fun sample(progress: Float): Pair<Double, Double> {
        val t = first.timeSec + progress.coerceIn(0f, 1f) * span
        var right = 1
        while (right < gains.points.size - 1 && gains.points[right].timeSec < t) right++
        val r = gains.points[right]
        val l = gains.points[right - 1]
        val fraction = if (r.timeSec > l.timeSec) {
            ((t - l.timeSec) / (r.timeSec - l.timeSec)).coerceIn(0.0, 1.0)
        } else {
            1.0
        }
        return (l.outgoingGain + (r.outgoingGain - l.outgoingGain) * fraction) to
            (l.incomingGain + (r.incomingGain - l.incomingGain) * fraction)
    }
    val outgoing = if (gains.usesOutgoing) {
        sample(outgoingProgress).first.toFloat().coerceIn(0f, 1f)
    } else {
        baseOutgoing
    }
    val incoming = if (gains.usesIncoming) {
        sample(incomingProgress).second.toFloat().coerceIn(0f, 1f)
    } else {
        baseIncoming
    }
    return outgoing to incoming
}

/** What a track pair falls back to when no smart plan can be made. */
enum class AutoMixFallbackBehavior { Crossfade, ShortCrossfade, Normal }

/** The equal-power gains at [progress]: the curve the overlap scorer evaluates with. */
fun equalPowerGains(progress: Double): Pair<Double, Double> {
    val clamped = progress.coerceIn(0.0, 1.0)
    val smoothed = clamped * clamped * (3 - 2 * clamped)
    return cos(smoothed * PI / 2) to sin(smoothed * PI / 2)
}

/**
 * Native rate schedule sampling for one deck: the song-time step table (RateSchedule steps,
 * each rate = song span / stretched span, am_apple_playback_rate) gives the rate at the deck's
 * content position. A missing lane, an empty table or a position outside keeps the
 * progress-driven linear ramp [fallback] in charge.
 */
fun autoMixTempoRate(
    lane: AutoMixRateLane?,
    songPositionSec: Double,
    fallback: Float,
): Float {
    if (lane == null || lane.steps.isEmpty() || !songPositionSec.isFinite()) return fallback
    for (index in lane.steps.indices) {
        val step = lane.steps[index]
        if (songPositionSec >= step.songStartSec - 1e-9 && songPositionSec < step.songEndSec - 1e-9) {
            return if (step.rate.isFinite() && step.rate > 0f) step.rate else fallback
        }
    }
    return fallback
}

/**
 * Maps a deck's song-time content position to wall-clock transition seconds using the target
 * alignedBeatSchedule27 step bounds. Returns null for the legacy 0.5 s rate-lane fallback.
 */
fun autoMixRateLaneTransitionSec(
    lane: AutoMixRateLane?,
    songPositionSec: Double,
): Double? {
    if (lane == null || lane.steps.isEmpty() || !songPositionSec.isFinite()) return null
    val first = lane.steps.first()
    val last = lane.steps.last()
    if (!first.transitionStartSec.isFinite() || !last.transitionEndSec.isFinite()) return null
    if (songPositionSec <= first.songStartSec) return first.transitionStartSec
    for (step in lane.steps) {
        if (!step.transitionStartSec.isFinite() || !step.transitionEndSec.isFinite()) return null
        if (songPositionSec < step.songEndSec - 1e-9) {
            val span = step.songEndSec - step.songStartSec
            if (!(span > 0.0)) return step.transitionStartSec
            val u = ((songPositionSec - step.songStartSec) / span).coerceIn(0.0, 1.0)
            return step.transitionStartSec + (step.transitionEndSec - step.transitionStartSec) * u
        }
    }
    return last.transitionEndSec
}
