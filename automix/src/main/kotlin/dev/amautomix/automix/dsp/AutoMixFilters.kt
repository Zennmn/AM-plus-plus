package dev.amautomix.automix.dsp

import dev.amautomix.automix.bridge.AutoMixLaneFilter
import dev.amautomix.automix.bridge.AutoMixStyleFilters
import dev.amautomix.automix.scheduler.ResolvedRamp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sinh

/**
 * AURemixFX filter shape (TahoeDsp27.configureRemixFilter, 0x2ad623e70): the filter type 0 = LP,
 * 1 = HP, 2 = combined DJ LP/HP, resolved with the cutoff knob, gives (highPass, cutoffHz) or null
 * when the effect leaves the filter off (LP at >= 19.5 kHz, HP at <= 22 Hz, cutoff <= 0).
 *
 * Type 2 sweeps one knob over both filters: norm = log10(min(fc, 20000)/20)/3; for norm < 0.5 it
 * is a low-pass at 20*10^(3*(2*norm)) (= fc^2 / 20), otherwise a high-pass at
 * 20*10^(3*(2*norm-1)) (= fc^2 / 20000), so the knob opens a low-pass up to 20 kHz at mid-travel
 * and then closes a high-pass from 20 Hz at the top.
 */
internal fun remixFilterShapeOf(type: Int, cutoffHz: Float): Pair<Boolean, Double>? {
    if (cutoffHz <= 0f || !cutoffHz.isFinite()) return null
    val fc = cutoffHz.toDouble()
    val clampedType = type.coerceIn(0, 2)
    var highPass: Boolean
    var effective = fc
    if (clampedType == 2) {
        val norm = if (fc < 20.0) 0.0 else kotlin.math.log10(minOf(fc, 20_000.0) / 20.0) / 3.0
        if (norm < 0.5) {
            highPass = false
            effective = 20.0 * 10.0.pow(3.0 * (2.0 * norm))
        } else {
            highPass = true
            effective = 20.0 * 10.0.pow(3.0 * (2.0 * norm - 1.0))
        }
    } else {
        highPass = clampedType == 1
    }
    val enabled = if (highPass) effective > 22.0 else effective < 19_500.0
    return if (enabled) highPass to effective else null
}

/** Which filter values a transition wants on one deck; the DSPGraph defaults bypass both filters. */
data class AutoMixFilterSettings(
    val lowPassHz: Float = AutoMixFilterState.DEFAULT_LOW_PASS_HZ,
    val lowPassResonance: Float = 0f,
    val highPassHz: Float = AutoMixFilterState.DEFAULT_HIGH_PASS_HZ,
    /** hp_reso: dB resonance of the main high-pass (Q = 10^(reso*0.05)); 0 is Q 1. */
    val highPassResonance: Float = 0f,
    /** REMIX_FX filter A/B: cutoff in Hz; 0 means the filter is off. */
    val remixFilterAHz: Float = 0f,
    /** AURemixFX filter type: 0 = LP, 1 = HP, 2 = combined DJ LP/HP (configureRemixFilter). */
    val remixFilterAType: Int = 0,
    val remixFilterAResonance: Float = 0f,
    val remixFilterBHz: Float = 0f,
    val remixFilterBType: Int = 0,
    val remixFilterBResonance: Float = 0f,
    /**
     * Target TahoeDsp27 L111 hasHp/hasLp: true when the lane carries a HI_PASS/LOW_PASS
     * instruction. The style mapping sets these; null (direct settings / DSPGraph defaults)
     * keeps the legacy bypass-threshold heuristic so default 22 kHz / 10 Hz stay bypassed.
     */
    val lowPassEnabled: Boolean? = null,
    val highPassEnabled: Boolean? = null,
) {
    /** 1 = HP; type 2 (combined) starts as a low-pass, see [remixFilterShape]. */
    val remixFilterAHighPass: Boolean get() = remixFilterAType == 1
    val remixFilterBHighPass: Boolean get() = remixFilterBType == 1
}

