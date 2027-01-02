package dev.amautomix.automix.dsp

import dev.amautomix.automix.scheduler.LaneExpander
import dev.amautomix.automix.scheduler.ResolvedRamp
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sinh
import kotlin.math.tan

/**
 * One Core 27 lane, owned by one deck for one transition. Construct before arming.
 * The caller supplies interleaved stereo after TimePitch and the latency-corrected song time.
 */
class Core27StereoDsp(private val sampleRate: Int, ramps: List<ResolvedRamp>) {
    init { require(sampleRate > 0) }

    private val parameters = ramps.groupBy { it.parameterId }
    val hasOutGain: Boolean = parameters.containsKey("out_gain")
    private val remix = ramps.any { it.instructionName == "REMIX_FX" }
    private val highPass = ramps.any { it.instructionName == "HI_PASS" }
    private val lowPass = ramps.any { it.instructionName == "LOW_PASS" }
    private val peak = parameters.containsKey("Fcg1")
    private val syncStart = parameters["remixfx_lfo_phase_sync"]?.minOf { it.startSec } ?: Double.POSITIVE_INFINITY
    private val fade = (1 - exp(-1.0 / (sampleRate * 0.010).coerceAtLeast(1.0))).toFloat()
    private val pair = FloatArray(2)
    private val wet = FloatArray(2)
    private val scratch = FloatArray(16)
    private val eq = Filter()
    private val hp = Filter()
    private val lp = Filter()
    private val sendHp = Filter()
    private val sendLp = Filter()
    private val filterA = Filter()
    private val filterB = Filter()
    private val reverbHp = Filter().apply { firstOrderHighPass(250.0, sampleRate) }
    private val gater = AutoMixGaterDsp(core27 = true)
    private val flanger = AutoMixFlangerDsp().apply { if (remix) configure(sampleRate, 2) }
    private var phase = 0.0
    private var synced = false
    private var repeating = false
    private var repeatPost = false
    private var reverbOn = false
    private var reverbPost = false
    private var reverbMix = 0f
    private var time = 0.0
    private val minBpm = parameters["remixfx_beats_per_minute"]?.minOf { minOf(it.startValue, it.endValue) }
        ?.coerceIn(30.0, 260.0) ?: 120.0
    private val minEffectiveBpm = (minBpm * 0.75).coerceAtLeast(30.0)
    private val repeater = if (parameters.containsKey("remixfx_repeater_on")) {
        val beats = parameters["remixfx_repeater_rate"]?.maxOf {
            REMIX_REPEATER_BEATS[minOf(it.startValue, it.endValue).toInt().coerceIn(0, 7)]
        } ?: REMIX_REPEATER_BEATS[1]
        AutoMixRepeaterDsp(core27 = true).apply {
            configure(sampleRate, 2, ceil(sampleRate * 60.0 * beats / minEffectiveBpm).toInt() + 16)
        }
    } else null
    private val freeze = if (parameters.containsKey("remixfx_reverb_on")) AutoMixReverb2(sampleRate.toDouble(), clampRingWrite = true) else null
    private val tape = if (parameters.containsKey("remixfx_delay_on")) Delay(ceil(sampleRate * 240.0 / minEffectiveBpm).toInt() + 4) else null
    private val delay = if (ramps.any { it.instructionName == "AUX_DELAY" }) Delay(maxOf(2048, ceil(sampleRate * 2.5).toInt())) else null
    private val aux = if (ramps.any { it.instructionName == "AUX_REVERB" }) {
        AutoMixReverb2(sampleRate.toDouble(), clampRingWrite = true).apply {
            val max = parameters["fx_reverb_max_delay_time"]?.maxOf { maxOf(it.startValue, it.endValue) } ?: 0.05
            val min = parameters["fx_reverb_min_delay_time"]?.maxOf { maxOf(it.startValue, it.endValue) } ?: 0.008
            reserveDelay(maxOf(max.coerceIn(0.05, 1.0), min.coerceIn(0.0001, 1.0) + 0.001))
        }
    } else null
    private val send = delay != null || aux != null || parameters.containsKey("fx_mixer_wet")

