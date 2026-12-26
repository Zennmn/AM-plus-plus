package dev.amautomix.automix.dsp
import dev.amautomix.automix.bridge.*

import dev.amautomix.automix.catalog.Curve
import dev.amautomix.automix.scheduler.AutomationPoint
import dev.amautomix.automix.scheduler.LaneTrack
import dev.amautomix.automix.scheduler.ResolvedRamp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The AutoMix style filters: biquad response, and sampling a lane's LP/HP tracks at a transition
 * progress. The filter values are the DSPGraph ones (lp_cutoff_freq in Hz, resonance 0..1).
 */
class AutoMixFilterTest {
    private val sampleRate = 48_000

    @Test
    fun lowPassKeepsLowsAndCutsHighs() {
        val coefficients = AutoMixBiquadCoefficients.lowPass(200.0, 0.0, sampleRate)

        assertTrue(gainAt(100.0, coefficients) > 0.8)
        assertTrue(gainAt(1_000.0, coefficients) < 0.2)
    }

    @Test
    fun highPassKeepsHighsAndCutsLows() {
        val coefficients = AutoMixBiquadCoefficients.highPass(2_000.0, 0.0, sampleRate)

        assertTrue(gainAt(5_000.0, coefficients) > 0.8)
        assertTrue(gainAt(200.0, coefficients) < 0.2)
    }

    @Test
    fun coefficientsFollowTheAppleBiquadFormula() {
        // And-Mix apple-schedule/style8_filter.c (= AutoMixStyle8Filter): Q = 10^(resonance*0.05),
        // cutoff clamped to >= 10 Hz, coefficients normalized by a0 (a1, a2, b0, b1, b2).
        val lowPass = AutoMixBiquadCoefficients.lowPass(1_000.0, 0.0, 44_100)
        assertEquals(-1.848496916f, lowPass.a1, 1e-6f)
        assertEquals(0.867418586f, lowPass.a2, 1e-6f)
        assertEquals(0.004730417f, lowPass.b0, 1e-6f)
        assertEquals(0.009460835f, lowPass.b1, 1e-6f)
        assertEquals(0.004730417f, lowPass.b2, 1e-6f)

        // HP 5 kHz, resonance 0.5 -> Q = 10^0.025, 48 kHz
        val highPass = AutoMixBiquadCoefficients.highPass(5_000.0, 0.5, 48_000)
        assertEquals(-1.232533378f, highPass.a1, 1e-6f)
        assertEquals(0.553574322f, highPass.a2, 1e-6f)
        assertEquals(0.696526925f, highPass.b0, 1e-6f)
        assertEquals(-1.393053850f, highPass.b1, 1e-6f)
        assertEquals(0.696526925f, highPass.b2, 1e-6f)

        // the Apple formula clamps the cutoff to at least 10 Hz (the old RBJ guess bypassed at 0.45*fs)
        val clamped = AutoMixBiquadCoefficients.lowPass(5.0, 0.0, 44_100)
        val tenHz = AutoMixBiquadCoefficients.lowPass(10.0, 0.0, 44_100)
        assertEquals(tenHz.b0, clamped.b0, 0.0f)
        assertEquals(tenHz.a1, clamped.a1, 0.0f)

        // a non-positive cutoff means "filter off" for the AutoMix settings
        assertEquals(AutoMixBiquadCoefficients.PASSTHROUGH, AutoMixBiquadCoefficients.lowPass(0.0, 0.0, 44_100))
    }

    @Test
    fun remixFiltersUseTheTahoeRemixResonanceMapping() {
        // TahoeDsp27.configureRemixFilter: resonance 0..0.95 -> Q = 0.70710678 / (1 - 0.82*res),
        // unlike the main lane filters' dB formula Q = 10^(res*0.05).
        val remix = AutoMixBiquadCoefficients.remix(highPass = false, cutoffHz = 1_000.0, resonance = 0.3, sampleRate = 48_000)
        val expectedQ = 0.70710678 / (1.0 - 0.82 * 0.3)
        val expected = AutoMixStyle8Filter.coefficientsForQ(AutoMixFilterKind.LOWPASS, 1_000f, expectedQ, 48_000.0)
        assertEquals(expected[2].toFloat(), remix.b0, 1e-6f)
        assertEquals(expected[3].toFloat(), remix.b1, 1e-6f)
        assertEquals(expected[0].toFloat(), remix.a1, 1e-6f)

        // the main-lane Apple formula keeps Q = 10^(0.3 * 0.05) = 1.034 and gives other coefficients
        val main = AutoMixBiquadCoefficients.lowPass(1_000.0, 0.3, 48_000)
        assertTrue(abs(main.b0 - remix.b0) > 1e-5f)
        // resonance is clamped to 0.95 for the remix filters (Q -> ~5.0)
        val clamped = AutoMixBiquadCoefficients.remix(false, 1_000.0, 2.0, 48_000)
        val maxRes = AutoMixBiquadCoefficients.remix(false, 1_000.0, 0.95, 48_000)
        assertEquals(maxRes.b0, clamped.b0, 0.0f)
    }