/**
 * One lane's filter schedule for the audio thread: the exact song-time ramps plus the lane's
 * absolute song-time window. The audio thread evaluates it every 64 frames (like TahoeDsp27's
 * processSubBlock) so filter sweeps and pre-buffered incoming audio follow the target's
 * song-time schedule instead of 20 ms controller updates or a static progress-0 pre-buffer.
 */
data class AutoMixFilterSchedule(
    val filters: AutoMixStyleFilters,
    val lane: AutoMixLaneFilter,
    val ramps: List<ResolvedRamp>,
    val startMs: Long,
    val endMs: Long,
    /** BeatMatched recipe: evaluate RECEIVE_MIXER out_gain in the audio thread too. */
    val outGainInDsp: Boolean = false,
    /**
     * CORE26 TahoeLaneDsp semantics: gain is evaluated at the sub-block end and ramped linearly
     * per frame from the previous value (filters at the sub-block start). CORE27 TahoeDsp27 holds
     * the midpoint out_gain constant across its 64-frame sub-block.
     */
    val gainRampPerFrame: Boolean = false,
)

/**
 * The live filter settings of one deck: the AutoMix transition loop writes it, the audio thread
 * reads it. Only the three volatile floats cross the threads; a 20 ms envelope tolerates reading a
 * mix of two adjacent writes.
 *
 * [armSchedule] additionally publishes one immutable [AutoMixFilterSchedule] for the audio thread
 * (target-aligned per-sub-block filter evaluation). When a schedule is armed the processor ignores
 * the per-tick settings; [clearSchedule] drops it and restores the bypass defaults.
 */
class AutoMixFilterState {
    @Volatile var lowPassHz: Float = DEFAULT_LOW_PASS_HZ
    @Volatile var lowPassResonance: Float = 0f
    @Volatile var highPassHz: Float = DEFAULT_HIGH_PASS_HZ
    @Volatile var highPassResonance: Float = 0f
    @Volatile var remixFilterAHz: Float = 0f
    @Volatile var remixFilterAType: Int = 0
    @Volatile var remixFilterAResonance: Float = 0f
    @Volatile var remixFilterBHz: Float = 0f
    @Volatile var remixFilterBType: Int = 0
    @Volatile var remixFilterBResonance: Float = 0f
    @Volatile var lowPassEnabled: Boolean? = null
    @Volatile var highPassEnabled: Boolean? = null

    /** Immutable audio-thread schedule; null means use the per-tick settings above. */
    @Volatile private var schedule: AutoMixFilterSchedule? = null

    /**
     * Set when a cancelled transition should let the audio thread ramp the last baked out_gain
     * back to 1 instead of stepping immediately (cancelling after a BeatMatched fade).
     */
    @Volatile private var recoverGainAfterClear: Boolean = false

    /**
     * Publishes a new song-time filter schedule. Idempotent: an equal schedule keeps the existing
     * object so the audio thread does not reset its biquad memory on every prepare tick.
     */
    fun armSchedule(
        filters: AutoMixStyleFilters,
        lane: AutoMixLaneFilter,
        ramps: List<ResolvedRamp>,
        startMs: Long,
        endMs: Long,
        outGainInDsp: Boolean = false,
        gainRampPerFrame: Boolean = false,
    ) {
        val next = AutoMixFilterSchedule(filters, lane, ramps, startMs, endMs, outGainInDsp, gainRampPerFrame)
        recoverGainAfterClear = false
        if (schedule == next) return
        schedule = next
    }

    /** The current audio-thread filter schedule, or null for the controller-written fallback. */
    fun currentSchedule(): AutoMixFilterSchedule? = schedule

    /**
     * Drops the audio-thread schedule and restores the bypass defaults. The defaults are written
     * before the volatile schedule reference is cleared, so an audio thread that observes null
     * cannot pick up the previous schedule's last settings for one sub-block.
     */
    fun clearSchedule(recoverOutGain: Boolean = false) {
        val current = schedule ?: return
        recoverGainAfterClear = recoverOutGain && current.outGainInDsp
        apply(AutoMixFilterSettings())
        schedule = null
    }