    fun reset() {
        pair.fill(0f)
        wet.fill(0f)
        scratch.fill(0f)
        eq.reset()
        hp.reset()
        lp.reset()
        sendHp.reset()
        sendLp.reset()
        filterA.reset()
        filterB.reset()
        reverbHp.reset()
        reverbHp.firstOrderHighPass(250.0, sampleRate)
        gater.flush()
        flanger.flush()
        phase = 0.0
        synced = false
        repeating = false
        repeatPost = false
        reverbOn = false
        reverbPost = false
        reverbMix = 0f
        repeater?.flush()
        tape?.reset()
        delay?.reset()
        freeze?.reset()
        aux?.reset()
    }

    fun processStereo(pcm: FloatArray, offset: Int, frames: Int, renderedSong: Double, blockRate: Double) {
        require(offset >= 0 && frames >= 0 && offset <= pcm.size && frames <= (pcm.size - offset) / 2)
        val rate = if (blockRate > 0.1 && blockRate < 4.0) blockRate else 1.0
        val perFrame = rate / sampleRate
        var pos = 0
        while (pos < frames) {
            val count = minOf(64, frames - pos)
            processSubBlock(pcm, offset + 2 * pos, count, renderedSong + pos * perFrame, perFrame, rate)
            pos += count
        }
    }

    private fun value(id: String, default: Double = 0.0, at: Double = time): Double {
        val lane = parameters[id] ?: return default
        return LaneExpander.evaluateParameter(lane, id, at, default)
    }

    private fun unit(id: String, default: Double = 0.0) = value(id, default).coerceIn(0.0, 1.0).toFloat()

