package dev.amautomix.automix.dsp

import dev.amautomix.automix.bridge.AutoMixRateLane
import dev.amautomix.automix.bridge.autoMixFilterAt
import dev.amautomix.automix.bridge.autoMixFilterSettingsAtSongTime
import dev.amautomix.automix.scheduler.LaneExpander
import dev.amautomix.automix.scheduler.ResolvedRamp
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * TahoeDsp27 L361: the AUX_REVERB randomization flag is the boolean threshold
 * `fx_reverb_randomize_reflections >= 0.5`; the raw automation value is not a seed. When set,
 * the target AppleReverb2 uses the fixed seed 1.
 */
internal fun auxReverbRandomizeEnabled(raw: Float): Boolean = raw >= 0.5f

/**
 * The AutoMix send/delay chain of one deck, in DSPGraph terms:
 *   input -> send (send_mixer_gain) -> delay (dry/wet, time, feedback, LP) -> wet (fx_mixer_wet)
 *   input -> dry (fx_mixer_dry)
 * Defaults are the DSPGraph ones: dry 1, wet 0 (the wet path is muted until a style opens it).
 */
data class AutoMixEffectSettings(
    /** INPUT_GAIN player_gain: the lane input gain (Gain1, before AURemixFX). */
    val inputGain: Float = 1f,
    val dryGain: Float = 1f,
    val wetGain: Float = 0f,
    val sendGain: Float = 1f,
    // The defaults below are the 27.2.1 DSPGraph parameter defaults (DSPGraph.dspg):
    // DLdw 0, DLdt 1, DLfb 50, DLlf 2500, RXvw 1, RXvt 1, RXfr 1/RXfm 1/RXff 0/RXfd 0/RXfc 0,
    // RXgr 1/RXgd 1/RXgw 0.5/RXgg 0.5/RXgf 0.5, RXpr 1/RXpm 1, RVdw 0, RVlf 1, RVhf 0.5,
    // RVmi .008, RVma .05, RVga 0. A style that turns an effect on without automating one of its
    // parameters keeps the graph's default, not zero.
    val delayDryWet: Float = 0f,
    val delaySeconds: Float = 1f,
    val delayFeedback: Float = 0.5f,
    val delayLowPassHz: Float = 2500f,
    /**
     * REMIX_FX reverb (TahoeDsp27 L279/L327-331/L373-375/L487-490): an AppleReverb2, NOT the
     * CPlatinumVerb of CLiveRemixerFX_FreezeReverb. When on it runs
     * setParams(rxRevTime, rxRevTime * 0.7, 100, 0): rxRevTime is the low decay, 0.7 * rxRevTime
     * the high decay, wet 100% and gain 0 dB; the ring layout is .008/.05 s with fixed seed 1.
     * RXvt defaults to 1 s and clamps 0.2..20; RXvs (send) defaults 0; RXvd/RXvw (dry/wet) 1.
     */
    val reverbOn: Boolean = false,
    val reverbSend: Float = 0f,
    val reverbDry: Float = 1f,
    val reverbWet: Float = 1f,
    val reverbSeconds: Float = 1f,
    /** REMIX_FX flanger: LFO Hz, depth/center/mix 0..1, feedback 0..1. */
    val flangerOn: Boolean = false,
    val flangerRate: Float = 1f,
    val flangerDepth: Float = 0f,
    val flangerFeedback: Float = 0f,
    val flangerCenter: Float = 0f,
    val flangerMix: Float = 1f,
    /** REMIX_FX gater: cycles per second and depth 0..1. */
    val gaterOn: Boolean = false,
    /** remixfx_gater_rate: an index into REMIX_LFO_BEATS (beat-synced period), not Hz. */
    val gaterRateHz: Float = 1f,
    val gaterDepth: Float = 1f,
    /** remixfx_gater_pw (0..1); the bridge does not sample it yet, so it keeps the native 0.5. */
    val gaterPulseWidth: Float = 0.5f,
    /** remixfx_gater_noise_level / _cutoff (0..1 each); the emitter gain is 10^(3*(level*cutoff-1)). */
    val gaterNoiseLevel: Float = 0f,
    val gaterNoiseCutoff: Float = 0f,
    /** REMIX_FX repeater: loop = one beat / rate; mix blends the loop with the live signal. */
    val repeaterOn: Boolean = false,
    val repeaterRate: Float = 1f,
    val repeaterMix: Float = 1f,
    val beatsPerMinute: Float = 120f,
    /**
     * REMIX_FX TapeDelay (remixfx_delay_*), after the flanger and before the remix reverb: on,
     * rate index into the 24-entry divisor table, feedback 0..0.90 and level 0..1.
     */
    val tapeDelayOn: Boolean = false,
    val tapeDelayRate: Float = 10f,
    val tapeDelayFeedback: Float = 0f,
    val tapeDelayLevel: Float = 0f,
    /**
     * AUX_REVERB in the wet branch (after the delay). TahoeDsp27 L358-368 evaluates the
     * fx_reverb_* automations every block (engine RV* parameters): RVdw dry/wet 0..1 (sent as
     * wet percent 0..100, default 0), RVlf/RVhf decay seconds (clamp 0.1..20, default 1/.5),
     * RVmi/RVma min/max delay seconds (clamp 0.0001..1, default .008/.05, max >= min + .001),
     * RVrr randomization: a boolean threshold (>= 0.5 enables the fixed-seed1 Darwin jitter; the
     * raw value is NOT a seed), and RVga gain dB (clamp -24..24, default 0.0).
     */
    val auxReverbDryWet: Float = 0f,
    val auxReverbSeconds: Float = 1f,
    val auxReverbHighDecay: Float = 0.5f,
    val auxReverbMinDelay: Float = 0.008f,
    val auxReverbMaxDelay: Float = 0.05f,
    val auxReverbRandomize: Float = 1f,
    val auxReverbGainDb: Float = 0f,
    /** AUFilter peak EQ (Fcg1/Fcf1/Fbw1): centre Hz, gain dB and bandwidth octaves. */
    val peakEqHz: Float = 2500f,
    val peakEqGainDb: Float = 0f,
    val peakEqBandwidthOctaves: Float = 2f,
    /** remixfx_lfo_phase_sync: on the rising edge the gater and flanger LFO phases restart. */
    val lfoPhaseSync: Boolean = false,
    /**
     * True when the style activates the wet branch (AUX_DELAY / AUX_REVERB tracks or
     * fx_mixer_wet), even while the current wet gain is 0. TahoeDsp27 hasWetBranch always runs
     * the send/delay, AUX_REVERB and HP2/LP2 stages, so their state advances before the wet gain
     * opens (styles 5/7/14/16/17 ramp fx_mixer_wet from 0). Direct callers leave it false and
     * the wet branch follows wetGain > 0.
     */
    val wetBranchEnabled: Boolean = false,
    /**
     * Target TahoeDsp27 L111 hasRemixFx: true when the lane carries the REMIX_FX instruction.
     * The lane mapping sets it from the bridge; null (direct settings / fixtures) falls back to
     * inferring REMIX_FX from the remix values in [AutoMixEffectDsp].
     */
    val remixFxEnabled: Boolean? = null,
)