    /** Consumes the cancel-recovery request once the audio thread has seen the cleared schedule. */
    fun consumeRecoverGainAfterClear(): Boolean {
        val value = recoverGainAfterClear
        recoverGainAfterClear = false
        return value
    }

    fun apply(settings: AutoMixFilterSettings) {
        lowPassHz = settings.lowPassHz
        lowPassResonance = settings.lowPassResonance
        highPassHz = settings.highPassHz
        highPassResonance = settings.highPassResonance
        remixFilterAHz = settings.remixFilterAHz
        remixFilterAType = settings.remixFilterAType
        remixFilterAResonance = settings.remixFilterAResonance
        remixFilterBHz = settings.remixFilterBHz
        remixFilterBType = settings.remixFilterBType
        remixFilterBResonance = settings.remixFilterBResonance
        lowPassEnabled = settings.lowPassEnabled
        highPassEnabled = settings.highPassEnabled
    }

    fun reset(recoverOutGain: Boolean = false) {
        recoverGainAfterClear = recoverOutGain && schedule?.outGainInDsp == true
        apply(AutoMixFilterSettings())
        schedule = null
    }

    fun snapshot(): AutoMixFilterSettings = AutoMixFilterSettings(
        lowPassHz = lowPassHz,
        lowPassResonance = lowPassResonance,
        highPassHz = highPassHz,
        highPassResonance = highPassResonance,
        remixFilterAHz = remixFilterAHz,
        remixFilterAType = remixFilterAType,
        remixFilterAResonance = remixFilterAResonance,
        remixFilterBHz = remixFilterBHz,
        remixFilterBType = remixFilterBType,
        remixFilterBResonance = remixFilterBResonance,
        lowPassEnabled = lowPassEnabled,
        highPassEnabled = highPassEnabled,
    )

    companion object {
        const val DEFAULT_LOW_PASS_HZ: Float = 22_000f
        const val DEFAULT_HIGH_PASS_HZ: Float = 10f

        /** A cutoff this high is the DSPGraph default: the filter is left alone (bypassed). */
        const val LOW_PASS_BYPASS_HZ: Float = 19_500f
        const val HIGH_PASS_BYPASS_HZ: Float = 15f
    }
}

/**
 * Apple's Tahoe biquad coefficients, already divided by a0.
 *
 * The design is the DSP graph's (And-Mix apple-schedule/style8_filter.c, ported as
 * [AutoMixStyle8Filter]): normalized = 2*max(cutoff,10)/sampleRate; angle = min(normalized,0.99)*pi;
 * Q = 10^(resonance*0.05) (resonance 0..1); omega = min(angle, 3.1101767270538954);
 * alpha = sin(omega)/(2Q); a1 = -2cos(omega)/(1+alpha); a2 = (1-alpha)/(1+alpha);
 * b0 = b2 = numerator/(1+alpha); b1 = middle/(1+alpha) with
 * numerator = (1-cos)/2 (LP) or (1+cos)/2 (HP) and middle = +/-2*numerator.
 *
 * This replaces the earlier RBJ guess (Q = 0.7071 + resonance*9.3, cutoff clamped at 0.45*fs).
 * The field order stays (b0, b1, b2, a1, a2) for the existing callers/tests.
 */
