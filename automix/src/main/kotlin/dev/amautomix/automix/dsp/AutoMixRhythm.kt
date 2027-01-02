package dev.amautomix.automix.dsp

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/** 26B131 LFO bank (0x2ad6566a8), in beats: four multi-bar periods, then whole-note divisions. */
internal val REMIX_LFO_BEATS: DoubleArray = doubleArrayOf(
    64.0, 32.0, 16.0, 8.0, 4.0, 2.0, 4.0 / 3.0, 1.0,
    2.0 / 3.0, 0.5, 1.0 / 3.0, 0.25, 1.0 / 6.0, 0.125, 1.0 / 12.0, 0.0625,
)

/** 26B131 repeater loop lengths in beats, indexed by remixfx_repeater_rate (0..7). */
internal val REMIX_REPEATER_BEATS: DoubleArray = doubleArrayOf(
    8.0, 4.0, 2.0, 1.0, 0.5, 0.25, 0.125, 0.0625,
)

/** TahoeDsp27 MIN_REMIX_BPM / remixfx_beats_per_minute upper clamp (L30 / L282). */
private const val MIN_REMIX_BPM: Double = 30.0
private const val MAX_REMIX_BPM: Double = 260.0

/**
 * TahoeDsp27 L282/L333: remixfx_beats_per_minute = clamp(eval(..., 120), 30, 260), shared by the
 * gater, flanger and repeater beat-LFO/loop lengths. TahoeDsp27.clamp maps a non-finite value to
 * its lower bound (30); the eval fallback 120 applies only when the parameter ramp is absent,
 * which the mapping already resolves before this clamp.
 */
internal fun remixBeatsPerMinute(value: Float): Double =
    if (!value.isFinite()) MIN_REMIX_BPM else value.toDouble().coerceIn(MIN_REMIX_BPM, MAX_REMIX_BPM)

/**
 * TahoeDsp27 L305/L316/L323/L558: rate indices are (int) clamp(rate, 0, count - 1), i.e. the
 * value is clamped and then truncated towards zero (2.9 -> 2, -1 -> 0), not rounded.
 */
internal fun remixRateIndex(rate: Float, count: Int): Int {
    if (count <= 1 || !rate.isFinite()) return 0
    return rate.coerceIn(0f, (count - 1).toFloat()).toInt()
}

/**
 * AURemixFX gater, ported from And-Mix TahoeDsp27.java (L304-313, L437-450, L467-468):
 *  - rate is an index into REMIX_LFO_BEATS (beat-synced period, truncated as in the target);
 *    phase advances 2*pi / (periodBeats * beatFrames) per sample;
 *  - pulse width (remixfx_gater_pw, default 0.5, not sampled by the bridge) sets
 *    lower = 0.8 - 1.8*pw, upper = 1.0 - 1.8*pw; open = clamp((sin(phase) - lower) /
 *    (upper - lower), 0, 1); gain = 1 - depth * (1 - open);
 *  - the seeded noise layer has independent gain and low-pass cutoff on Core 27.
 *
 * TahoeDsp27 L467-468 advances gaterPhase on EVERY frame while the lane has REMIX_FX, even while
 * rxGateOn is false: the effect chain calls advance() once per frame. A style that switches the
 * gater on mid-transition (styles 17/19) therefore starts at the full song-locked LFO phase.
 */
internal class AutoMixGaterDsp(private val core27: Boolean = false) {
    private var phase = 0.0
    private var increment = 0.0
    private var lower = 0.0
    private var upper = 0.2
    private var depth = 1f
    private var active = false
    private var noiseGain = 0f
    private var noiseCutoff = 0.5f
    private var noiseSeed = NOISE_SEED
    private val noiseLp = FloatArray(2)

    fun apply(
        rateIndex: Float,
        depth: Float,
        pulseWidth: Float,
        noiseLevel: Float,
        noiseCutoff: Float,
        beatsPerMinute: Float,
        sampleRate: Int,
        on: Boolean,
    ) {
        val index = remixRateIndex(rateIndex, REMIX_LFO_BEATS.size)
        val bpm = remixBeatsPerMinute(beatsPerMinute)
        val beatFrames = 60.0 * sampleRate / bpm
        increment = 2.0 * PI / (REMIX_LFO_BEATS[index] * beatFrames)
        val pw = pulseWidth.coerceIn(0f, 1f).toDouble()
        lower = 0.8 - 1.8 * pw
        upper = 1.0 - 1.8 * pw
        this.depth = depth.coerceIn(0f, 1f)
        // Core 27 uses cutoff only in the noise low-pass filter.
        val cutoff = noiseCutoff.coerceIn(0f, 1f)
        val n = noiseLevel.coerceIn(0f, 1f) * if (core27) 1f else cutoff
        noiseGain = if (n <= 0f) 0f else 10.0.pow(3.0 * (n - 1.0)).toFloat()
        this.noiseCutoff = cutoff
        // Like the native gate, the noise layer keeps running even at depth 0 (gain stays 1).
        active = on && (core27 || this.depth > BYPASS_EPSILON || noiseGain > 0f)
    }