/** Live effect settings of one deck: the transition loop writes, the audio thread reads. */
class AutoMixEffectState {
    @Volatile var inputGain: Float = 1f
    @Volatile var dryGain: Float = 1f
    @Volatile var wetGain: Float = 0f
    @Volatile var sendGain: Float = 1f
    @Volatile var delayDryWet: Float = 0f
    @Volatile var delaySeconds: Float = 1f
    @Volatile var delayFeedback: Float = 0.5f
    @Volatile var delayLowPassHz: Float = 2500f
    @Volatile var reverbOn: Boolean = false
    @Volatile var reverbSend: Float = 0f
    @Volatile var reverbDry: Float = 1f
    @Volatile var reverbWet: Float = 1f
    @Volatile var reverbSeconds: Float = 1f
    @Volatile var flangerOn: Boolean = false
    @Volatile var flangerRate: Float = 1f
    @Volatile var flangerDepth: Float = 0f
    @Volatile var flangerFeedback: Float = 0f
    @Volatile var flangerCenter: Float = 0f
    @Volatile var flangerMix: Float = 1f
    @Volatile var gaterOn: Boolean = false
    @Volatile var gaterRateHz: Float = 1f
    @Volatile var gaterDepth: Float = 1f
    @Volatile var gaterPulseWidth: Float = 0.5f
    @Volatile var gaterNoiseLevel: Float = 0f
    @Volatile var gaterNoiseCutoff: Float = 0f
    @Volatile var repeaterOn: Boolean = false
    @Volatile var repeaterRate: Float = 1f
    @Volatile var repeaterMix: Float = 1f
    @Volatile var beatsPerMinute: Float = 120f
    @Volatile var tapeDelayOn: Boolean = false
    @Volatile var tapeDelayRate: Float = 10f
    @Volatile var tapeDelayFeedback: Float = 0f
    @Volatile var tapeDelayLevel: Float = 0f
    @Volatile var auxReverbDryWet: Float = 0f
    @Volatile var auxReverbSeconds: Float = 1f
    @Volatile var auxReverbHighDecay: Float = 0.5f
    @Volatile var auxReverbMinDelay: Float = 0.008f
    @Volatile var auxReverbMaxDelay: Float = 0.05f
    @Volatile var auxReverbRandomize: Float = 1f
    @Volatile var auxReverbGainDb: Float = 0f
    @Volatile var peakEqHz: Float = 2500f
    @Volatile var peakEqGainDb: Float = 0f
    @Volatile var peakEqBandwidthOctaves: Float = 2f
    @Volatile var lfoPhaseSync: Boolean = false
    @Volatile var wetBranchEnabled: Boolean = false
    @Volatile var remixFxEnabled: Boolean? = null

    /**
     * Content position (microseconds) of the PCM the deck's [AutoMixEffectEngine] has just
     * processed: the write cursor, not the audible playhead. The AudioTrack buffer on this device
     * is 1.6 s, so the style's filters/effects are heard 1.6 s after they are written; the
     * controller samples them at this position to keep them aligned with the audible gain envelope.
     */
    @Volatile private var writtenContentUs: Long = AutoMixPcmEncoding.TIME_UNSET

    /**
     * Song-time tempo schedule for the pitch processor on this deck (target RateSchedule +
     * 0.5 s steps). The controller publishes it at transition begin and updates the fallback rate
     * every 20 ms; clearing it returns the deck to the plain PlaybackParameters speed.
     */
    @Volatile var pitchRateLane: AutoMixRateLane? = null
    @Volatile var pitchFallbackRate: Float = 1f

    fun publishPitchPlan(lane: AutoMixRateLane?, fallbackRate: Float) {
        pitchRateLane = lane
        pitchFallbackRate = fallbackRate
    }

    fun updatePitchFallback(rate: Float) {
        pitchFallbackRate = rate
    }

    fun clearPitchPlan() {
        pitchRateLane = null
        pitchFallbackRate = 1f
    }

    fun publishWrittenContent(contentUs: Long) {
        writtenContentUs = contentUs
    }

    /** Write-cursor content position in ms; [Long.MIN_VALUE] while the processor has not flushed. */
    fun writtenContentMs(): Long =
        if (writtenContentUs == AutoMixPcmEncoding.TIME_UNSET) Long.MIN_VALUE else writtenContentUs / 1_000L

    fun apply(settings: AutoMixEffectSettings) {
        inputGain = settings.inputGain
        dryGain = settings.dryGain
        wetGain = settings.wetGain
        sendGain = settings.sendGain
        delayDryWet = settings.delayDryWet
        delaySeconds = settings.delaySeconds
        delayFeedback = settings.delayFeedback
        delayLowPassHz = settings.delayLowPassHz
        reverbOn = settings.reverbOn
        reverbSend = settings.reverbSend
        reverbDry = settings.reverbDry
        reverbWet = settings.reverbWet
        reverbSeconds = settings.reverbSeconds
        flangerOn = settings.flangerOn
        flangerRate = settings.flangerRate
        flangerDepth = settings.flangerDepth
        flangerFeedback = settings.flangerFeedback
        flangerCenter = settings.flangerCenter
        flangerMix = settings.flangerMix
        gaterOn = settings.gaterOn
        gaterRateHz = settings.gaterRateHz
        gaterDepth = settings.gaterDepth
        gaterPulseWidth = settings.gaterPulseWidth
        gaterNoiseLevel = settings.gaterNoiseLevel
        gaterNoiseCutoff = settings.gaterNoiseCutoff
        repeaterOn = settings.repeaterOn
        repeaterRate = settings.repeaterRate
        repeaterMix = settings.repeaterMix
        beatsPerMinute = settings.beatsPerMinute
        tapeDelayOn = settings.tapeDelayOn
        tapeDelayRate = settings.tapeDelayRate
        tapeDelayFeedback = settings.tapeDelayFeedback
        tapeDelayLevel = settings.tapeDelayLevel
        auxReverbDryWet = settings.auxReverbDryWet
        auxReverbSeconds = settings.auxReverbSeconds
        auxReverbHighDecay = settings.auxReverbHighDecay
        auxReverbMinDelay = settings.auxReverbMinDelay
        auxReverbMaxDelay = settings.auxReverbMaxDelay
        auxReverbRandomize = settings.auxReverbRandomize
        auxReverbGainDb = settings.auxReverbGainDb
        peakEqHz = settings.peakEqHz
        peakEqGainDb = settings.peakEqGainDb
        peakEqBandwidthOctaves = settings.peakEqBandwidthOctaves
        lfoPhaseSync = settings.lfoPhaseSync
        wetBranchEnabled = settings.wetBranchEnabled
        remixFxEnabled = settings.remixFxEnabled
    }

    fun reset() = apply(AutoMixEffectSettings())

    fun snapshot(): AutoMixEffectSettings = AutoMixEffectSettings(
        inputGain = inputGain,
        dryGain = dryGain,
        wetGain = wetGain,
        sendGain = sendGain,
        delayDryWet = delayDryWet,
        delaySeconds = delaySeconds,
        delayFeedback = delayFeedback,
        delayLowPassHz = delayLowPassHz,
        reverbOn = reverbOn,
        reverbSend = reverbSend,
        reverbDry = reverbDry,
        reverbWet = reverbWet,
        reverbSeconds = reverbSeconds,
        flangerOn = flangerOn,
        flangerRate = flangerRate,
        flangerDepth = flangerDepth,
        flangerFeedback = flangerFeedback,
        flangerCenter = flangerCenter,
        flangerMix = flangerMix,
        gaterOn = gaterOn,
        gaterRateHz = gaterRateHz,
        gaterDepth = gaterDepth,
        gaterPulseWidth = gaterPulseWidth,
        gaterNoiseLevel = gaterNoiseLevel,
        gaterNoiseCutoff = gaterNoiseCutoff,
        repeaterOn = repeaterOn,
        repeaterRate = repeaterRate,
        repeaterMix = repeaterMix,
        beatsPerMinute = beatsPerMinute,
        tapeDelayOn = tapeDelayOn,
        tapeDelayRate = tapeDelayRate,
        tapeDelayFeedback = tapeDelayFeedback,
        tapeDelayLevel = tapeDelayLevel,
        auxReverbDryWet = auxReverbDryWet,
        auxReverbSeconds = auxReverbSeconds,
        auxReverbHighDecay = auxReverbHighDecay,
        auxReverbMinDelay = auxReverbMinDelay,
        auxReverbMaxDelay = auxReverbMaxDelay,
        auxReverbRandomize = auxReverbRandomize,
        auxReverbGainDb = auxReverbGainDb,
        peakEqHz = peakEqHz,
        peakEqGainDb = peakEqGainDb,
        peakEqBandwidthOctaves = peakEqBandwidthOctaves,
        lfoPhaseSync = lfoPhaseSync,
        wetBranchEnabled = wetBranchEnabled,
        remixFxEnabled = remixFxEnabled,
    )
}

