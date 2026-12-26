package dev.amautomix.automix.dsp

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin

/** Filter kinds used by the Tahoe DSP graph (AM_APPLE_GAIN is a passthrough). */
enum class AutoMixFilterKind { LOWPASS, HIGHPASS }

/**
 * The Biquad design used by the Tahoe DSP graph ("style8_filter" in And-Mix's
 * apple-schedule/style8_filter.c), plus the direct-form-I section loop.
 *
 * Coefficients follow the C order a1, a2, b0, b1, b2 (already divided by a0):
 *   normalized = 2 * max(cutoff, 10 Hz) / sampleRate, angle = min(normalized, 0.99) * pi
 *   omega      = min(angle, 3.1101767270538954)
 *   quality    = 10^(resonance * 0.05)            (resonance is in dB)
 *   alpha      = sin(omega) / (2 * quality)
 *   numerator  = (1 - cos)/2 (LP) | (1 + cos)/2 (HP); middle = numerator * 2 (LP) | * -2 (HP)
 *   a1 = -2 cos / (1 + alpha), a2 = (1 - alpha) / (1 + alpha)
 *   b0 = b2 = numerator / (1 + alpha), b1 = middle / (1 + alpha)
 *
 * The C process loop itself is lifted from CoreAudio's binary
 * (am_apple_style8_filter_process); the direct-form-I recurrence
 *   y = b0 x + b1 x[n-1] + b2 x[n-2] - a1 y[n-1] - a2 y[n-2]
 * is the only shape consistent with these RBJ coefficients and the two
 * input/output history pairs, but it was not compared against the lifted code.
 */
object AutoMixStyle8Filter {
    private const val PI = 3.141592653589793
    private const val MAX_OMEGA = 3.1101767270538954
    private const val MIN_CUTOFF = 10.0

    /**
     * Returns the 5 coefficients in the C order: a1, a2, b0, b1, b2.
     *
     * resonance is the Tahoe dB parameter: Q = 10^(clamp(resonance, -20, 24) * 0.05)
     * (TahoeDsp27.resonanceQ, 1.0 at 0 dB).
     */
    fun coefficients(
        kind: AutoMixFilterKind,
        cutoff: Float,
        resonance: Float,
        sampleRate: Double,
    ): DoubleArray {
        val clampedResonance = resonance.coerceIn(-20.0f, 24.0f)
        return coefficientsForQ(kind, cutoff, 10.0.pow(clampedResonance * 0.05), sampleRate)
    }

    /**
     * Same design with an explicit quality factor. The main lane filters pass the Apple Q above;
     * the AURemixFX Filter A/B pass the TahoeDsp27.configureRemixFilter value
     * Q = 0.70710678 / (1 - 0.82 * clamp(resonance, 0, 0.95)).
     */
    fun coefficientsForQ(
        kind: AutoMixFilterKind,
        cutoff: Float,
        q: Double,
        sampleRate: Double,
    ): DoubleArray {
        require(sampleRate > 0.0) { "Invalid sample rate: " + sampleRate }
        val clampedCutoff = if (cutoff <= MIN_CUTOFF) MIN_CUTOFF else cutoff.toDouble()
        val normalized = (2.0 * clampedCutoff) / sampleRate
        val angle = (if (normalized > 0.99) 0.99 else normalized) * PI
        val quality = q
        if (!(angle > 0.0) || !(quality > 0.0)) {
            return doubleArrayOf(0.0, 0.0, 1.0, 0.0, 0.0)
        }
        val omega = if (angle > MAX_OMEGA) MAX_OMEGA else angle
        val cosine = cos(omega)
        val alpha = sin(omega) / (quality + quality)
        val numerator = (if (kind == AutoMixFilterKind.HIGHPASS) cosine + 1.0 else 1.0 - cosine) * 0.5
        val middle = numerator * (if (kind == AutoMixFilterKind.HIGHPASS) -2.0 else 2.0)
        val denominator = 1.0 / (alpha + 1.0)
        return doubleArrayOf(
            (cosine * -2.0) * denominator,
            denominator * (1.0 - alpha),
            denominator * numerator,
            denominator * middle,
            denominator * numerator,
        )
    }

    /**
     * Processes [frames] samples: input[i * inputStride] -> output[i * outputStride].
     * [coefficients] is [a1, a2, b0, b1, b2]; [inputHistory] / [outputHistory] hold
     * two doubles (the previous two samples) and are updated in place.
     */
    fun process(
        frames: Int,
        input: FloatArray,
        inputStride: Int,
        output: FloatArray,
        outputStride: Int,
        coefficients: DoubleArray,
        inputHistory: DoubleArray,
        outputHistory: DoubleArray,
    ) {
        require(frames >= 0)
        require(coefficients.size == 5)
        require(inputHistory.size >= 2 && outputHistory.size >= 2)
        val a1 = coefficients[0]
        val a2 = coefficients[1]
        val b0 = coefficients[2]
        val b1 = coefficients[3]
        val b2 = coefficients[4]
        var x1 = inputHistory[0]
        var x2 = inputHistory[1]
        var y1 = outputHistory[0]
        var y2 = outputHistory[1]
        for (index in 0 until frames) {
            val x = input[index * inputStride].toDouble()
            val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1
            x1 = x
            y2 = y1
            y1 = y
            output[index * outputStride] = y.toFloat()
        }
        inputHistory[0] = x1
        inputHistory[1] = x2
        outputHistory[0] = y1
        outputHistory[1] = y2
    }

    /** Convenience: an independent biquad section with its own history. */
    class Section(private val coefficients: DoubleArray) {
        private val inputHistory = DoubleArray(2)
        private val outputHistory = DoubleArray(2)

        fun process(input: FloatArray, output: FloatArray, frames: Int) {
            AutoMixStyle8Filter.process(
                frames, input, 1, output, 1, coefficients, inputHistory, outputHistory,
            )
        }

        fun processInPlace(buffer: FloatArray, frames: Int) {
            AutoMixStyle8Filter.process(
                frames, buffer, 1, buffer, 1, coefficients, inputHistory, outputHistory,
            )
        }

        fun reset() {
            inputHistory.fill(0.0)
            outputHistory.fill(0.0)
        }
    }

    /** 10 * log10(|H(f)|^2) at a given frequency, for tests / diagnostics. */
    fun magnitudeDbAt(coefficients: DoubleArray, frequency: Double, sampleRate: Double): Double {
        val w = 2.0 * PI * frequency / sampleRate
        val cos1 = cos(w)
        val cos2 = cos(2 * w)
        val sin1 = sin(w)
        val sin2 = sin(2 * w)
        val a1 = coefficients[0]
        val a2 = coefficients[1]
        val b0 = coefficients[2]
        val b1 = coefficients[3]
        val b2 = coefficients[4]
        val numRe = b0 + b1 * cos1 + b2 * cos2
        val numIm = -(b1 * sin1 + b2 * sin2)
        val denRe = 1.0 + a1 * cos1 + a2 * cos2
        val denIm = -(a1 * sin1 + a2 * sin2)
        val num = numRe * numRe + numIm * numIm
        val den = denRe * denRe + denIm * denIm
        if (!(den > 0.0) || !(num > 0.0)) return -Double.MAX_VALUE
        return 10.0 * ln(num / den) / ln(10.0)
    }
}
