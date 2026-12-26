package dev.amautomix.automix.dsp

import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.sin

/**
 * AURemixFX flanger, ported from And-Mix TahoeDsp27.java (26B131 AURemixFX, the line
 * "if (rxFlangeOn && rxFlangeMix > 0.001f ...)"):
 *  - the LFO is a beat-synced sine: index = (int) clamp(remixfx_flanger_rate, 0, 15), period =
 *    REMIX_LFO_BEATS[index] beats (LFO_BEATS: 64, 32, 16, 8, 4, 2, 4/3, 1, 2/3, 0.5, 1/3, 0.25,
 *    1/6, 0.125, 1/12, 0.0625 beats); the phase advances 2*pi / (periodBeats * beatFrames) per
 *    sample;
 *  - lfo = 0.5 + 0.5*sin(phase); delay ms = 0.6 + center*4.5 + (lfo - 0.5)*depth*3.5, clamped to
 *    [1, capacity-3] samples of a max(256, ceil(sr*0.03)) ring;
 *  - fractional read (linear interpolation), write = clampAudio(x + delayed*feedback) with
 *    feedback clamped to +/-0.85, output = x*(1-mix) + delayed*mix.
 *
 * The earlier version used rate as Hz and a 0.5..10 ms delay range; both are replaced.
 */
internal class AutoMixFlangerDsp {
    private var sampleRate = 0
    private var channelCount = 0
    private var phaseIncrement = 0.0
    private var depth = 0.3f
    private var feedback = 0.5f
    private var center = 0.5f
    private var mix = 0f
    private var active = false
    private var buffers = emptyArray<FloatArray>()
    private var writeIndex = 0

    fun configure(sampleRate: Int, channelCount: Int) {
        this.sampleRate = sampleRate
        this.channelCount = channelCount
        val capacity = max(256, ceil(sampleRate * 0.03).toInt())
        buffers = Array(channelCount) { FloatArray(capacity) }
        writeIndex = 0
    }

    fun apply(
        rateIndex: Float,
        depth: Float,
        feedback: Float,
        center: Float,
        mix: Float,
        beatsPerMinute: Float,
        sampleRate: Int,
        on: Boolean,
    ) {
        this.sampleRate = sampleRate
        // TahoeDsp27 L282/L316: rxBpm clamps 30..260 and the rate index is a truncating
        // (int) clamp(rate, 0, 15) (remixBeatsPerMinute / remixRateIndex in AutoMixRhythm.kt).
        val index = remixRateIndex(rateIndex, REMIX_LFO_BEATS.size)
        val bpm = remixBeatsPerMinute(beatsPerMinute)
        val beatFrames = 60.0 * sampleRate / bpm
        phaseIncrement = 2.0 * PI / (REMIX_LFO_BEATS[index] * beatFrames)
        this.depth = depth.coerceIn(0f, 1f)
        this.feedback = feedback.coerceIn(-0.85f, 0.85f)
        this.center = center.coerceIn(0f, 1f)
        this.mix = mix.coerceIn(0f, 1f)
        active = on && this.mix > 0.001f
    }

    fun flush() {
        buffers.forEach { it.fill(0f) }
        writeIndex = 0
    }

    /**
     * remixfx_lfo_phase_sync edge: the flanger LFO phase is owned by the effect chain
     * (AutoMixEffectDsp.flangerPhase), which resets it together with this call.
     */
    fun resetPhase() {
        // nothing internal: the phase is passed into process() by the chain
    }

    /** Processes one sample of [channel] at the shared LFO [phase] (radians, 0..2*pi). */
    fun process(input: Float, channel: Int, phase: Double): Float {
        if (!active || channelCount <= 0 || channel >= buffers.size) return input
        val buffer = buffers[channel]
        // TahoeDsp27 L454-457: Math.sin(flangerPhase) is double; lfo and the delay arithmetic are
        // float. Keep the phase itself double so the LFO does not drift over a long transition.
        val lfo = (0.5 + 0.5 * sin(phase)).toFloat()
        val baseMs = 0.6f + center * 4.5f
        var delaySamples = (baseMs + (lfo - 0.5f) * depth * 3.5f) * 0.001f * sampleRate
        delaySamples = delaySamples.coerceIn(1.0f, buffer.size - 3.0f)
        val delayed = readFractional(buffer, writeIndex, delaySamples)
        buffer[writeIndex] = clampAudio(input + delayed * feedback)
        return input * (1f - mix) + delayed * mix
    }

    /** Advances the shared LFO phase (double, TahoeDsp27 L469-470); call once per frame. */
    fun advance(phase: Double): Double {
        val next = phase + phaseIncrement
        return if (next >= 2.0 * PI) next - 2.0 * PI else next
    }

    /** Advances the shared ring cursor; call once per frame after all channels wrote. */
    fun advanceWrite() {
        if (buffers.isEmpty()) return
        writeIndex += 1
        if (writeIndex >= buffers[0].size) writeIndex = 0
    }

    private fun readFractional(buffer: FloatArray, writePos: Int, delaySamples: Float): Float {
        val length = buffer.size
        var pos = writePos - delaySamples
        while (pos < 0f) pos += length
        val i0 = (pos.toInt()) % length
        val i1 = (i0 + 1) % length
        val fraction = pos - pos.toInt()
        return buffer[i0] + (buffer[i1] - buffer[i0]) * fraction
    }

    private fun clampAudio(value: Float): Float = if (value.isFinite()) value.coerceIn(-4f, 4f) else 0f

    companion object {
        const val BYPASS_EPSILON: Float = 0.0001f
    }
}