/**
 * The pure DSP of the AutoMix chain, in the TahoeDsp27.processSubBlock order. Per frame:
 *   Gain1 (player_gain)
 *   -> AURemixFX: repeater -> Filter A -> Filter B -> gater -> flanger -> remix TapeDelay
 *      -> remix reverb (AUReverb2, stereo-coupled, inline dry/wet)
 *   -> AUFilter peak EQ (Fcg1/Fcf1/Fbw1) -> main lane filters: AUHP1 -> AULP1
 *   -> dry (fx_mixer_dry)
 *   -> send (send_mixer_gain) -> delay (dry/wet, time, feedback, one-pole LP)
 *      -> AUX_REVERB (AUReverb2 -> HP2 10 Hz -> LP2 22 kHz, wet-only) -> wet (fx_mixer_wet)
 *
 * The lane and remix filters come from [AutoMixFilterDsp] so the remix pair sits after the
 * repeater and the main pair after the whole remix section, as in the native graph. The remix
 * TapeDelay (TahoeDsp27 L472-485: 24-entry divisor table, 8 kHz one-pole damping, sqrt(2) wet)
 * and the peak EQ (TahoeDsp27 L239-244/L494-498) are implemented at their native nodes; no
 * reachable 27.2.1 style currently opens either (no remixfx_delay_* / FILTER parameters in the
 * 24-style catalog), so the current output is unchanged.
 *
 * The reverbs are the Apple AUReverb2 port ([AutoMixReverb2]) instead of the earlier in-house
 * Schroeder reverb ([AutoMixReverbDsp] stays in AutoMixReverb.kt for comparison). AUReverb2
 * couples the stereo pair (it excites all 16 rings from the average of both channels), so the
 * deck path drives this class frame-wise through [processFrame]; [process] is the single-channel
 * streaming entry the mono unit tests use.
 */
class AutoMixEffectDsp {
    private var sampleRate = 0
    private var channelCount = 0
    private var maxDelaySamples = 0
    private var delayTargetSeconds = 1f
    private var delayTimeSmoothed = -1f
    private var delayFeedback = 0.5f
    private var lowPassCoefficient = 1f
    private var writeCursor = 0
    private var buffer = FloatArray(0)
    private var lowPassState = FloatArray(0)
    // REMIX_FX TapeDelay (TahoeDsp27 L472-485): allocated lazily the first time a style opens it.
    private var maxTapeDelaySamples = 0
    private var tapeDelaySamples = 0
    private var tapeDelayLowPassCoefficient = 1f
    private var tapeDelayWriteCursor = 0
    private var tapeDelayBuffer = FloatArray(0)
    private var tapeDelayLowPassState = FloatArray(0)
    private var tapeDelayActive = false
    private var tapeDelayFeedback = 0f
    private var tapeDelayGain = 0f
    private var wetPathActive = false
    private var reverbActive = false
    private var flangerActive = false
    private var flangerPhase = 0.0
    private var settings = AutoMixEffectSettings()
    private val flanger = AutoMixFlangerDsp()
    private val gater = AutoMixGaterDsp()
    private val repeater = AutoMixRepeaterDsp()
    private val filters = AutoMixFilterDsp()
    // AUFilter peak EQ (TahoeDsp27 L239-244/L494-498), applied before the main HP/LP.
    private var peakEqActive = false
    private var peakEq = AutoMixBiquadCoefficients.PASSTHROUGH
    private var peakEqState = arrayOf<AutoMixBiquadState>()
    private var auxReverbActive = false
    private var reverb2: AutoMixReverb2? = null
    // AUX_REVERB wet-only return stage (TahoeDsp27 L528-537): AppleReverb2 output (already mixed
    // by wetPercent) -> HP2 10 Hz -> LP2 22 kHz -> caller's wetGain; no wet recovery, no dry add.
    private var auxStage: AutoMixSmartReverbReturn? = null
    private var auxSample: AutoMixSmartReverbSample? = null
    private var reverbPrepared = false
    private var reverbSecondsApplied = Float.NaN
    private var lfoSyncPositive = false

    /** Diagnostics: current REMIX_FX reverb ring lengths in frames (null before first use). */
    internal val remixReverbRingFrames: IntArray? get() = reverb2?.ringFrames

    /** Diagnostics: current AUX_REVERB ring lengths in frames (null while the wet path is off). */
    internal val auxReverbRingFrames: IntArray? get() = auxStage?.reverbDelayFrames

    /** Diagnostics: the AUX_REVERB sample last handed to the return stage. */
    internal val currentAuxSample: AutoMixSmartReverbSample? get() = auxSample

    private var frameValues = FloatArray(2)
    private var frameDelayedMix = FloatArray(2)
    private var frameDry = FloatArray(2)
    private val reverbOutputs = FloatArray(2)
    private val reverbScratch = FloatArray(16)
    private val auxReverbOutputs = FloatArray(2)
    private val monoInput = FloatArray(1)
    private val monoOutput = FloatArray(1)

    fun configure(sampleRate: Int, channelCount: Int) {
        this.sampleRate = sampleRate
        this.channelCount = channelCount
        // TahoeDsp27 L132: maxDelaySamples = max(2048, ceil(sampleRate * 2.5)).
        maxDelaySamples = max(2048, ceil(sampleRate * 2.5).toInt())
        buffer = FloatArray(channelCount * maxDelaySamples)
        lowPassState = FloatArray(channelCount)
        writeCursor = 0
        delayTargetSeconds = 1f
        delayTimeSmoothed = -1f
        delayFeedback = 0.5f
        maxTapeDelaySamples = max(2, ceil(sampleRate * 240.0 / MIN_REMIX_BPM).toInt() + 1)
        tapeDelayBuffer = FloatArray(0)
        tapeDelayLowPassState = FloatArray(channelCount)
        tapeDelayWriteCursor = 0
        tapeDelaySamples = 0
        tapeDelayActive = false
        tapeDelayFeedback = 0f
        tapeDelayGain = 0f
        tapeDelayLowPassCoefficient =
            (1.0 - exp(-2.0 * PI * min(8000.0, sampleRate * 0.45) / sampleRate)).toFloat()
        val frameSize = max(channelCount, 2)
        frameValues = FloatArray(frameSize)
        frameDelayedMix = FloatArray(frameSize)
        frameDry = FloatArray(frameSize)
        flanger.configure(sampleRate, channelCount)
        flangerPhase = 0.0
        gater.flush()
        repeater.configure(sampleRate, channelCount)
        filters.configure(sampleRate, channelCount)
        peakEq = AutoMixBiquadCoefficients.PASSTHROUGH
        peakEqActive = false
        peakEqState = Array(channelCount) { AutoMixBiquadState() }
        // AUX/REMIX use the target AppleReverb2 path that clamps ring writes to [-4, 4]
        // (TahoeDsp27 L654/L873); the Smart native C path does not clamp.
        reverb2 = AutoMixReverb2(sampleRate.toDouble(), clampRingWrite = true)
        auxStage = AutoMixSmartReverbReturn(sampleRate.toDouble(), clampRingWrite = true)
        auxSample = null
        reverbPrepared = false
        reverbSecondsApplied = Float.NaN
        lfoSyncPositive = false
        apply(settings)
    }

