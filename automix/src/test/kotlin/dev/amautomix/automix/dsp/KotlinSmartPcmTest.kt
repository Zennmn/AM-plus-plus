package dev.amautomix.automix.dsp
import dev.amautomix.automix.bridge.*

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

class KotlinSmartPcmTest {
    @Test
    fun failedOrUnsupportedSmartProcessingKeepsDryAudioOnlyBeforeTheTail() {
        for (channels in 1..2) {
            val state = AutoMixSmartState()
            // Mono is unsupported. Stereo has an invalid region and cannot create the effect.
            state.activate(44, if (channels == 1) 0.0 else 0.5, 0.5, 0.0, 1.0)
            val engine = AutoMixSmartPcmEngine(state)
            engine.configure(8000, channels, AutoMixPcmEncoding.PCM_16BIT)
            engine.flush(499_750L) // Two frames before the outgoing region ends.
            repeat(2) { block ->
                val bytes = ByteArray(8 * channels) { 42 }
                val input = ByteBuffer.wrap(bytes)
                engine.queueInput(input)
                assertFalse(input.hasRemaining())
                val actual = ByteArray(bytes.size)
                engine.getOutput().get(actual)
                bytes.fill(0, if (block == 0) 4 * channels else 0)
                assertArrayEquals(bytes, actual)
                assertTrue(state.tailFinished)
            }
        }
    }

    @Test
    fun smartTailSilencesTheRestOfTheLastBlockAndLaterBlocks() {
        val effect = KotlinSmartPcm(33, 8000, 0.0, 0.5, 0.0, 0.5)
        for (offset in listOf(-2L, 2L)) {
            val data = ByteArray(40) { 42 }
            val pcm = ByteBuffer.wrap(data).order(ByteOrder.nativeOrder()).apply { position(8) }
            assertTrue(effect.process(pcm, 4, 4, effect.tailEndFrame() + offset))
            assertTrue(effect.tailFinished())
            assertTrue(data.take(8).all { it == 42.toByte() })
            assertTrue(data.drop(8).all { it == 0.toByte() })
        }
    }

    @Test
    fun style33RendersActiveWindowAndDrainsTheTail() {
        val rate = 8000
        val engine = KotlinSmartPcm(33, rate, 0.0, 0.5, 1.0, 2.0)
        assertEquals(0L, engine.startFrame())
        // 6 s high decay + 0.5 s safety margin.
        assertEquals(4000L + 52_000L, engine.tailEndFrame())
        assertFalse(engine.tailFinished())

        val frames = 4000
        val bytes = frames * 2 * 2
        val active = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder())
        for (index in 0 until frames) {
            val sample = (0.25 * sin(2.0 * PI * 220.0 * index / rate)).toFloat()
            active.putShort((sample * 32767).toInt().toShort())
            active.putShort((sample * 32767).toInt().toShort())
        }
        active.position(0)
        assertTrue(engine.process(active, frames, 2, 0))
        active.position(0)
        var activePeak = 0
        repeat(frames) {
            activePeak = maxOf(activePeak, kotlin.math.abs(active.getShort().toInt()))
            active.getShort()
        }
        assertTrue(activePeak > 0, "active window must not be silent")