    fun flush() {
        phase = 0.0
        noiseSeed = NOISE_SEED
        noiseLp.fill(0f)
    }

    /** remixfx_lfo_phase_sync edge: restart the beat LFO from zero (TahoeDsp27 L391-393). */
    fun resetPhase() {
        phase = 0.0
    }

    fun process(input: Float, channel: Int): Float {
        if (!active) return input
        val waveform = sin(phase)
        val open = ((waveform - lower) / (upper - lower)).coerceIn(0.0, 1.0)
        val gain = if (core27) 1f - depth * (1f - open.toFloat()) else (1.0 - depth * (1.0 - open)).toFloat()
        var output = input * gain
        if (noiseGain > 0f) {
            // TahoeDsp27 gater noise layer: one xorshift sample per channel, one-pole low-passed
            // with the cutoff knob itself as the coefficient, added scaled by noiseGain * gate gain.
            val index = channel and 1
            val noise = nextNoise()
            noiseLp[index] += (noise - noiseLp[index]) * noiseCutoff
            output += noiseLp[index] * noiseGain * gain
        }
        return output
    }

    /** Advances the beat LFO phase; the effect chain calls this once per frame (TahoeDsp27 L467). */
    fun advance() {
        phase += increment
        if (phase >= 2.0 * PI) phase -= 2.0 * PI
    }

    /** Diagnostics/tests: current gater LFO phase in radians. */
    internal fun phaseRadians(): Double = phase

    /** xorshift32 (13/17/5) with the Java seed 0x13579BDF; return (int >> 8) / 2^23. */
    private fun nextNoise(): Float {
        var x = noiseSeed
        x = x xor (x shl 13)
        x = x xor (x ushr 17)
        x = x xor (x shl 5)
        noiseSeed = x
        return (x shr 8) * (1.0f / 8388608.0f)
    }

    companion object {
        const val BYPASS_EPSILON: Float = 0.0001f
        private const val NOISE_SEED: Int = 0x13579BDF
    }
}

/**
 * AURemixFX repeater, ported from And-Mix TahoeDsp27.java (updateRepeater L549-577 and the
 * repeater block L395-427):
 *  - loop length = REPEATER_BEATS[(int) clamp(remixfx_repeater_rate)] beats
 *    (8, 4, 2, 1, 0.5, 0.25, 0.125, 0.0625 beats) resolved with the remix BPM clamp (30..260);
 *  - the dry/wet pair is equal-power: dry = cos(mix*pi/2), wet = sin(mix*pi/2) (dry = 0 at mix 1),
 *    smoothed per frame with a one-pole (8.7 ms on Core 27, 2 ms on the earlier path).
 *  - the first loop is captured, then played back in place of the live signal; a 2 ms
 *    raised-cosine splice blends the loop tail into the loop head over the last
 *    min(loopLen/4, int(sr*0.002)) samples (L414-421) and the dry/wet blend is applied only to
 *    the loop playback (while capturing, live samples pass through untouched, L404-410);
 *  - active follows remixfx_repeater_on only (mix does not gate capture);
 *  - on a rate change while active the capture/loop cursors carry over: loopPos %= loopSamples,
 *    loopPos = 0 when still capturing past the new loop, and repCapturing = capturePos < loopSamples
 *    (a longer loop finishes capturing the existing phrase prefix, L566-576). Disabling keeps
 *    the positions and only clears active/capturing; the next enable starts a fresh capture.
 */
internal class AutoMixRepeaterDsp(private val core27: Boolean = false) {
    private var sampleRate = 0
    private var channelCount = 0
    /** repLoopLen: current loop length in nominal frames at captureBpm. */
    private var loopSamples = 1
    private var lastRateIndex = -1
    private var dryGain = 1f
    private var wetGain = 0f
    /** repActive: remixfx_repeater_on; not gated by remixfx_repeater_mix. */
    private var active = false
    /** repCapturing: true while the loop is being filled; capturePos is where the next frame goes. */
    private var capturing = false
    private var capturePos = 0
    /** Cumulative logical frames captured at captureBpm timebase. */
    private var capturePhase = 0.0
    private var captureBpm = 120.0
    private var currentBpm = 120.0
    /** Physical frames per logical frame in the captured buffer (1.0 at constant tempo). */
    private var capturedScale = 1.0
    /** Continuous read cursor in logical frames [0, loopSamples) while loop playback is active. */
    private var loopPhase = 0.0
    private var drySmoothed = 1f
    private var wetSmoothed = 0f
    private var smoothAlpha = 1f
    private var buffers = emptyArray<FloatArray>()