internal data class AutoMixBiquadCoefficients(
    val b0: Float,
    val b1: Float,
    val b2: Float,
    val a1: Float,
    val a2: Float,
) {
    companion object {
        /** Apple biquad filterAngle upper clamp (TahoeDsp27.Biquad.MAX_ANGLE). */
        private const val MAX_ANGLE: Double = 3.1101767270538954

        val PASSTHROUGH = AutoMixBiquadCoefficients(1f, 0f, 0f, 0f, 0f)

        fun lowPass(cutoffHz: Double, resonance: Double, sampleRate: Int): AutoMixBiquadCoefficients =
            of(AutoMixFilterKind.LOWPASS, cutoffHz, resonance, sampleRate)

        fun highPass(cutoffHz: Double, resonance: Double, sampleRate: Int): AutoMixBiquadCoefficients =
            of(AutoMixFilterKind.HIGHPASS, cutoffHz, resonance, sampleRate)

        /**
         * AURemixFX Filter A/B (And-Mix TahoeDsp27.configureRemixFilter, 0x2ad623e70..0x2ad623f44):
         * type 0 = LP, 1 = HP, 2 = combined DJ LP/HP (sampled by the bridge), and resonance is a
         * 0..0.95 factor mapped to Q = 0.70710678 / (1 - 0.82 * resonance), not the dB formula of
         * the main lane filters.
         */
        fun remix(highPass: Boolean, cutoffHz: Double, resonance: Double, sampleRate: Int): AutoMixBiquadCoefficients {
            if (sampleRate <= 0 || cutoffHz <= 0.0) return PASSTHROUGH
            val clamped = resonance.coerceIn(0.0, 0.95)
            val q = 0.70710678 / (1.0 - 0.82 * clamped)
            val apple = AutoMixStyle8Filter.coefficientsForQ(
                kind = if (highPass) AutoMixFilterKind.HIGHPASS else AutoMixFilterKind.LOWPASS,
                cutoff = cutoffHz.toFloat(),
                q = q,
                sampleRate = sampleRate.toDouble(),
            )
            return AutoMixBiquadCoefficients(
                b0 = apple[2].toFloat(), b1 = apple[3].toFloat(), b2 = apple[4].toFloat(),
                a1 = apple[0].toFloat(), a2 = apple[1].toFloat(),
            )
        }

        /**
         * AUFilter peak EQ (TahoeDsp27.Biquad.configurePeak, L694-704): Fcf1 = centre Hz (clamped to
         * >= 10 Hz and angle <= 3.1101767270538954 rad, the same filterAngle as the other Apple
         * biquads), Fcg1 = gain in dB (amplitude = 10^(gainDb/40)), Fbw1 = bandwidth in octaves.
         * The filter is the RBJ peaking-EQ form; at 0 dB it is the identity.
         */
        fun peak(
            cutoffHz: Double,
            gainDb: Double,
            bandwidthOctaves: Double,
            sampleRate: Int,
        ): AutoMixBiquadCoefficients {
            if (sampleRate <= 0 || !cutoffHz.isFinite() || !gainDb.isFinite() ||
                !bandwidthOctaves.isFinite()
            ) {
                return PASSTHROUGH
            }
            val omega = min(2.0 * PI * max(10.0, cutoffHz) / sampleRate, MAX_ANGLE)
            val sinOmega = sin(omega)
            val amplitude = 10.0.pow(gainDb / 40.0)
            val alpha = sinOmega * sinh(0.5 * ln(2.0) * bandwidthOctaves * omega / sinOmega)
            val a0 = 1.0 + alpha / amplitude
            if (!a0.isFinite() || a0 == 0.0) return PASSTHROUGH
            val invA0 = 1.0 / a0
            val cosOmega = cos(omega)
            val coefficients = AutoMixBiquadCoefficients(
                b0 = ((1.0 + alpha * amplitude) * invA0).toFloat(),
                b1 = (-2.0 * cosOmega * invA0).toFloat(),
                b2 = ((1.0 - alpha * amplitude) * invA0).toFloat(),
                a1 = (-2.0 * cosOmega * invA0).toFloat(),
                a2 = ((1.0 - alpha / amplitude) * invA0).toFloat(),
            )
            return if (coefficients.b0.isFinite() && coefficients.b1.isFinite() &&
                coefficients.b2.isFinite() && coefficients.a1.isFinite() && coefficients.a2.isFinite()
            ) {
                coefficients
            } else {
                PASSTHROUGH
            }
        }

        /**
         * A cutoff <= 0 means "this filter is off" for the AutoMix settings; the Apple formula
         * itself clamps the cutoff to at least 10 Hz.
         */
        private fun of(
            kind: AutoMixFilterKind,
            cutoffHz: Double,
            resonance: Double,
            sampleRate: Int,
        ): AutoMixBiquadCoefficients {
            if (sampleRate <= 0 || cutoffHz <= 0.0) return PASSTHROUGH
            val apple = AutoMixStyle8Filter.coefficients(
                kind = kind,
                cutoff = cutoffHz.toFloat(),
                resonance = resonance.toFloat(),
                sampleRate = sampleRate.toDouble(),
            )
            // Apple order is a1, a2, b0, b1, b2.
            return AutoMixBiquadCoefficients(
                b0 = apple[2].toFloat(),
                b1 = apple[3].toFloat(),
                b2 = apple[4].toFloat(),
                a1 = apple[0].toFloat(),
                a2 = apple[1].toFloat(),
            )
        }
    }
}