    fun apply(newSettings: AutoMixEffectSettings) {
        settings = newSettings
        if (sampleRate <= 0) return
        // TahoeDsp27 L351-356: the AUX delay target clamps 0.01..2.2 s, feedback 0..0.92 and the
        // LP cutoff 100 Hz..0.45*sr. The read time itself is smoothed per frame in processFrame.
        delayTargetSeconds = clampTarget(
            newSettings.delaySeconds, MIN_AUX_DELAY_SECONDS, MAX_AUX_DELAY_SECONDS
        )
        delayFeedback = clampTarget(newSettings.delayFeedback, 0f, MAX_AUX_DELAY_FEEDBACK)
        val cutoff = clampTarget(newSettings.delayLowPassHz, MIN_AUX_DELAY_LP_HZ, sampleRate * 0.45f)
        lowPassCoefficient = (1.0 - exp(-2.0 * PI * cutoff / sampleRate)).toFloat()
        // Target TahoeDsp27 L334 hasWetBranch: run the send/delay + wet-branch stages whenever
        // the style activates them, even at wetGain 0, so their history advances before the wet
        // gain opens. Direct settings without the flag keep the old wetGain > 0 gate.
        wetPathActive = newSettings.wetBranchEnabled || newSettings.wetGain > BYPASS_EPSILON
        // TahoeDsp27 L373/L487: REMIX_FX runs whenever rxRevOn, regardless of send/dry/wet
        // values; setParams is called then and the dry/wet pair still applies at send = 0.
        reverbActive = newSettings.reverbOn
        if (reverbActive) ensureReverb(newSettings.reverbSeconds)
        // TahoeDsp27 L453: the flanger branch requires rxFlangeOn && rxFlangeMix > 0.001.
        flangerActive = newSettings.flangerOn && newSettings.flangerMix > FLANGER_MIX_EPSILON
        // The rate fields are the AURemixFX LFO/repeater table indices (TahoeDsp27 LFO_BEATS /
        // REPEATER_BEATS), so the modulation periods follow remixfx_beats_per_minute.
        flanger.apply(
            rateIndex = newSettings.flangerRate,
            depth = newSettings.flangerDepth,
            feedback = newSettings.flangerFeedback,
            center = newSettings.flangerCenter,
            mix = newSettings.flangerMix,
            beatsPerMinute = newSettings.beatsPerMinute,
            sampleRate = sampleRate,
            on = flangerActive,
        )
        gater.apply(
            rateIndex = newSettings.gaterRateHz,
            depth = newSettings.gaterDepth,
            pulseWidth = newSettings.gaterPulseWidth,
            noiseLevel = newSettings.gaterNoiseLevel,
            noiseCutoff = newSettings.gaterNoiseCutoff,
            beatsPerMinute = newSettings.beatsPerMinute,
            sampleRate = sampleRate,
            on = newSettings.gaterOn,
        )
        repeater.apply(
            bpm = newSettings.beatsPerMinute,
            rate = newSettings.repeaterRate,
            mix = newSettings.repeaterMix,
            on = newSettings.repeaterOn,
        )
        // REMIX_FX TapeDelay: tapeDelayBeats(rate) = 4 / TAPE_DELAY_DIVISORS[rate], converted to
        // samples with the native remix bpm clamp (30..260), TahoeDsp27 L323/L333/L372.
        val tapeBpm = if (newSettings.beatsPerMinute.isFinite()) {
            newSettings.beatsPerMinute.toDouble().coerceIn(MIN_REMIX_BPM, MAX_REMIX_BPM)
        } else {
            MIN_REMIX_BPM
        }
        // TahoeDsp27 L323: (int) clamp(rate, 0, 23), a truncating cast.
        val tapeRateIndex = newSettings.tapeDelayRate
            .coerceIn(0f, (TAPE_DELAY_DIVISORS.size - 1).toFloat()).toInt()
        val tapeBeats = 4.0 / TAPE_DELAY_DIVISORS[tapeRateIndex]
        val tapeBeatFrames = 60.0 * sampleRate / tapeBpm
        tapeDelaySamples = (tapeBeats * tapeBeatFrames).roundToInt().coerceIn(1, maxTapeDelaySamples - 1)
        tapeDelayActive = newSettings.tapeDelayOn && newSettings.tapeDelayLevel > TAPE_DELAY_LEVEL_EPSILON
        tapeDelayFeedback = newSettings.tapeDelayFeedback.coerceIn(0f, TAPE_DELAY_MAX_FEEDBACK)
        tapeDelayGain = newSettings.tapeDelayLevel.coerceIn(0f, 1f) * TAPE_DELAY_WET_SCALE
        if (tapeDelayActive && tapeDelayBuffer.size != channelCount * maxTapeDelaySamples) {
            tapeDelayBuffer = FloatArray(channelCount * maxTapeDelaySamples)
            tapeDelayLowPassState.fill(0f)
            tapeDelayWriteCursor = 0
        }
        // AUFilter peak EQ (Fcg1 dB / Fcf1 Hz / Fbw1 octaves); 0 dB is the native identity.
        peakEq = if (newSettings.peakEqGainDb != 0f) {
            AutoMixBiquadCoefficients.peak(
                cutoffHz = newSettings.peakEqHz.toDouble(),
                gainDb = newSettings.peakEqGainDb.toDouble(),
                bandwidthOctaves = newSettings.peakEqBandwidthOctaves.toDouble(),
                sampleRate = sampleRate,
            )
        } else {
            AutoMixBiquadCoefficients.PASSTHROUGH
        }
        peakEqActive = peakEq != AutoMixBiquadCoefficients.PASSTHROUGH
        // Target TahoeDsp27 L334/L528-537: whenever the wet branch is open it ALWAYS runs the
        // AUX AppleReverb2 (at wetPercent 0 that is a passthrough of the send/delay signal) and
        // ALWAYS applies HP2 10 Hz / LP2 22 kHz before fx_mixer_wet. So this must not be gated by
        // auxReverbDryWet: styles with AUX_DELAY only (or a wet=0 tick) still get the wet-branch
        // filter, and an AUX_REVERB at wet=0 still feeds/filters the wet signal.
        // Direct AutoMixEffectSettings callers that do not set wetBranchEnabled keep the old
        // auxReverbDryWet gate; production lanes set the flag from hasWetBranch so AUX_DELAY-only
        // styles and wet=0 AUX_REVERB ticks still run the HP2/LP2 wet branch.
        auxReverbActive = newSettings.wetBranchEnabled ||
            (newSettings.wetGain > BYPASS_EPSILON && newSettings.auxReverbDryWet > BYPASS_EPSILON)
        auxSample = if (auxReverbActive) buildAuxSample(newSettings) else null
    }

    /**
     * Applies the lane filter settings inside the effect chain: remix Filter A/B after the
     * repeater and the main LP/HP after the remix section, at the native nodes. Defaults bypass
     * all four filters.
     */
    fun applyFilters(newSettings: AutoMixFilterSettings) {
        filters.apply(newSettings)
    }

    /** Resets the biquad delay memories for a new filter schedule (fresh target DSP27 state). */
    fun resetFilterStates() {
        filters.resetStates()
    }

    /**
     * Prepares the REMIX_FX reverb on first use and re-derives its decay when the style's
     * reverb time changes (the C generation-change path keeps the ring history).
     *
     * TahoeDsp27 L373-375 / L487-490: the remix reverb is an AppleReverb2, NOT CPlatinumVerb. While
     * rxRevOn it runs `setParams(rxRevTime, rxRevTime * 0.7, 100, 0)`: rxRevTime (clamped 0.2..20,
     * default 1) is the low decay, 0.7 * rxRevTime the high decay, wet 100% and gain 0 dB. The
     * ring layout is the AUReverb2 catalogue range .008/.05 s with the fixed seed 1 and ring
     * writes clamped to [-4, 4] as in AppleReverb2.
     */
    private fun ensureReverb(seconds: Float) {
        val reverb = reverb2 ?: AutoMixReverb2(sampleRate.toDouble(), clampRingWrite = true).also { reverb2 = it }
        val time = clampTarget(seconds, MIN_REVERB_SECONDS, MAX_REVERB_SECONDS)
        val low = time
        val high = time * REMIX_REVERB_HIGH_DECAY_RATIO
        if (!reverbPrepared) {
            reverb.initialize(
                minimumDelay = REVERB_MIN_DELAY_SECONDS,
                maximumDelay = REVERB_MAX_DELAY_SECONDS,
                seed = REVERB_SEED,
                lowDecay = low,
                highDecay = high,
                wetPercent = 100f,
                gainDb = 0f,
                randomize = true,
            )
            reverbPrepared = true
            reverbSecondsApplied = time
        } else if (time != reverbSecondsApplied) {
            reverb.update(low, high, 100f, 0f)
            reverbSecondsApplied = time
        }
    }