    fun configure(sampleRate: Int, channelCount: Int, reserveFrames: Int = 0) {
        this.sampleRate = sampleRate
        this.channelCount = channelCount
        buffers = emptyArray()
        loopSamples = 1
        lastRateIndex = -1
        active = false
        capturing = false
        capturePos = 0
        capturePhase = 0.0
        captureBpm = 120.0
        currentBpm = 120.0
        capturedScale = 1.0
        loopPhase = 0.0
        drySmoothed = 1f
        wetSmoothed = 0f
        dryGain = 1f
        wetGain = 0f
        val smoothing = if (core27) 0.0087 else 0.002
        smoothAlpha = (1.0 - exp(-1.0 / max(1.0, sampleRate * smoothing))).toFloat()
        if (core27) ensureCapacity(reserveFrames)
    }

    fun apply(bpm: Float, rate: Float, mix: Float, on: Boolean) {
        setMix(mix.toDouble())
        updateLoop(remixBeatsPerMinute(bpm), rate, on)
    }

    fun setMix(mix: Double) {
        val clampedMix = if (mix.isFinite()) mix.coerceIn(0.0, 1.0) else 0.0
        val mixAngle = clampedMix * (PI / 2.0)
        dryGain = if (clampedMix >= 1f) 0f else cos(mixAngle).toFloat()
        wetGain = sin(mixAngle).toFloat()
    }

    fun updateLoop(safeBpm: Double, rate: Float, on: Boolean) {
        if (sampleRate <= 0) return
        val bpm = if (safeBpm.isFinite()) safeBpm.coerceIn(MIN_REMIX_BPM, MAX_REMIX_BPM) else MIN_REMIX_BPM
        val index = remixRateIndex(rate, REMIX_REPEATER_BEATS.size)

        // TahoeDsp27 updateRepeater L550-555: while disabled only clear active/capturing and
        // leave the loop/capture positions untouched.
        if (!on) {
            active = false
            capturing = false
            return
        }
        currentBpm = bpm
        // L559: once active, the loop length is only recomputed when the rate index changes.
        if (active && index == lastRateIndex) return

        if (!active) {
            captureBpm = bpm
        }
        val beatFrames = 60.0 * sampleRate / captureBpm
        val newLoop = max(1, (REMIX_REPEATER_BEATS[index] * beatFrames).roundToInt())
        if (!core27 || buffers.isEmpty() || buffers[0].size < newLoop) ensureCapacity(newLoop)
        loopSamples = min(newLoop, buffers[0].size)
        val wasCapturing = capturing
        if (!active) {
            capturePos = 0
            capturePhase = 0.0
            capturedScale = 1.0
            loopPhase = 0.0
        } else {
            loopPhase %= loopSamples.toDouble()
            if (wasCapturing && capturePhase >= loopSamples) loopPhase = 0.0
        }
        // L573-576: a longer loop can finish capturing past the existing phrase prefix.
        val capLimit = buffers[0].size
        capturing = capturePhase < loopSamples && capturePos < capLimit
        if (wasCapturing && !capturing) {
            capturedScale = computeCapturedScale()
        }
        active = true
        lastRateIndex = index
    }

    fun flush() {
        buffers.forEach { it.fill(0f) }
        loopSamples = 1
        lastRateIndex = -1
        active = false
        capturing = false
        capturePos = 0
        capturePhase = 0.0
        captureBpm = 120.0
        currentBpm = 120.0
        capturedScale = 1.0
        loopPhase = 0.0
        drySmoothed = 1f
        wetSmoothed = 0f
        dryGain = 1f
        wetGain = 0f
    }

    /**
     * Native repBuf capacity: max(2048, ceil(sr * 2.5)) (TahoeDsp27 L132/L144-145), grown with
     * Arrays.copyOf when a loop is longer (L562-565). Contents survive a rate change.
     */
    private fun ensureCapacity(minLoop: Int) {
        val baseCapacity = max(2048, ceil(sampleRate * 2.5).toInt())
        val required = max(baseCapacity, minLoop)
        if (buffers.isEmpty() || buffers.size != channelCount) {
            buffers = Array(channelCount) { FloatArray(required) }
            return
        }
        if (buffers[0].size >= required) return
        buffers = Array(channelCount) { channel ->
            val old = buffers.getOrNull(channel)
            if (old == null) FloatArray(required) else old.copyOf(required)
        }
    }