/**
 * One channel of the Apple direct-form-I biquad (the C's am_apple_style8_filter_process):
 *   y[n] = b0*x[n] + b1*x[n-1] + b2*x[n-2] - a1*y[n-1] - a2*y[n-2]
 * with the two previous inputs/outputs kept in double precision, as in the reference.
 */
internal class AutoMixBiquadState {
    private var x1: Double = 0.0
    private var x2: Double = 0.0
    private var y1: Double = 0.0
    private var y2: Double = 0.0

    fun process(input: Float, coefficients: AutoMixBiquadCoefficients): Float {
        val x = input.toDouble()
        val y = coefficients.b0 * x + coefficients.b1 * x1 + coefficients.b2 * x2 -
            coefficients.a1 * y1 - coefficients.a2 * y2
        x2 = x1
        x1 = x
        y2 = y1
        y1 = y
        return y.toFloat()
    }

    fun primeDc(sample: Float) {
        val v = sample.toDouble()
        x1 = v
        x2 = v
        y1 = v
        y2 = v
    }

    fun reset() {
        x1 = 0.0
        x2 = 0.0
        y1 = 0.0
        y2 = 0.0
    }
}

/**
 * The pure DSP of the AutoMix lane filters (TahoeDsp27.processSubBlock): the main LOW_PASS /
 * HI_PASS pair and the AURemixFX Filter A/B pair, each with its own per-channel biquad memory.
 *
 * [AutoMixEffectDsp] drives this inside the deck's effect chain so the filters sit at the native
 * nodes: repeater -> [processRemix] (Filter A -> Filter B) -> gater -> flanger -> remix reverb
 * -> [processMain] (AUHP1 -> AULP1) -> dry/send. [AutoMixEffectEngine] keeps the old standalone
 * placement (both pairs in one processor ahead of the effect chain) for callers that still insert
 * it directly.
 */
class AutoMixFilterDsp {
    private var sampleRate = 0
    private var channelCount = 0
    private var applied: AutoMixFilterSettings? = null
    private var appliedSampleRate = 0
    private var bypassed = true
    private var lowPassActive = false
    private var highPassActive = false
    private var remixFilterAActive = false
    private var remixFilterBActive = false
    private var lowPass = AutoMixBiquadCoefficients.PASSTHROUGH
    private var highPass = AutoMixBiquadCoefficients.PASSTHROUGH
    private var remixFilterA = AutoMixBiquadCoefficients.PASSTHROUGH
    private var remixFilterB = AutoMixBiquadCoefficients.PASSTHROUGH
    private var lowPassState = arrayOf<AutoMixBiquadState>()
    private var highPassState = arrayOf<AutoMixBiquadState>()
    private var remixFilterAState = arrayOf<AutoMixBiquadState>()
    private var remixFilterBState = arrayOf<AutoMixBiquadState>()
    private var lowPassFadePos = IntArray(0)
    private var highPassFadePos = IntArray(0)
    private var remixFilterAFadePos = IntArray(0)
    private var remixFilterBFadePos = IntArray(0)
    private var lowPassNeedsDcPrime = BooleanArray(0)
    private var remixFilterANeedsDcPrime = BooleanArray(0)
    private var remixFilterBNeedsDcPrime = BooleanArray(0)
    private var remixFilterAIsLowPass = false
    private var remixFilterBIsLowPass = false
    private var hasProcessedFrames = false

