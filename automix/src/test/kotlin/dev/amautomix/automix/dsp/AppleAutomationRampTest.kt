package dev.amautomix.automix.dsp
import dev.amautomix.automix.bridge.*

import kotlin.math.sqrt
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Reference vectors for Apple's automation curve, recovered from the disassembly of
 * am_apple_automation_ramp_value (libam_apple_schedule.so @ 0xbbc0, body @ 0xbbe8).
 *
 * The two endpoint values at the top come straight from And-Mix's own smoke test
 * (And-Mix/stage2/apple-schedule/smoke.c, fallback gain ramps): a tag 0 fade-out over
 * 169..171 s and a tag 64 fade-in over 0..2 s both evaluate to sqrt(0.5) at the midpoint.
 */
class AppleAutomationRampTest {
    private val eps = 1e-12

    @Test
    fun fallbackFadeRampsMatchTheSmokeVectors() {
        // fallback[0]: tag 0 (1 - sqrt(1 - u)), start_value 1.0 -> end_value 0.0 over 169..171 s
        val fadeOut = AppleAutomationRamp.value(
            startValue = 1.0, endValue = 0.0,
            startTime = 169.0, endTime = 171.0,
            curveTag = 0, time = 170.0,
        )
        assertEquals(sqrt(0.5), fadeOut, eps)

        // fallback[1]: tag 64 (sqrt(u)), start_value 0.0 -> end_value 1.0 over 0..2 s
        val fadeIn = AppleAutomationRamp.value(
            startValue = 0.0, endValue = 1.0,
            startTime = 0.0, endTime = 2.0,
            curveTag = 64, time = 1.0,
        )
        assertEquals(sqrt(0.5), fadeIn, eps)
    }

    @Test
    fun curveTagTableMatchesTheDisassembly() {
        val u = 0.5
        assertEquals(1.0 - sqrt(0.5), AppleAutomationRamp.shape(u, 0), eps)
        assertEquals(0.25, AppleAutomationRamp.shape(u, 1), eps)
        // 2..63 all take pow(u, 4.0)
        assertEquals(0.0625, AppleAutomationRamp.shape(u, 2), eps)
        assertEquals(0.0625, AppleAutomationRamp.shape(u, 63), eps)
        assertEquals(sqrt(0.5), AppleAutomationRamp.shape(u, 64), eps)
        assertEquals(0.75, AppleAutomationRamp.shape(u, 65), eps)
        // 66..127 all take 1 - pow(1 - u, 4.0)
        assertEquals(0.9375, AppleAutomationRamp.shape(u, 66), eps)
        assertEquals(0.9375, AppleAutomationRamp.shape(u, 127), eps)
        // 128..191 and 192..255 are linear (only 0x81 is special, handled in value())
        assertEquals(u, AppleAutomationRamp.shape(u, 128), eps)
        assertEquals(u, AppleAutomationRamp.shape(u, 191), eps)
        assertEquals(u, AppleAutomationRamp.shape(u, 192), eps)
        assertEquals(u, AppleAutomationRamp.shape(u, 255), eps)
    }

    @Test
    fun curveTagIsAnUnsignedByte() {
        // the C field is an unsigned char: the Kotlin parameter is masked to its low byte
        assertEquals(AppleAutomationRamp.shape(0.5, 0), AppleAutomationRamp.shape(0.5, 0x100), eps)
        assertEquals(AppleAutomationRamp.shape(0.5, 64), AppleAutomationRamp.shape(0.5, 0x140), eps)
    }

    @Test
    fun linearRampIsExactAtAnyFraction() {
        // tag 128: the am_apple_beat_matched_rates incoming rate ramp uses this tag
        assertEquals(0.875, AppleAutomationRamp.value(0.5, 2.0, 10.0, 20.0, 128, 12.5), eps)
        assertEquals(1.25, AppleAutomationRamp.value(0.5, 2.0, 10.0, 20.0, 128, 15.0), eps)
        // the incoming rate ramp of the C reference: incoming_initial -> 1.0
        val incomingInitial = 0.8
        val sampled = AppleAutomationRamp.value(incomingInitial, 1.0, 4.0, 14.0, 128, 9.0)
        assertEquals(0.8 + 0.2 * 0.5, sampled, eps)
    }