    private fun computeCapturedScale(): Double {
        val denom = max(capturePhase, loopSamples.toDouble())
        if (denom <= 0.0) return 1.0
        val scale = capturePos.toDouble() / denom
        return if (abs(scale - 1.0) <= 1e-12) 1.0 else scale
    }

    private fun readLinear(buffer: FloatArray, pos: Double, validLen: Int): Float {
        if (validLen <= 0) return 0f
        if (validLen == 1) return buffer[0]
        val clamped = pos.coerceIn(0.0, validLen.toDouble())
        val i0 = clamped.toInt().coerceAtMost(validLen - 1)
        val frac = (clamped - i0).toFloat().coerceIn(0f, 1f)
        if (frac == 0f) return buffer[i0]
        val i1 = if (i0 + 1 < validLen) i0 + 1 else 0
        return buffer[i0] + (buffer[i1] - buffer[i0]) * frac
    }

    fun process(input: Float, channel: Int): Float {
        if (sampleRate <= 0 || channelCount <= 0) return input
        // L398-403: dry/wet targets (1/0 while inactive) are smoothed every frame. The native
        // order updates them before the capture/playback block, so do it once before channel 0.
        if (channel == 0) {
            val targetDry = if (active) dryGain else 1f
            val targetWet = if (active) wetGain else 0f
            drySmoothed += smoothAlpha * (targetDry - drySmoothed + 1e-10f)
            wetSmoothed += smoothAlpha * (targetWet - wetSmoothed + 1e-10f)
            if (abs(targetDry - drySmoothed) < 1e-5f) drySmoothed = targetDry
            if (abs(targetWet - wetSmoothed) < 1e-5f) wetSmoothed = targetWet
        }

        val buffer = buffers.getOrNull(channel)
        var output = input
        if (active && buffer != null && loopSamples > 0 && loopSamples <= buffer.size) {
            if (capturing) {
                // L404-410: capture live input; it passes through unmodified (no dry/wet mix).
                if (capturePos < buffer.size) buffer[capturePos] = input
                output = input
            } else {
                // L411-426: loop playback with the 2 ms raised-cosine wrap splice.
                val xfadeSamples = min(loopSamples / 4, (sampleRate * 0.002).toInt())
                val exactInt = capturedScale == 1.0 && currentBpm == captureBpm &&
                    loopPhase == loopPhase.toInt().toDouble()
                val looped = if (exactInt) {
                    val index = loopPhase.toInt() % loopSamples
                    var sample = buffer[index]
                    val remain = loopSamples - index
                    if (remain < xfadeSamples) {
                        val w = (0.5 - 0.5 * cos(PI * remain / xfadeSamples)).toFloat()
                        val head = if (core27) xfadeSamples - remain else 0
                        sample = sample * w + buffer[head] * (1f - w)
                    }
                    sample
                } else {
                    val validLen = min(capturePos, buffer.size)
                    var sample = readLinear(buffer, loopPhase * capturedScale, validLen)
                    val remain = loopSamples - loopPhase
                    if (xfadeSamples > 0 && remain < xfadeSamples) {
                        val w = (0.5 - 0.5 * cos(PI * remain / xfadeSamples)).toFloat()
                        val headPhase = if (core27) xfadeSamples - remain else 0.0
                        val headSample = readLinear(buffer, headPhase * capturedScale, validLen)
                        sample = sample * w + headSample * (1f - w)
                    }
                    sample
                }
                output = input * drySmoothed + looped * wetSmoothed
            }
        }

        if (channel == channelCount - 1 && active) {
            val step = if (currentBpm == captureBpm) 1.0 else currentBpm / captureBpm
            if (capturing) {
                capturePos += 1
                capturePhase += step
                val capLimit = buffers.firstOrNull()?.size ?: 0
                if (capturePhase >= loopSamples || (capLimit > 0 && capturePos >= capLimit)) {
                    capturedScale = computeCapturedScale()
                    capturing = false
                    loopPhase = if (capturePhase >= loopSamples) {
                        (capturePhase - loopSamples) % loopSamples
                    } else {
                        0.0
                    }
                }
            } else {
                loopPhase += step
                if (loopPhase >= loopSamples) {
                    loopPhase %= loopSamples
                }
            }
        }
        return output
    }

    companion object {
        const val BYPASS_EPSILON: Float = 0.0001f
    }
}