    /** True while all four filters are bypassed (the default settings). */
    val isBypassed: Boolean get() = bypassed

    fun configure(sampleRate: Int, channelCount: Int) {
        this.sampleRate = sampleRate
        this.channelCount = channelCount
        lowPassState = Array(channelCount) { AutoMixBiquadState() }
        highPassState = Array(channelCount) { AutoMixBiquadState() }
        remixFilterAState = Array(channelCount) { AutoMixBiquadState() }
        remixFilterBState = Array(channelCount) { AutoMixBiquadState() }
        lowPassFadePos = IntArray(channelCount) { FADE_IN_FRAMES }
        highPassFadePos = IntArray(channelCount) { FADE_IN_FRAMES }
        remixFilterAFadePos = IntArray(channelCount) { FADE_IN_FRAMES }
        remixFilterBFadePos = IntArray(channelCount) { FADE_IN_FRAMES }
        lowPassNeedsDcPrime = BooleanArray(channelCount)
        remixFilterANeedsDcPrime = BooleanArray(channelCount)
        remixFilterBNeedsDcPrime = BooleanArray(channelCount)
        remixFilterAIsLowPass = false
        remixFilterBIsLowPass = false
        hasProcessedFrames = false
        appliedSampleRate = 0
        applied = null
        bypassed = true
        lowPassActive = false
        highPassActive = false
        remixFilterAActive = false
        remixFilterBActive = false
        lowPass = AutoMixBiquadCoefficients.PASSTHROUGH
        highPass = AutoMixBiquadCoefficients.PASSTHROUGH
        remixFilterA = AutoMixBiquadCoefficients.PASSTHROUGH
        remixFilterB = AutoMixBiquadCoefficients.PASSTHROUGH
    }

