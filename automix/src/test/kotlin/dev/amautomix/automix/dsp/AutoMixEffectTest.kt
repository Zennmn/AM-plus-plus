package dev.amautomix.automix.dsp
import dev.amautomix.automix.bridge.*

import dev.amautomix.automix.catalog.Curve
import dev.amautomix.automix.catalog.StyleCatalog
import dev.amautomix.automix.scheduler.AutomationPoint
import dev.amautomix.automix.scheduler.LaneExpander
import dev.amautomix.automix.scheduler.LaneTrack
import dev.amautomix.automix.scheduler.ResolvedRamp
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The AutoMix send/delay chain: the pure DSP (dry passthrough, an echo after the delay time, the
 * feedback tail) and the per-progress sampling of a lane's AUX_DELAY tracks.
 */
class AutoMixEffectTest {
    private val sampleRate = 48_000

    @Test
    fun processorPublishesTheWriteCursorFromTheStreamOffset() {
        // Media3 hands the processor the content position of the stream in StreamMetadata
        // (positionOffsetUs); frames counted from there are the write cursor - what the device's
        // 1.6 s AudioTrack buffer holds ahead of the audible playhead. The controller samples the
        // style's filters/effects at this cursor so they land with the audible gain envelope.
        val state = AutoMixEffectState()
        val processor = AutoMixEffectEngine(state)
        val format = AutoMixPcmFormat(sampleRate, 2, AutoMixPcmEncoding.PCM_16BIT)
        assertTrue(processor.configure(format))
        processor.flush(1_263_000L)
        assertEquals(Long.MIN_VALUE, state.writtenContentMs())

        fun feed(frames: Int) {
            val buffer = ByteBuffer.allocateDirect(frames * 4).order(ByteOrder.nativeOrder())
            processor.queueInput(buffer)
            processor.getOutput().clear()
        }

        feed(4_800) // 100 ms at 48 kHz
        assertEquals(1_363L, state.writtenContentMs())
        feed(2_400) // 50 ms more
        assertEquals(1_413L, state.writtenContentMs())

        // A new stream restarts the cursor at its own offset (e.g. the transition's incoming start).
        processor.flush(8_940_000L)
        assertEquals(Long.MIN_VALUE, state.writtenContentMs())
        feed(4_800)
        assertEquals(9_040L, state.writtenContentMs())
    }

    @Test
    fun missingRemixParametersKeepTheDspGraphDefaults() {
        // DSPGraph.dspg (27.2.1) parameter defaults: DLdw 0 / DLdt 1 / DLfb 50 / DLlf 2500,
        // RXvw 1 / RXvt 1, RXfr 1 / RXfm 1 / RXff 0 / RXfd 0 / RXfc 0, RXgr 1 / RXgd 1,
        // RXpr 1 / RXpm 1, RVdw 0 / RVlf 1. A style that switches an effect on without automating
        // one of its parameters keeps that default. Style 19 (Dance - Any Key) turns the repeater
        // on without remixfx_repeater_mix, so the default of 1 (full loop mix) is what makes the
        // effect audible at all.
        val effects = AutoMixStyleEffects(
            durationSeconds = 10.0,
            outgoing = AutoMixLaneEffect(
                repeaterOn = LaneTrack(
                    "REMIX_FX", "remixfx_repeater_on",
                    listOf(AutomationPoint(0.0, 0.0), AutomationPoint(10.0, 1.0)),
                ),
            ),
            incoming = AutoMixLaneEffect(),
        )
        val end = autoMixEffectAt(1f, effects, effects.outgoing)!!
        assertTrue(end.repeaterOn)
        assertEquals(1f, end.repeaterMix, 1e-4f) // RXpm
        assertEquals(1f, end.repeaterRate, 1e-4f) // RXpr
        assertEquals(1f, end.reverbWet, 1e-4f) // RXvw
        assertEquals(1f, end.reverbSeconds, 1e-3f) // RXvt
        assertEquals(1f, end.reverbDry, 1e-4f) // RXvd
        assertEquals(0f, end.reverbSend, 1e-4f) // RXvs
        assertEquals(0f, end.delayDryWet, 1e-4f) // DLdw
        assertEquals(1f, end.delaySeconds, 1e-4f) // DLdt
        assertEquals(0.5f, end.delayFeedback, 1e-4f) // DLfb 50/100
        assertEquals(2500f, end.delayLowPassHz, 1e-3f) // DLlf
        assertEquals(1f, end.flangerMix, 1e-4f) // RXfm
        assertEquals(1f, end.flangerRate, 1e-4f) // RXfr
        assertEquals(0f, end.flangerDepth, 1e-4f) // RXfd
        assertEquals(0f, end.flangerFeedback, 1e-4f) // RXff
        assertEquals(0f, end.flangerCenter, 1e-4f) // RXfc
        assertEquals(1f, end.gaterDepth, 1e-4f) // RXgd
        assertEquals(1f, end.gaterRateHz, 1e-4f) // RXgr
        assertEquals(0.5f, end.gaterPulseWidth, 1e-4f) // RXgw
        assertEquals(1f, end.auxReverbSeconds, 1e-3f) // RVlf
        assertEquals(0f, end.auxReverbDryWet, 1e-4f) // RVdw
        assertEquals(0.5f, end.auxReverbHighDecay, 1e-4f) // RVhf
        assertEquals(0.008f, end.auxReverbMinDelay, 1e-5f) // RVmi
        assertEquals(0.05f, end.auxReverbMaxDelay, 1e-5f) // RVma
        assertEquals(1f, end.auxReverbRandomize, 1e-4f) // RVrr raw (boolean threshold in DSP)
        assertEquals(0f, end.auxReverbGainDb, 1e-4f) // RVga default 0.0 dB (TahoeDsp27 L366)
    }

    @Test
    fun auxReverbSamplerReadsTheEngineRvParameters() {
        // AutomationEffectParameter table (27.2.1): fx_reverb_* -> RVdw/RVlf/RVhf/RVmi/RVma/RVrr/
        // RVga. Styles 11/13/14/33/44 automate the high decay, min/max delay and randomization
        // separately from the low decay; the old sampler ignored all four and forced RVhf = 0.5*RVlf.
        fun track(name: String, start: Float, end: Float) =
            LaneTrack("AUX_REVERB", name, listOf(AutomationPoint(0.0, start.toDouble()), AutomationPoint(10.0, end.toDouble())))
        val effects = AutoMixStyleEffects(
            durationSeconds = 10.0,
            outgoing = AutoMixLaneEffect(
                auxReverbDryWet = track("fx_reverb_dry_wet", 0f, 100f),
                auxReverbSeconds = track("fx_reverb_low_frequency_decay_time", 0.001f, 5f),
                auxReverbHighDecaySeconds = track("fx_reverb_high_frequency_decay_time", 0.001f, 6f),
                auxReverbMinDelaySeconds = track("fx_reverb_min_delay_time", 0.008f, 0.01f),
                auxReverbMaxDelaySeconds = track("fx_reverb_max_delay_time", 0.106f, 0.03f),
                auxReverbRandomize = track("fx_reverb_randomize_reflections", 333f, 333f),
                auxReverbGainDb = track("fx_reverb_gain", 1f, 1f),
            ),
            incoming = AutoMixLaneEffect(),
        )

        val end = autoMixEffectAt(1f, effects, effects.outgoing)!!
        assertEquals(1f, end.auxReverbDryWet, 1e-4f) // RVdw 100/100
        assertEquals(5f, end.auxReverbSeconds, 1e-3f) // RVlf
        assertEquals(6f, end.auxReverbHighDecay, 1e-3f) // RVhf (not 0.5 * RVlf)
        assertEquals(0.01f, end.auxReverbMinDelay, 1e-4f) // RVmi
        assertEquals(0.03f, end.auxReverbMaxDelay, 1e-4f) // RVma
        assertEquals(333f, end.auxReverbRandomize, 1e-3f) // RVrr raw; >= 0.5 -> randomize true, seed1
        assertEquals(1f, end.auxReverbGainDb, 1e-4f) // RVga

        // A minimum delay above the default maximum keeps maximumDelay > minimumDelay (AUReverb2).
        val extreme = AutoMixStyleEffects(
            durationSeconds = 10.0,
            outgoing = AutoMixLaneEffect(
                auxReverbMinDelaySeconds = track("fx_reverb_min_delay_time", 0.9f, 0.9f),
            ),
            incoming = AutoMixLaneEffect(),
        )
        val guard = autoMixEffectAt(1f, extreme, extreme.outgoing)!!
        assertEquals(0.9f, guard.auxReverbMinDelay, 1e-3f)
        assertTrue(guard.auxReverbMaxDelay > guard.auxReverbMinDelay, "max delay " + guard.auxReverbMaxDelay)
    }

    @Test
    fun dryOnlyIsTransparentWhileWetIsMuted() {
        val dsp = AutoMixEffectDsp()
        dsp.configure(sampleRate, 1)
        dsp.apply(AutoMixEffectSettings(wetGain = 0f))

        for (index in 0 until 64) {
            val input = (index + 1) / 64f
            assertEquals(input, dsp.process(input, 0), 1e-6f)
        }
    }

