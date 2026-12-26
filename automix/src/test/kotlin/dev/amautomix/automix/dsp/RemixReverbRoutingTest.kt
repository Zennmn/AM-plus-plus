package dev.amautomix.automix.dsp
import dev.amautomix.automix.bridge.*

import dev.amautomix.automix.scheduler.AutomationPoint
import dev.amautomix.automix.scheduler.LaneTrack
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * REMIX_FX reverb routing parity with TahoeDsp27 L279/L327-331/L373-375/L487-490:
 * the remix reverb is an AppleReverb2 (NOT CPlatinumVerb), run as
 * setParams(rxRevTime, rxRevTime * 0.7, 100, 0), with ring layout .008/.05 s and fixed seed 1.
 * rxRevTime defaults to 1 s and clamps 0.2..20; RXvs defaults 0; RXvd/RXvw default 1.
 */
class RemixReverbRoutingTest {
    private val rate = 48_000

    private fun expectedRings(seed: Int = 1, minimum: Float = 0.008f, maximum: Float = 0.05f): IntArray {
        val lengths = IntArray(AutoMixReverb2.DELAY_COUNT)
        AutoMixReverb2.reverbLengths(lengths, rate.toDouble(), minimum, maximum, AutoMixReverb2.draws(seed))
        return lengths
    }

    private fun reverbOnlyDsp(settings: AutoMixEffectSettings): AutoMixEffectDsp {
        val dsp = AutoMixEffectDsp()
        dsp.configure(rate, 1)
        dsp.apply(settings)
        return dsp
    }

    /** Target setParams: low = time, high = time * 0.7, wet 100%, gain 0 dB. */
    private fun targetReverb(seconds: Float): AutoMixReverb2 {
        val time = seconds.coerceIn(0.2f, 20f)
        return AutoMixReverb2(rate.toDouble(), clampRingWrite = true).also {
            it.initialize(0.008f, 0.05f, 1, time, time * 0.7f, 100f, 0f, randomize = true)
        }
    }

    @Test
    fun remixReverbDefaultsMatchTheTarget() {
        val defaults = AutoMixEffectSettings()
        assertFalse(defaults.reverbOn)
        assertEquals(0f, defaults.reverbSend, 0f, "RXvs send default")
        assertEquals(1f, defaults.reverbDry, 0f, "RXvd dry default")
        assertEquals(1f, defaults.reverbWet, 0f, "RXvw wet default")
        assertEquals(1f, defaults.reverbSeconds, 0f, "RXvt time default")
    }

    @Test
    fun remixSamplerClampsTimeAndKeepsTheTargetDefaults() {
        fun track(id: String, start: Float, end: Float) =
            LaneTrack("REMIX_FX", id, listOf(AutomationPoint(0.0, start.toDouble()), AutomationPoint(10.0, end.toDouble())))

        val effects = AutoMixStyleEffects(
            durationSeconds = 10.0,
            outgoing = AutoMixLaneEffect(
                reverbOn = track("remixfx_reverb_on", 0f, 1f),
                reverbTime = track("remixfx_reverb_time", 0.01f, 100f),
            ),
            incoming = AutoMixLaneEffect(),
        )
        val start = autoMixEffectAt(0f, effects, effects.outgoing)!!
        val end = autoMixEffectAt(1f, effects, effects.outgoing)!!
        assertFalse(start.reverbOn)
        assertTrue(end.reverbOn)
        assertEquals(0.2f, start.reverbSeconds, 1e-5f, "rxRevTime clamp low (TahoeDsp27 L328)")
        assertEquals(20f, end.reverbSeconds, 1e-4f, "rxRevTime clamp high (TahoeDsp27 L328)")
        // Missing RXvs/RXvd/RXvw tracks keep the target eval defaults.
        assertEquals(0f, end.reverbSend, 0f)
        assertEquals(1f, end.reverbDry, 0f)
        assertEquals(1f, end.reverbWet, 0f)

        // Missing RXvt keeps default 1 s.
        val missing = AutoMixStyleEffects(
            durationSeconds = 10.0,
            outgoing = AutoMixLaneEffect(reverbOn = track("remixfx_reverb_on", 1f, 1f)),
            incoming = AutoMixLaneEffect(),
        )
        assertEquals(1f, autoMixEffectAt(0f, missing, missing.outgoing)!!.reverbSeconds, 0f)
    }

    @Test
    fun remixUsesAppleReverb2SetParamsTimeAndHighDecay() {
        // 6 s: low = 6, high = 4.2 (not 0.99 * 6 both, the old CPlatinum approximation).
        val dsp = reverbOnlyDsp(
            AutoMixEffectSettings(
                dryGain = 1f,
                wetGain = 0f,
                reverbOn = true,
                reverbSend = 1f,
                reverbDry = 0f,
                reverbWet = 1f,
                reverbSeconds = 6f,
            ),
        )
        val expected = targetReverb(6f)
        val scratch = FloatArray(16)
        val out = FloatArray(2)
        val frames = 6_000
        for (index in 0 until frames) {
            val input = if (index == 0) 1f else 0f
            val actual = dsp.process(input, 0)
            expected.renderFrame(input, input, out, scratch)
            assertEquals(out[0], actual, 1e-6f, "setParams(6, 4.2, 100, 0) frame " + index)
        }
        assertEquals(expectedRings().toList(), dsp.remixReverbRingFrames!!.toList(), "ring layout .008/.05 s seed 1")
    }