    @Test
    fun filterAtSamplesInTransitionSeconds() {
        val lowPass = LaneTrack(
            instructionName = "LOW_PASS",
            parameterId = "lp_cutoff_freq",
            points = listOf(AutomationPoint(0.0, 20_000.0), AutomationPoint(10.0, 200.0)),
        )
        val filters = AutoMixStyleFilters(
            durationSeconds = 10.0,
            outgoing = AutoMixLaneFilter(lowPassHz = lowPass),
            incoming = AutoMixLaneFilter(),
        )

        val start = autoMixFilterAt(0f, filters, filters.outgoing)!!
        assertEquals(20_000f, start.lowPassHz, 1f)
        assertEquals(AutoMixFilterState.DEFAULT_HIGH_PASS_HZ, start.highPassHz, 0.01f)

        val middle = autoMixFilterAt(0.5f, filters, filters.outgoing)!!
        assertEquals(10_100f, middle.lowPassHz, 5f)

        val end = autoMixFilterAt(1f, filters, filters.outgoing)!!
        assertEquals(200f, end.lowPassHz, 1f)

        assertNull(autoMixFilterAt(0.5f, filters, filters.incoming))
    }

    @Test
    fun remixFiltersStayOffUntilTheirOnValueCrossesHalf() {
        val on = LaneTrack("REMIX_FX", "remixfx_filter_a_on", listOf(AutomationPoint(0.0, 0.0), AutomationPoint(10.0, 1.0)))
        val cutoff = LaneTrack("REMIX_FX", "remixfx_filter_a_cutoff", listOf(AutomationPoint(0.0, 20.0), AutomationPoint(10.0, 1_000.0)))
        val type = LaneTrack("REMIX_FX", "remixfx_filter_a_type", listOf(AutomationPoint(0.0, 1.0), AutomationPoint(10.0, 1.0)))
        val filters = AutoMixStyleFilters(
            durationSeconds = 10.0,
            outgoing = AutoMixLaneFilter(
                remixFilterAOn = on,
                remixFilterAType = type,
                remixFilterACutoff = cutoff,
            ),
            incoming = AutoMixLaneFilter(),
        )

        // on is below 0.5 at the very start: the cutoff is ignored and the filter stays off
        assertEquals(0f, autoMixFilterAt(0f, filters, filters.outgoing)!!.remixFilterAHz, 1e-3f)
        val half = autoMixFilterAt(0.5f, filters, filters.outgoing)!!
        assertEquals(510f, half.remixFilterAHz, 5f)
        assertTrue(half.remixFilterAHighPass)
        val end = autoMixFilterAt(1f, filters, filters.outgoing)!!
        assertEquals(1_000f, end.remixFilterAHz, 2f)
        // filter B was never mentioned by this lane
        assertEquals(0f, end.remixFilterBHz, 1e-3f)
    }

    @Test
    fun filterSchedulePublishesAsOneImmutableStateAndClearsCleanly() {
        val ramps = listOf(
            ResolvedRamp("HI_PASS", "hp_cutoff_freq", 0.0, 8.0, 20_000.0, 10.0, Curve.EASE_OUT_2),
        )
        val filters = AutoMixStyleFilters(
            durationSeconds = 8.0,
            outgoing = AutoMixLaneFilter(),
            incoming = AutoMixLaneFilter(),
            incomingRamps = ramps,
        )
        val state = AutoMixFilterState()
        state.armSchedule(filters, filters.incoming, ramps, 0L, 8_000L)
        val armed = state.currentSchedule()
        assertNotNull(armed)
        // Re-arming the same schedule keeps the object identity (the audio thread must not reset
        // its biquad memory on every prepare tick).
        state.armSchedule(filters, filters.incoming, ramps, 0L, 8_000L)
        assertSame(armed, state.currentSchedule())
        // Legacy per-tick writes do not drop an armed schedule.
        state.apply(AutoMixFilterSettings(lowPassHz = 500f, lowPassEnabled = true))
        assertSame(armed, state.currentSchedule())
        state.clearSchedule()
        assertNull(state.currentSchedule())
        assertEquals(AutoMixFilterState.DEFAULT_LOW_PASS_HZ, state.snapshot().lowPassHz, 0.01f)
        state.armSchedule(filters, filters.incoming, ramps, 0L, 8_000L)
        state.reset()
        assertNull(state.currentSchedule())
    }