    /**
     * The AUX_REVERB branch is a wet-only path (TahoeDsp27 L528-537): AppleReverb2 at this
     * sample (its output already mixes send and wet by wetPercent), then HP2 10 Hz -> LP2 22 kHz,
     * then the caller's wetGain. Unlike the Smart return (smart_reverb_return.c), it has NO wet
     * recovery and NO extra dry add - the main dry path is only added in [processFrame].
     * The sample is rebuilt in [apply] whenever the settings change (per block, as the controller
     * publishes the lane automations), so the render path allocates nothing and the aux reverb
     * sees the latest min/max/randomize/decay/wet/gain. At wetPercent 0 the target still runs the
     * wet branch: AppleReverb2 passes its send/delay input through and HP2/LP2 filter it.
     *
     * TahoeDsp27 L358-368 clamps every block: minDelay 0.0001..1 (default .008), maxDelay
     * min+.001..1 (default .05), randomize = fx_reverb_randomize_reflections >= 0.5 with the
     * fixed seed 1 (the raw 333 in styles 33/44 is NOT a seed), low/high decay 0.1..20
     * (default 1/.5), wet 0..100 (default 0) and gain -24..24 dB (default 0.0, not 1).
     */
    private fun buildAuxSample(settings: AutoMixEffectSettings): AutoMixSmartReverbSample {
        val low = clampTarget(settings.auxReverbSeconds, 0.1f, 20f)
        val high = clampTarget(settings.auxReverbHighDecay, 0.1f, 20f)
        val minimumDelay = clampTarget(settings.auxReverbMinDelay, 0.0001f, 1f)
        // Java clamp(minDelay + 0.001, 1.0): min wins when the lower bound passes 1.0.
        val maximumDelay = clampTarget(settings.auxReverbMaxDelay, minimumDelay + 0.001f, 1f)
        return AutoMixSmartReverbSample(
            reverb = AutoMixSmartReverbDefaults(
                wetPercent = clampTarget(settings.auxReverbDryWet * 100f, 0f, 100f),
                gainDb = clampTarget(settings.auxReverbGainDb, -24f, 24f),
                minimumDelay = minimumDelay,
                maximumDelay = maximumDelay,
                lowDecay = low,
                highDecay = high,
                seed = REVERB_SEED.toFloat(),
                randomize = auxReverbRandomizeEnabled(settings.auxReverbRandomize),
            ),
            sendGain = 1f,
            returnGain = 1f,
        )
    }

    fun flush() {
        buffer.fill(0f)
        lowPassState.fill(0f)
        writeCursor = 0
        delayTargetSeconds = 1f
        delayTimeSmoothed = -1f
        delayFeedback = 0.5f
        flanger.flush()
        flangerPhase = 0.0
        gater.flush()
        repeater.flush()
        filters.flush()
        tapeDelayBuffer.fill(0f)
        tapeDelayLowPassState.fill(0f)
        tapeDelayWriteCursor = 0
        peakEqState.forEach { it.reset() }
        if (reverbPrepared) reverb2?.reset()
        auxStage?.reset()
        lfoSyncPositive = false
    }

    /**
     * Processes one frame of [channelCount] interleaved samples: inputs -> outputs. Outputs may
     * alias inputs. AUReverb2 needs both channels of a frame, so the deck path uses this instead
     * of the per-channel entry point.
     */
    fun processFrame(inputs: FloatArray, outputs: FloatArray) {
        val channels = channelCount
        if (channels <= 0 || sampleRate <= 0) {
            for (channel in 0 until channels) outputs[channel] = inputs[channel]
            return
        }
        val active = settings
        // TahoeDsp27 L111/L467-470: on a REMIX_FX lane the gater and flanger LFO phases advance on
        // every frame even while both effects are switched off, so the phase at the style's
        // switch-on step reflects the elapsed song time. The lane settings carry no instruction
        // name, so infer REMIX_FX from the remix tracks the catalog styles emit; an AUX_DELAY /
        // Smart / fallback lane leaves the phases untouched.
        val remixFx = active.hasRemixFxSettings()
        // remixfx_lfo_phase_sync (TahoeDsp27.processSubBlock L388-394): on the 0 -> 1 edge the
        // gater and flanger LFO phases restart from zero so both lock to the song clock.
        val syncPositive = active.lfoPhaseSync
        if (syncPositive && !lfoSyncPositive) {
            gater.resetPhase()
            flanger.resetPhase()
            flangerPhase = 0.0
        }
        lfoSyncPositive = syncPositive
        // 1. channel-local AURemixFX in the native order (TahoeDsp27.processSubBlock L395-470):
        //    Repeater -> Filter A -> Filter B -> Gater -> Flanger. The native repeater captures its
        //    loop ahead of the remix filters (pre-FX), so the filters act on the loop output too;
        //    Gain1 (player_gain) is the first stage of the lane graph.
        for (channel in 0 until channels) {
            var value = inputs[channel] * active.inputGain
            value = repeater.process(value, channel)
            value = filters.processRemix(value, channel)
            value = gater.process(value, channel)
            if (flangerActive) value = flanger.process(value, channel, flangerPhase)
            frameValues[channel] = value
        }
        // The flanger ring cursor only moves while the flanger actually runs; the gater and
        // flanger LFO phases advance on every REMIX_FX frame regardless (TahoeDsp27 L462-470).
        if (flangerActive) flanger.advanceWrite()
        if (remixFx) {
            gater.advance()
            flangerPhase = flanger.advance(flangerPhase)
        }
        // 1b. REMIX_FX TapeDelay (TahoeDsp27 L471-485): after the flanger and before the reverb.
        //     The feedback path is one-pole low-passed at 8 kHz; the wet is the raw delay tap *
        //     level * sqrt(2); the read tap and the feedback write are clamped to [-4, 4].
        if (tapeDelayActive) {
            for (channel in 0 until channels) {
                val base = channel * maxTapeDelaySamples
                var readIndex = tapeDelayWriteCursor - tapeDelaySamples
                if (readIndex < 0) readIndex += maxTapeDelaySamples
                val delayed = tapeDelayBuffer[base + readIndex]
                val lowPassed = tapeDelayLowPassState[channel] +
                    (delayed - tapeDelayLowPassState[channel]) * tapeDelayLowPassCoefficient
                tapeDelayLowPassState[channel] = lowPassed
                tapeDelayBuffer[base + tapeDelayWriteCursor] =
                    clampAudio(frameValues[channel] + lowPassed * tapeDelayFeedback)
                frameValues[channel] = clampAudio(frameValues[channel] + delayed * tapeDelayGain)
            }
            tapeDelayWriteCursor += 1
            if (tapeDelayWriteCursor >= maxTapeDelaySamples) tapeDelayWriteCursor = 0
        }
        // 2. REMIX_FX reverb (AppleReverb2, setParams(time, time*0.7, 100, 0)). remixfx_reverb
        //    runs whenever rxRevOn: send = rxRevSend (clamped 0..1), then
        //    out = l * rxRevDry + reverb.out * rxRevWet (TahoeDsp27 L487-490), even at send = 0.
        if (reverbActive) {
            val reverb = reverb2
            val send = active.reverbSend.coerceIn(0f, 1f)
            val dry = active.reverbDry.coerceIn(0f, 1f)
            val wet = active.reverbWet.coerceIn(0f, 1f)
            if (reverb != null) {
                val leftValue = frameValues[0] * send
                val rightValue = (if (channels >= 2) frameValues[1] else frameValues[0]) * send
                reverb.renderFrame(leftValue, rightValue, reverbOutputs, reverbScratch)
                for (channel in 0 until channels) {
                    val reverbOut = reverbOutputs[if (channel == 0) 0 else if (channel == 1) 1 else 0]
                    frameValues[channel] = frameValues[channel] * dry + reverbOut * wet
                }
            } else {
                for (channel in 0 until channels) frameValues[channel] *= dry
            }
        }
        // 2a. AUFilter peak EQ (Fcg1/Fcf1/Fbw1), ahead of the main HP/LP (TahoeDsp27 L495-498).
        if (peakEqActive) {
            for (channel in 0 until channels) {
                frameValues[channel] = peakEqState[channel].process(frameValues[channel], peakEq)
            }
        }
        // 2b. Main lane filters (AUHP1 -> AULP1) after the whole remix section, in front of the
        //     dry/send split (TahoeDsp27.processSubBlock L494-510).
        for (channel in 0 until channels) {
            frameValues[channel] = filters.processMain(frameValues[channel], channel)
        }
        // 3. dry, and the send/delay path when the wet path is open
        for (channel in 0 until channels) {
            frameDry[channel] = frameValues[channel] * active.dryGain
        }
        if (!wetPathActive) {
            for (channel in 0 until channels) outputs[channel] = frameDry[channel]
            return
        }
        // TahoeDsp27 L513-525: the AUX delay time is a 0.002 one-pole toward the block target
        // (snapped on the first frame after configure/reset), the tap is a fractional read clamped
        // to the buffer range and the feedback write is clampAudio'd.
        if (delayTimeSmoothed < 0f) {
            delayTimeSmoothed = delayTargetSeconds
        } else {
            delayTimeSmoothed += (delayTargetSeconds - delayTimeSmoothed) * AUX_DELAY_TIME_SMOOTHING
        }
        val delaySamples = clampTarget(
            delayTimeSmoothed * sampleRate, 1f, (maxDelaySamples - 3).toFloat()
        )
        for (channel in 0 until channels) {
            val value = frameValues[channel]
            val base = channel * maxDelaySamples
            val delayed = readFractional(buffer, base, maxDelaySamples, writeCursor, delaySamples)
            val filtered = lowPassState[channel] + lowPassCoefficient * (delayed - lowPassState[channel])
            lowPassState[channel] = filtered
            val send = value * active.sendGain
            buffer[base + writeCursor] = clampAudio(send + filtered * delayFeedback)
            frameDelayedMix[channel] = send * (1f - active.delayDryWet) + filtered * active.delayDryWet
        }
        writeCursor += 1
        if (writeCursor >= maxDelaySamples) writeCursor = 0
        // 4. AUX_REVERB in the wet branch, then the wet gain. TahoeDsp27 L528-537 is wet-only:
        //    AUReverb2 output (it already mixes send/wet by wetPercent) -> HP2 -> LP2 -> wetGain;
        //    no wet recovery and no added dry (the dry path is frameDry above).
        if (auxReverbActive) {
            val stage = auxStage
            val sample = auxSample
            if (stage != null && sample != null) {
                val leftMix = frameDelayedMix[0]
                val rightMix = if (channels >= 2) frameDelayedMix[1] else frameDelayedMix[0]
                // AUX wet-only return: AppleReverb2 output -> HP2 -> LP2 (no recovery/dry add).
                stage.processAuxFrame(sample, leftMix, rightMix, auxReverbOutputs)
                for (channel in 0 until channels) {
                    val wet = auxReverbOutputs[if (channel == 0) 0 else if (channel == 1) 1 else 0]
                    outputs[channel] = frameDry[channel] + wet * active.wetGain
                }
            } else {
                for (channel in 0 until channels) {
                    outputs[channel] = frameDry[channel] + frameDelayedMix[channel] * active.wetGain
                }
            }
        } else {
            for (channel in 0 until channels) {
                outputs[channel] = frameDry[channel] + frameDelayedMix[channel] * active.wetGain
            }
        }
    }