    /**
     * Updates the coefficients when [settings] or the sample rate changed. The transition envelope
     * moves cutoffs every 20 ms; the biquad delay memory must carry over, resetting it on every
     * tick would restart the filter from zero 50 times a second. Only a filter switching back on
     * starts from clean memory.
     */
    fun apply(settings: AutoMixFilterSettings) {
        if (sampleRate <= 0 || channelCount <= 0) return
        if (settings == applied && sampleRate == appliedSampleRate) return
        applied = settings
        appliedSampleRate = sampleRate

        val wasLowPassActive = lowPassActive
        val wasHighPassActive = highPassActive
        val wasRemixFilterAActive = remixFilterAActive
        val wasRemixFilterBActive = remixFilterBActive
        // Target TahoeDsp27 L248-265: with a HI_PASS/LOW_PASS instruction the main filter is
        // active whenever the cutoff is inside (10 Hz, sr*0.4995) / (0, sr*0.4995). Direct
        // settings without the instruction flags keep the legacy bypass-threshold heuristic so
        // the DSPGraph defaults (22 kHz / 10 Hz) stay bypassed.
        val targetMaxCutoff = sampleRate * 0.4995f
        lowPassActive = when (settings.lowPassEnabled) {
            true -> settings.lowPassHz > 0f && settings.lowPassHz < targetMaxCutoff
            false -> false
            else -> settings.lowPassHz < min(AutoMixFilterState.LOW_PASS_BYPASS_HZ, sampleRate * 0.45f)
        }
        highPassActive = when (settings.highPassEnabled) {
            true -> settings.highPassHz > 10f && settings.highPassHz < targetMaxCutoff
            false -> false
            else -> settings.highPassHz > AutoMixFilterState.HIGH_PASS_BYPASS_HZ &&
                settings.highPassHz < sampleRate * 0.45f
        }
        // TahoeDsp27.configureRemixFilter: a low-pass is active below 19.5 kHz, a high-pass above
        // 22 Hz (the thresholds the native effect reports as enabled).
        val shapeA = remixFilterShapeOf(settings.remixFilterAType, settings.remixFilterAHz)
        val shapeB = remixFilterShapeOf(settings.remixFilterBType, settings.remixFilterBHz)
        remixFilterAActive = shapeA != null
        remixFilterBActive = shapeB != null
        remixFilterAIsLowPass = shapeA != null && !shapeA.first
        remixFilterBIsLowPass = shapeB != null && !shapeB.first
        bypassed = !lowPassActive && !highPassActive && !remixFilterAActive && !remixFilterBActive

        lowPass = if (lowPassActive) {
            AutoMixBiquadCoefficients.lowPass(settings.lowPassHz.toDouble(), settings.lowPassResonance.toDouble(), sampleRate)
        } else {
            AutoMixBiquadCoefficients.PASSTHROUGH
        }
        highPass = if (highPassActive) {
            AutoMixBiquadCoefficients.highPass(settings.highPassHz.toDouble(), settings.highPassResonance.toDouble(), sampleRate)
        } else {
            AutoMixBiquadCoefficients.PASSTHROUGH
        }
        remixFilterA = shapeA?.let {
            AutoMixBiquadCoefficients.remix(it.first, it.second, settings.remixFilterAResonance.toDouble(), sampleRate)
        } ?: AutoMixBiquadCoefficients.PASSTHROUGH
        remixFilterB = shapeB?.let {
            AutoMixBiquadCoefficients.remix(it.first, it.second, settings.remixFilterBResonance.toDouble(), sampleRate)
        } ?: AutoMixBiquadCoefficients.PASSTHROUGH
        if (lowPassActive && !wasLowPassActive) {
            lowPassState.forEach { it.reset() }
            armMidStreamFade(lowPassFadePos, lowPassNeedsDcPrime, dcPrime = true)
        }
        if (highPassActive && !wasHighPassActive) {
            highPassState.forEach { it.reset() }
            armMidStreamFade(highPassFadePos, null, dcPrime = false)
        }
        if (remixFilterAActive && !wasRemixFilterAActive) {
            remixFilterAState.forEach { it.reset() }
            armMidStreamFade(remixFilterAFadePos, remixFilterANeedsDcPrime, dcPrime = remixFilterAIsLowPass)
        }
        if (remixFilterBActive && !wasRemixFilterBActive) {
            remixFilterBState.forEach { it.reset() }
            armMidStreamFade(remixFilterBFadePos, remixFilterBNeedsDcPrime, dcPrime = remixFilterBIsLowPass)
        }
    }

    /** Main lane filters in the native order: AUHP1 then AULP1 (TahoeDsp27.processSubBlock L499-505). */
    fun processMain(input: Float, channel: Int): Float {
        hasProcessedFrames = true
        var value = input
        if (highPassActive) {
            value = processWithFade(value, channel, highPassState, highPass, highPassFadePos, null)
        }
        if (lowPassActive) {
            value = processWithFade(value, channel, lowPassState, lowPass, lowPassFadePos, lowPassNeedsDcPrime)
        }
        return value
    }

    /** AURemixFX Filter A then Filter B (TahoeDsp27.processSubBlock L428-435). */
    fun processRemix(input: Float, channel: Int): Float {
        hasProcessedFrames = true
        var value = input
        if (remixFilterAActive) {
            value = processWithFade(value, channel, remixFilterAState, remixFilterA, remixFilterAFadePos, remixFilterANeedsDcPrime)
        }
        if (remixFilterBActive) {
            value = processWithFade(value, channel, remixFilterBState, remixFilterB, remixFilterBFadePos, remixFilterBNeedsDcPrime)
        }
        return value
    }

    /** Legacy single-processor order: main filters, then the remix pair. */
    fun process(input: Float, channel: Int): Float = processRemix(processMain(input, channel), channel)

