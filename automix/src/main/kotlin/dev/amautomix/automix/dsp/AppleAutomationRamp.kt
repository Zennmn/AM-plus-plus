package dev.amautomix.automix.dsp

import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Apple's continuous automation ramp, recovered from
 * am_apple_automation_ramp_value in And-Mix's libam_apple_schedule.so.
 *
 * The .so body is lifted instruction-for-instruction from Apple's CoreAudio image
 * (And-Mix/stage2/apple-schedule/build.py -> automation_assembly), so these are the
 * real iOS/Apple-Music curve semantics, not an approximation.
 *
 * The ramp is the struct
 *   { start_value, end_value, start_time, end_time, curve_tag }  (curve_tag is a u8)
 * and value() reproduces the function step by step:
 *
 *   1. if !(time < end_time)   -> end_value      (fcmp time, end; b.pl — unordered too)
 *   2. if !(start_time < time) -> start_value    (fcmp start, time; b.pl)
 *   3. u = (time - start_time) / (end_time - start_time)
 *   4. u' = curve(curve_tag, u)                  (see [shape])
 *   5. value = start_value + u' * (end_value - start_value), with u' <= 0 returning
 *      start_value and u' >= 1 returning end_value
 *
 * curve_tag table (top two bits select the family, low six the variant):
 *
 *   0             0x00  u' = 1 - sqrt(1 - u)    "sqrt out"/decelerating (fallback fade-out)
 *   1             0x01  u' = u * u
 *   2 .. 63       0x02..0x3F  u' = u^4          (pow(u, 4.0); 0x27..0x3F share it)
 *   64            0x40  u' = sqrt(u)            "sqrt in"/accelerating (fallback fade-in)
 *   65            0x41  u' = 1 - (1 - u)^2
 *   66 .. 127     0x42..0x7F  u' = 1 - (1 - u)^4
 *   128 .. 191    0x80..0xBF  linear except 0x81 (the beat-matched rate ramp uses 0x80)
 *   129           0x81  exponential: exp2(log2(start) + u * (log2(end) - log2(start)))
 *   192 .. 255    0xC0..0xFF  linear
 *
 * 0x81 is the only tag that transforms the endpoint values instead of the progress.
 */
/** 2^x (libm exp2; kotlin.math has no exp2). */
private fun exp2(value: Double): Double = 2.0.pow(value)

object AppleAutomationRamp {
    /** Linear ramp; am_apple_beat_matched_rates and am_apple_resolve_rate_ramp use this. */
    const val LINEAR: Int = 0x80

    /** Geometric (log2-space) ramp; the only tag that interpolates in value space. */
    const val EXPONENTIAL: Int = 0x81

    /**
     * Applies only the curve shaping to the normalised progress [u] (0..1).
     * Tag 0x81 is not a progress curve; [value] handles it and this returns [u] unchanged.
     */
    fun shape(u: Double, curveTag: Int): Double = when (curveTag and 0xFF) {
        0 -> 1.0 - sqrt(1.0 - u)
        1 -> u * u
        in 2..63 -> u.pow(4.0)
        64 -> sqrt(u)
        65 -> 1.0 - (1.0 - u) * (1.0 - u)
        in 66..127 -> 1.0 - (1.0 - u).pow(4.0)
        else -> u
    }

    /** Evaluates the ramp at song/clock time [time], 1:1 with the native function. */
    fun value(
        startValue: Double,
        endValue: Double,
        startTime: Double,
        endTime: Double,
        curveTag: Int,
        time: Double,
    ): Double {
        // fcmp d1(time), d0(end_time); b.pl -> end_value (also taken when unordered).
        if (!(time < endTime)) return endValue
        // fcmp d2(start_time), d1(time); b.pl -> start_value.
        if (!(startTime < time)) return startValue

        // Defensive min/max + direction handling from the native code. With finite times and
        // start_time < time < end_time this is simply u = (time - start) / (end - start).
        val low = min(startTime, endTime)
        val high = max(startTime, endTime)
        if (low > high) return Double.NaN // b.hi after fcmp low, high (unordered)
        val u = when {
            low >= time -> if (startTime < endTime) 0.0 else 1.0
            time >= high -> if (startTime < endTime) 1.0 else 0.0
            else -> (time - startTime) / (endTime - startTime)
        }

        val tag = curveTag and 0xFF
        if (tag == EXPONENTIAL) {
            // 0x81 transforms both endpoints with log2, interpolates, then maps back with exp2.
            val logStart = log2(startValue)
            val logEnd = log2(endValue)
            return when {
                u <= 0.0 -> exp2(logStart)
                u >= 1.0 -> exp2(logEnd)
                else -> exp2(logStart + u * (logEnd - logStart))
            }
        }
        val shaped = shape(u, tag)
        return when {
            shaped <= 0.0 -> startValue
            shaped >= 1.0 -> endValue
            else -> startValue + shaped * (endValue - startValue)
        }
    }
}
