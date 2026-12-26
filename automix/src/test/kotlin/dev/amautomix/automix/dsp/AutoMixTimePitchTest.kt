package dev.amautomix.automix.dsp
import dev.amautomix.automix.bridge.*

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Pins the AUNewTimePitch port to the named constants and semantics of And-Mix's
 * new_time_pitch_*.c reference: the split FFT convention, the hop/debt timing, the transparent
 * rate==1 path (sample aligned, unity), the output duration at half/double rate, and the
 * phase-vocoder path staying finite while the rate changes.
 */
class AutoMixTimePitchTest {
    private fun sine(length: Int, frequency: Double, rate: Int = 44100, amplitude: Float = 0.4f): FloatArray =
        FloatArray(length) { index -> (amplitude * sin(2.0 * PI * frequency * index / rate)).toFloat() }

    private fun drainAll(render: AutoMixTimePitchRender, sink: MutableList<Float>, stereo: Boolean = false) {
        val left = FloatArray(2048)
        val right = FloatArray(2048)
        while (true) {
            val drained = render.drain(left, if (stereo) right else null, left.size)
            if (drained == 0) return
            for (index in 0 until drained) {
                sink.add(left[index])
                if (stereo) sink.add(right[index])
            }
        }
    }

    @Test
    fun fftForwardIsTwiceTheUnscaledDftAndInverseIsUnnormalized() {
        val length = 256
        val fft = AutoMixTimePitchFft(length)
        val real = FloatArray(length / 2)
        val imag = FloatArray(length / 2)
        val output = FloatArray(length)

        // DC: forward real[0] = 2 * sum(x) = 2N; no Nyquist energy.
        val ones = FloatArray(length) { 1.0f }
        fft.forward(ones, real, imag)
        assertEquals(2.0f * length, real[0], 1e-2f)
        assertEquals(0.0f, imag[0], 1e-3f)
        for (bin in 1 until length / 2) assertEquals(0.0f, real[bin], 1e-3f)

        // round trip: inverse(forward(x)) = 2N * x
        val input = FloatArray(length) { index ->
            (0.5 * sin(2.0 * PI * 7 * index / length) + 0.25 * cos(2.0 * PI * 19 * index / length)).toFloat()
        }
        fft.forward(input, real, imag)
        fft.inverse(real, imag, output)
        var maxError = 0f
        for (index in 0 until length) {
            val expected = (2.0 * length * input[index]).toFloat()
            maxError = maxOf(maxError, abs(output[index] - expected))
        }
        assertTrue(maxError < 2.0f, "fft round-trip error " + maxError)
    }

    @Test
    fun timingHopsFollowTheCWindowOverlapAndDebtRules() {
        val timing = AutoMixTimePitchTiming()
        timing.updateHops(2048, 8.0f, 1.0)
        assertEquals(256.0, timing.output, 0.0)
        assertEquals(256.0, timing.nominalInput, 0.0)
        assertEquals(256.0, timing.workingInput, 0.0)

        timing.updateHops(2048, 8.0f, 2.0)
        assertEquals(512.0, timing.nominalInput, 0.0)
        assertEquals(512.0, timing.workingInput, 0.0) // working += newNominal - oldNominal

        timing.updateHops(2048, 8.0f, 0.5)
        assertEquals(128.0, timing.nominalInput, 0.0)
        assertEquals(128.0, timing.workingInput, 0.0)

        // use_output_hop moves the working input to the output hop and records the debt
        timing.useOutputHop()
        assertEquals(256.0, timing.workingInput, 0.0)
        assertEquals(128, timing.debt)
        // repay: at most 25% of the nominal hop per call
        timing.repayHopDebt()
        assertEquals(96.0, timing.workingInput, 0.0)
        assertEquals(96, timing.debt)
        timing.repayHopDebt()
        timing.repayHopDebt()
        timing.repayHopDebt()
        // the last capped repayment still holds working = nominal - 32, and clears the debt
        assertEquals(0, timing.debt)
        assertEquals(96.0, timing.workingInput, 0.0)
        // with no debt left the next call restores the nominal hop
        timing.repayHopDebt()
        assertEquals(128.0, timing.workingInput, 0.0)
    }

