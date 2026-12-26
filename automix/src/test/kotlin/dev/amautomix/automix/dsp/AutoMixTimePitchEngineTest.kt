package dev.amautomix.automix.dsp

import dev.amautomix.automix.bridge.AutoMixRateLane
import dev.amautomix.automix.bridge.AutoMixRateStep
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AutoMixTimePitchEngineTest {
    private val pcm16Format = AutoMixPcmFormat(48_000, 2, AutoMixPcmEncoding.PCM_16BIT)
    private val pcmFloatFormat = AutoMixPcmFormat(48_000, 2, AutoMixPcmEncoding.PCM_FLOAT)

    private fun pcm16Sine(frames: Int, sampleRate: Int = 48_000): ByteBuffer {
        val buf = ByteBuffer.allocateDirect(frames * 2 * Short.SIZE_BYTES).order(ByteOrder.nativeOrder())
        for (frame in 0 until frames) {
            val s = (sin(2.0 * PI * 440.0 * frame / sampleRate) * 16_000.0).toInt().toShort()
            buf.putShort(s).putShort(s)
        }
        buf.flip()
        return buf
    }

    private fun pcmFloatSine(frames: Int, sampleRate: Int = 48_000): ByteBuffer {
        val buf = ByteBuffer.allocateDirect(frames * 2 * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
        for (frame in 0 until frames) {
            val s = (0.5 * sin(2.0 * PI * 440.0 * frame / sampleRate)).toFloat()
            buf.putFloat(s).putFloat(s)
        }
        buf.flip()
        return buf
    }

    @Test
    fun unitySpeedIsBitExactPassThroughAndIdentityClockMapping() {
        val engine = AutoMixTimePitchEngine()
        assertTrue(engine.configure(pcm16Format))
        val input = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder())
        input.putShort(1000).putShort(-1000).putShort(12345).putShort(-23456).flip()
        val expected = ByteArray(8).also { input.duplicate().get(it) }
        input.rewind()

        engine.queueInput(input)
        val output = engine.getOutput()
        val actual = ByteArray(output.remaining()).also { output.get(it) }

        assertFalse(engine.isEngaged)
        assertArrayEquals(expected, actual)
        assertEquals(0.0, engine.inputFramesForOutput(0.0), 1e-9)
        assertEquals(12_345.5, engine.inputFramesForOutput(12_345.5), 1e-9)
    }

    @Test
    fun firstNonUnityRateEngagesEngineAndMapsDurations() {
        val engine = AutoMixTimePitchEngine()
        assertTrue(engine.configure(pcm16Format))
        engine.setSpeed(2f)
        // First block builds the 7/8-window warmup history; second block engages stretcher.
        engine.queueInput(ByteBuffer.allocateDirect(4096 * 4).order(ByteOrder.nativeOrder()))
        engine.getOutput()
        engine.queueInput(ByteBuffer.allocateDirect(4096 * 4).order(ByteOrder.nativeOrder()))
        engine.getOutput()

        assertTrue(engine.isEngaged)
        assertEquals(2_000L, engine.mediaDurationForPlayoutUs(1_000L))
        assertEquals(500L, engine.getDurationAfterProcessorApplied(1_000L))
    }

    @Test
    fun ledgerTracksAccelerationWithoutDrift() {
        val engine = AutoMixTimePitchEngine()
        assertTrue(engine.configure(pcm16Format))
        engine.setSpeed(2.0f)

        // Warmup block (4096 frames passed through 1:1)
        val warmupFrames = 4_096
        engine.queueInput(pcm16Sine(warmupFrames))
        val warmupOut = engine.getOutput().remaining() / 4
        assertEquals(warmupFrames, warmupOut)
        assertFalse(engine.isEngaged)

        // Feed 48,000 frames (1 second of source audio) at 2.0x -> ~24,000 output frames
        var totalOutputFrames = warmupOut.toLong()
        repeat(12) {
            engine.queueInput(pcm16Sine(4_000))
            totalOutputFrames += engine.getOutput().remaining() / 4
        }
        assertTrue(engine.isEngaged)
        assertTrue(totalOutputFrames > warmupFrames + 15_000)

        // Before engagement: 1:1 identity
        assertEquals(2_048.0, engine.inputFramesForOutput(2_048.0), 1e-6)
        assertEquals(warmupFrames.toDouble(), engine.inputFramesForOutput(warmupFrames.toDouble()), 1e-6)

        // Inside the 2.0x segment: every delta output frame advances 2.0 input frames
        val probeA = warmupFrames + 4_000.0
        val probeB = warmupFrames + 14_000.0
        val mappedA = engine.inputFramesForOutput(probeA)
        val mappedB = engine.inputFramesForOutput(probeB)
        assertEquals(warmupFrames + 4_000.0 * 2.0, mappedA, 128.0)
        assertEquals(warmupFrames + 14_000.0 * 2.0, mappedB, 128.0)
        // Differential rate between two points in steady 2.0x must be exact 2.0
        assertEquals(2.0, (mappedB - mappedA) / (probeB - probeA), 1e-3)
    }

    @Test
    fun ledgerTracksDecelerationWithoutDrift() {
        val engine = AutoMixTimePitchEngine()
        assertTrue(engine.configure(pcmFloatFormat))
        engine.setSpeed(0.5f)

        val warmupFrames = 4_096
        engine.queueInput(pcmFloatSine(warmupFrames))
        var totalOutputFrames = (engine.getOutput().remaining() / 8).toLong()
        assertEquals(warmupFrames.toLong(), totalOutputFrames)

        // Feed 24,000 source frames at 0.5x -> ~48,000 output frames
        repeat(12) {
            engine.queueInput(pcmFloatSine(2_000))
            totalOutputFrames += engine.getOutput().remaining() / 8
        }
        assertTrue(engine.isEngaged)
        assertTrue(totalOutputFrames > warmupFrames + 30_000)

        val probeA = warmupFrames + 5_000.0
        val probeB = warmupFrames + 25_000.0
        val mappedA = engine.inputFramesForOutput(probeA)
        val mappedB = engine.inputFramesForOutput(probeB)
        assertEquals(warmupFrames + 5_000.0 * 0.5, mappedA, 128.0)
        assertEquals(warmupFrames + 25_000.0 * 0.5, mappedB, 128.0)
        assertEquals(0.5, (mappedB - mappedA) / (probeB - probeA), 1e-3)
    }

    @Test
    fun ledgerTracksVariableRateThenReturningToUnityAndRingWraparound() {
        val engine = AutoMixTimePitchEngine()
        assertTrue(engine.configure(pcm16Format))
        engine.setSpeed(1.5f)

        // Warmup 4096 frames
        engine.queueInput(pcm16Sine(4_096))
        var totalOut = (engine.getOutput().remaining() / 4).toLong()

        // Phase 1: 1.5x for 24,000 source frames (~16,000 output frames)
        repeat(6) {
            engine.queueInput(pcm16Sine(4_000))
            totalOut += engine.getOutput().remaining() / 4
        }
        assertTrue(engine.isEngaged)
        val outAfterFast = totalOut.toDouble()
        val inAfterFast = engine.inputFramesForOutput(outAfterFast)

        // Phase 2: return to 1.0x for 300,000 frames (> 580 hops -> wraps the 512-entry ring buffer)
        engine.setSpeed(1.0f)
        repeat(75) {
            engine.queueInput(pcm16Sine(4_000))
            totalOut += engine.getOutput().remaining() / 4
        }
        val outAfterUnity = totalOut.toDouble()
        val deltaOutUnity = outAfterUnity - outAfterFast
        assertTrue(deltaOutUnity > 280_000.0)

        // Recent points inside the 1.0x phase must preserve exact cumulative input offset with slope 1.0
        val probe1 = outAfterUnity - 20_000.0
        val probe2 = outAfterUnity - 2_000.0
        val in1 = engine.inputFramesForOutput(probe1)
        val in2 = engine.inputFramesForOutput(probe2)
        assertEquals(1.0, (in2 - in1) / (probe2 - probe1), 1e-4)

        // Total cumulative input offset from fast phase must not have drifted during 1.0x phase
        val expectedInAtEnd = inAfterFast + deltaOutUnity
        assertEquals(expectedInAtEnd, engine.inputFramesForOutput(outAfterUnity), 512.0)

        // Flush clears ledger and disengages engine -> reverts to exact identity
        engine.flush()
        assertFalse(engine.isEngaged)
        assertEquals(99_999.0, engine.inputFramesForOutput(99_999.0), 1e-9)

        // Reset also clears cleanly
        engine.reset()
        assertFalse(engine.isEngaged)
        assertEquals(42.5, engine.inputFramesForOutput(42.5), 1e-9)
    }

    @Test
    fun ledgerPreservesCumulativeOffsetAfterLongUnityTailPast512And2048Hops() {
        val engine = AutoMixTimePitchEngine()
        assertTrue(engine.configure(pcmFloatFormat))
        engine.setSpeed(1.05f)

        // Warmup 4096 frames + 2 seconds stretched at 1.05x (~96,000 input frames).
        engine.queueInput(pcmFloatSine(4_096))
        var totalOut = (engine.getOutput().remaining() / 8).toLong()
        repeat(24) {
            engine.queueInput(pcmFloatSine(4_000))
            totalOut += engine.getOutput().remaining() / 8
        }
        assertTrue(engine.isEngaged)
        val outAfterStretch = totalOut.toDouble()
        val inAfterStretch = engine.inputFramesForOutput(outAfterStretch)
        val stretchDelta = inAfterStretch - outAfterStretch
        assertTrue(stretchDelta > 3_500.0, "expected positive frame lead from 1.05x stretch, got $stretchDelta")

        // Continue at 1.0x for 6 seconds (> 512 hops): both mid-history and tail must preserve cumulative offset.
        engine.setSpeed(1.0f)
        repeat(72) {
            engine.queueInput(pcmFloatSine(4_000))
            totalOut += engine.getOutput().remaining() / 8
        }
        val outAfter6s = totalOut.toDouble()
        assertEquals(inAfterStretch + (outAfter6s - outAfterStretch), engine.inputFramesForOutput(outAfter6s), 512.0)
        // With LEDGER_CAPACITY = 2048, the point right after stretch is still retained in the ring without wraparound.
        assertEquals(inAfterStretch, engine.inputFramesForOutput(outAfterStretch), 1e-6)

        // Continue another 20 seconds at 1.0x (crossing 2048-entry ring wraparound): cumulative offset still stays locked.
        repeat(240) {
            engine.queueInput(pcmFloatSine(4_000))
            totalOut += engine.getOutput().remaining() / 8
        }
        val outAfter26s = totalOut.toDouble()
        assertEquals(inAfterStretch + (outAfter26s - outAfterStretch), engine.inputFramesForOutput(outAfter26s), 512.0)
    }

    @Test
    fun unifiedEngineChainRunsEffectTimePitchAndSmartPcmTailEndToEnd() {
        val format = AutoMixPcmFormat(48_000, 2, AutoMixPcmEncoding.PCM_FLOAT)
        val effectState = AutoMixEffectState()
        val filterState = AutoMixFilterState()
        val smartState = AutoMixSmartState()
        smartState.activate(
            style = 33,
            outgoingStartSec = 0.0,
            outgoingEndSec = 0.5,
            incomingStartSec = 0.0,
            incomingEndSec = 0.5,
        )

        val effectEngine = AutoMixEffectEngine(effectState, filterState)
        val timePitchEngine = AutoMixTimePitchEngine(effectState)
        val smartEngine = AutoMixSmartPcmEngine(smartState)

        assertTrue(effectEngine.configure(format))
        assertTrue(timePitchEngine.configure(format))
        assertTrue(smartEngine.configure(format))
        effectEngine.flush(0L)
        timePitchEngine.flush(0L)
        smartEngine.flush(0L)

        // Feed 0.5 s of stereo float sine through Effect -> TimePitch -> SmartPcm
        var totalMainBytes = 0
        repeat(10) {
            val chunk = pcmFloatSine(2_400)
            effectEngine.queueInput(chunk)
            val afterEffect = effectEngine.getOutput()
            if (afterEffect.hasRemaining()) timePitchEngine.queueInput(afterEffect)
            val afterPitch = timePitchEngine.getOutput()
            if (afterPitch.hasRemaining()) smartEngine.queueInput(afterPitch)
            totalMainBytes += smartEngine.getOutput().remaining()
        }
        assertEquals(24_000 * 8, totalMainBytes)

        // Propagate EOS through all 3 stages; SmartPcm must synthesize the 6.5 s tail
        effectEngine.queueEndOfStream()
        timePitchEngine.queueEndOfStream()
        val tailFromPitch = timePitchEngine.getOutput()
        if (tailFromPitch.hasRemaining()) smartEngine.queueInput(tailFromPitch)
        smartEngine.queueEndOfStream()

        var tailBytes = 0
        var tailEnergy = 0.0
        var guard = 0
        while (!smartEngine.isEnded() && guard++ < 1_000) {
            val out = smartEngine.getOutput().order(ByteOrder.nativeOrder())
            tailBytes += out.remaining()
            while (out.remaining() >= Float.SIZE_BYTES) {
                val sample = out.float
                tailEnergy += abs(sample).toDouble()
            }
        }
        assertTrue(effectEngine.isEnded())
        assertTrue(timePitchEngine.isEnded())
        assertTrue(smartEngine.isEnded())
        assertTrue(smartState.tailFinished)
        // 6.5 s tail at 48 kHz * 8 bytes/frame = 2,496,000 bytes
        assertEquals(312_000 * 8, tailBytes)
        assertTrue(tailEnergy > 1.0)
    }

    @Test
    fun engagingNonUnityRatesHasSeamless48kHzFloatSineContinuity() {
        val sampleRate = 48_000
        val amp = 0.8
        val rates = doubleArrayOf(1.00267, 1.3285776, 0.87634236)

        fun stereoSineBlock(startFrame: Long, frames: Int): ByteBuffer {
            val buf = ByteBuffer.allocateDirect(frames * 2 * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
            for (i in 0 until frames) {
                val angle = 2.0 * PI * 440.0 * (startFrame + i) / sampleRate
                buf.putFloat((amp * sin(angle)).toFloat()).putFloat((amp * cos(angle)).toFloat())
            }
            buf.flip()
            return buf
        }

        fun maxAdjacentDiff(samples: List<Float>): Float {
            var maxDiff = 0f
            var i = 2
            while (i + 1 < samples.size) {
                maxDiff = maxOf(maxDiff, abs(samples[i] - samples[i - 2]))
                maxDiff = maxOf(maxDiff, abs(samples[i + 1] - samples[i - 1]))
                i += 2
            }
            return maxDiff
        }

        // Case A: pitchRateLane with non-unity rate starting at 0.5s (tests early transparent pre-warm + switch).
        for (rate in rates) {
            val state = AutoMixEffectState()
            val lane = AutoMixRateLane(
                songStartSec = 0.5,
                songEndSec = 2.0,
                startRate = rate,
                endRate = rate,
                steps = listOf(AutoMixRateStep(0.5, 2.0, rate.toFloat())),
            )
            state.publishPitchPlan(lane, 1.0f)
            val engine = AutoMixTimePitchEngine(state)
            assertTrue(engine.configure(pcmFloatFormat))
            engine.flush(0L)

            val output = ArrayList<Float>(sampleRate * 2)
            var fedFrames = 0L
            var engagedBeforeStart = false
            val totalFrames = sampleRate // 1.0 s
            while (fedFrames < totalFrames) {
                val chunk = minOf(1024L, totalFrames - fedFrames).toInt()
                engine.queueInput(stereoSineBlock(fedFrames, chunk))
                fedFrames += chunk
                if (fedFrames < sampleRate / 2 && engine.isEngaged) {
                    engagedBeforeStart = true
                }
                val out = engine.getOutput().order(ByteOrder.nativeOrder())
                while (out.hasRemaining()) output.add(out.float)
            }
            assertTrue(engagedBeforeStart, "rate=$rate should pre-warm engine ahead of firstNonUnityStart")
            val maxDiff = maxAdjacentDiff(output)
            assertTrue(maxDiff < 0.10f, "lane rate=$rate maxDiff=$maxDiff exceeded 0.10")
        }

        // Case B: direct setSpeed(rate) switch right after 7/8-window passthrough (no pre-warm lead).
        for (rate in rates) {
            val engine = AutoMixTimePitchEngine()
            assertTrue(engine.configure(pcmFloatFormat))
            engine.setSpeed(1.0f)

            val output = ArrayList<Float>(sampleRate * 2)
            var fedFrames = 0L
            // 4800 frames (> 3584 = 7/8 window) at 1.0x passthrough.
            while (fedFrames < 4_800L) {
                val chunk = minOf(1024L, 4_800L - fedFrames).toInt()
                engine.queueInput(stereoSineBlock(fedFrames, chunk))
                fedFrames += chunk
                val out = engine.getOutput().order(ByteOrder.nativeOrder())
                while (out.hasRemaining()) output.add(out.float)
            }
            assertFalse(engine.isEngaged)

            // Switch directly to non-unity rate and continue feeding 0.5 s of continuous sine.
            engine.setSpeed(rate.toFloat())
            val endFrames = fedFrames + sampleRate / 2
            while (fedFrames < endFrames) {
                val chunk = minOf(1024L, endFrames - fedFrames).toInt()
                engine.queueInput(stereoSineBlock(fedFrames, chunk))
                fedFrames += chunk
                val out = engine.getOutput().order(ByteOrder.nativeOrder())
                while (out.hasRemaining()) output.add(out.float)
            }
            assertTrue(engine.isEngaged)
            val maxDiff = maxAdjacentDiff(output)
            assertTrue(maxDiff < 0.10f, "direct rate=$rate maxDiff=$maxDiff exceeded 0.10")
        }
    }
}