        // Drain the 6.5 s tail with zero excitation. The reverb state must emit non-zero audio.
        val tail = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder())
        var tailPeak = 0
        var position = frames.toLong()
        while (position < engine.tailEndFrame()) {
            val count = minOf(frames, (engine.tailEndFrame() - position).toInt())
            tail.clear()
            for (index in 0 until count * 2) tail.putShort(0)
            tail.position(0)
            assertTrue(engine.process(tail, count, 2, position))
            tail.position(0)
            repeat(count) {
                tailPeak = maxOf(tailPeak, kotlin.math.abs(tail.getShort().toInt()))
                tail.getShort()
            }
            position += count
        }
        assertTrue(tailPeak > 0, "reverb tail must contain audio")
        assertTrue(engine.tailFinished())
        assertEquals(engine.tailEndFrame(), engine.processedThroughFrame())
    }

    @Test
    fun stylesWithoutOutgoingReverbAreDry() {
        val engine = KotlinSmartPcm(3, 8000, 0.0, 0.5, 1.0, 2.0)
        val frames = 128
        val buffer = ByteBuffer.allocateDirect(frames * 2 * 2).order(ByteOrder.nativeOrder())
        for (index in 0 until frames * 2) buffer.putShort((index * 31).toShort())
        buffer.position(0)
        assertTrue(engine.process(buffer, frames, 2, 0))
        buffer.position(0)
        for (index in 0 until frames * 2) {
            assertEquals((index * 31).toShort().toInt(), buffer.getShort().toInt())
        }
    }

    @Test
    fun targetSmartSampleAndRingsMatchThePostStepGolden() {
        val rate = 44100
        val engine = KotlinSmartPcm(33, rate, 0.0, 0.5, 1.0, 2.0)
        val sample = engine.currentReverbSample
        // Target smart_reverb_return.c dynamic sample at region start + 1e-6 (smoke.c):
        // zero-length steps give high 6 / low 5 / min .9 / wet 100 / return 1; max .05 is
        // the catalogue default; seed is 1.
        assertEquals(6.0f, sample.reverb.highDecay, 0f)
        assertEquals(5.0f, sample.reverb.lowDecay, 0f)
        assertEquals(0.9f, sample.reverb.minimumDelay, 0f)
        assertEquals(0.05f, sample.reverb.maximumDelay, 0f)
        assertEquals(100.0f, sample.reverb.wetPercent, 0f)
        assertEquals(1.0f, sample.reverb.gainDb, 0f)
        assertEquals(1.0f, sample.reverb.seed, 0f)
        assertTrue(sample.reverb.randomize)
        assertEquals(1.0f, sample.returnGain, 0f)
        // Max decay 6 s + 0.5 s safety margin = 6.5 s after the .5 s outgoing end.
        assertEquals(22_050L + 286_650L, engine.tailEndFrame())

        val frames = 128
        val buffer = ByteBuffer.allocateDirect(frames * 2 * 2).order(ByteOrder.nativeOrder())
        for (index in 0 until frames * 2) buffer.putShort(0)
        buffer.position(0)
        assertTrue(engine.process(buffer, frames, 2, 0))
        assertArrayEquals(
            intArrayOf(
                39703, 31063, 27449, 21317, 17539, 14221, 13093, 10567,
                8161, 7253, 5737, 4783, 3853, 3313, 2671, 2207,
            ),
            engine.reverbDelayFrames,
        )
    }

    @Test
    fun sendRampIsZeroToThreeQuarterOverTwoSecondsOrTheRegion() {
        val longRegion = KotlinSmartPcm(33, 8000, 0.0, 4.0, 4.0, 5.0)
        assertEquals(0.0f, longRegion.sendGainAt(0.0), 1e-6f)
        assertEquals(0.1875f, longRegion.sendGainAt(0.5), 1e-6f)
        assertEquals(0.375f, longRegion.sendGainAt(1.0), 1e-6f)
        assertEquals(0.5625f, longRegion.sendGainAt(1.5), 1e-6f)
        assertEquals(0.75f, longRegion.sendGainAt(2.0), 1e-6f)
        assertEquals(0.75f, longRegion.sendGainAt(3.0), 1e-6f)

        // Ramp end clamps to a shorter outgoing region (target resolve_rate_ramp).
        val shortRegion = KotlinSmartPcm(33, 8000, 10.0, 11.0, 11.0, 12.0)
        assertEquals(0.0f, shortRegion.sendGainAt(10.0), 1e-6f)
        assertEquals(0.375f, shortRegion.sendGainAt(10.5), 1e-6f)
        assertEquals(0.75f, shortRegion.sendGainAt(11.0), 1e-6f)
        assertEquals(0.75f, shortRegion.sendGainAt(12.0), 1e-6f)
    }

    @Test
    fun style44SharesTheStyle33OutgoingReverbAndTail() {
        val rate = 8000
        val frames = 1024
        val samples = ShortArray(frames * 2) { index ->
            val frame = index / 2
            val value = 0.3 * sin(2.0 * PI * 220.0 * frame / rate)
            (value * 32767).toInt().toShort()
        }
        val style33 = KotlinSmartPcm(33, rate, 0.0, 0.5, 1.0, 2.0)
        val style44 = KotlinSmartPcm(44, rate, 0.0, 0.5, 1.0, 2.0)
        val buffer33 = ByteBuffer.allocateDirect(frames * 2 * 2).order(ByteOrder.nativeOrder())
        val buffer44 = ByteBuffer.allocateDirect(frames * 2 * 2).order(ByteOrder.nativeOrder())
        for (index in samples.indices) {
            buffer33.putShort(index * 2, samples[index])
            buffer44.putShort(index * 2, samples[index])
        }
        buffer33.position(0)
        buffer44.position(0)
        assertTrue(style33.process(buffer33, frames, 2, 0))
        assertTrue(style44.process(buffer44, frames, 2, 0))
        val out33 = ShortArray(frames * 2) { buffer33.getShort(it * 2) }
        val out44 = ShortArray(frames * 2) { buffer44.getShort(it * 2) }
        assertArrayEquals(out33, out44)
        assertArrayEquals(style33.reverbDelayFrames, style44.reverbDelayFrames)

        // Drain one tail block after effectEnd (0.5 s = 4000 frames).
        val tailStart = 4000L
        val tailCount = 128
        val tail33 = ByteBuffer.allocateDirect(tailCount * 2 * 2).order(ByteOrder.nativeOrder())
        val tail44 = ByteBuffer.allocateDirect(tailCount * 2 * 2).order(ByteOrder.nativeOrder())
        for (index in 0 until tailCount * 2) {
            tail33.putShort(index * 2, 0)
            tail44.putShort(index * 2, 0)
        }
        tail33.position(0)
        tail44.position(0)
        assertTrue(style33.process(tail33, tailCount, 2, tailStart))
        assertTrue(style44.process(tail44, tailCount, 2, tailStart))
        for (index in 0 until tailCount * 2) {
            assertEquals(tail33.getShort(index * 2).toInt(), tail44.getShort(index * 2).toInt())
        }
    }

    @Test
    fun resetRestartsTheEffectFromCleanReverbState() {
        val rate = 8000
        val frames = 512
        fun render(engine: KotlinSmartPcm): ShortArray {
            val buffer = ByteBuffer.allocateDirect(frames * 2 * 2).order(ByteOrder.nativeOrder())
            for (frame in 0 until frames) {
                val sample = (0.25 * sin(2.0 * PI * 220.0 * frame / rate) * 32767).toInt().toShort()
                buffer.putShort(frame * 4, sample)
                buffer.putShort(frame * 4 + 2, sample)
            }
            buffer.position(0)
            assertTrue(engine.process(buffer, frames, 2, 0))
            return ShortArray(frames * 2) { buffer.getShort(it * 2) }
        }
        val engine = KotlinSmartPcm(33, rate, 0.0, 1.0, 2.0, 3.0)
        val first = render(engine)
        val fresh = render(KotlinSmartPcm(33, rate, 0.0, 1.0, 2.0, 3.0))
        assertArrayEquals(first, fresh)
        assertEquals(frames.toLong(), engine.processedThroughFrame())

        engine.reset()
        assertEquals(-1L, engine.processedThroughFrame())
        val afterReset = render(engine)
        assertArrayEquals(first, afterReset)
    }

    @Test
    fun smart44CrossingStartFrameHasNoColdStartSpike() {
        val sampleRate = 48_000
        val amp = 0.8
        val smartState = AutoMixSmartState()
        smartState.activate(
            style = 44,
            outgoingStartSec = 10.0,
            outgoingEndSec = 15.0,
            incomingStartSec = 0.0,
            incomingEndSec = 5.0,
        )
        val engine = AutoMixSmartPcmEngine(smartState)
        assertTrue(engine.configure(AutoMixPcmFormat(sampleRate, 2, AutoMixPcmEncoding.PCM_FLOAT)))
        // Start 200 ms before startFrameValue (480,000) and run 500 ms across the boundary.
        engine.flush(9_800_000L)

        val totalFrames = (sampleRate * 0.5).toInt()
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
            engine.queueInput(buf)
            val out = engine.getOutput().order(ByteOrder.nativeOrder())
            for (i in 0 until chunk * 2) output[offset * 2 + i] = out.float
            offset += chunk
        }
        var maxDiff = 0f
        for (frame in 1 until totalFrames) {
            maxDiff = maxOf(maxDiff, kotlin.math.abs(output[frame * 2] - output[(frame - 1) * 2]))
            maxDiff = maxOf(maxDiff, kotlin.math.abs(output[frame * 2 + 1] - output[(frame - 1) * 2 + 1]))
        }
        assertTrue(maxDiff < 0.10f, "Smart 44 startFrame crossing maxDiff=$maxDiff exceeded 0.10")
    }
}