    /**
     * Single-channel streaming entry kept for the mono unit tests: AUReverb2 couples the stereo
     * pair, so a multi-channel instance must be driven through [processFrame].
     */
    fun process(input: Float, channel: Int): Float {
        check(channelCount == 1) {
            "AutoMixEffectDsp with " + channelCount + " channels must be driven with processFrame"
        }
        monoInput[0] = input
        processFrame(monoInput, monoOutput)
        return monoOutput[0]
    }

    /**
     * Target hasRemixFx = hasInstruction("REMIX_FX") (TahoeDsp27 L111): the gater/flanger LFO
     * phases advance on every frame of such a lane even while the effects are off. The lane
     * settings carry the remix tracks as values, so REMIX_FX is inferred from the tracks the
     * catalog emits (flanger/gater/repeater/reverb, beats-per-minute, or a non-default remix
     * parameter). AUX_DELAY (15/16), Smart and fallback lanes stay at the default values and leave
     * the phases untouched, matching the target's hasRemixFx gate. Direct DSP callers that switch
     * a remix effect on or carry a remix parameter are treated as a REMIX_FX lane.
     */
    private fun AutoMixEffectSettings.hasRemixFxSettings(): Boolean =
        remixFxEnabled ?: (
            lfoPhaseSync || gaterOn || flangerOn || repeaterOn || reverbOn ||
                beatsPerMinute != DEFAULT_REMIX_BPM || flangerRate != 1f ||
                flangerDepth != 0f || flangerFeedback != 0f || flangerCenter != 0f ||
                flangerMix != 1f || gaterRateHz != 1f || gaterDepth != 1f ||
                repeaterRate != 1f || repeaterMix != 1f ||
                tapeDelayOn || tapeDelayRate != 10f || tapeDelayFeedback != 0f ||
                tapeDelayLevel != 0f
            )

    /** TahoeDsp27.readFrac: linear interpolation between the two ring samples around the tap. */
    private fun readFractional(
        buffer: FloatArray,
        base: Int,
        length: Int,
        writePos: Int,
        delaySamples: Float,
    ): Float {
        var pos = writePos - delaySamples
        while (pos < 0f) pos += length
        val i0 = pos.toInt() % length
        val i1 = (i0 + 1) % length
        val fraction = pos - pos.toInt()
        return buffer[base + i0] + (buffer[base + i1] - buffer[base + i0]) * fraction
    }

    /** TahoeDsp27.clampAudio: clamp to [-4, 4] and replace non-finite values with 0. */
    private fun clampAudio(value: Float): Float =
        if (!value.isFinite()) 0f else max(-4f, min(4f, value))

    /**
     * TahoeDsp27.clamp(v, lo, hi): non-finite falls back to lo; otherwise `max(lo, min(hi, v))`
     * (matching Java when a lower bound such as minDelay + 0.001 exceeds 1.0).
     */
    private fun clampTarget(value: Float, lo: Float, hi: Float): Float =
        if (!value.isFinite()) lo else max(lo, min(hi, value))

    companion object {
        /** TahoeDsp27 L132: AUX delay ring capacity = max(2048, ceil(sr * 2.5)). */
        const val MAX_DELAY_SECONDS: Float = 2.5f
        const val MIN_DELAY_SECONDS: Float = 0.01f
        const val BYPASS_EPSILON: Float = 0.0001f

        /** TahoeDsp27 L351-356: AUX delay target/feedback/LP clamps and the L453 flanger mix gate. */
        private const val MIN_AUX_DELAY_SECONDS: Float = 0.01f
        private const val MAX_AUX_DELAY_SECONDS: Float = 2.2f
        private const val MAX_AUX_DELAY_FEEDBACK: Float = 0.92f
        private const val MIN_AUX_DELAY_LP_HZ: Float = 100f
        private const val AUX_DELAY_TIME_SMOOTHING: Float = 0.002f
        private const val FLANGER_MIX_EPSILON: Float = 0.001f
        private const val DEFAULT_REMIX_BPM: Float = 120f

        /** TahoeDsp27 MIN_REMIX_BPM / remixfx_beats_per_minute clamp (30..260). */
        private const val MIN_REMIX_BPM: Double = 30.0
        private const val MAX_REMIX_BPM: Double = 260.0
        private const val TAPE_DELAY_LEVEL_EPSILON: Float = 0.001f
        private const val TAPE_DELAY_MAX_FEEDBACK: Float = 0.90f
        private const val TAPE_DELAY_WET_SCALE: Float = 1.4142135f

        /** TahoeDsp27 TAPE_DELAY_DIVISORS: 2^octave * {1, 4/3, 3/2} for octave 0..7 (24 entries). */
        private val TAPE_DELAY_DIVISORS: DoubleArray = DoubleArray(24) { index ->
            val octave = index / 3
            val scale = (1 shl octave).toDouble()
            when (index % 3) {
                0 -> scale
                1 -> (4.0 / 3.0) * scale
                else -> 1.5 * scale
            }
        }

        /** AUReverb2 catalogue defaults (smart reverb sample): 0.008..0.05 s, seed 1. */
        private const val REVERB_MIN_DELAY_SECONDS: Float = 0.008f
        private const val REVERB_MAX_DELAY_SECONDS: Float = 0.05f
        private const val REVERB_SEED: Int = 1
        /** TahoeDsp27 L328/L374: rxRevTime clamps 0.2..20 s; high decay = 0.7 * rxRevTime. */
        private const val MIN_REVERB_SECONDS: Float = 0.2f
        private const val MAX_REVERB_SECONDS: Float = 20f
        private const val REMIX_REVERB_HIGH_DECAY_RATIO: Float = 0.7f
    }
}