    @Test
    fun defaultFilterStateIsBypassed() {
        val state = AutoMixFilterState()

        assertEquals(AutoMixFilterState.DEFAULT_LOW_PASS_HZ, state.snapshot().lowPassHz, 0.01f)
        assertEquals(AutoMixFilterState.DEFAULT_HIGH_PASS_HZ, state.snapshot().highPassHz, 0.01f)

        state.apply(AutoMixFilterSettings(lowPassHz = 800f, lowPassResonance = 0.4f, highPassHz = 250f))
        assertEquals(800f, state.snapshot().lowPassHz, 0.01f)
        assertEquals(250f, state.snapshot().highPassHz, 0.01f)

        state.reset()
        assertEquals(AutoMixFilterState.DEFAULT_LOW_PASS_HZ, state.snapshot().lowPassHz, 0.01f)
    }

    /** Steady-state peak amplitude of a unit sine at [frequency] after the biquad. */
    private fun gainAt(frequency: Double, coefficients: AutoMixBiquadCoefficients): Double {
        val state = AutoMixBiquadState()
        val samples = sampleRate
        var peak = 0.0
        for (index in 0 until samples) {
            val input = sin(2.0 * PI * frequency * index / sampleRate).toFloat()
            val output = state.process(input, coefficients)
            if (index > samples / 4) peak = maxOf(peak, abs(output).toDouble())
        }
        return peak
    }

    @Test
    fun highPassResonanceIsSampledAndUsedByTheBiquad() {
        val hpReso = LaneTrack("HIGH_PASS", "hp_reso", listOf(AutomationPoint(0.0, 0.0), AutomationPoint(10.0, 12.0)))
        val hpHz = LaneTrack("HIGH_PASS", "hp_cutoff_freq", listOf(AutomationPoint(0.0, 2_000.0), AutomationPoint(10.0, 2_000.0)))
        val filters = AutoMixStyleFilters(
            durationSeconds = 10.0,
            outgoing = AutoMixLaneFilter(highPassHz = hpHz, highPassResonance = hpReso),
            incoming = AutoMixLaneFilter(),
        )
        assertEquals(0f, autoMixFilterAt(0f, filters, filters.outgoing)!!.highPassResonance, 1e-4f)
        assertEquals(12f, autoMixFilterAt(1f, filters, filters.outgoing)!!.highPassResonance, 1e-3f)
        assertEquals(0f, AutoMixFilterSettings().highPassResonance, 0f)
        // the resonance changes the high-pass Q: Q = 10^(12 * 0.05) = 3.98 at 12 dB
        val flat = AutoMixBiquadCoefficients.highPass(2_000.0, 0.0, 48_000)
        val peaked = AutoMixBiquadCoefficients.highPass(2_000.0, 12.0, 48_000)
        assertTrue(abs(flat.b1 - peaked.b1) > 1e-4f)
        // the filter state carries the resonance through apply/snapshot
        val state = AutoMixFilterState()
        state.apply(AutoMixFilterSettings(highPassHz = 250f, highPassResonance = 6f))
        assertEquals(6f, state.snapshot().highPassResonance, 1e-4f)
    }

    @Test
    fun remixFilterTypeTwoMapsTheKnobOntoBothFilters() {
        // TahoeDsp27.configureRemixFilter type 2: norm = log10(min(fc,20000)/20)/3; below 0.5 a
        // low-pass at fc^2/20, from 0.5 a high-pass at fc^2/20000.
        fun check(type: Int, cutoff: Float, highPass: Boolean, effective: Double) {
            val shape = remixFilterShapeOf(type, cutoff)
            assertTrue(shape != null, "shape for type " + type + " at " + cutoff + ": " + shape)
            assertEquals(highPass, shape!!.first, "high-pass for type " + type + " at " + cutoff)
            assertEquals(effective, shape.second, 1e-6, "effective cutoff for type " + type + " at " + cutoff)
        }
        check(2, 20f, false, 20.0)
        check(2, 200f, false, 2_000.0)
        check(2, 300f, false, 4_500.0)
        check(2, 2_000f, true, 200.0)
        check(2, 20_000f, true, 20_000.0)
        // type 0 = LP (off >= 19.5 kHz), type 1 = HP (off <= 22 Hz)
        check(0, 1_000f, false, 1_000.0)
        assertNull(remixFilterShapeOf(0, 20_000f))
        check(1, 100f, true, 100.0)
        assertNull(remixFilterShapeOf(1, 20f))
        assertNull(remixFilterShapeOf(2, 0f))
    }