    @Test
    fun remixTimeChangeUpdatesDecayAndKeepsRingHistory() {
        val initial = AutoMixEffectSettings(
            dryGain = 1f,
            wetGain = 0f,
            reverbOn = true,
            reverbSend = 1f,
            reverbDry = 0f,
            reverbWet = 1f,
            reverbSeconds = 6f,
        )
        val dsp = reverbOnlyDsp(initial)
        val rings = dsp.remixReverbRingFrames!!.copyOf()
        val expected = targetReverb(6f)
        val scratch = FloatArray(16)
        val out = FloatArray(2)
        val firstFrames = 400
        for (index in 0 until firstFrames) {
            val input = if (index == 0) 1f else 0f
            assertEquals(run {
                expected.renderFrame(input, input, out, scratch)
                out[0]
            }, dsp.process(input, 0), 1e-6f, "initial frame " + index)
        }
        // rxRevTime changes: 6 -> 2 s; setParams(2, 1.4, 100, 0) keeps ring history.
        dsp.apply(initial.copy(reverbSeconds = 2f))
        assertEquals(rings.toList(), dsp.remixReverbRingFrames!!.toList(), "time change keeps the ring layout")
        expected.update(2f, 1.4f, 100f, 0f)
        for (index in firstFrames until 8_000) {
            val actual = dsp.process(0f, 0)
            expected.renderFrame(0f, 0f, out, scratch)
            assertEquals(out[0], actual, 1e-6f, "updated frame " + index)
        }
    }

    @Test
    fun remixEnsureReverbClampsTimeToPointTwoThroughTwenty() {
        fun outputFor(seconds: Float): FloatArray {
            val dsp = reverbOnlyDsp(
                AutoMixEffectSettings(
                    dryGain = 1f,
                    wetGain = 0f,
                    reverbOn = true,
                    reverbSend = 1f,
                    reverbDry = 0f,
                    reverbWet = 1f,
                    reverbSeconds = seconds,
                ),
            )
            return FloatArray(2_000) { index -> dsp.process(if (index == 0) 1f else 0f, 0) }
        }

        val low = outputFor(0.01f)
        val lowExpected = FloatArray(2_000)
        targetReverb(0.2f).let { reverb ->
            val scratch = FloatArray(16)
            val out = FloatArray(2)
            for (index in lowExpected.indices) {
                val input = if (index == 0) 1f else 0f
                reverb.renderFrame(input, input, out, scratch)
                lowExpected[index] = out[0]
            }
        }
        for (index in low.indices) assertEquals(lowExpected[index], low[index], 1e-6f, "low clamp frame $index")

        val high = outputFor(100f)
        val highExpected = FloatArray(2_000)
        targetReverb(20f).let { reverb ->
            val scratch = FloatArray(16)
            val out = FloatArray(2)
            for (index in highExpected.indices) {
                val input = if (index == 0) 1f else 0f
                reverb.renderFrame(input, input, out, scratch)
                highExpected[index] = out[0]
            }
        }
        for (index in high.indices) assertEquals(highExpected[index], high[index], 1e-6f, "high clamp frame $index")
    }

    @Test
    fun remixRunsWheneverOnEvenWithZeroSendOrWet() {
        // TahoeDsp27 L373/L487-490: rxRevOn gates the branch; send only scales the reverb input
        // and the dry/wet pair still applies when send = 0 or wet = 0.
        val zeroSend = AutoMixEffectSettings(
            dryGain = 1f,
            wetGain = 0f,
            reverbOn = true,
            reverbSend = 0f,
            reverbDry = 0.5f,
            reverbWet = 0.5f,
            reverbSeconds = 2f,
        )
        val dspSend = reverbOnlyDsp(zeroSend)
        assertNotNull(dspSend.remixReverbRingFrames, "setParams/ensureReverb runs whenever on")
        assertEquals(0.5f, dspSend.process(1f, 0), 1e-6f, "dry still applies at send=0")

        val zeroWet = AutoMixEffectSettings(
            dryGain = 1f,
            wetGain = 0f,
            reverbOn = true,
            reverbSend = 1f,
            reverbDry = 0.5f,
            reverbWet = 0f,
            reverbSeconds = 2f,
        )
        val dspWet = reverbOnlyDsp(zeroWet)
        assertEquals(0.5f, dspWet.process(1f, 0), 1e-6f, "dry still applies at wet=0")
    }

    @Test
    fun remixDryAndWetMixAndSendFollowTarget() {
        // TahoeDsp27 L487-490: reverb input = l * send, output = l * dry + reverb.out * wet.
        val dry = 0.6f
        val wet = 0.4f
        val send = 0.5f
        val settings = AutoMixEffectSettings(
            dryGain = 1f,
            wetGain = 0f,
            reverbOn = true,
            reverbSend = send,
            reverbDry = dry,
            reverbWet = wet,
            reverbSeconds = 3f,
        )
        val dsp = reverbOnlyDsp(settings)
        val reverb = targetReverb(3f)
        val scratch = FloatArray(16)
        val out = FloatArray(2)
        for (index in 0 until 4_000) {
            val input = if (index == 0) 1f else 0f
            val actual = dsp.process(input, 0)
            reverb.renderFrame(input * send, input * send, out, scratch)
            val expected = input * dry + out[0] * wet
            assertEquals(expected, actual, 1e-6f, "dry/wet/send frame " + index)
        }
    }
}