/**
 * Pure-JVM per-deck AutoMix DSP engine wrapping [AutoMixEffectDsp] and [AutoMixFilterDsp]:
 *   Gain1 (player_gain) -> repeater -> Filter A/B -> gater -> flanger -> remix TapeDelay
 *   -> remix reverb -> peak EQ -> main AUHP1/AULP1 -> dry/send -> delay -> aux reverb -> wet.
 *
 * Processes 16-bit signed PCM ([AutoMixPcmEncoding.PCM_16BIT] = 2) and 32-bit float PCM
 * ([AutoMixPcmEncoding.PCM_FLOAT] = 4) in 64-frame sub-blocks with exact song-time evaluation
 * of armed [AutoMixFilterSchedule] ramps and `out_gain`.
 */
class AutoMixEffectEngine(
    private val state: AutoMixEffectState,
    /** The same per-deck filter state the controller writes; null keeps all filters bypassed. */
    private val filterState: AutoMixFilterState? = null,
) {
    private var sampleRate = 0
    private var channelCount = 0
    private var encoding = AutoMixPcmEncoding.INVALID
    private var supported = false
    private var applied: AutoMixEffectSettings? = null
    private var appliedFilters: AutoMixFilterSettings? = null
    private var appliedSchedule: AutoMixFilterSchedule? = null
    private var scheduledFilterSettings: AutoMixFilterSettings? = null
    /** Current/end RECEIVE_MIXER out_gain and per-frame ramp state for the armed schedule. */
    private var currentOutGain = 1f
    private var targetOutGain = 1f
    private var rampOutGainFrames = 0
    private var outGainInitialized = false
    /** Cancel recovery: ramp the last baked out_gain back to 1 over [OUT_GAIN_RECOVERY_MS]. */
    private var recoveryFramesLeft = 0
    private var recoveryStep = 0f
    private var frameInput = FloatArray(2)
    private var frameOutput = FloatArray(2)
    private val dsp = AutoMixEffectDsp()
    /** Content position of the stream started by the last flush (microseconds). */
    private var streamContentOffsetUs: Long = AutoMixPcmEncoding.TIME_UNSET
    private var processedFrames: Long = 0L
    private var inputEnded = false
    private var backingBuffer: ByteBuffer = AutoMixPcmEncoding.EMPTY_BUFFER
    private var outputPending = false

    fun configure(format: AutoMixPcmFormat): Boolean =
        configure(format.sampleRate, format.channelCount, format.encoding)

    fun configure(sampleRate: Int, channelCount: Int, encoding: Int): Boolean {
        val valid = sampleRate > 0 && channelCount > 0 &&
            (encoding == AutoMixPcmEncoding.PCM_16BIT || encoding == AutoMixPcmEncoding.PCM_FLOAT)
        this.sampleRate = sampleRate
        this.channelCount = channelCount
        this.encoding = encoding
        this.supported = valid
        frameInput = if (channelCount > 0) FloatArray(channelCount) else FloatArray(2)
        frameOutput = if (channelCount > 0) FloatArray(channelCount) else FloatArray(2)
        applied = null
        appliedFilters = null
        appliedSchedule = null
        scheduledFilterSettings = null
        streamContentOffsetUs = AutoMixPcmEncoding.TIME_UNSET
        processedFrames = 0L
        inputEnded = false
        outputPending = false
        resetOutGainState()
        if (valid) {
            dsp.configure(sampleRate, channelCount)
        }
        return valid
    }

    fun queueInput(inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) return
        inputBuffer.order(ByteOrder.nativeOrder())
        val output = acquireOutputBuffer(inputBuffer.remaining())
        val channels = channelCount
        if (!supported || channels <= 0) {
            output.put(inputBuffer)
            outputPending = output.position() > 0
            return
        }
        val frameBytes = channels * if (encoding == AutoMixPcmEncoding.PCM_FLOAT) Float.SIZE_BYTES else Short.SIZE_BYTES
        val frames = if (frameBytes > 0) inputBuffer.remaining() / frameBytes else 0
        // Target TahoeDsp27 evaluates its recipe every 64 frames (processSubBlock), including the
        // filter cutoffs and the effect parameters.
        var remaining = frames
        while (remaining > 0) {
            val chunk = min(SUBBLOCK_FRAMES, remaining)
            refreshConfiguration()
            refreshFilters(processedFrames, chunk)
            val rampFrames = rampOutGainFrames
            val gainStart = currentOutGain
            val gainEnd = targetOutGain
            val gainStep = if (rampFrames > 0) (gainEnd - gainStart) / rampFrames.toFloat() else 0f
            var frameGain = gainStart
            when (encoding) {
                AutoMixPcmEncoding.PCM_FLOAT -> repeat(chunk) { frame ->
                    for (channel in 0 until channels) frameInput[channel] = inputBuffer.float
                    dsp.processFrame(frameInput, frameOutput)
                    val gain = if (frame < rampFrames) frameGain else gainEnd
                    for (channel in 0 until channels) output.putFloat(frameOutput[channel] * gain)
                    if (frame < rampFrames) frameGain += gainStep
                }
                AutoMixPcmEncoding.PCM_16BIT -> repeat(chunk) { frame ->
                    for (channel in 0 until channels) {
                        frameInput[channel] = inputBuffer.short / Short.MAX_VALUE.toFloat()
                    }
                    dsp.processFrame(frameInput, frameOutput)
                    val gain = if (frame < rampFrames) frameGain else gainEnd
                    for (channel in 0 until channels) {
                        val scaled = (frameOutput[channel] * gain).coerceIn(-1f, 1f)
                        output.putShort((scaled * Short.MAX_VALUE).toInt().toShort())
                    }
                    if (frame < rampFrames) frameGain += gainStep
                }
            }
            currentOutGain = gainEnd
            if (recoveryFramesLeft > 0) {
                recoveryFramesLeft -= min(chunk, recoveryFramesLeft)
                if (recoveryFramesLeft <= 0) {
                    recoveryFramesLeft = 0
                    recoveryStep = 0f
                    currentOutGain = 1f
                    targetOutGain = 1f
                    rampOutGainFrames = 0
                }
            }
            processedFrames += chunk
            remaining -= chunk
        }
        while (inputBuffer.hasRemaining() && output.hasRemaining()) output.put(inputBuffer.get())
        outputPending = output.position() > 0
        if (frames > 0) {
            val offset = streamContentOffsetUs
            if (offset != AutoMixPcmEncoding.TIME_UNSET && sampleRate > 0) {
                state.publishWrittenContent(offset + processedFrames * 1_000_000L / sampleRate)
            }
        }
    }

    fun queueEndOfStream() {
        inputEnded = true
    }

    fun getOutput(): ByteBuffer {
        if (!outputPending) return AutoMixPcmEncoding.EMPTY_BUFFER
        backingBuffer.flip()
        outputPending = false
        return backingBuffer
    }

    fun isEnded(): Boolean = inputEnded && !outputPending

    val isOutGainRecovering: Boolean
        get() = recoveryFramesLeft > 0 || (appliedSchedule?.outGainInDsp == true && currentOutGain != 1f)

    fun setStreamContentOffsetUs(offsetUs: Long) {
        this.streamContentOffsetUs = offsetUs
    }

    fun flush(streamContentOffsetUs: Long = AutoMixPcmEncoding.TIME_UNSET) {
        this.streamContentOffsetUs = streamContentOffsetUs
        processedFrames = 0L
        inputEnded = false
        outputPending = false
        state.publishWrittenContent(AutoMixPcmEncoding.TIME_UNSET)
        dsp.flush()
        appliedSchedule = null
        scheduledFilterSettings = null
        appliedFilters = null
        resetOutGainState()
    }

    fun reset() {
        flush()
        sampleRate = 0
        channelCount = 0
        encoding = AutoMixPcmEncoding.INVALID
        supported = false
        applied = null
        frameInput = FloatArray(2)
        frameOutput = FloatArray(2)
        backingBuffer = AutoMixPcmEncoding.EMPTY_BUFFER
    }

    private fun acquireOutputBuffer(additionalBytes: Int): ByteBuffer {
        if (!outputPending) {
            if (backingBuffer.capacity() < additionalBytes) {
                backingBuffer = ByteBuffer.allocateDirect(additionalBytes).order(ByteOrder.nativeOrder())
            } else {
                backingBuffer.clear()
            }
            return backingBuffer
        }
        val needed = backingBuffer.position() + additionalBytes
        if (backingBuffer.capacity() < needed) {
            val grown = ByteBuffer.allocateDirect(needed).order(ByteOrder.nativeOrder())
            backingBuffer.flip()
            grown.put(backingBuffer)
            backingBuffer = grown
        }
        return backingBuffer
    }

    private fun refreshConfiguration() {
        val settings = state.snapshot()
        if (settings != applied) {
            applied = settings
            dsp.apply(settings)
        }
    }

    private fun refreshFilters(processedBefore: Long, chunkFrames: Int) {
        val schedule = filterState?.currentSchedule()
        if (schedule != null) {
            recoveryFramesLeft = 0
            recoveryStep = 0f
            val songStartMs = contentPositionMs(processedBefore.toDouble())
            val songMidMs = contentPositionMs(processedBefore + chunkFrames / 2.0)
            val songEndMs = contentPositionMs(processedBefore + chunkFrames.toDouble())
            val refMs = songMidMs ?: songStartMs ?: 0.0
            val windowStartMs = (schedule.startMs - DSP27_PREROLL_MS).toDouble()
            val windowEndMs = (schedule.endMs + DSP27_TAIL_MS).toDouble()
            if (refMs >= windowStartMs && refMs <= windowEndMs) {
                val filterSongMs = if (schedule.gainRampPerFrame) (songStartMs ?: refMs) else refMs
                val filterSongSec = filterSongMs / 1_000.0
                val settings = if (schedule.ramps.isNotEmpty()) {
                    autoMixFilterSettingsAtSongTime(schedule.ramps, filterSongSec)
                } else {
                    val span = (schedule.endMs - schedule.startMs).coerceAtLeast(1L).toDouble()
                    val progress = ((filterSongMs - schedule.startMs.toDouble()) / span).coerceIn(0.0, 1.0)
                    autoMixFilterAt(progress.toFloat(), schedule.filters, schedule.lane)
                        ?: AutoMixFilterSettings()
                }
                val scheduleChanged = schedule != appliedSchedule
                applyScheduledFilters(schedule, settings)
                if (schedule.outGainInDsp && schedule.ramps.isNotEmpty()) {
                    if (schedule.gainRampPerFrame) {
                        val startGain = evalOutGain(schedule.ramps, (songStartMs ?: refMs) / 1_000.0)
                        val endGain = evalOutGain(schedule.ramps, (songEndMs ?: refMs) / 1_000.0)
                        if (scheduleChanged || !outGainInitialized) {
                            if (processedBefore == 0L) currentOutGain = startGain
                            outGainInitialized = true
                        }
                        targetOutGain = endGain
                        rampOutGainFrames = chunkFrames
                    } else {
                        val gain = evalOutGain(schedule.ramps, refMs / 1_000.0)
                        currentOutGain = gain
                        targetOutGain = gain
                        rampOutGainFrames = 0
                        outGainInitialized = true
                    }
                } else {
                    currentOutGain = 1f
                    targetOutGain = 1f
                    rampOutGainFrames = 0
                    outGainInitialized = true
                }
            } else {
                val outGain = if (refMs < windowStartMs && schedule.outGainInDsp && schedule.ramps.isNotEmpty()) {
                    evalOutGain(schedule.ramps, refMs / 1_000.0)
                } else {
                    1f
                }
                currentOutGain = outGain
                targetOutGain = outGain
                rampOutGainFrames = 0
                outGainInitialized = false
                applyScheduledFilters(schedule, AutoMixFilterSettings())
            }
            return
        }

        if (appliedSchedule != null) {
            val cleared = appliedSchedule
            appliedSchedule = null
            scheduledFilterSettings = null
            outGainInitialized = false
            val recover = cleared?.outGainInDsp == true &&
                filterState?.consumeRecoverGainAfterClear() == true &&
                currentOutGain != 1f
            if (recover) {
                recoveryFramesLeft = (sampleRate * OUT_GAIN_RECOVERY_MS / 1_000).coerceAtLeast(1)
                recoveryStep = (1f - currentOutGain) / recoveryFramesLeft.toFloat()
            } else {
                currentOutGain = 1f
                targetOutGain = 1f
                rampOutGainFrames = 0
            }
        }
        if (recoveryFramesLeft > 0) {
            val rampFrames = min(chunkFrames, recoveryFramesLeft)
            targetOutGain = if (rampFrames == recoveryFramesLeft) {
                1f
            } else {
                currentOutGain + recoveryStep * rampFrames.toFloat()
            }
            rampOutGainFrames = rampFrames
        } else {
            currentOutGain = 1f
            targetOutGain = 1f
            rampOutGainFrames = 0
        }
        val filters = filterState?.snapshot()
        if (filters != appliedFilters) {
            appliedFilters = filters
            dsp.applyFilters(filters ?: AutoMixFilterSettings())
        }
    }

    private fun applyScheduledFilters(
        schedule: AutoMixFilterSchedule,
        settings: AutoMixFilterSettings,
    ) {
        if (schedule != appliedSchedule) {
            appliedSchedule = schedule
            scheduledFilterSettings = null
            appliedFilters = null
            outGainInitialized = false
            dsp.resetFilterStates()
        }
        if (settings != scheduledFilterSettings) {
            scheduledFilterSettings = settings
            dsp.applyFilters(settings)
        }
    }

    private fun evalOutGain(ramps: List<ResolvedRamp>, songSec: Double): Float =
        LaneExpander.evaluateParameter(ramps, "out_gain", songSec, 1.0).toFloat()

    private fun resetOutGainState() {
        currentOutGain = 1f
        targetOutGain = 1f
        rampOutGainFrames = 0
        outGainInitialized = false
        recoveryFramesLeft = 0
        recoveryStep = 0f
    }

    private fun contentPositionMs(frame: Double): Double? {
        if (sampleRate <= 0) return null
        val offsetUs = if (streamContentOffsetUs == AutoMixPcmEncoding.TIME_UNSET) 0L else streamContentOffsetUs
        return offsetUs / 1_000.0 + frame * 1_000.0 / sampleRate
    }

    private companion object {
        /** TahoeDsp27.SUBBLOCK_FRAMES. */
        const val SUBBLOCK_FRAMES = 64
        /** TahoeAudioProcessor: DSP27 runs while song is in [start - 0.15 s, end + 5 s]. */
        const val DSP27_PREROLL_MS = 150L
        const val DSP27_TAIL_MS = 5_000L
        /** Cancel recovery ramp: smooth a baked out_gain back to unity instead of stepping. */
        const val OUT_GAIN_RECOVERY_MS = 200
    }
}