    private fun processSubBlock(pcm: FloatArray, base: Int, count: Int, start: Double, step: Double, blockRate: Double) {
        time = start + count * 0.5 * step
        val playerGain = value("player_gain", 1.0).toFloat()
        val outGain = value("out_gain", 1.0).toFloat()
        if (peak) eq.peak(value("Fcf1", 2500.0), value("Fcg1"), value("Fbw1", 2.0), sampleRate)
        val hpOn = highPass && hp.configure(true, value("hp_cutoff_freq", 10.0), value("hp_reso"), sampleRate)
        val lpOn = lowPass && lp.configure(false, value("lp_cutoff_freq", 22000.0), value("lp_reso"), sampleRate)
        val dry = value("fx_mixer_dry", 1.0).toFloat()
        val sendGain = value("send_mixer_gain", 1.0).toFloat()
        val wetGain = value("fx_mixer_wet").toFloat()
        val sendHpOn = send && sendHp.configure(true, value("fx_hp_cutoff_frequency", 10.0), value("fx_hp_resonance"), sampleRate)
        val sendLpOn = send && sendLp.configure(false, value("fx_lp_cutoff_frequency", 22000.0), value("fx_lp_resonance"), sampleRate)
        delay?.configure(
            value("fx_delay_delay_time", 1.0).coerceIn(0.01, 2.2).toFloat(),
            (value("fx_delay_feedback", 50.0) / 100).coerceIn(0.0, 0.92).toFloat(),
            value("fx_delay_lp_cutoff_frequency", 2500.0).coerceIn(100.0, sampleRate * 0.45),
            (value("fx_delay_dry_wet") / 100).coerceIn(0.0, 1.0).toFloat(),
        )
        if (aux != null) {
            val min = value("fx_reverb_min_delay_time", 0.008).coerceIn(0.0001, 1.0).toFloat()
            val max = maxOf(min + 0.001, minOf(1.0, value("fx_reverb_max_delay_time", 0.05))).toFloat()
            aux.configureDelayLines(min, max, value("fx_reverb_randomize_reflections", 1.0) >= 0.5)
            aux.update(value("fx_reverb_low_frequency_decay_time", 1.0).coerceIn(0.1, 20.0).toFloat(),
                value("fx_reverb_high_frequency_decay_time", 0.5).coerceIn(0.1, 20.0).toFloat(),
                value("fx_reverb_dry_wet").coerceIn(0.0, 100.0).toFloat(), value("fx_reverb_gain").coerceIn(-24.0, 24.0).toFloat())
        }
        val bpm = (value("remixfx_beats_per_minute", 120.0).coerceIn(30.0, 260.0) * blockRate).coerceIn(30.0, 260.0)
        val reverbSend = unit("remixfx_reverb_send")
        val reverbWet = unit("remixfx_reverb_wet", 1.0)
        val reverbDry = unit("remixfx_reverb_dry", 1.0)
        var q1 = false
        var flange = false
        var tapeOn = false
        if (remix) {
            val alpha = 1.0 - exp(-count / (sampleRate * 0.050))
            filterA.remix(value("remixfx_filter_a_on") >= 0.5, value("remixfx_filter_a_cutoff", 1000.0),
                value("remixfx_filter_a_resonance"), value("remixfx_filter_a_type"), alpha, sampleRate)
            filterB.remix(value("remixfx_filter_b_on") >= 0.5, value("remixfx_filter_b_cutoff", 1000.0),
                value("remixfx_filter_b_resonance"), value("remixfx_filter_b_type"), alpha, sampleRate)
            val gate = value("remixfx_gater_on") >= 0.5
            gater.apply(value("remixfx_gater_rate", 1.0).toFloat(), unit("remixfx_gater_depth", 1.0),
                unit("remixfx_gater_pw", 0.5), unit("remixfx_gater_noise_level", 0.5),
                unit("remixfx_gater_noise_cutoff", 0.5), bpm.toFloat(), sampleRate, gate)
            val mix = unit("remixfx_flanger_mix", 1.0)
            flange = value("remixfx_flanger_on") >= 0.5 && mix > 0.001f
            flanger.apply(value("remixfx_flanger_rate", 1.0).toFloat(), unit("remixfx_flanger_depth"),
                value("remixfx_flanger_feedback").toFloat(), unit("remixfx_flanger_center"), mix, bpm.toFloat(), sampleRate, flange)
            val level = unit("remixfx_delay_level")
            tapeOn = tape != null && value("remixfx_delay_on") >= 0.5 && level > 0.001f
            if (tape != null && tapeOn) {
                val index = value("remixfx_delay_rate", 10.0).toInt().coerceIn(0, 23)
                val divisor = (1 shl (index / 3)) * when (index % 3) {
                    1 -> 4.0 / 3
                    2 -> 1.5
                    else -> 1.0
                }
                tape.configure((240.0 / (bpm * divisor)).toFloat(), unit("remixfx_delay_feedback").coerceAtMost(0.9f),
                    minOf(8000.0, sampleRate * 0.45), level)
            }
            q1 = filterA.on || filterB.on || gate || flange || tapeOn
            val active = value("remixfx_reverb_on") >= 0.5
            if (active && !reverbOn) reverbPost = q1
            reverbOn = active
            if (active) {
                val decay = value("remixfx_reverb_time", 1.0).coerceIn(0.2, 20.0).toFloat()
                freeze?.update(decay, decay * 0.7f, 100f, 0f)
            }
            repeater?.setMix(value("remixfx_repeater_mix", 1.0))
        }

        for (i in 0 until count) {
            val index = base + 2 * i
            pair[0] = pcm[index] * playerGain
            pair[1] = pcm[index + 1] * playerGain
            if (remix) {
                val song = start + i * step
                val sync = song >= syncStart && value("remixfx_lfo_phase_sync", at = song) > 0
                if (sync && !synced) {
                    phase = 0.0
                    gater.resetPhase()
                }
                synced = sync
                // Latch each buffer effect's slot at its rising edge, independently of later Q1 changes.
                if (repeater != null) {
                    val active = value("remixfx_repeater_on", at = song) > 0
                    if (active && !repeating) repeatPost = q1
                    repeating = active
                    repeater.updateLoop(bpm, value("remixfx_repeater_rate", 1.0, song).toFloat(), active)
                    if (!repeatPost) repeatFrame(repeater)
                }
                if (!reverbOn) reverbMix = maxOf(0f, reverbMix - fade)
                else if (!reverbPost) freezeFrame(reverbSend, reverbDry, reverbWet)
                filterA.blend(pair, fade)
                filterB.blend(pair, fade)
                for (ch in 0..1) {
                    val gated = gater.process(pair[ch], ch)
                    pair[ch] = if (flange) flanger.process(gated, ch, phase) else gated
                }
                if (flange) flanger.advanceWrite()
                phase = flanger.advance(phase)
                gater.advance()
                if (tapeOn) tape?.process(pair, true)
                if (repeatPost && repeater != null) repeatFrame(repeater)
                if (reverbOn && reverbPost) freezeFrame(reverbSend, reverbDry, reverbWet)
            }
            if (peak) eq.process(pair)
            if (hpOn) hp.process(pair)
            if (lpOn) lp.process(pair)
            if (send) {
                wet[0] = pair[0] * sendGain
                wet[1] = pair[1] * sendGain
                delay?.process(wet, false)
                aux?.renderFrame(wet[0], wet[1], wet, scratch)
                if (sendHpOn) sendHp.process(wet)
                if (sendLpOn) sendLp.process(wet)
            }
            for (ch in 0..1) pcm[index + ch] = (pair[ch] * dry + if (send) wet[ch] * wetGain else 0f) * outGain
        }
    }