    /** Resets the biquad delay memories without changing the active flags/coefficients. */
    fun resetStates() {
        lowPassState.forEach { it.reset() }
        highPassState.forEach { it.reset() }
        remixFilterAState.forEach { it.reset() }
        remixFilterBState.forEach { it.reset() }
        if (hasProcessedFrames) {
            if (lowPassActive) armMidStreamFade(lowPassFadePos, lowPassNeedsDcPrime, dcPrime = true)
            if (highPassActive) armMidStreamFade(highPassFadePos, null, dcPrime = false)
            if (remixFilterAActive) armMidStreamFade(remixFilterAFadePos, remixFilterANeedsDcPrime, dcPrime = remixFilterAIsLowPass)
            if (remixFilterBActive) armMidStreamFade(remixFilterBFadePos, remixFilterBNeedsDcPrime, dcPrime = remixFilterBIsLowPass)
        } else {
            clearFadeStates()
        }
    }

    fun flush() {
        hasProcessedFrames = false
        resetStates()
    }

    fun reset() {
        sampleRate = 0
        channelCount = 0
        applied = null
        appliedSampleRate = 0
        bypassed = true
        lowPassActive = false
        highPassActive = false
        remixFilterAActive = false
        remixFilterBActive = false
        remixFilterAIsLowPass = false
        remixFilterBIsLowPass = false
        hasProcessedFrames = false
        lowPass = AutoMixBiquadCoefficients.PASSTHROUGH
        highPass = AutoMixBiquadCoefficients.PASSTHROUGH
        remixFilterA = AutoMixBiquadCoefficients.PASSTHROUGH
        remixFilterB = AutoMixBiquadCoefficients.PASSTHROUGH
        lowPassState = arrayOf()
        highPassState = arrayOf()
        remixFilterAState = arrayOf()
        remixFilterBState = arrayOf()
        lowPassFadePos = IntArray(0)
        highPassFadePos = IntArray(0)
        remixFilterAFadePos = IntArray(0)
        remixFilterBFadePos = IntArray(0)
        lowPassNeedsDcPrime = BooleanArray(0)
        remixFilterANeedsDcPrime = BooleanArray(0)
        remixFilterBNeedsDcPrime = BooleanArray(0)
    }

    private fun armMidStreamFade(fadePos: IntArray, needsDcPrime: BooleanArray?, dcPrime: Boolean) {
        if (hasProcessedFrames) {
            fadePos.fill(0)
            needsDcPrime?.fill(dcPrime)
        } else {
            fadePos.fill(FADE_IN_FRAMES)
            needsDcPrime?.fill(false)
        }
    }

    private fun clearFadeStates() {
        lowPassFadePos.fill(FADE_IN_FRAMES)
        highPassFadePos.fill(FADE_IN_FRAMES)
        remixFilterAFadePos.fill(FADE_IN_FRAMES)
        remixFilterBFadePos.fill(FADE_IN_FRAMES)
        lowPassNeedsDcPrime.fill(false)
        remixFilterANeedsDcPrime.fill(false)
        remixFilterBNeedsDcPrime.fill(false)
    }

    private fun processWithFade(
        input: Float,
        channel: Int,
        states: Array<AutoMixBiquadState>,
        coefficients: AutoMixBiquadCoefficients,
        fadePos: IntArray,
        needsDcPrime: BooleanArray?,
    ): Float {
        val state = states[channel]
        if (needsDcPrime != null && needsDcPrime[channel]) {
            state.primeDc(input)
            needsDcPrime[channel] = false
        }
        val filtered = state.process(input, coefficients)
        val pos = fadePos[channel]
        if (pos < FADE_IN_FRAMES) {
            val mix = pos.toFloat() / FADE_IN_FRAMES.toFloat()
            fadePos[channel] = pos + 1
            return input + (filtered - input) * mix
        }
        return filtered
    }

    private companion object {
        const val FADE_IN_FRAMES = 64
    }
}