    @Test
    fun wetPathEchoesAfterTheDelayTime() {
        val dsp = AutoMixEffectDsp()
        dsp.configure(sampleRate, 1)
        dsp.apply(
            AutoMixEffectSettings(
                dryGain = 0f,
                wetGain = 1f,
                sendGain = 1f,
                delayDryWet = 1f,
                delaySeconds = 0.01f,
                delayFeedback = 0f,
                delayLowPassHz = 20_000f,
            )
        )
        val output = FloatArray(2_000) { index -> dsp.process(if (index == 0) 1f else 0f, 0) }

        // 0.01 s at 48 kHz = 480 samples
        assertEquals(0f, output[0], 1e-6f)
        val firstEcho = output.indices.firstOrNull { kotlin.math.abs(output[it]) > 0.05f } ?: -1
        assertEquals(480, firstEcho, "first echo index, output[480]=" + output[480])
        assertTrue(output[firstEcho] > 0.5f, "echo amplitude " + output[firstEcho])
        // the one-pole low-pass leaves a short decay tail on the echo,
        assertTrue(output[483] < 0.01f)
    }

    @Test
    fun feedbackRepeatsTheEcho() {
        val dsp = AutoMixEffectDsp()
        dsp.configure(sampleRate, 1)
        dsp.apply(
            AutoMixEffectSettings(
                dryGain = 0f,
                wetGain = 1f,
                sendGain = 1f,
                delayDryWet = 1f,
                delaySeconds = 0.01f,
                delayFeedback = 0.5f,
                delayLowPassHz = 20_000f,
            )
        )
        val output = FloatArray(2_000) { index -> dsp.process(if (index == 0) 1f else 0f, 0) }

        assertTrue(output[480] > 0.5f)
        assertTrue(output[960] > 0.25f)
        assertTrue(output[960] < output[480])
    }

    @Test
    fun effectAtScalesTheStylePercentages() {
        val dry = LaneTrack("RECEIVE_MIXER", "fx_mixer_dry", listOf(AutomationPoint(0.0, 1.0), AutomationPoint(10.0, 0.0)))
        val wet = LaneTrack("RECEIVE_MIXER", "fx_mixer_wet", listOf(AutomationPoint(0.0, 0.0), AutomationPoint(10.0, 1.0)))
        val send = LaneTrack("SEND_MIXER", "send_mixer_gain", listOf(AutomationPoint(0.0, 0.5), AutomationPoint(10.0, 0.0)))
        val dryWet = LaneTrack("AUX_DELAY", "fx_delay_dry_wet", listOf(AutomationPoint(0.0, 0.0), AutomationPoint(10.0, 100.0)))
        val feedback = LaneTrack("AUX_DELAY", "fx_delay_feedback", listOf(AutomationPoint(0.0, 35.0), AutomationPoint(10.0, 35.0)))
        val delayTime = LaneTrack("AUX_DELAY", "fx_delay_delay_time", listOf(AutomationPoint(0.0, 0.25), AutomationPoint(10.0, 0.25)))
        val lowPass = LaneTrack("AUX_DELAY", "fx_delay_lp_cutoff_frequency", listOf(AutomationPoint(0.0, 3_000.0), AutomationPoint(10.0, 3_000.0)))
        val effects = AutoMixStyleEffects(
            durationSeconds = 10.0,
            outgoing = AutoMixLaneEffect(
                dryGain = dry,
                wetGain = wet,
                sendGain = send,
                delayDryWet = dryWet,
                delayTime = delayTime,
                delayFeedback = feedback,
                delayLowPassHz = lowPass,
            ),
            incoming = AutoMixLaneEffect(),
        )

        val start = autoMixEffectAt(0f, effects, effects.outgoing)!!
        assertEquals(1f, start.dryGain, 1e-4f)
        assertEquals(0f, start.wetGain, 1e-4f)
        assertEquals(0.5f, start.sendGain, 1e-4f)
        assertEquals(0f, start.delayDryWet, 1e-4f)
        assertEquals(0.35f, start.delayFeedback, 1e-4f)
        assertEquals(0.25f, start.delaySeconds, 1e-4f)
        assertEquals(3_000f, start.delayLowPassHz, 1e-2f)

        val end = autoMixEffectAt(1f, effects, effects.outgoing)!!
        assertEquals(0f, end.dryGain, 1e-4f)
        assertEquals(1f, end.wetGain, 1e-4f)
        assertEquals(0f, end.sendGain, 1e-4f)
        assertEquals(1f, end.delayDryWet, 1e-4f)

        assertNull(autoMixEffectAt(0.5f, effects, effects.incoming))
    }

    @Test
    fun reverbAddsATailThatDecays() {
        val dsp = AutoMixEffectDsp()
        dsp.configure(sampleRate, 1)
        dsp.apply(
            AutoMixEffectSettings(
                dryGain = 1f,
                wetGain = 0f,
                reverbOn = true,
                reverbSend = 1f,
                reverbDry = 0f,
                reverbWet = 1f,
                reverbSeconds = 2f,
            )
        )
        val output = FloatArray(24_000) { index -> dsp.process(if (index == 0) 1f else 0f, 0) }

        fun energy(from: Int, to: Int): Double {
            var sum = 0.0
            for (index in from until to) sum += output[index] * output[index].toDouble()
            return sum
        }

        // AUReverb2's shortest ring is 389 frames at 48 kHz (0.008 s catalogue minimum delay), so
        // nothing comes out before that (the old Schroeder reverb started at ~1.2k samples).
        assertTrue(energy(0, 300) < 1e-6)
        val early = energy(1_000, 6_000)
        assertTrue(early > 1e-4, "early tail energy " + early)
        val late = energy(18_000, 23_000)
        assertTrue(late > 0.0, "late " + late + " vs early " + early)
        assertTrue(late < early, "late " + late + " vs early " + early)
    }

    @Test
    fun reverbSendScalesTheReverbInput() {
        // remixfx_reverb_send fades the tail in: the reverb input is scaled by it (TahoeDsp27
        // L487-490), so a send of 0.25 yields a quarter of the full-send tail sample by sample.
        fun tail(send: Float): FloatArray {
            val dsp = AutoMixEffectDsp()
            dsp.configure(sampleRate, 1)
            dsp.apply(
                AutoMixEffectSettings(
                    dryGain = 1f,
                    wetGain = 0f,
                    reverbOn = true,
                    reverbSend = send,
                    reverbDry = 0f,
                    reverbWet = 1f,
                    reverbSeconds = 2f,
                )
            )
            return FloatArray(12_000) { index -> dsp.process(if (index == 0) 1f else 0f, 0) }
        }

        val full = tail(1f)
        val quarter = tail(0.25f)
        var energy = 0.0
        for (index in 400 until full.size) {
            assertEquals(full[index] * 0.25f, quarter[index], 1e-5f, "frame " + index)
            energy += full[index] * full[index].toDouble()
        }
        assertTrue(energy > 1e-4, "full-send reverb tail must not be silent")
    }

    @Test
    fun reverbSamplerReadsTheRemixReverbTracks() {
        val on = LaneTrack("REMIX_FX", "remixfx_reverb_on", listOf(AutomationPoint(0.0, 0.0), AutomationPoint(10.0, 1.0)))
        val send = LaneTrack("REMIX_FX", "remixfx_reverb_send", listOf(AutomationPoint(0.0, 0.0), AutomationPoint(10.0, 0.56)))
        val wet = LaneTrack("REMIX_FX", "remixfx_reverb_wet", listOf(AutomationPoint(0.0, 0.7), AutomationPoint(10.0, 0.7)))
        val time = LaneTrack("REMIX_FX", "remixfx_reverb_time", listOf(AutomationPoint(0.0, 6.0), AutomationPoint(10.0, 6.0)))
        val effects = AutoMixStyleEffects(
            durationSeconds = 10.0,
            outgoing = AutoMixLaneEffect(
                reverbOn = on,
                reverbSend = send,
                reverbWet = wet,
                reverbTime = time,
            ),
            incoming = AutoMixLaneEffect(),
        )

        val start = autoMixEffectAt(0f, effects, effects.outgoing)!!
        assertFalse(start.reverbOn)
        assertEquals(0f, start.reverbSend, 1e-4f)
        val end = autoMixEffectAt(1f, effects, effects.outgoing)!!
        assertTrue(end.reverbOn)
        assertEquals(0.56f, end.reverbSend, 1e-3f)
        assertEquals(0.7f, end.reverbWet, 1e-3f)
        assertEquals(6f, end.reverbSeconds, 1e-3f)
        // a track the style does not mention keeps the DSPGraph default (dry = 1)
        assertEquals(1f, end.reverbDry, 1e-3f)
    }

    @Test
    fun flangerMixesTheModulatedCopyWhenSwitchedOn() {
        val dsp = AutoMixEffectDsp()
        dsp.configure(sampleRate, 1)
        dsp.apply(
            AutoMixEffectSettings(
                flangerOn = true,
                flangerRate = 2f,
                flangerDepth = 0.5f,
                flangerCenter = 0.5f,
                flangerFeedback = 0f,
                flangerMix = 1f,
            )
        )
        var changed = 0
        for (index in 0 until 4_000) {
            val input = kotlin.math.sin(2.0 * Math.PI * 440.0 * index / sampleRate).toFloat()
            val output = dsp.process(input, 0)
            if (kotlin.math.abs(output - input) > 1e-3f) changed++
        }
        // the flanged copy is delayed/modulated, so a steady tone comes out different
        assertTrue(changed > 1_000, "changed samples " + changed)
    }