    private fun repeatFrame(effect: AutoMixRepeaterDsp) {
        pair[0] = effect.process(pair[0], 0)
        pair[1] = effect.process(pair[1], 1)
    }

    private fun freezeFrame(send: Float, dry: Float, gain: Float) {
        val effect = freeze ?: return
        reverbMix += (1f - reverbMix) * fade
        effect.renderFrame(pair[0] * send, pair[1] * send, wet, scratch)
        reverbHp.process(wet)
        for (ch in 0..1) pair[ch] = pair[ch] * dry + wet[ch] * (gain * reverbMix)
    }

    private inner class Delay(private val capacity: Int) {
        private val ring = Array(2) { FloatArray(capacity) }
        private val low = FloatArray(2)
        private var write = 0
        private var seconds = -1f
        private var target = 0f
        private var feedback = 0f
        private var alpha = 0f
        private var mix = 0f

        fun reset() {
            ring[0].fill(0f)
            ring[1].fill(0f)
            low.fill(0f)
            write = 0
            seconds = -1f
        }

        fun configure(delay: Float, fb: Float, cutoff: Double, level: Float) {
            target = delay
            if (seconds < 0) seconds = delay
            feedback = fb
            alpha = (1 - exp(-2 * PI * cutoff / sampleRate)).toFloat()
            mix = level
        }

        fun process(frame: FloatArray, tape: Boolean) {
            seconds += (target - seconds) * 0.002f
            val frames = (if (tape) (target * sampleRate).roundToInt().toFloat()
                else seconds * sampleRate).coerceIn(1f, capacity - 3f)
            val position = (write - frames).let { if (it < 0) it + capacity else it }
            val i = position.toInt() % capacity
            val j = (i + 1) % capacity
            val frac = position - position.toInt()
            for (ch in 0..1) {
                val buffer = ring[ch]
                val delayed = buffer[i] + (buffer[j] - buffer[i]) * frac
                low[ch] += (delayed - low[ch]) * alpha
                buffer[write] = clip(frame[ch] + low[ch] * feedback)
                frame[ch] = if (tape) clip(frame[ch] + delayed * (mix * 1.4142135f))
                    else frame[ch] * (1f - mix) + delayed * mix
            }
            if (++write == capacity) write = 0
        }

        private fun clip(v: Float) = if (v.isFinite()) v.coerceIn(-4f, 4f) else 0f
    }

    /** Coefficients change at sub-block boundaries. Keep stereo histories in place. */
    private class Filter {
        private var b0 = 1.0
        private var b1 = 0.0
        private var b2 = 0.0
        private var a1 = 0.0
        private var a2 = 0.0
        private val x1 = DoubleArray(2)
        private val x2 = DoubleArray(2)
        private val y1 = DoubleArray(2)
        private val y2 = DoubleArray(2)
        private var cutoff = -1.0
        private var mix = 0f
        var on = false
            private set