    @Test
    fun remixFilterTypeIsSampledAsAnInteger() {
        val type = LaneTrack("REMIX_FX", "remixfx_filter_a_type", listOf(AutomationPoint(0.0, 2.0), AutomationPoint(10.0, 2.0)))
        val cutoff = LaneTrack("REMIX_FX", "remixfx_filter_a_cutoff", listOf(AutomationPoint(0.0, 200.0), AutomationPoint(10.0, 2_000.0)))
        val filters = AutoMixStyleFilters(
            durationSeconds = 10.0,
            outgoing = AutoMixLaneFilter(remixFilterAType = type, remixFilterACutoff = cutoff),
            incoming = AutoMixLaneFilter(),
        )
        val settings = autoMixFilterAt(0.5f, filters, filters.outgoing)!!
        assertEquals(2, settings.remixFilterAType)
        assertFalse(settings.remixFilterAHighPass)
        // type 2 with a 200 Hz knob is a low-pass at 2 kHz; type 1 with the same knob was a high-pass
        val manual = AutoMixFilterSettings(remixFilterAHz = 200f, remixFilterAType = 2)
        assertEquals(2, manual.remixFilterAType)
        assertFalse(manual.remixFilterAHighPass)
        assertTrue(manual.copy(remixFilterAType = 1).remixFilterAHighPass)
    }

    // --- task-38: the extracted filter DSP used inside AutoMixEffectDsp ---

    @Test
    fun mainFilterDspRunsTheHighPassThenTheLowPass() {
        // TahoeDsp27.processSubBlock L499-505: hp1 then lp1. The old AutoMixFilterProcessor ran the
        // low-pass first; the extracted filter DSP follows the native order.
        val dsp = AutoMixFilterDsp()
        dsp.configure(sampleRate, 1)
        dsp.apply(AutoMixFilterSettings(lowPassHz = 500f, highPassHz = 2_000f))
        assertFalse(dsp.isBypassed)
        val highPassState = AutoMixBiquadState()
        val lowPassState = AutoMixBiquadState()
        val hp = AutoMixBiquadCoefficients.highPass(2_000.0, 0.0, sampleRate)
        val lp = AutoMixBiquadCoefficients.lowPass(500.0, 0.0, sampleRate)
        for (index in 0 until 1_000) {
            val input = sin(2.0 * PI * 300.0 * index / sampleRate).toFloat()
            val expected = lowPassState.process(highPassState.process(input, hp), lp)
            assertEquals(expected, dsp.process(input, 0), 1e-6f, "frame $index")
        }
    }

    @Test
    fun extractedFilterDspAppliesTheMainPairThenTheRemixPair() {
        // The standalone AutoMixFilterProcessor order is preserved for callers that still insert
        // it directly: main pair, then remix Filter A/B.
        val dsp = AutoMixFilterDsp()
        dsp.configure(sampleRate, 1)
        dsp.apply(
            AutoMixFilterSettings(
                highPassHz = 100f,
                lowPassHz = 6_000f,
                remixFilterAHz = 1_000f,
                remixFilterAType = 0,
            )
        )
        val mainHighPass = AutoMixBiquadState()
        val mainLowPass = AutoMixBiquadState()
        val remix = AutoMixBiquadState()
        val hp = AutoMixBiquadCoefficients.highPass(100.0, 0.0, sampleRate)
        val lp = AutoMixBiquadCoefficients.lowPass(6_000.0, 0.0, sampleRate)
        val remixLp = AutoMixBiquadCoefficients.remix(false, 1_000.0, 0.0, sampleRate)
        for (index in 0 until 1_000) {
            val input = if (index == 0) 1f else 0f
            val expected = remix.process(mainLowPass.process(mainHighPass.process(input, hp), lp), remixLp)
            assertEquals(expected, dsp.process(input, 0), 1e-6f, "frame $index")
        }
        // the defaults bypass every filter
        val idle = AutoMixFilterDsp()
        idle.configure(sampleRate, 1)
        idle.apply(AutoMixFilterSettings())
        assertTrue(idle.isBypassed)
    }
}