    @Test
    fun flangerFollowsTheSwitchAndMixTracks() {
        val on = LaneTrack("REMIX_FX", "remixfx_flanger_on", listOf(AutomationPoint(0.0, 0.0), AutomationPoint(10.0, 1.0)))
        val mix = LaneTrack("REMIX_FX", "remixfx_flanger_mix", listOf(AutomationPoint(0.0, 0.0), AutomationPoint(10.0, 0.45)))
        val rate = LaneTrack("REMIX_FX", "remixfx_flanger_rate", listOf(AutomationPoint(0.0, 2.0), AutomationPoint(10.0, 2.0)))
        val effects = AutoMixStyleEffects(
            durationSeconds = 10.0,
            outgoing = AutoMixLaneEffect(
                flangerOn = on,
                flangerRate = rate,
                flangerMix = mix,
            ),
            incoming = AutoMixLaneEffect(),
        )

        assertFalse(autoMixEffectAt(0f, effects, effects.outgoing)!!.flangerOn)
        val end = autoMixEffectAt(1f, effects, effects.outgoing)!!
        assertTrue(end.flangerOn)
        assertEquals(0.45f, end.flangerMix, 1e-3f)
        assertEquals(2f, end.flangerRate, 1e-3f)
        // DSPGraph default for the flanger centre (RXfc) is 0.0, not the old hand-written 0.5.
        assertEquals(0f, end.flangerCenter, 1e-3f)
    }

    @Test
    fun gaterChopsTheSignalByItsDepth() {
        val dsp = AutoMixEffectDsp()
        dsp.configure(sampleRate, 1)
        dsp.apply(AutoMixEffectSettings(gaterOn = true, gaterRateHz = 5f, gaterDepth = 1f))

        var minimum = Float.MAX_VALUE
        var maximum = -Float.MAX_VALUE
        for (index in 0 until sampleRate) {
            val output = dsp.process(1f, 0)
            minimum = minOf(minimum, output)
            maximum = maxOf(maximum, output)
        }
        assertEquals(1f, maximum, 0.05f, "max gate level")
        assertTrue(minimum < 0.2f, "min gate level " + minimum)
    }

    @Test
    fun repeaterLoopsTheCapturedBeat() {
        val dsp = AutoMixEffectDsp()
        dsp.configure(sampleRate, 1)
        // remixfx_repeater_rate is an index into REPEATER_BEATS (8,4,2,1,0.5,...): rate 3 loops
        // one beat = 0.5 s = 24 000 samples at 120 bpm (the native table, TahoeDsp27.updateRepeater).
        dsp.apply(
            AutoMixEffectSettings(
                repeaterOn = true,
                repeaterRate = 3f,
                repeaterMix = 1f,
                beatsPerMinute = 120f,
            )
        )
        val output = FloatArray(26_000) { index -> dsp.process(if (index == 0) 1f else 0f, 0) }

        assertEquals(1f, output[0], 1e-4f)
        assertEquals(0f, output[100], 1e-4f)
        // the captured beat comes back one loop later instead of the silence
        assertEquals(1f, output[24_000], 1e-4f)
        assertEquals(0f, output[24_001], 1e-4f)
    }

    @Test
    fun repeaterMixBlendsTheLoopWithTheLiveSignal() {
        val dsp = AutoMixEffectDsp()
        dsp.configure(sampleRate, 1)
        dsp.apply(
            AutoMixEffectSettings(
                repeaterOn = true,
                repeaterRate = 4f,
                repeaterMix = 0.5f,
                beatsPerMinute = 120f,
            )
        )
        // rate 4 -> 0.5 beats = 12 000 samples; the dry/wet pair is equal-power:
        // dry = cos(mix*pi/2), wet = sin(mix*pi/2), smoothed over 2 ms (TahoeDsp27)
        val output = FloatArray(13_500) { index ->
            val input = if (index == 0) 1f else 0.4f
            dsp.process(input, 0)
        }
        val dry = kotlin.math.cos(kotlin.math.PI / 4.0).toFloat()
        val wet = kotlin.math.sin(kotlin.math.PI / 4.0).toFloat()
        // loop position 0 holds the captured 1.0, the rest 0.4; the smoothing has settled by then
        assertEquals(0.4f * dry + 1f * wet, output[12_000], 5e-3f)
        assertEquals(0.4f * dry + 0.4f * wet, output[12_100], 5e-3f)
    }

    @Test
    fun repeaterLoopLengthComesFromTheBeatTable() {
        fun sampleAt(rate: Float, index: Int): Float {
            val dsp = AutoMixEffectDsp()
            dsp.configure(sampleRate, 1)
            dsp.apply(
                AutoMixEffectSettings(
                    repeaterOn = true,
                    repeaterRate = rate,
                    repeaterMix = 1f,
                    beatsPerMinute = 120f,
                )
            )
            var value = 0f
            for (frame in 0..index) value = dsp.process(if (frame == 0) 1f else 0f, 0)
            return value
        }
        // 120 bpm: 1 beat = 24 000 frames. rate 5 -> 0.25 beats = 6 000, rate 4 -> 0.5 beats = 12 000
        assertEquals(1f, sampleAt(5f, 6_000), 1e-4f)
        assertEquals(0f, sampleAt(4f, 6_000), 1e-4f)
        assertEquals(1f, sampleAt(4f, 12_000), 1e-4f)
    }

    @Test
    fun gaterRateIsABeatSyncedLfoIndex() {
        fun minimum(rate: Float, frames: Int): Float {
            val dsp = AutoMixEffectDsp()
            dsp.configure(sampleRate, 1)
            dsp.apply(
                AutoMixEffectSettings(
                    gaterOn = true,
                    gaterRateHz = rate,
                    gaterDepth = 1f,
                    gaterPulseWidth = 0.5f,
                    beatsPerMinute = 120f,
                )
            )
            var min = Float.MAX_VALUE
            for (frame in 0 until frames) min = minOf(min, dsp.process(1f, 0))
            return min
        }
        // index 7 -> LFO_BEATS[7] = 1 beat = 0.5 s at 120 bpm: one full gate cycle in 24 000 frames
        assertTrue(minimum(7f, 24_000) < 0.05f, "index 7 closes")
        // index 0 -> 64 beats = 32 s: the sine only reaches ~0.1 in 24 000 frames, so the gate
        // (pw 0.5 -> lower -0.1, upper 0.1) stays open above 0.5
        assertTrue(minimum(0f, 24_000) > 0.45f, "index 0 stays open")
    }

    @Test
    fun gaterAndRepeaterSamplerReadsTheirTracks() {
        val gaterOn = LaneTrack("REMIX_FX", "remixfx_gater_on", listOf(AutomationPoint(0.0, 0.0), AutomationPoint(10.0, 1.0)))
        val gaterRate = LaneTrack("REMIX_FX", "remixfx_gater_rate", listOf(AutomationPoint(0.0, 7.0), AutomationPoint(10.0, 7.0)))
        val gaterDepth = LaneTrack("REMIX_FX", "remixfx_gater_depth", listOf(AutomationPoint(0.0, 0.0), AutomationPoint(10.0, 1.0)))
        val repeaterOn = LaneTrack("REMIX_FX", "remixfx_repeater_on", listOf(AutomationPoint(0.0, 0.0), AutomationPoint(10.0, 1.0)))
        val repeaterRate = LaneTrack("REMIX_FX", "remixfx_repeater_rate", listOf(AutomationPoint(0.0, 2.0), AutomationPoint(10.0, 2.0)))
        val repeaterMix = LaneTrack("REMIX_FX", "remixfx_repeater_mix", listOf(AutomationPoint(0.0, 0.0), AutomationPoint(10.0, 1.0)))
        val effects = AutoMixStyleEffects(
            durationSeconds = 10.0,
            outgoing = AutoMixLaneEffect(
                gaterOn = gaterOn,
                gaterRate = gaterRate,
                gaterDepth = gaterDepth,
                repeaterOn = repeaterOn,
                repeaterRate = repeaterRate,
                repeaterMix = repeaterMix,
            ),
            incoming = AutoMixLaneEffect(),
        )
        val start = autoMixEffectAt(0f, effects, effects.outgoing)!!
        assertFalse(start.gaterOn)
        assertFalse(start.repeaterOn)
        val end = autoMixEffectAt(1f, effects, effects.outgoing)!!
        assertTrue(end.gaterOn)
        assertEquals(7f, end.gaterRateHz, 1e-3f)
        assertEquals(1f, end.gaterDepth, 1e-3f)
        assertTrue(end.repeaterOn)
        assertEquals(2f, end.repeaterRate, 1e-3f)
        assertEquals(1f, end.repeaterMix, 1e-3f)
        assertEquals(120f, end.beatsPerMinute, 1e-3f)
    }

    @Test
    fun auxReverbTailsInTheWetBranch() {
        val dsp = AutoMixEffectDsp()
        dsp.configure(sampleRate, 1)
        dsp.apply(
            AutoMixEffectSettings(
                dryGain = 0f,
                wetGain = 1f,
                sendGain = 1f,
                delayDryWet = 0f,
                auxReverbDryWet = 1f,
                auxReverbSeconds = 2f,
            )
        )
        val output = FloatArray(20_000) { index -> dsp.process(if (index == 0) 1f else 0f, 0) }

        // TahoeDsp27 L528-537 wet-only AUX branch: AUReverb2 output (wetPercent 100 -> wet only,
        // which is 0 on the first frame) -> HP2 10Hz/LP2 22kHz -> wetGain; the main dry path is
        // not added here. The tail arrives after the shortest ring (389 frames at 48 kHz).
        assertEquals(0f, output[0], 1e-4f)
        var energy = 0.0
        for (index in 1_200 until 6_000) energy += output[index] * output[index].toDouble()
        assertTrue(energy > 1e-4, "aux reverb wet energy " + energy)
    }