        fun reset() {
            x1.fill(0.0)
            x2.fill(0.0)
            y1.fill(0.0)
            y2.fill(0.0)
            cutoff = -1.0
            mix = 0f
            on = false
        }

        private fun angle(fc: Double, sr: Int) = minOf(2 * PI * maxOf(10.0, fc) / sr, 0.99 * PI)

        fun firstOrderHighPass(fc: Double, sr: Int) {
            val k = tan(angle(fc, sr) * 0.5)
            b0 = 1 / (1 + k)
            b1 = -b0
            b2 = 0.0
            a1 = (k - 1) * b0
            a2 = 0.0
        }

        fun configure(high: Boolean, fc: Double, resonance: Double, sr: Int): Boolean {
            if (fc <= (if (high) 10.0 else 0.0) || fc >= sr * 0.4995) return false
            coefficients(high, fc, 10.0.pow(resonance.coerceIn(-20.0, 24.0) * 0.05), sr)
            return true
        }

        fun remix(enabled: Boolean, target: Double, resonance: Double, type: Double, alpha: Double, sr: Int) {
            if (!enabled) {
                cutoff = -1.0
                on = false
                return
            }
            cutoff = if (cutoff < 0) target else cutoff + (target - cutoff) * alpha
            val mode = type.toInt().coerceIn(0, 2)
            val norm = Math.log10(cutoff.coerceIn(20.0, 20000.0) / 20.0) / 3.0
            val high = mode == 1 || mode == 2 && norm >= 0.5
            val fc = if (mode != 2) cutoff else 20.0 * 10.0.pow(3.0 * (2 * norm - if (high) 1 else 0))
            on = if (high) fc > 22.0 else fc < 19500.0
            if (on) coefficients(high, fc, 0.70710678 / (1.0 - 0.82 * resonance.coerceIn(0.0, 0.95)), sr)
        }

        private fun coefficients(high: Boolean, fc: Double, q: Double, sr: Int) {
            val omega = angle(fc, sr)
            val cosine = cos(omega)
            val alpha = sin(omega) / (2 * q.coerceIn(0.25, 16.0))
            val inv = 1.0 / (1.0 + alpha)
            b0 = (if (high) 1.0 + cosine else 1.0 - cosine) * 0.5 * inv
            b1 = if (high) -2 * b0 else 2 * b0
            b2 = b0
            a1 = -2 * cosine * inv
            a2 = (1 - alpha) * inv
        }

        fun peak(fc: Double, gain: Double, octaves: Double, sr: Int) {
            val omega = angle(fc, sr)
            val amplitude = 10.0.pow(gain / 40.0)
            val alpha = sin(omega) * sinh(0.5 * Math.log(2.0) * octaves * omega / sin(omega))
            val inv = 1.0 / (1.0 + alpha / amplitude)
            b0 = (1.0 + alpha * amplitude) * inv
            b1 = -2.0 * cos(omega) * inv
            a1 = b1
            b2 = (1 - alpha * amplitude) * inv
            a2 = (1 - alpha / amplitude) * inv
        }

        fun blend(frame: FloatArray, fade: Float) {
            mix += ((if (on) 1f else 0f) - mix) * fade
            if (mix <= 1e-5f) mix = 0f else process(frame, mix)
        }

        fun process(frame: FloatArray, blend: Float = 1f) {
            for (ch in 0..1) {
                val x = frame[ch]
                val y = b0 * x + b1 * x1[ch] + b2 * x2[ch] - a1 * y1[ch] - a2 * y2[ch]
                x2[ch] = x1[ch]
                x1[ch] = x.toDouble()
                y2[ch] = y1[ch]
                y1[ch] = y
                frame[ch] = if (blend == 1f) y.toFloat() else x + (y.toFloat() - x) * blend
            }
        }
    }
}