    @Test
    fun rateOneIsSampleAlignedAndUnity() {
        val window = 2048
        val render = AutoMixTimePitchRender(window, stereo = false)
        val total = window * 6
        val input = sine(total, 440.0)
        val output = ArrayList<Float>()
        var cursor = 0
        while (cursor + window <= total) {
            val mid = input.copyOfRange(cursor, cursor + window)
            val advance = render.hop(mid, null, 1.0)
            assertEquals(256, advance, "rate 1 advance")
            cursor += advance
            drainAll(render, output)
        }
        assertTrue(output.size > window * 2, "expected a few windows of output, got " + output.size)
        var maxError = 0f
        for (index in window until output.size) {
            maxError = maxOf(maxError, abs(output[index] - input[index]))
        }
        // the transparent path stages window^2 * x / 3; eight overlapping Hann^2 windows sum to 3
        assertTrue(maxError < 0.01f, "identity max error " + maxError)
    }

    @Test
    fun rateScalesTheOutputDuration() {
        val window = 2048
        val total = window * 16
        val input = sine(total, 440.0)
        for (rate in doubleArrayOf(0.5, 2.0, 1.5)) {
            val render = AutoMixTimePitchRender(window, stereo = false)
            val output = ArrayList<Float>()
            var cursor = 0
            var consumed = 0
            while (cursor + window <= total) {
                val advance = render.hop(input.copyOfRange(cursor, cursor + window), null, rate)
                if (advance == 0) break
                cursor += advance
                consumed += advance
                drainAll(render, output)
            }
            val expected = consumed / rate
            assertTrue(abs(output.size - expected) <= window + 16, "rate " + rate + " consumed " + consumed + " output " + output.size + " expected ~" + expected)
        }
    }

    @Test
    fun changingRateNeverProducesNaN() {
        val window = 1024
        val render = AutoMixTimePitchRender(window, stereo = true)
        val rates = doubleArrayOf(1.0, 1.3, 0.5, 2.0, 0.75, 1.5, 4.0, 0.25, 1.0, 0.9)
        val total = window * 12
        val left = FloatArray(total) { index -> (0.3 * sin(2.0 * PI * 220.0 * index / 44100.0)).toFloat() }
        val right = FloatArray(total) { index -> (0.3 * cos(2.0 * PI * 330.0 * index / 44100.0)).toFloat() }
        val output = ArrayList<Float>()
        var cursor = 0
        var hopIndex = 0
        while (cursor + window <= total) {
            val rate = rates[hopIndex % rates.size]
            val advance = render.hop(
                left.copyOfRange(cursor, cursor + window),
                right.copyOfRange(cursor, cursor + window),
                rate,
            )
            if (advance == 0) break
            cursor += advance
            hopIndex += 1
            drainAll(render, output, stereo = true)
        }
        assertTrue(hopIndex > 10)
        for (value in output) {
            assertTrue(value.isFinite(), "non-finite output " + value)
            assertTrue(abs(value) < 8.0f, "runaway output " + value)
        }
        // out-of-contract rates refuse the hop without touching the timing
        val timingBefore = render.timing.output
        assertEquals(0, render.hop(FloatArray(window), null, 0.0))
        assertEquals(0, render.hop(FloatArray(window), null, 4.5))
        assertEquals(timingBefore, render.timing.output, 0.0)
    }

    @Test
    fun streamBuffersAreMovedThroughQueueProcessDrainAtRateOne() {
        val window = 2048
        val tp = AutoMixTimePitch(sampleRate = 44100, channelCount = 1, windowLength = window)
        val total = window * 4
        val input = sine(total, 330.0)
        val output = ArrayList<Float>()
        val outBuf = FloatArray(AutoMixTimePitch.STREAM_BLOCK)
        var pos = 0
        var guard = 0
        while (pos < total && guard++ < 10000) {
            val chunk = minOf(window, total - pos)
            pos += tp.queueFloat(input.copyOfRange(pos, pos + chunk), chunk)
            while (true) {
                val consumed = tp.process(1.0)
                while (true) {
                    val drained = tp.drain(outBuf, outBuf.size)
                    if (drained == 0) break
                    for (index in 0 until drained) output.add(outBuf[index])
                }
                if (consumed == 0) break
            }
        }
        tp.finish()
        var flushGuard = 0
        while (flushGuard++ < 1000) {
            val consumed = tp.process(1.0)
            while (true) {
                val drained = tp.drain(outBuf, outBuf.size)
                if (drained == 0) break
                for (index in 0 until drained) output.add(outBuf[index])
            }
            if (consumed == 0) break
        }
        assertTrue(output.size >= total - window, "stream output " + output.size)
        assertTrue(output.size <= total + window)
        var maxError = 0f
        for (index in window until (output.size - window)) {
            maxError = maxOf(maxError, abs(output[index] - input[index]))
        }
        assertTrue(maxError < 0.01f, "stream identity max error " + maxError)
    }