    @Test
    fun auxReverbDryWetZeroStillAppliesTheWetBranchHp2Lp2() {
        // TahoeDsp27 L334/L528-537: the wet branch always runs HP2 10 Hz -> LP2 22 kHz before
        // fx_mixer_wet. At fx_reverb_dry_wet = 0 AUReverb2 is a passthrough (out = send), so the
        // output is exactly the HP2/LP2-filtered send/delay signal, with no reverb tail added.
        val dsp = AutoMixEffectDsp()
        dsp.configure(sampleRate, 1)
        dsp.apply(
            AutoMixEffectSettings(
                wetBranchEnabled = true,
                dryGain = 0f,
                wetGain = 1f,
                sendGain = 1f,
                delayDryWet = 0f,
                auxReverbDryWet = 0f,
                auxReverbSeconds = 2f,
            )
        )
        val output = FloatArray(20_000) { index -> dsp.process(if (index == 0) 1f else 0f, 0) }

        val hp = AutoMixStyle8Filter.Section(
            AutoMixStyle8Filter.coefficients(
                AutoMixFilterKind.HIGHPASS, 10f, 0f, sampleRate.toDouble(),
            ),
        )
        val lp = AutoMixStyle8Filter.Section(
            AutoMixStyle8Filter.coefficients(
                AutoMixFilterKind.LOWPASS, 22000f, 0f, sampleRate.toDouble(),
            ),
        )
        val frame = FloatArray(1)
        for (index in output.indices) {
            frame[0] = if (index == 0) 1f else 0f
            hp.processInPlace(frame, 1)
            lp.processInPlace(frame, 1)
            assertEquals(frame[0], output[index], 1e-6f, "HP2/LP2 wet branch frame " + index)
        }
    }

    @Test
    fun auxReverbSamplerScalesTheDryWetPercentage() {
        val dryWet = LaneTrack("AUX_REVERB", "fx_reverb_dry_wet", listOf(AutomationPoint(0.0, 0.0), AutomationPoint(10.0, 100.0)))
        val seconds = LaneTrack("AUX_REVERB", "fx_reverb_low_frequency_decay_time", listOf(AutomationPoint(0.0, 1.5), AutomationPoint(10.0, 4.0)))
        val effects = AutoMixStyleEffects(
            durationSeconds = 10.0,
            outgoing = AutoMixLaneEffect(auxReverbDryWet = dryWet, auxReverbSeconds = seconds),
            incoming = AutoMixLaneEffect(),
        )

        val start = autoMixEffectAt(0f, effects, effects.outgoing)!!
        assertEquals(0f, start.auxReverbDryWet, 1e-4f)
        assertEquals(1.5f, start.auxReverbSeconds, 1e-3f)
        val end = autoMixEffectAt(1f, effects, effects.outgoing)!!
        assertEquals(1f, end.auxReverbDryWet, 1e-4f)
        assertEquals(4f, end.auxReverbSeconds, 1e-3f)
    }

    @Test
    fun inputGainMutesTheInputButLeavesTheDelayTail() {
        fun outputWith(gainAt: (Int) -> Float): FloatArray {
            val dsp = AutoMixEffectDsp()
            dsp.configure(sampleRate, 1)
            val base = AutoMixEffectSettings(
                dryGain = 0f, wetGain = 1f, sendGain = 1f, delayDryWet = 1f,
                delaySeconds = 0.01f, delayFeedback = 0.5f, delayLowPassHz = 20_000f,
            )
            dsp.apply(base.copy(inputGain = gainAt(0)))
            return FloatArray(1_500) { index ->
                if (index > 0 && gainAt(index) != gainAt(index - 1)) {
                    dsp.apply(base.copy(inputGain = gainAt(index)))
                }
                dsp.process(if (index == 0) 1f else 0f, 0)
            }
        }
        // Style 16 drops player_gain to 0 after a quarter of the transition: the input is muted
        // but the delay was already fed, so its echo still comes out (out_gain is the deck master).
        val dropped = outputWith { if (it < 100) 1f else 0f }
        assertTrue(dropped[480] > 0.5f, "echo after the input gain dropped: " + dropped[480])
        assertTrue(dropped[960] > 0.2f, "second echo: " + dropped[960])
        // muted from the start: nothing enters the delay at all
        val muted = outputWith { 0f }
        assertTrue(kotlin.math.abs(muted[480]) < 1e-6f, "muted input: " + muted[480])
    }

    @Test
    fun lfoPhaseSyncRestartsTheGaterAndFlangerPhase() {
        val dsp = AutoMixEffectDsp()
        dsp.configure(sampleRate, 1)
        val settings = AutoMixEffectSettings(
            gaterOn = true, gaterRateHz = 7f, gaterDepth = 1f, gaterPulseWidth = 0.5f,
            beatsPerMinute = 120f, lfoPhaseSync = false,
        )
        dsp.apply(settings)
        // run into the closed part of the gate (sin(phase) < -0.1 -> gain 0)
        var closedAt = -1
        for (index in 0 until 24_000) {
            if (dsp.process(1f, 0) < 0.01f) { closedAt = index; break }
        }
        assertTrue(closedAt > 100, "gater closed at " + closedAt)
        // the sync flag rises: both LFO phases restart at 0 -> sin(0) = 0 -> open = 0.5 -> gain 0.5
        dsp.apply(settings.copy(lfoPhaseSync = true))
        assertEquals(0.5f, dsp.process(1f, 0), 0.02f)
        // the reset happens on the edge only: the gate keeps advancing and closes again
        var closedAfterSync = -1
        for (index in 0 until 24_000) {
            if (dsp.process(1f, 0) < 0.01f) { closedAfterSync = index; break }
        }
        assertTrue(closedAfterSync > 100, "gate closes again after the sync: " + closedAfterSync)
    }

    @Test
    fun inputGainAndLfoPhaseSyncAreSampledFromTheLane() {
        val player = LaneTrack("INPUT_GAIN", "player_gain", listOf(AutomationPoint(0.0, 1.0), AutomationPoint(10.0, 0.0)))
        val sync = LaneTrack("REMIX_FX", "remixfx_lfo_phase_sync", listOf(AutomationPoint(0.0, 0.0), AutomationPoint(10.0, 1.0)))
        val effects = AutoMixStyleEffects(
            durationSeconds = 10.0,
            outgoing = AutoMixLaneEffect(playerGain = player, lfoPhaseSync = sync),
            incoming = AutoMixLaneEffect(),
        )
        val start = autoMixEffectAt(0f, effects, effects.outgoing)!!
        assertEquals(1f, start.inputGain, 1e-4f)
        assertFalse(start.lfoPhaseSync)
        val end = autoMixEffectAt(1f, effects, effects.outgoing)!!
        assertEquals(0f, end.inputGain, 1e-4f)
        assertTrue(end.lfoPhaseSync)
        // default settings keep a unity input gain and no sync
        assertEquals(1f, AutoMixEffectSettings().inputGain, 0f)
        assertFalse(AutoMixEffectSettings().lfoPhaseSync)
    }

    @Test
    fun gaterNoiseLayerFollowsTheTahoeFormula() {
        fun nextNoise(seed: Int): Pair<Int, Float> {
            var x = seed
            x = x xor (x shl 13)
            x = x xor (x ushr 17)
            x = x xor (x shl 5)
            return x to (x shr 8) * (1.0f / 8388608.0f)
        }
        val (_, first) = nextNoise(0x13579BDF)
        val dsp = AutoMixEffectDsp()
        dsp.configure(sampleRate, 1)
        dsp.apply(
            AutoMixEffectSettings(
                gaterOn = true, gaterRateHz = 7f, gaterDepth = 1f, gaterPulseWidth = 0.5f,
                gaterNoiseLevel = 1f, gaterNoiseCutoff = 1f, beatsPerMinute = 120f,
            )
        )
        // noiseGain = 10^(3*(1*1-1)) = 1; at phase 0 the gate is half open (gain 0.5) and the
        // low-pass with cutoff 1 passes the first xorshift sample unchanged.
        val output = FloatArray(64) { dsp.process(0f, 0) }
        assertEquals(0.5f * first, output[0], 1e-5f)
        for (value in output) assertTrue(kotlin.math.abs(value) < 2f, "noise runaway " + value)

        // noiseLevel 0 -> no noise layer at all, a silent input stays silent
        val quiet = AutoMixEffectDsp()
        quiet.configure(sampleRate, 1)
        quiet.apply(
            AutoMixEffectSettings(
                gaterOn = true, gaterRateHz = 7f, gaterDepth = 1f, gaterNoiseLevel = 0f,
                gaterNoiseCutoff = 0f, beatsPerMinute = 120f,
            )
        )
        assertTrue(kotlin.math.abs(quiet.process(0f, 0)) < 1e-6f)
    }

