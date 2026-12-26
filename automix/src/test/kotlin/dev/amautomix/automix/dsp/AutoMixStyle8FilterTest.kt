package dev.amautomix.automix.dsp
import dev.amautomix.automix.bridge.*

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Pins the Tahoe biquad design (And-Mix apple-schedule/style8_filter.c) and the
 * direct-form-I section loop.
 */
class AutoMixStyle8FilterTest {
    private val tolerance = 1e-9

    @Test
    fun lowPassCoefficientsMatchTheReferenceValues() {
        val expected = doubleArrayOf(
            -1.848496916133, 0.867418585785, 0.004730417413, 0.009460834826, 0.004730417413,
        )
        val actual = AutoMixStyle8Filter.coefficients(AutoMixFilterKind.LOWPASS, 1000f, 0f, 44100.0)
        for (index in expected.indices) {
            assertEquals(expected[index], actual[index], 1e-9, "coefficient " + index)
        }
    }

    @Test
    fun highPassCoefficientsMatchTheReferenceValues() {
        val expected = doubleArrayOf(
            -1.376690209785, 0.735280032072, 0.777992560464, -1.555985120928, 0.777992560464,
        )
        val actual = AutoMixStyle8Filter.coefficients(AutoMixFilterKind.HIGHPASS, 5000f, 6f, 48000.0)
        for (index in expected.indices) {
            assertEquals(expected[index], actual[index], 1e-9, "coefficient " + index)
        }
    }

    @Test
    fun lowPassHasUnityDcAndHighPassRejectsDc() {
        val rate = 44100.0
        val lowPass = AutoMixStyle8Filter.coefficients(AutoMixFilterKind.LOWPASS, 1000f, 0f, rate)
        val highPass = AutoMixStyle8Filter.coefficients(AutoMixFilterKind.HIGHPASS, 1000f, 0f, rate)
        assertEquals(0.0, AutoMixStyle8Filter.magnitudeDbAt(lowPass, 0.0, rate), 1e-6)
        assertTrue(AutoMixStyle8Filter.magnitudeDbAt(lowPass, 18000.0, rate) < -20.0)
        assertTrue(AutoMixStyle8Filter.magnitudeDbAt(highPass, 0.0, rate) < -100.0)
        assertTrue(AutoMixStyle8Filter.magnitudeDbAt(highPass, 18000.0, rate) > -1.0)
    }

    @Test
    fun cutoffIsClampedToAtLeastTenHertz() {
        val clamped = AutoMixStyle8Filter.coefficients(AutoMixFilterKind.LOWPASS, 5f, 0f, 44100.0)
        val ten = AutoMixStyle8Filter.coefficients(AutoMixFilterKind.LOWPASS, 10f, 0f, 44100.0)
        for (index in clamped.indices) assertEquals(ten[index], clamped[index], 0.0)
    }

    @Test
    fun coefficientsMatchTheClosedFormFormula() {
        val rate = 48000.0
        val cutoff = 22000f
        val resonance = 3f
        val c = AutoMixStyle8Filter.coefficients(AutoMixFilterKind.LOWPASS, cutoff, resonance, rate)
        val normalized = (2.0 * cutoff) / rate
        val angle = (if (normalized > 0.99) 0.99 else normalized) * PI
        val quality = 10.0.pow(resonance * 0.05)
        val omega = if (angle > 3.1101767270538954) 3.1101767270538954 else angle
        val cosine = cos(omega)
        val alpha = sin(omega) / (quality + quality)
        val numerator = (1.0 - cosine) * 0.5
        val denominator = 1.0 / (alpha + 1.0)
        assertEquals((cosine * -2.0) * denominator, c[0], tolerance)
        assertEquals(denominator * (1.0 - alpha), c[1], tolerance)
        assertEquals(denominator * numerator, c[2], tolerance)
        assertEquals(denominator * (numerator * 2.0), c[3], tolerance)
        assertEquals(denominator * numerator, c[4], tolerance)
        assertEquals(c[2], c[4], 0.0)
    }

    @Test
    fun processImplementsDirectFormOneAndKeepsHistory() {
        val coefficients = doubleArrayOf(-0.5, 0.2, 0.3, 0.4, 0.1)
        val input = floatArrayOf(1f, 0.5f, -0.25f, 0.125f)
        val output = FloatArray(4)
        val inputHistory = DoubleArray(2)
        val outputHistory = DoubleArray(2)

        AutoMixStyle8Filter.process(4, input, 1, output, 1, coefficients, inputHistory, outputHistory)

        // y0 = b0 * x0
        assertEquals(0.3, output[0].toDouble(), 1e-6)
        // y1 = b0*x1 + b1*x0 - a1*y0
        val y1 = 0.3 * 0.5 + 0.4 * 1.0 - (-0.5) * 0.3
        assertEquals(y1, output[1].toDouble(), 1e-6)
        // state keeps the last two input and output samples
        assertEquals(0.125, inputHistory[0], 1e-6)
        assertEquals(-0.25, inputHistory[1], 1e-6)
        assertEquals(output[3].toDouble(), outputHistory[0], 1e-6)
        assertEquals(output[2].toDouble(), outputHistory[1], 1e-6)
    }

    @Test
    fun twoSectionChainIsStableForASine() {
        val lp = AutoMixStyle8Filter.Section(
            AutoMixStyle8Filter.coefficients(AutoMixFilterKind.LOWPASS, 1000f, 0f, 44100.0),
        )
        val hp = AutoMixStyle8Filter.Section(
            AutoMixStyle8Filter.coefficients(AutoMixFilterKind.HIGHPASS, 50f, 0f, 44100.0),
        )
        val frames = 4410
        val buffer = FloatArray(frames) { index -> sin(2.0 * PI * 440.0 * index / 44100.0).toFloat() }
        lp.processInPlace(buffer, frames)
        hp.processInPlace(buffer, frames)
        for (index in 0 until frames) assertTrue(buffer[index].isFinite())
        // a 440 Hz sine passes a 1 kHz low-pass at roughly unity (within a few dB)
        val peak = (2205 until frames).maxOf { kotlin.math.abs(buffer[it]) }
        assertTrue(peak > 0.3f && peak < 1.6f, "peak " + peak)
    }
}