    @Test
    fun exponentialRampInterpolatesInLog2Space() {
        // 0x81: exp2(log2(start) + u * (log2(end) - log2(start))) = start * (end/start)^u
        assertEquals(2.0, AppleAutomationRamp.value(1.0, 4.0, 0.0, 1.0, 129, 0.5), 1e-9)
        assertEquals(2.0 * sqrt(sqrt(4.0)), AppleAutomationRamp.value(2.0, 8.0, 0.0, 1.0, 129, 0.25), 1e-9)
        assertEquals(4.0, AppleAutomationRamp.value(1.0, 4.0, 0.0, 1.0, 129, 1.0), 1e-9)
        assertEquals(1.0, AppleAutomationRamp.value(1.0, 4.0, 0.0, 1.0, 129, 0.0), 1e-9)
    }

    @Test
    fun exponentialRampNeedsPositiveEndpoints() {
        // log2(0) = -inf: the mid-ramp interpolation becomes NaN on the hardware path as well
        assertTrue(AppleAutomationRamp.value(0.0, 4.0, 0.0, 1.0, 129, 0.5).isNaN())
        // the endpoints themselves are still mapped by exp2(log2(v)) = v
        assertEquals(0.0, AppleAutomationRamp.value(0.0, 4.0, 0.0, 1.0, 129, 0.0), 0.0)
        assertEquals(4.0, AppleAutomationRamp.value(0.0, 4.0, 0.0, 1.0, 129, 1.0), 1e-9)
    }

    @Test
    fun clampsOutsideTheTimeWindow() {
        // time >= end_time -> end_value; time <= start_time -> start_value (checked in that order)
        assertEquals(3.0, AppleAutomationRamp.value(0.0, 3.0, 1.0, 2.0, 0, 2.0), eps)
        assertEquals(3.0, AppleAutomationRamp.value(0.0, 3.0, 1.0, 2.0, 0, 99.0), eps)
        assertEquals(0.0, AppleAutomationRamp.value(0.0, 3.0, 1.0, 2.0, 0, 1.0), eps)
        assertEquals(0.0, AppleAutomationRamp.value(0.0, 3.0, 1.0, 2.0, 0, -99.0), eps)
    }

    @Test
    fun reversedTimeWindowIsAStepAtEndTime() {
        // start_time > end_time: time < end_time -> start_value, time >= end_time -> end_value
        // (the native code returns before the normalised interpolation in both cases)
        assertEquals(5.0, AppleAutomationRamp.value(5.0, 9.0, 2.0, 1.0, 128, 0.5), eps)
        assertEquals(9.0, AppleAutomationRamp.value(5.0, 9.0, 2.0, 1.0, 128, 1.5), eps)
    }

    @Test
    fun unorderedComparisonsFollowTheNativeBranches() {
        // fcmp time, end_time; b.pl is taken for NaN -> end_value
        assertEquals(1.0, AppleAutomationRamp.value(0.0, 1.0, 0.0, 1.0, 0, Double.NaN), eps)
        // NaN start_value propagates through the interpolation
        assertTrue(AppleAutomationRamp.value(Double.NaN, 1.0, 0.0, 1.0, 128, 0.5).isNaN())
    }

    @Test
    fun descendingValuesKeepTheirDirection() {
        // tag 0 fade-out 1 -> 0 over 169..171 s: start / quarter / end
        assertEquals(1.0, AppleAutomationRamp.value(1.0, 0.0, 169.0, 171.0, 0, 169.0), eps)
        assertEquals(sqrt(0.75), AppleAutomationRamp.value(1.0, 0.0, 169.0, 171.0, 0, 169.5), eps)
        assertEquals(0.0, AppleAutomationRamp.value(1.0, 0.0, 169.0, 171.0, 0, 171.0), eps)
        // tag 1 (u^2) on an increasing value ramp
        assertEquals(0.25, AppleAutomationRamp.value(0.0, 1.0, 0.0, 1.0, 1, 0.5), eps)
    }
}