    @Test
    fun gaterNoiseParametersAreSampledFromTheLane() {
        val level = LaneTrack("REMIX_FX", "remixfx_gater_noise_level", listOf(AutomationPoint(0.0, 0.0), AutomationPoint(10.0, 1.0)))
        val cutoff = LaneTrack("REMIX_FX", "remixfx_gater_noise_cutoff", listOf(AutomationPoint(0.0, 0.0), AutomationPoint(10.0, 0.5)))
        val effects = AutoMixStyleEffects(
            durationSeconds = 10.0,
            outgoing = AutoMixLaneEffect(gaterNoiseLevel = level, gaterNoiseCutoff = cutoff),
            incoming = AutoMixLaneEffect(),
        )
        val start = autoMixEffectAt(0f, effects, effects.outgoing)!!
        assertEquals(0f, start.gaterNoiseLevel, 1e-4f)
        assertEquals(0f, start.gaterNoiseCutoff, 1e-4f)
        val end = autoMixEffectAt(1f, effects, effects.outgoing)!!
        assertEquals(1f, end.gaterNoiseLevel, 1e-4f)
        assertEquals(0.5f, end.gaterNoiseCutoff, 1e-4f)
        // a lane that never mentions them uses the native eval fallback 0.5 for both
        val fallback = AutoMixLaneEffect(gaterOn = level)
        val sampled = autoMixEffectAt(0.5f, AutoMixStyleEffects(10.0, fallback, AutoMixLaneEffect()), fallback)!!
        assertEquals(0.5f, sampled.gaterNoiseLevel, 1e-4f)
        assertEquals(0.5f, sampled.gaterNoiseCutoff, 1e-4f)
    }

    // --- task-38: the lane filters now sit at their native nodes inside AutoMixEffectDsp ---

    @Test
    fun remixFiltersRunAfterTheRepeater() {
        // TahoeDsp27.processSubBlock L395-435: the repeater captures/plays back ahead of FilterA/B
        // (pre-FX). An impulse looped one beat later must come back with the same first filtered
        // sample as the direct path; with the old pre-repeater filter it was filtered twice and
        // came back as b0*b0.
        val dsp = AutoMixEffectDsp()
        dsp.configure(sampleRate, 1)
        dsp.apply(
            AutoMixEffectSettings(
                repeaterOn = true,
                repeaterRate = 4f, // REPEATER_BEATS[4] = 0.5 beat = 12 000 frames at 120 bpm
                repeaterMix = 1f,
                beatsPerMinute = 120f,
            )
        )
        dsp.applyFilters(AutoMixFilterSettings(remixFilterAHz = 1_000f, remixFilterAType = 0))
        val loopFrames = 12_000
        val output = FloatArray(loopFrames + 200) { index -> dsp.process(if (index == 0) 1f else 0f, 0) }
        val b0 = AutoMixBiquadCoefficients.remix(false, 1_000.0, 0.0, sampleRate).b0
        assertEquals(b0, output[0], 1e-6f, "first filtered impulse")
        assertEquals(b0, output[loopFrames], 1e-5f, "loop replay filtered once")
        assertTrue(kotlin.math.abs(output[loopFrames] - b0 * b0) > 1e-3f, "pre-repeater filtering would replay b0*b0, got " + output[loopFrames])
    }

    @Test
    fun remixFiltersRunBeforeTheGater() {
        // AURemixFX: Filter A/B run ahead of the gater (TahoeDsp27 L428-451). The reference feeds
        // the filtered impulse into a gater-only DSP; a filter placed after the gater would not
        // match (the gate is time-varying, so the two orders do not commute).
        val gaterSettings = AutoMixEffectSettings(
            gaterOn = true,
            gaterRateHz = 15f, // REMIX_LFO_BEATS[15] = 0.0625 beat -> 1 500 frames at 120 bpm
            gaterDepth = 1f,
            gaterPulseWidth = 0.5f,
            beatsPerMinute = 120f,
        )
        val combined = AutoMixEffectDsp()
        combined.configure(sampleRate, 1)
        combined.apply(gaterSettings)
        combined.applyFilters(AutoMixFilterSettings(remixFilterAHz = 1_000f, remixFilterAType = 0))
        val gaterOnly = AutoMixEffectDsp()
        gaterOnly.configure(sampleRate, 1)
        gaterOnly.apply(gaterSettings)
        val coefficients = AutoMixBiquadCoefficients.remix(false, 1_000.0, 0.0, sampleRate)
        val filter = AutoMixBiquadState()
        for (index in 0 until 2_000) {
            val input = if (index == 0) 1f else 0f
            val filtered = filter.process(input, coefficients)
            assertEquals(gaterOnly.process(filtered, 0), combined.process(input, 0), 1e-5f, "frame $index")
        }
    }

    @Test
    fun mainFiltersRunAfterTheRemixSection() {
        // The main AUHP1/AULP1 sit after the whole AURemixFX section (TahoeDsp27 L494-510), so the
        // main low-pass filters the gated signal, not the gater's input.
        val gaterSettings = AutoMixEffectSettings(
            gaterOn = true,
            gaterRateHz = 15f,
            gaterDepth = 1f,
            gaterPulseWidth = 0.5f,
            beatsPerMinute = 120f,
        )
        val combined = AutoMixEffectDsp()
        combined.configure(sampleRate, 1)
        combined.apply(gaterSettings)
        combined.applyFilters(AutoMixFilterSettings(lowPassHz = 1_000f))
        val gaterOnly = AutoMixEffectDsp()
        gaterOnly.configure(sampleRate, 1)
        gaterOnly.apply(gaterSettings)
        val coefficients = AutoMixBiquadCoefficients.lowPass(1_000.0, 0.0, sampleRate)
        val filter = AutoMixBiquadState()
        for (index in 0 until 2_000) {
            val input = if (index == 0) 1f else 0f
            val gated = gaterOnly.process(input, 0)
            assertEquals(filter.process(gated, coefficients), combined.process(input, 0), 1e-5f, "frame $index")
        }
    }