    @Test
    fun stereoShortStreamKeepsFiniteUnityAtRateOne() {
        val window = 1024
        val tp = AutoMixTimePitch(sampleRate = 48000, channelCount = 2, windowLength = window)
        val total = window * 4
        val interleaved = FloatArray(total * 2) { index ->
            val frame = index / 2
            if (index % 2 == 0) {
                (0.3 * sin(2.0 * PI * 440.0 * frame / 48000.0)).toFloat()
            } else {
                (-0.3 * sin(2.0 * PI * 440.0 * frame / 48000.0)).toFloat()
            }
        }
        val output = ArrayList<Float>()
        val outBuf = FloatArray(AutoMixTimePitch.STREAM_BLOCK * 2)
        var pos = 0 // frames
        var guard = 0
        while (pos < total && guard++ < 10000) {
            val chunk = minOf(window, total - pos)
            val pcm = FloatArray(chunk * 2)
            for (index in 0 until chunk * 2) pcm[index] = interleaved[pos * 2 + index]
            val accepted = tp.queueFloat(pcm, chunk)
            pos += accepted
            while (true) {
                val consumed = tp.process(1.0)
                while (true) {
                    val drained = tp.drain(outBuf, outBuf.size / 2)
                    if (drained == 0) break
                    for (frame in 0 until drained) {
                        output.add(outBuf[frame * 2])
                        output.add(outBuf[frame * 2 + 1])
                    }
                }
                if (consumed == 0) break
            }
        }
        tp.finish()
        var flushGuard = 0
        while (flushGuard++ < 1000) {
            val consumed = tp.process(1.0)
            while (true) {
                val drained = tp.drain(outBuf, outBuf.size / 2)
                if (drained == 0) break
                for (frame in 0 until drained) {
                    output.add(outBuf[frame * 2])
                    output.add(outBuf[frame * 2 + 1])
                }
            }
            if (consumed == 0) break
        }
        val frames = output.size / 2
        assertTrue(frames >= total - window, "stereo output frames " + frames)
        for (value in output) assertTrue(value.isFinite(), "non-finite " + value)
        // left = +sine, right = -sine survive the M/S matrix & unity path
        var maxError = 0f
        for (frame in window until (frames - window)) {
            maxError = maxOf(maxError, abs(output[frame * 2] - interleaved[frame * 2]))
            maxError = maxOf(maxError, abs(output[frame * 2 + 1] - interleaved[frame * 2 + 1]))
        }
        assertTrue(maxError < 0.01f, "stereo identity max error " + maxError)
    }

    @Test
    fun shortInputRoundTripsThroughTheSixteenBitQueueAtRateOne() {
        val window = 1024
        val tp = AutoMixTimePitch(sampleRate = 44100, channelCount = 1, windowLength = window)
        val total = window * 3
        val input = ShortArray(total) { index ->
            (12000.0 * sin(2.0 * PI * 300.0 * index / 44100.0)).toInt().toShort()
        }
        val collected = ArrayList<Short>()
        val outBuf = ShortArray(AutoMixTimePitch.STREAM_BLOCK)
        var pos = 0
        var guard = 0
        while (pos < total && guard++ < 10000) {
            val chunk = minOf(window, total - pos)
            pos += tp.queue(input.copyOfRange(pos, pos + chunk), chunk)
            while (true) {
                val consumed = tp.process(1.0)
                while (true) {
                    val drained = tp.drain16(outBuf, outBuf.size)
                    if (drained == 0) break
                    for (index in 0 until drained) collected.add(outBuf[index])
                }
                if (consumed == 0) break
            }
        }
        tp.finish()
        var flushGuard = 0
        while (flushGuard++ < 1000) {
            val consumed = tp.process(1.0)
            while (true) {
                val drained = tp.drain16(outBuf, outBuf.size)
                if (drained == 0) break
                for (index in 0 until drained) collected.add(outBuf[index])
            }
            if (consumed == 0) break
        }
        assertTrue(collected.size >= total - window, "short output " + collected.size)
        var maxError = 0
        for (index in window until (collected.size - window)) {
            maxError = maxOf(maxError, abs(collected[index].toInt() - input[index].toInt()))
        }
        // queue scales by 1/32768, drain16 by 32768 with roundf; only float rounding remains
        assertTrue(maxError <= 2, "short identity max error " + maxError)
    }
}