    @Test
    fun effectProcessorAppliesTheFilterStateAtTheRemixNodes() {
        // The processor takes the same AutoMixFilterState the controller writes and drives the
        // filter pair from inside the effect chain (MusicService no longer inserts
        // AutoMixFilterProcessor). Repeater + remix LP verifies the state is picked up and that the
        // loop is filtered once, after the repeater.
        val effectState = AutoMixEffectState()
        val filterState = AutoMixFilterState()
        effectState.apply(
            AutoMixEffectSettings(
                repeaterOn = true,
                repeaterRate = 4f,
                repeaterMix = 1f,
                beatsPerMinute = 120f,
            )
        )
        filterState.apply(AutoMixFilterSettings(remixFilterAHz = 1_000f, remixFilterAType = 0))
        val processor = AutoMixEffectEngine(effectState, filterState)
        processor.configure(AutoMixPcmFormat(sampleRate, 1, AutoMixPcmEncoding.PCM_FLOAT))
        val frames = 12_200
        val input = ByteBuffer.allocateDirect(frames * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
        input.putFloat(1f)
        for (index in 1 until frames) input.putFloat(0f)
        input.flip()
        processor.queueInput(input)
        val output = processor.getOutput().order(ByteOrder.nativeOrder())
        val b0 = AutoMixBiquadCoefficients.remix(false, 1_000.0, 0.0, sampleRate).b0
        assertEquals(b0, output.float, 1e-6f, "direct filtered sample")
        var loopSample = Float.NaN
        for (index in 1 until frames) {
            val value = output.float
            if (index == 12_000) loopSample = value
        }
        assertEquals(b0, loopSample, 1e-5f, "loop replay filtered once")
        processor.reset()
    }

    // --- task-40: remix TapeDelay and AUFilter peak EQ (unreachable in the 27.2.1 style catalog) ---

    @Test
    fun tapeDelayAndPeakEqAreSampledFromTheLane() {
        val delayOn = LaneTrack("REMIX_FX", "remixfx_delay_on", listOf(AutomationPoint(0.0, 0.0), AutomationPoint(10.0, 1.0)))
        val delayRate = LaneTrack("REMIX_FX", "remixfx_delay_rate", listOf(AutomationPoint(0.0, 10.0), AutomationPoint(10.0, 23.0)))
        val delayFeedback = LaneTrack("REMIX_FX", "remixfx_delay_feedback", listOf(AutomationPoint(0.0, 0.0), AutomationPoint(10.0, 1.0)))
        val delayLevel = LaneTrack("REMIX_FX", "remixfx_delay_level", listOf(AutomationPoint(0.0, 0.0), AutomationPoint(10.0, 0.8)))
        val peakHz = LaneTrack("FILTER", "Fcf1", listOf(AutomationPoint(0.0, 2_500.0), AutomationPoint(10.0, 1_000.0)))
        val peakGain = LaneTrack("FILTER", "Fcg1", listOf(AutomationPoint(0.0, 0.0), AutomationPoint(10.0, 6.0)))
        val peakBandwidth = LaneTrack("FILTER", "Fbw1", listOf(AutomationPoint(0.0, 2.0), AutomationPoint(10.0, 1.0)))
        val lane = AutoMixLaneEffect(
            tapeDelayOn = delayOn,
            tapeDelayRate = delayRate,
            tapeDelayFeedback = delayFeedback,
            tapeDelayLevel = delayLevel,
            peakEqHz = peakHz,
            peakEqGainDb = peakGain,
            peakEqBandwidthOctaves = peakBandwidth,
        )
        val effects = AutoMixStyleEffects(10.0, lane, AutoMixLaneEffect())

        val start = autoMixEffectAt(0f, effects, lane)!!
        assertFalse(start.tapeDelayOn)
        assertEquals(10f, start.tapeDelayRate, 1e-3f)
        assertEquals(0f, start.tapeDelayFeedback, 1e-4f)
        assertEquals(0f, start.tapeDelayLevel, 1e-4f)
        assertEquals(2_500f, start.peakEqHz, 1e-2f)
        assertEquals(0f, start.peakEqGainDb, 1e-4f)
        assertEquals(2f, start.peakEqBandwidthOctaves, 1e-4f)

        val end = autoMixEffectAt(1f, effects, lane)!!
        assertTrue(end.tapeDelayOn)
        assertEquals(23f, end.tapeDelayRate, 1e-3f)
        // TahoeDsp27 L324 clamps remixfx_delay_feedback to 0.90 (a style value above it saturates).
        assertEquals(0.90f, end.tapeDelayFeedback, 1e-4f)
        assertEquals(0.8f, end.tapeDelayLevel, 1e-4f)
        assertEquals(1_000f, end.peakEqHz, 1e-2f)
        assertEquals(6f, end.peakEqGainDb, 1e-4f)
        assertEquals(1f, end.peakEqBandwidthOctaves, 1e-4f)

        // DSPGraph defaults: delay off at rate index 10, 0 feedback/level; peak EQ 2500 Hz / 0 dB / 2 oct
        val defaults = AutoMixEffectSettings()
        assertFalse(defaults.tapeDelayOn)
        assertEquals(10f, defaults.tapeDelayRate, 0f)
        assertEquals(0f, defaults.tapeDelayFeedback, 0f)
        assertEquals(0f, defaults.tapeDelayLevel, 0f)
        assertEquals(2_500f, defaults.peakEqHz, 0f)
        assertEquals(0f, defaults.peakEqGainDb, 0f)
        assertEquals(2f, defaults.peakEqBandwidthOctaves, 0f)
    }

    @Test
    fun tapeDelayReplaysAtTheDivisorTime() {
        // remixfx_delay_rate 10 -> TAPE_DELAY_DIVISORS[10] = 32/3 -> 4/(32/3) = 3/8 beat;
        // 120 bpm -> 0.1875 s = 9000 frames at 48 kHz. Level 1 makes the wet tap sqrt(2) * the
        // delayed sample (TahoeDsp27 L482) and feedback 0 keeps it a single echo.
        val dsp = AutoMixEffectDsp()
        dsp.configure(sampleRate, 1)
        dsp.apply(AutoMixEffectSettings(tapeDelayOn = true, tapeDelayLevel = 1f, beatsPerMinute = 120f))
        val delayFrames = 9_000
        val output = FloatArray(delayFrames + 100) { index -> dsp.process(if (index == 0) 1f else 0f, 0) }
        assertEquals(1f, output[0], 1e-6f, "dry impulse")
        assertEquals(0f, output[delayFrames - 1], 1e-6f, "nothing before the tap")
        assertEquals(1.4142135f, output[delayFrames], 1e-4f, "wet tap one delay later")
    }

    @Test
    fun tapeDelayFeedbackIsDampedAtEightKilohertz() {
        // TahoeDsp27 L476-479: the feedback path is one-pole LP at min(8 kHz, 0.45 sr). The spec's
        // Core27Check.verifyRemixFilterType2AndTapeDelayDamping compares 400 Hz and 14 kHz tail
        // energies at rate 9 (0.5 beat = 12000 frames at 120 bpm), feedback 0.7, level 0.5 and
        // requires low > 1.8 * high.
        fun tailEnergy(freq: Double): Double {
            val dsp = AutoMixEffectDsp()
            dsp.configure(sampleRate, 1)
            dsp.apply(
                AutoMixEffectSettings(
                    tapeDelayOn = true,
                    tapeDelayRate = 9f,
                    tapeDelayFeedback = 0.7f,
                    tapeDelayLevel = 0.5f,
                    beatsPerMinute = 120f,
                )
            )
            val frames = sampleRate
            var energy = 0.0
            for (index in 0 until frames) {
                val input = if (index < sampleRate / 4) {
                    (0.25 * sin(2.0 * PI * freq * index / sampleRate)).toFloat()
                } else {
                    0f
                }
                val output = dsp.process(input, 0)
                if (index >= sampleRate / 2) energy += output * output.toDouble()
            }
            return energy
        }
        val low = tailEnergy(400.0)
        val high = tailEnergy(14_000.0)
        assertTrue(low > high * 1.8, "8 kHz damping: low=" + low + " high=" + high)
    }

    @Test
    fun tapeDelayRunsAfterTheFlanger() {
        // The tape delay is inside AURemixFX after the flanger (TahoeDsp27 L453-485), so it must
        // receive the flanged signal: delay(flanger(x)), not flanger(delay(x)).
        val flangerSettings = AutoMixEffectSettings(
            flangerOn = true,
            flangerRate = 2f,
            flangerDepth = 0.5f,
            flangerCenter = 0.5f,
            flangerFeedback = 0.3f,
            flangerMix = 0.6f,
        )
        val delaySettings = AutoMixEffectSettings(
            tapeDelayOn = true,
            tapeDelayLevel = 1f,
            tapeDelayFeedback = 0.5f,
            beatsPerMinute = 120f,
        )
        val combined = AutoMixEffectDsp()
        combined.configure(sampleRate, 1)
        combined.apply(
            flangerSettings.copy(
                tapeDelayOn = true,
                tapeDelayLevel = 1f,
                tapeDelayFeedback = 0.5f,
                beatsPerMinute = 120f,
            )
        )
        val flangerOnly = AutoMixEffectDsp()
        flangerOnly.configure(sampleRate, 1)
        flangerOnly.apply(flangerSettings)
        val delayOnly = AutoMixEffectDsp()
        delayOnly.configure(sampleRate, 1)
        delayOnly.apply(delaySettings)
        for (index in 0 until 3_000) {
            val input = if (index == 0) 1f else 0f
            val expected = delayOnly.process(flangerOnly.process(input, 0), 0)
            assertEquals(expected, combined.process(input, 0), 1e-5f, "frame $index")
        }
    }

    @Test
    fun tapeDelayRunsBeforeTheRemixReverb() {
        // TahoeDsp27 L472-491: the TapeDelay is before the remix AUReverb2, so the reference is
        // reverb(delay(x)); a delay after the reverb would not match.
        val delaySettings = AutoMixEffectSettings(
            tapeDelayOn = true,
            tapeDelayLevel = 1f,
            tapeDelayFeedback = 0.5f,
            beatsPerMinute = 120f,
        )
        val reverbSettings = AutoMixEffectSettings(
            reverbOn = true,
            reverbSend = 1f,
            reverbDry = 0f,
            reverbWet = 1f,
            reverbSeconds = 2f,
        )
        val combined = AutoMixEffectDsp()
        combined.configure(sampleRate, 1)
        combined.apply(
            delaySettings.copy(
                reverbOn = true,
                reverbSend = 1f,
                reverbDry = 0f,
                reverbWet = 1f,
                reverbSeconds = 2f,
            )
        )
        val delayOnly = AutoMixEffectDsp()
        delayOnly.configure(sampleRate, 1)
        delayOnly.apply(delaySettings)
        val reverbOnly = AutoMixEffectDsp()
        reverbOnly.configure(sampleRate, 1)
        reverbOnly.apply(reverbSettings)
        for (index in 0 until 3_000) {
            val input = if (index == 0) 1f else 0f
            val expected = reverbOnly.process(delayOnly.process(input, 0), 0)
            assertEquals(expected, combined.process(input, 0), 1e-5f, "frame $index")
        }
    }

    @Test
    fun peakEqBoostsAtFcf1ByFcg1Db() {
        // AUFilter (TahoeDsp27 L239-244 / Biquad.configurePeak L694-704; Core27Check): Fcf1
        // 1000 Hz, Fcg1 6 dB, Fbw1 2 octaves -> ~2.0x at 1 kHz and ~flat at 100 Hz; 0 dB is the
        // identity.
        fun gainAt(frequency: Double, settings: AutoMixEffectSettings): Double {
            val dsp = AutoMixEffectDsp()
            dsp.configure(sampleRate, 1)
            dsp.apply(settings)
            val frames = sampleRate / 5
            var inputEnergy = 0.0
            var outputEnergy = 0.0
            for (index in 0 until frames) {
                val input = sin(2.0 * PI * frequency * index / sampleRate).toFloat()
                val output = dsp.process(input, 0)
                if (index >= frames / 2) {
                    inputEnergy += input * input.toDouble()
                    outputEnergy += output * output.toDouble()
                }
            }
            return sqrt(outputEnergy / inputEnergy)
        }
        val eq = AutoMixEffectSettings(peakEqHz = 1_000f, peakEqGainDb = 6f, peakEqBandwidthOctaves = 2f)
        val peak = gainAt(1_000.0, eq)
        assertTrue(peak > 1.98 && peak < 2.01, "6 dB peak at 1 kHz: " + peak)
        val low = gainAt(100.0, eq)
        assertTrue(low <= 1.05, "100 Hz mostly flat: " + low)
        val flat = gainAt(
            1_000.0,
            AutoMixEffectSettings(peakEqHz = 1_000f, peakEqGainDb = 0f, peakEqBandwidthOctaves = 2f),
        )
        assertEquals(1.0, flat, 1e-3)
    }

    @Test
    fun flushClearsTapeDelayAndPeakEqMemory() {
        val dsp = AutoMixEffectDsp()
        dsp.configure(sampleRate, 1)
        dsp.apply(
            AutoMixEffectSettings(
                tapeDelayOn = true,
                tapeDelayLevel = 1f,
                tapeDelayFeedback = 0.5f,
                peakEqHz = 1_000f,
                peakEqGainDb = 6f,
                peakEqBandwidthOctaves = 2f,
            )
        )
        // Charge both memories, flush, then silence must stay silent (no echo, no filter tail).
        dsp.process(1f, 0)
        dsp.flush()
        for (index in 0 until 20_000) {
            assertEquals(0f, dsp.process(0f, 0), 1e-6f, "frame $index")
        }
    }

    @Test
    fun effectProcessorEvaluatesAnArmedFilterScheduleEvery64FramesAtSongTime() {
        // Target TahoeDsp27.processSubBlock reconfigures its filters every 64 frames from the
        // block's song time. A single large Media3 buffer must produce the same output as a
        // 64-frame reference configured from the exact song-time ramps, including a high-pass
        // sweep that starts near Nyquist (the BM 8/9/12 click source when stepped per 20 ms).
        val ramps = listOf(
            ResolvedRamp("HI_PASS", "hp_cutoff_freq", 0.0, 8.0, 20_000.0, 10.0, Curve.EASE_OUT_2),
            ResolvedRamp("LOW_PASS", "lp_cutoff_freq", 0.0, 8.0, 1_200.0, 20_000.0, Curve.EASE_IN_4),
        )
        val filters = AutoMixStyleFilters(
            durationSeconds = 8.0,
            outgoing = AutoMixLaneFilter(),
            incoming = AutoMixLaneFilter(),
            outgoingRamps = ramps,
            incomingRamps = ramps,
        )
        val filterState = AutoMixFilterState()
        filterState.armSchedule(
            filters = filters,
            lane = filters.incoming,
            ramps = ramps,
            startMs = 0L,
            endMs = 8_000L,
        )
        val effectState = AutoMixEffectState()
        val processor = AutoMixEffectEngine(effectState, filterState)
        processor.configure(AutoMixPcmFormat(sampleRate, 2, AutoMixPcmEncoding.PCM_FLOAT))
        processor.flush(0L)

        val frames = 4_800
        val input = FloatArray(frames * 2) { index ->
            val frame = index / 2
            (0.5 * sin(2.0 * PI * 440.0 * frame / sampleRate)).toFloat()
        }
        val buffer = ByteBuffer.allocateDirect(frames * 2 * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
        input.forEach { buffer.putFloat(it) }
        buffer.flip()
        processor.queueInput(buffer)
        val output = processor.getOutput().order(ByteOrder.nativeOrder())
        val actual = FloatArray(frames * 2) { output.float }

        val reference = AutoMixFilterDsp()
        reference.configure(sampleRate, 2)
        val expected = FloatArray(frames * 2)
        var frame = 0
        while (frame < frames) {
            val chunk = minOf(64, frames - frame)
            val songMs = (frame + chunk / 2.0) * 1_000.0 / sampleRate
            reference.apply(autoMixFilterSettingsAtSongTime(ramps, songMs / 1_000.0))
            repeat(chunk) {
                expected[(frame + it) * 2] = reference.process(input[(frame + it) * 2], 0)
                expected[(frame + it) * 2 + 1] = reference.process(input[(frame + it) * 2 + 1], 1)
            }
            frame += chunk
        }
        for (index in actual.indices) {
            assertEquals(expected[index], actual[index], 1e-5f, "frame $index")
        }
        // The sweep is active: a 20 kHz HP at the start and 1.2 kHz LP produce a clear change
        // versus bypass (interleaved frame 0 is zero for the sine input, so compare frame 1 left).
        assertTrue(abs(actual[2] - input[2]) > 1e-4f)
    }

    @Test
    fun effectProcessorBakesTheDsp27OutGainIntoPrebufferedPcm() {
        // CORE27 BeatMatched RECEIVE_MIXER out_gain runs inside TahoeDsp27 (held constant at the
        // 64-frame sub-block midpoint), not on the deck volume; a pre-buffered incoming lane
        // therefore already carries the opening 0 -> 1 gain instead of starting at unity.
        val ramps = listOf(
            ResolvedRamp("RECEIVE_MIXER", "out_gain", 0.0, 8.0, 0.0, 1.0, Curve.LINEAR),
        )
        val filters = AutoMixStyleFilters(
            durationSeconds = 8.0,
            outgoing = AutoMixLaneFilter(),
            incoming = AutoMixLaneFilter(),
            outgoingRamps = ramps,
            incomingRamps = ramps,
        )
        val filterState = AutoMixFilterState()
        filterState.armSchedule(
            filters = filters,
            lane = filters.incoming,
            ramps = ramps,
            startMs = 0L,
            endMs = 8_000L,
            outGainInDsp = true,
        )
        val processor = AutoMixEffectEngine(AutoMixEffectState(), filterState)
        processor.configure(AutoMixPcmFormat(sampleRate, 2, AutoMixPcmEncoding.PCM_FLOAT))
        processor.flush(0L)
        val frames = 4_800
        val buffer = ByteBuffer.allocateDirect(frames * 2 * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
        repeat(frames) {
            buffer.putFloat(0.5f)
            buffer.putFloat(-0.5f)
        }
        buffer.flip()
        processor.queueInput(buffer)
        val output = processor.getOutput().order(ByteOrder.nativeOrder())
        var frame = 0
        while (frame < frames) {
            val chunk = minOf(64, frames - frame)
            val songMs = (frame + chunk / 2.0) * 1_000.0 / sampleRate
            val outGain = LaneExpander.evaluateParameter(ramps, "out_gain", songMs / 1_000.0, 1.0).toFloat()
            repeat(chunk) {
                assertEquals(0.5f * outGain, output.float, 1e-5f, "L sample " + (frame + it))
                assertEquals(-0.5f * outGain, output.float, 1e-5f, "R sample " + (frame + it))
            }
            frame += chunk
        }
    }

    @Test
    fun effectProcessorRampsCore26OutGainPerFrameFromTheEndKey() {
        // CORE26 TahoeLaneDsp: filters at sub-block start, out_gain target at the sub-block end,
        // linear per-frame ramp from the previous gain. Reference implements that law on the same
        // 64-frame chunks; the first chunk starts at out_gain(songStart) = 0, not at unity.
        val ramps = listOf(
            ResolvedRamp("RECEIVE_MIXER", "out_gain", 0.0, 8.0, 0.0, 1.0, Curve.LINEAR),
        )
        val filters = AutoMixStyleFilters(
            durationSeconds = 8.0,
            outgoing = AutoMixLaneFilter(),
            incoming = AutoMixLaneFilter(),
            outgoingRamps = ramps,
            incomingRamps = ramps,
        )
        val filterState = AutoMixFilterState()
        filterState.armSchedule(
            filters = filters,
            lane = filters.incoming,
            ramps = ramps,
            startMs = 0L,
            endMs = 8_000L,
            outGainInDsp = true,
            gainRampPerFrame = true,
        )
        val processor = AutoMixEffectEngine(AutoMixEffectState(), filterState)
        processor.configure(AutoMixPcmFormat(sampleRate, 2, AutoMixPcmEncoding.PCM_FLOAT))
        processor.flush(0L)
        val frames = 4_800
        val buffer = ByteBuffer.allocateDirect(frames * 2 * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
        repeat(frames) {
            buffer.putFloat(0.5f)
            buffer.putFloat(-0.5f)
        }
        buffer.flip()
        processor.queueInput(buffer)
        val output = processor.getOutput().order(ByteOrder.nativeOrder())

        var currentGain = LaneExpander.evaluateParameter(ramps, "out_gain", 0.0, 1.0).toFloat()
        var frame = 0
        while (frame < frames) {
            val chunk = minOf(64, frames - frame)
            val songEndMs = (frame + chunk) * 1_000.0 / sampleRate
            val endGain = LaneExpander.evaluateParameter(ramps, "out_gain", songEndMs / 1_000.0, 1.0).toFloat()
            val step = (endGain - currentGain) / chunk
            var gain = currentGain
            repeat(chunk) {
                assertEquals(0.5f * gain, output.float, 1e-5f, "L sample " + (frame + it))
                assertEquals(-0.5f * gain, output.float, 1e-5f, "R sample " + (frame + it))
                gain += step
            }
            currentGain = endGain
            frame += chunk
        }
    }

    @Test
    fun lateCore26ScheduleSeedsTheFirstFrameFromSongTime() {
        val ramps = listOf(ResolvedRamp("RECEIVE_MIXER", "out_gain", 0.0, 1.0, 1.0, 0.0, Curve.LINEAR))
        val filters = AutoMixStyleFilters(1.0, AutoMixLaneFilter(), AutoMixLaneFilter(), ramps, ramps)
        val state = AutoMixFilterState()
        val processor = AutoMixEffectEngine(AutoMixEffectState(), state)
        processor.configure(AutoMixPcmFormat(sampleRate, 2, AutoMixPcmEncoding.PCM_FLOAT))
        assertEquals(0.5f, feedConstantStereo(processor, sampleRate / 2).float, 1e-6f)

        state.armSchedule(filters, filters.outgoing, ramps, 0L, 1_000L, outGainInDsp = true, gainRampPerFrame = true)
        val output = feedConstantStereo(processor, 128)
        repeat(128) { frame ->
            val expected = (0.5 * (0.5 - frame.toDouble() / sampleRate)).toFloat()
            assertEquals(expected, output.float, 1e-6f)
            assertEquals(expected, output.float, 1e-6f)
        }
    }

    @Test
    fun outGainHoldsItsEndValuePastTheFilterTailAndStillRecoversOnClear() {
        val ramps = listOf(ResolvedRamp("RECEIVE_MIXER", "out_gain", 0.0, 0.2, 1.0, 0.0, Curve.LINEAR))
        val filters = AutoMixStyleFilters(0.2, AutoMixLaneFilter(), AutoMixLaneFilter(), ramps, ramps)
        for (perFrame in listOf(true, false)) {
            val state = AutoMixFilterState()
            state.armSchedule(filters, filters.outgoing, ramps, 0L, 200L, outGainInDsp = true, gainRampPerFrame = perFrame)
            val processor = AutoMixEffectEngine(AutoMixEffectState(), state)
            processor.configure(AutoMixPcmFormat(sampleRate, 2, AutoMixPcmEncoding.PCM_FLOAT))
            repeat(52) { index ->
                val output = feedConstantStereo(processor, sampleRate / 8)
                if (index >= 2) while (output.hasRemaining()) assertEquals(0f, output.float, 0f)
            }

            state.clearSchedule(recoverOutGain = true)
            val recovery = feedConstantStereo(processor, sampleRate / 5)
            assertEquals(0f, recovery.float, 0f)
            assertEquals(0.25f, recovery.getFloat(sampleRate / 10 * 8), 1e-5f)
            assertEquals(0.5f, feedConstantStereo(processor, 64).float, 1e-6f)
        }
    }

    private fun feedConstantStereo(processor: AutoMixEffectEngine, frames: Int): ByteBuffer {
        val input = ByteBuffer.allocateDirect(frames * 8).order(ByteOrder.nativeOrder())
        repeat(frames) { input.putFloat(0.5f).putFloat(0.5f) }
        input.flip()
        processor.queueInput(input)
        return processor.getOutput().order(ByteOrder.nativeOrder())
    }

    @Test
    fun cancelResetRampsTheBakedOutGainBackToUnityInsteadOfStepping() {
        // A cancelled BeatMatched transition has out_gain baked into the buffered PCM; after the
        // schedule is cleared, new PCM must not jump to unity. The processor recovers from the last
        // baked gain over 200 ms.
        val ramps = listOf(
            ResolvedRamp("RECEIVE_MIXER", "out_gain", 0.0, 8.0, 0.0, 1.0, Curve.LINEAR),
        )
        val filters = AutoMixStyleFilters(
            durationSeconds = 8.0,
            outgoing = AutoMixLaneFilter(),
            incoming = AutoMixLaneFilter(),
            outgoingRamps = ramps,
            incomingRamps = ramps,
        )
        val filterState = AutoMixFilterState()
        filterState.armSchedule(
            filters = filters,
            lane = filters.incoming,
            ramps = ramps,
            startMs = 0L,
            endMs = 8_000L,
            outGainInDsp = true,
        )
        val processor = AutoMixEffectEngine(AutoMixEffectState(), filterState)
        processor.configure(AutoMixPcmFormat(sampleRate, 2, AutoMixPcmEncoding.PCM_FLOAT))
        processor.flush(0L)

        fun feed(frames: Int): FloatArray {
            val buffer = ByteBuffer.allocateDirect(frames * 2 * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
            repeat(frames) {
                buffer.putFloat(0.5f)
                buffer.putFloat(-0.5f)
            }
            buffer.flip()
            processor.queueInput(buffer)
            val output = processor.getOutput().order(ByteOrder.nativeOrder())
            return FloatArray(frames * 2) { output.float }
        }

        val before = feed(2_400) // 50 ms; baked gain is ~0.00625
        val lastBaked = before[before.size - 2]
        assertTrue(lastBaked < 0.01f, "baked gain should still be small: " + lastBaked)

        filterState.reset(recoverOutGain = true)
        val recovery = feed(4_800) // first 100 ms of the 200 ms recovery
        val firstAfter = recovery[0]
        assertTrue(firstAfter < 0.02f, "must not step to unity: " + firstAfter)
        assertTrue(firstAfter >= lastBaked * 0.5f, "recovery should rise: " + firstAfter)

        val tail = feed(4_800) // recovery completes at 200 ms
        assertEquals(0.5f, tail[tail.size - 2], 1e-3f, "unity after recovery")
    }

    @Test
    fun crossingStyle8AndStyle12WindowStartHasNoBiquadSpikeAndPreRollHoldsOutGain() {
        val stream = javaClass.classLoader!!.getResourceAsStream("automix/TransitionStyles.json")
            ?: error("test resource automix/TransitionStyles.json is missing")
        val catalog = stream.bufferedReader(Charsets.UTF_8).use { StyleCatalog.parse(it.readText()) }
        val amp = 0.8
        val outMs = 10_000L
        val startOffsetUs = 9_500_000L // 500 ms before outMs (350 ms before windowStartMs = 9850 ms)
        val totalFrames = (sampleRate * 0.8).toInt() // 9.5 s -> 10.3 s, crossing 9.85 s & 10.0 s

        for ((styleId, durationSec) in listOf(8 to 8.0, 12 to 16.0)) {
            val def = catalog.byId(styleId) ?: error("missing style $styleId")
            val dynamic = CupertinoAutoMixBridge.dynamicBeatLengthSec(120.0)
            val outRamps = LaneExpander.resolveRamps(def, true, outMs / 1_000.0, durationSec, 120.0, dynamic)
            val inRamps = LaneExpander.resolveRamps(def, false, outMs / 1_000.0, durationSec, 120.0, dynamic)
            val filters = AutoMixStyleFilters(
                durationSeconds = durationSec,
                outgoing = AutoMixLaneFilter(),
                incoming = AutoMixLaneFilter(),
                outgoingRamps = outRamps,
                incomingRamps = inRamps,
            )

            // Outgoing lane crossing windowStartMs (outMs - 150ms): no biquad cold-start click.
            val filterState = AutoMixFilterState()
            filterState.armSchedule(
                filters = filters,
                lane = filters.outgoing,
                ramps = outRamps,
                startMs = outMs,
                endMs = outMs + (durationSec * 1_000.0).toLong(),
                outGainInDsp = true,
                gainRampPerFrame = true,
            )
            val processor = AutoMixEffectEngine(AutoMixEffectState(), filterState)
            assertTrue(processor.configure(AutoMixPcmFormat(sampleRate, 2, AutoMixPcmEncoding.PCM_FLOAT)))
            processor.flush(startOffsetUs)

            val output = FloatArray(totalFrames * 2)
            var offset = 0
            while (offset < totalFrames) {
                val chunk = minOf(512, totalFrames - offset)
                val buf = ByteBuffer.allocateDirect(chunk * 2 * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
                for (i in 0 until chunk) {
                    val angle = 2.0 * PI * 440.0 * (offset + i) / sampleRate
                    buf.putFloat((amp * sin(angle)).toFloat()).putFloat((amp * cos(angle)).toFloat())
                }
                buf.flip()
                processor.queueInput(buf)
                val out = processor.getOutput().order(ByteOrder.nativeOrder())
                for (i in 0 until chunk * 2) output[offset * 2 + i] = out.float
                offset += chunk
            }
            var maxDiff = 0f
            for (frame in 1 until totalFrames) {
                maxDiff = maxOf(maxDiff, abs(output[frame * 2] - output[(frame - 1) * 2]))
                maxDiff = maxOf(maxDiff, abs(output[frame * 2 + 1] - output[(frame - 1) * 2 + 1]))
            }
            assertTrue(maxDiff < 0.10f, "style=$styleId outgoing maxDiff=$maxDiff exceeded 0.10")

            // Incoming lane pre-rolling >150 ms before startMs must hold its starting out_gain (not leak 1f).
            val inFilterState = AutoMixFilterState()
            inFilterState.armSchedule(
                filters = filters,
                lane = filters.incoming,
                ramps = inRamps,
                startMs = outMs,
                endMs = outMs + (durationSec * 1_000.0).toLong(),
                outGainInDsp = true,
                gainRampPerFrame = true,
            )
            val inProcessor = AutoMixEffectEngine(AutoMixEffectState(), inFilterState)
            assertTrue(inProcessor.configure(AutoMixPcmFormat(sampleRate, 2, AutoMixPcmEncoding.PCM_FLOAT)))
            inProcessor.flush(startOffsetUs)
            val expectedPreGain = LaneExpander.evaluateParameter(inRamps, "out_gain", startOffsetUs / 1_000_000.0, 1.0).toFloat()
            val preBuf = ByteBuffer.allocateDirect(512 * 2 * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
            repeat(512) { preBuf.putFloat(0.8f).putFloat(0.8f) }
            preBuf.flip()
            inProcessor.queueInput(preBuf)
            val preOut = inProcessor.getOutput().order(ByteOrder.nativeOrder())
            while (preOut.hasRemaining()) {
                assertEquals(0.8f * expectedPreGain, preOut.float, 1e-5f, "style=$styleId incoming pre-window gain leak")
            }
        }
    }
}
