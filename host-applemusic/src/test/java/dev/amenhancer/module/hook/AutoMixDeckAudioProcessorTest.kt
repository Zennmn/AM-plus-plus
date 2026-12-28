package dev.amenhancer.module.hook

import dev.amautomix.automix.bridge.AutoMixLaneFilter
import dev.amautomix.automix.bridge.AutoMixRateLane
import dev.amautomix.automix.bridge.AutoMixRateStep
import dev.amautomix.automix.bridge.AutoMixStyleFilters
import dev.amautomix.automix.bridge.CupertinoAutoMixDecision
import dev.amautomix.automix.bridge.SmartAutoMixPlan
import dev.amautomix.automix.catalog.Curve
import dev.amautomix.automix.catalog.StyleCatalog
import dev.amautomix.automix.dsp.AutoMixFilterSettings
import dev.amautomix.automix.dsp.AutoMixPcmEncoding
import dev.amautomix.automix.dsp.AutoMixTimePitchEngine
import dev.amautomix.automix.planner.PlannerCore
import dev.amautomix.automix.scheduler.LaneExpander
import dev.amautomix.automix.scheduler.ResolvedRamp
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoMixDeckAudioProcessorTest {
    private fun beat(ramps: List<ResolvedRamp>, speed: Float = 1f): CupertinoAutoMixDecision {
        val filters = AutoMixStyleFilters(1.0, AutoMixLaneFilter(), AutoMixLaneFilter(), ramps, ramps)
        val lane = AutoMixRateLane(0.0, 1.0, speed.toDouble(), speed.toDouble(),
            listOf(AutoMixRateStep(0.0, 1.0, speed, 0.0, 1.0)))
        val plan = SmartAutoMixPlan(0, 0, 1000, outgoingEndRate = speed, incomingStartRate = speed,
            confidence = 1.0, styleFilters = filters, filtersInDsp = true, outGainInDsp = true,
            outgoingRateLane = lane, incomingRateLane = lane)
        return CupertinoAutoMixDecision(plan, 18, "Beat", null, 1.0, 4, 1.0, core = PlannerCore.CORE27)
    }

    @Test fun `Core 27 processes stretched output once at rendered time without changing renderer mapping`() {
        val rate = 48_000
        val speed = 1.125f
        val (deck, processor) = createProcessor()
        val decision = beat(listOf(ResolvedRamp("RECEIVE_MIXER", "out_gain", 0.0, 1.0, 0.0, 1.0, Curve.LINEAR)), speed)
        deck.arm(decision, outgoing = false)
        processor.configure(Format(rate, 2, AutoMixPcmEncoding.PCM_FLOAT))
        deck.anchorIfNeeded(20_000_000, 100_000)
        processor.flush()
        // A legacy effect, if run in addition to the new graph, would alter the reference tone.
        deck.filterState.apply(AutoMixFilterSettings(lowPassHz = 80f, lowPassEnabled = true))
        val reference = AutoMixTimePitchEngine()
        reference.configure(rate, 2, AutoMixPcmEncoding.PCM_FLOAT)
        reference.setSpeed(speed)
        var outputFrames = 0.0
        var checked = 0
        repeat(40) { index ->
            val input = sineFloatStereo(512, rate, index * 512)
            reference.queueInput(input.duplicate())
            processor.queueInput(input)
            val expected = reference.getOutput()
            val actual = processor.getOutput()
            assertEquals(expected.remaining(), actual.remaining())
            if (index > 20 && actual.hasRemaining()) {
                val mapped = reference.inputFramesForOutput(outputFrames)
                val song = 0.1 + mapped / rate - reference.latencySec(speed.toDouble())
                val gain = (song + 32.0 * speed / rate).toFloat()
                for (i in 0 until 128) assertEquals(expected.getFloat(i * 4) * gain, actual.getFloat(i * 4), 1e-5f)
                val raw = 20_000_000L + Math.round(outputFrames * 1_000_000 / rate)
                val corrected = 20_000_000L + Math.round(mapped * 1_000_000 / rate)
                assertTrue(abs(deck.correctRendererPositionUs(raw) - corrected) <= 1)
                checked++
            }
            outputFrames += actual.remaining() / 8
        }
        assertTrue(checked > 5)
        deck.disarm()
        assertFalse(deck.postPitch)
        assertTrue(deck.isTimePitchEngaged)
        processor.queueEndOfStream()
        processor.getOutput()
        assertTrue(processor.isEnded())
    }

    @Test fun `pre-roll cannot leak dry B before rendered entry and EOS preserves undrained pitch output`() {
        val beat = beat(listOf(ResolvedRamp("RECEIVE_MIXER", "out_gain", 0.2, 1.0, 0.5, 0.5, Curve.LINEAR)), 1.125f)
        val decision = beat.copy(plan = beat.plan.copy(incomingStartMs = 200))
        fun render(drainLast: Boolean): ByteArray {
            val (deck, processor) = createProcessor()
            processor.configure(Format(48000, 2, AutoMixPcmEncoding.PCM_FLOAT))
            processor.flush()
            deck.arm(decision, outgoing = false)
            deck.muteUntilSongUs = 200_000
            deck.anchorIfNeeded(5_000_000, 100_000)
            val result = java.io.ByteArrayOutputStream()
            fun drain() {
                val out = processor.getOutput()
                val bytes = ByteArray(out.remaining())
                out.get(bytes)
                result.write(bytes)
            }
            repeat(24) { index ->
                processor.queueInput(sineFloatStereo(1024, 48000, index * 1024))
                if (index < 23 || drainLast) drain()
            }
            processor.queueEndOfStream()
            drain()
            assertTrue(processor.isEnded())
            return result.toByteArray()
        }
        val pcm = render(true)
        assertArrayEquals(pcm, render(false))
        val samples = ByteBuffer.wrap(pcm).order(ByteOrder.nativeOrder()).asFloatBuffer()
        // The first 4800 input frames are pre-roll. After TimePitch engages, its rendered
        // window still precedes entry for several more blocks.
        repeat(6400 * 2) { assertEquals(0f, samples.get(), 0f) }
        var peak = 0f
        while (samples.hasRemaining()) peak = maxOf(peak, abs(samples.get()))
        assertTrue(peak > 0.1f)
    }

    @Test fun `Core 27 PCM16 gain is gated after processing and multichannel bypasses the graph`() {
        val (deck, processor) = createProcessor()
        val decision = beat(listOf(ResolvedRamp("RECEIVE_MIXER", "out_gain", 0.0, 1.0, 0.25, 0.25, Curve.LINEAR)))
        processor.configure(Format(48000, 2, AutoMixPcmEncoding.PCM_16BIT))
        processor.flush()
        deck.arm(decision, outgoing = false)
        deck.anchorIfNeeded(1_000_000, 0)
        deck.muteUntilSongUs = 2_000
        val input = ByteBuffer.allocateDirect(256 * 4).order(ByteOrder.nativeOrder())
        repeat(256) { input.putShort(12000).putShort(-12000) }
        input.flip()
        processor.queueInput(input)
        val out = processor.getOutput()
        assertEquals(0, out.getShort(95 * 4).toInt())
        assertEquals(3000, out.getShort(200 * 4).toInt())
        assertEquals(-3000, out.getShort(200 * 4 + 2).toInt())
        processor.configure(Format(48000, 6, AutoMixPcmEncoding.PCM_FLOAT))
        processor.flush()
        val surround = constantFloatStereo(3 * 128, 0.25f)
        processor.queueInput(surround)
        assertSame(surround, processor.getOutput())
        processor.reset()
        assertFalse(deck.postPitch)
    }

    @Test fun `Core 27 flush and replacement cannot carry a prior low pass history`() {
        val (deck, processor) = createProcessor()
        val decision = beat(listOf(ResolvedRamp("LOW_PASS", "lp_cutoff_freq", 0.0, 1.0, 600.0, 600.0, Curve.LINEAR)))
        processor.configure(Format(48000, 2, AutoMixPcmEncoding.PCM_FLOAT))
        processor.flush()
        deck.arm(decision, outgoing = true)
        repeat(2) { pass ->
            deck.anchorIfNeeded(1_000_000, 0)
            processor.queueInput(constantFloatStereo(512, 0.5f))
            val out = processor.getOutput()
            assertTrue(out.getFloat(0) < 0.1f)
            assertTrue(out.getFloat(out.limit() - 4) > 0.4f)
            if (pass == 0) processor.flush() else deck.arm(decision.copy(), outgoing = false)
            deck.anchorIfNeeded(1_000_000, 0)
            processor.queueInput(constantFloatStereo(256, 0f))
            val silence = processor.getOutput()
            assertTrue(silence.hasRemaining())
            while (silence.hasRemaining()) assertEquals(0f, silence.float, 0f)
        }
    }

    @Test fun `outgoing Core 27 stays silent past transition end while incoming returns to unity`() {
        val (outDeck, outProc) = createProcessor()
        val (inDeck, inProc) = createProcessor()
        val decision = beat(listOf(ResolvedRamp("RECEIVE_MIXER", "out_gain", 0.0, 1.0, 1.0, 0.0, Curve.LINEAR)))
        for ((deck, proc, outgoing) in listOf(
            Triple(outDeck, outProc, true),
            Triple(inDeck, inProc, false),
        )) {
            proc.configure(Format(48_000, 2, AutoMixPcmEncoding.PCM_FLOAT))
            proc.flush()
            deck.arm(decision, outgoing = outgoing)
            deck.anchorIfNeeded(2_000_000L, 1_100_000L)
            proc.queueInput(constantFloatStereo(128, 0.5f))
        }
        val outBuf = outProc.getOutput()
        assertEquals(128 * 8, outBuf.remaining())
        while (outBuf.hasRemaining()) assertEquals(0f, outBuf.float, 0f)
        val inBuf = inProc.getOutput()
        assertEquals(128 * 8, inBuf.remaining())
        while (inBuf.hasRemaining()) assertEquals(0.5f, inBuf.float, 1e-6f)
    }

    @Test fun `sink initialization flush preserves the timestamp of the first submitted PCM only`() {
        val (deck, processor) = createProcessor()
        processor.configure(Format(48_000, 2, AutoMixDeckAudioProcessor.PCM_FLOAT))
        deck.armed = true
        deck.muteUntilSongUs = 5_000_000L
        deck.anchorIfNeeded(20_000_000L, 4_990_000L)
        processor.flush()
        processor.queueInput(constantFloatStereo(128, 0.5f))
        assertTrue(deck.isAnchoredAndEntered)
        val first = processor.getOutput()
        assertEquals(128 * 8, first.remaining())
        while (first.hasRemaining()) assertEquals(0f, first.float, 0f)
        processor.flush()
        assertFalse(deck.isAnchoredAndEntered)
        deck.anchorIfNeeded(30_000_000L, 6_000_000L)
        processor.queueInput(constantFloatStereo(128, 0.5f))
        assertEquals(0.5f, processor.getOutput().float, 1e-5f)
    }

    @Test fun `Style 12 incoming graph processes the region after outgoing gain ends`() {
        val style = StyleCatalog.loadFromClasspath().byId(12)!!
        val outRamps = LaneExpander.resolveRamps(style, true, 0.0, 8.0, 120.0, 0.5)
        val inRamps = LaneExpander.resolveRamps(style, false, 10.0, 18.0, 120.0, 0.5)
        assertEquals(6.0, outRamps.last { it.parameterId == "out_gain" }.endSec, 1e-6)
        val base = beat(inRamps)
        val decision = base.copy(styleId = 12, plan = base.plan.copy(
            styleId = 12, incomingStartMs = 10_000, outgoingSpanMs = 8_000, incomingSpanMs = 8_000,
            styleFilters = base.plan.styleFilters!!.copy(outgoingRamps = outRamps),
        ))
        val (deck, processor) = createProcessor()
        processor.configure(Format(48_000, 2, AutoMixPcmEncoding.PCM_FLOAT))
        processor.flush()
        deck.arm(decision, outgoing = false)
        deck.anchorIfNeeded(25_000_000, 17_000_000)
        assertFalse(deck.controlsOutGain)
        processor.queueInput(constantFloatStereo(128, 0.5f))
        assertEquals(128 * 8, processor.getOutput().remaining())
        assertTrue(deck.controlsOutGain)
    }

    @Test fun `incoming pitch tail reaches unity without restarting the renderer clock`() {
        val decision = incomingPitchTailDecision()
        val (deck, processor) = createProcessor()
        val (reference, referenceProcessor) = createProcessor()
        val sampleRate = 48_000
        val anchor = 5_000_000L
        val format = Format(sampleRate, 2, AutoMixPcmEncoding.PCM_FLOAT)
        for ((side, chain) in listOf(deck to processor, reference to referenceProcessor)) {
            chain.configure(format)
            chain.flush()
            side.arm(decision, outgoing = false)
            side.anchorIfNeeded(anchor, 0)
        }
        var outputFrames = 0L
        var compared = 0
        repeat(88) { index ->
            if (index == 32) {
                val raw = anchor + outputFrames * 1_000_000L / sampleRate
                val corrected = deck.correctRendererPositionUs(raw)
                assertNotEquals(raw, corrected)
                deck.finishIncomingTransition()
                assertTrue(deck.hasIncomingPitchTail)
                assertFalse(deck.postPitch)
                assertFalse(deck.controlsOutGain)
                assertSame(decision.plan.incomingRateLane, deck.effectState.pitchRateLane)
                assertEquals(1f, deck.effectState.pitchFallbackRate, 0f)
                assertEquals(corrected, deck.correctRendererPositionUs(raw))
            }
            val input = sineFloatStereo(512, sampleRate, index * 512)
            referenceProcessor.queueInput(input.duplicate())
            processor.queueInput(input)
            val expected = referenceProcessor.getOutput()
            val actual = processor.getOutput()
            assertEquals(expected.remaining(), actual.remaining())
            outputFrames += actual.remaining() / 8
            if (index >= 32) {
                while (actual.hasRemaining()) assertEquals(expected.float * 4f, actual.float, 1e-5f)
                if (outputFrames > 0) compared++
            }
            val raw = anchor + outputFrames * 1_000_000L / sampleRate
            assertEquals(reference.correctRendererPositionUs(raw), deck.correctRendererPositionUs(raw))
        }
        assertTrue(compared > 20)
        assertFalse(deck.hasIncomingPitchTail)
        assertNull(deck.effectState.pitchRateLane)
        assertTrue(deck.isTimePitchEngaged)
    }

    @Test fun `flush disarm and a new arm retire the preserved pitch plan`() {
        val old = incomingPitchTailDecision()
        val replacement = beat(emptyList(), speed = 0.95f)
        for (action in listOf("flush", "disarm", "arm")) {
            val (deck, processor) = createProcessor()
            processor.configure(Format(48_000, 2, AutoMixPcmEncoding.PCM_FLOAT))
            processor.flush()
            deck.arm(old, outgoing = false)
            deck.anchorIfNeeded(1_000_000, 0)
            repeat(16) { index ->
                processor.queueInput(sineFloatStereo(1024, 48_000, index * 1024))
                processor.getOutput()
            }
            deck.finishIncomingTransition()
            assertTrue(deck.hasIncomingPitchTail)
            when (action) {
                "flush" -> {
                    processor.flush()
                    assertFalse(deck.isTimePitchEngaged)
                    assertEquals(2_000_000L, deck.correctRendererPositionUs(2_000_000))
                }
                "disarm" -> deck.disarm()
                "arm" -> deck.arm(replacement, outgoing = false)
            }
            assertFalse(deck.hasIncomingPitchTail)
            assertSame(if (action == "arm") replacement.plan.incomingRateLane else null, deck.effectState.pitchRateLane)
        }
    }

    internal fun incomingPitchTailDecision(): CupertinoAutoMixDecision {
        val base = beat(listOf(ResolvedRamp("RECEIVE_MIXER", "out_gain", 0.0, 1.0, 0.25, 0.25, Curve.LINEAR)))
        return base.copy(plan = base.plan.copy(incomingStartRate = 1.12f, incomingRateLane = AutoMixRateLane(
            0.0, 1.0, 1.12, 1.0,
            listOf(AutoMixRateStep(0.0, 0.25, 1.12f), AutoMixRateStep(0.25, 0.60, 1.04f), AutoMixRateStep(0.60, 1.0, 1f)),
        )))
    }

    @Test fun `idle processor passes complete and partial buffers through without copying`() {
        val (deck, processor) = createProcessor()
        val format = Format(192_000, 2, AutoMixDeckAudioProcessor.PCM_FLOAT)
        assertSame(format, processor.configure(format))
        assertTrue(processor.isActive())
        processor.flush()
        assertEquals(AutoMixDeckAudioProcessor.PCM_FLOAT, deck.encoding)

        val input = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).apply {
            position(8)
            limit(24)
        }
        processor.queueInput(input)
        assertSame(input, processor.getOutput())
        assertEquals(8, input.position())
        input.position(input.limit())
        assertFalse(processor.getOutput().hasRemaining())

        // Partial stereo float frame still passes through untouched even when armed.
        deck.armed = true
        input.position(8)
        input.limit(29)
        processor.queueInput(input)
        assertSame(input, processor.getOutput())

        // Unsupported encoding deactivates the processor cleanly.
        val unknown = Format(44_100, 2, 3)
        assertSame(unknown, processor.configure(unknown))
        assertFalse(processor.isActive())
    }

    @Test fun `three stage chain applies filters on both PCM16 and Float and returns to passthrough after disarm`() {
        val (deck, processor) = createProcessor()
        val sampleRate = 48_000

        // PCM_FLOAT (ALAC high-res) low-pass attenuation of a 10 kHz tone.
        processor.configure(Format(sampleRate, 2, AutoMixDeckAudioProcessor.PCM_FLOAT))
        processor.flush()
        deck.anchorIfNeeded(1_000_000L, 1_000_000L)
        deck.filterState.apply(AutoMixFilterSettings(lowPassHz = 400f, lowPassEnabled = true))

        val floatFrames = 4_800
        val floatInput = ByteBuffer.allocateDirect(floatFrames * 8).order(ByteOrder.nativeOrder())
        repeat(floatFrames) { frame ->
            val sample = (0.5 * sin(2.0 * PI * 10_000.0 * frame / sampleRate)).toFloat()
            floatInput.putFloat(sample).putFloat(0f)
        }
        floatInput.flip()
        processor.queueInput(floatInput)
        val floatOut = processor.getOutput()
        assertEquals(floatFrames * 8, floatOut.remaining())
        var floatTailPeak = 0f
        repeat(floatFrames) { frame ->
            val left = floatOut.float
            val right = floatOut.float
            if (frame > floatFrames / 2) floatTailPeak = maxOf(floatTailPeak, abs(left))
            assertEquals(0f, right, 1e-6f)
        }
        assertTrue("expected strong 10kHz attenuation, got peak=$floatTailPeak", floatTailPeak < 0.05f)

        // Switch same processor to PCM_16BIT, verify filter and then clean zero-copy return after disarm.
        deck.disarm()
        processor.configure(Format(sampleRate, 2, AutoMixDeckAudioProcessor.PCM_16BIT))
        processor.flush()
        assertEquals(AutoMixDeckAudioProcessor.PCM_16BIT, deck.encoding)

        val pcm16Input = ByteBuffer.allocateDirect(512 * 4).order(ByteOrder.nativeOrder())
        repeat(512) { pcm16Input.putShort(12_000).putShort(-12_000) }
        pcm16Input.flip()
        processor.queueInput(pcm16Input)
        assertSame(pcm16Input, processor.getOutput())
    }

    @Test fun `pre-roll mute gate warms up time-pitch and silences frames strictly before muteUntilSongUs`() {
        val (deck, processor) = createProcessor()
        val sampleRate = 48_000
        val preRollFrames = 4096
        val startSongUs = 10_000_000L
        val preRollStartUs = startSongUs - (preRollFrames * 1_000_000L / sampleRate)

        processor.configure(Format(sampleRate, 2, AutoMixDeckAudioProcessor.PCM_FLOAT))
        processor.flush()
        deck.armed = true
        deck.muteUntilSongUs = startSongUs
        val lane = AutoMixRateLane(
            songStartSec = preRollStartUs / 1_000_000.0,
            songEndSec = 20.0,
            startRate = 1.04,
            endRate = 1.04,
            steps = listOf(AutoMixRateStep(preRollStartUs / 1_000_000.0, 20.0, 1.04f)),
        )
        deck.effectState.publishPitchPlan(lane, 1.04f)
        deck.anchorIfNeeded(5_000_000L, preRollStartUs)

        // Feed 2048 frames (purely inside pre-roll): output must be completely silent.
        val block1 = sineFloatStereo(2048, sampleRate, 0)
        processor.queueInput(block1)
        val out1 = processor.getOutput()
        assertTrue(out1.hasRemaining())
        while (out1.hasRemaining()) {
            assertEquals(0f, out1.float, 0f)
        }

        // Feed another 12,288 frames crossing pre-roll boundary (total 14,336 input frames):
        // time-pitch engages during pre-roll and unmutes cleanly once mapped song time >= startSongUs.
        var nonZeroAfterBoundary = 0
        repeat(12) { block ->
            processor.queueInput(sineFloatStereo(1024, sampleRate, 2048 + block * 1024))
            val out = processor.getOutput()
            while (out.hasRemaining()) {
                if (abs(out.float) > 0.05f) nonZeroAfterBoundary++
            }
        }
        assertTrue("time-pitch should be engaged after 7/8 warmup", deck.isTimePitchEngaged)
        assertTrue("audio should unmute after muteUntilSongUs (got $nonZeroAfterBoundary)", nonZeroAfterBoundary > 4000)
    }

    @Test fun `correctRendererPositionUs maps stretched output clock back to source song time`() {
        val (deck, processor) = createProcessor()
        val sampleRate = 48_000
        val anchorRendererUs = 20_000_000L
        val anchorContentUs = 5_000_000L

        processor.configure(Format(sampleRate, 2, AutoMixDeckAudioProcessor.PCM_16BIT))
        processor.flush()
        // ExoPlayer TIME_UNSET must be ignored cleanly.
        deck.anchorIfNeeded(AutoMixDeckAudioProcessor.EXO_TIME_UNSET, anchorContentUs)
        assertEquals(25_000_000L, deck.correctRendererPositionUs(25_000_000L))

        deck.armed = true
        val stretchRate = 1.05f
        val lane = AutoMixRateLane(
            songStartSec = 5.0,
            songEndSec = 30.0,
            startRate = stretchRate.toDouble(),
            endRate = stretchRate.toDouble(),
            steps = listOf(AutoMixRateStep(5.0, 30.0, stretchRate)),
        )
        deck.effectState.publishPitchPlan(lane, stretchRate)
        deck.anchorIfNeeded(anchorRendererUs, anchorContentUs)

        // Feed 1.5 seconds of PCM16 (72,000 frames) in 1024-frame blocks.
        var totalOutFrames = 0L
        val totalInFrames = 72_000
        var fed = 0
        while (fed < totalInFrames) {
            val chunk = minOf(1024, totalInFrames - fed)
            val buf = ByteBuffer.allocateDirect(chunk * 4).order(ByteOrder.nativeOrder())
            repeat(chunk) { i ->
                val v = (12_000 * sin(2.0 * PI * 440.0 * (fed + i) / sampleRate)).toInt().toShort()
                buf.putShort(v).putShort(v)
            }
            buf.flip()
            processor.queueInput(buf)
            val out = processor.getOutput()
            totalOutFrames += out.remaining() / 4
            fed += chunk
        }
        assertTrue("expected time-pitch engaged", deck.isTimePitchEngaged)

        // Pre-anchor renderer positions stay untouched.
        assertEquals(anchorRendererUs - 500_000L, deck.correctRendererPositionUs(anchorRendererUs - 500_000L))

        // At totalOutFrames played, corrected renderer position must advance faster than raw output by ~1.05x
        // after the 3584-frame 1:1 warmup prefix.
        val rawPlayedUs = totalOutFrames * 1_000_000L / sampleRate
        val rawRendererPosUs = anchorRendererUs + rawPlayedUs
        val correctedPosUs = deck.correctRendererPositionUs(rawRendererPosUs)
        val correctedElapsedUs = correctedPosUs - anchorRendererUs
        assertTrue(
            "expected correctedElapsedUs ($correctedElapsedUs) > rawPlayedUs ($rawPlayedUs)",
            correctedElapsedUs > rawPlayedUs + 20_000L,
        )
        // Roughly 3584 frames at 1.0x + remaining output frames at 1.05x.
        val expectedInputFrames = 3584.0 + (totalOutFrames - 3584.0) * stretchRate
        val expectedElapsedUs = (expectedInputFrames * 1_000_000.0 / sampleRate).toLong()
        assertEquals(expectedElapsedUs.toDouble(), correctedElapsedUs.toDouble(), 40_000.0)

        deck.disarm()
        assertEquals(correctedPosUs, deck.correctRendererPositionUs(rawRendererPosUs))

        // Flush resets engagement and returns identity mapping.
        processor.flush()
        assertFalse(deck.isTimePitchEngaged)
        assertEquals(rawRendererPosUs, deck.correctRendererPositionUs(rawRendererPosUs))
    }

    @Test fun `Smart 33 holds isEnded until EOS reverb tail drains and clears immediately on abort`() {
        val (deck, processor) = createProcessor()
        val sampleRate = 48_000
        processor.configure(Format(sampleRate, 2, AutoMixDeckAudioProcessor.PCM_FLOAT))
        processor.flush()
        deck.armed = true
        deck.smartState.activate(
            style = 33,
            outgoingStartSec = 10.0,
            outgoingEndSec = 12.0,
            incomingStartSec = 0.0,
            incomingEndSec = 2.0,
        )
        deck.anchorIfNeeded(10_000_000L, 10_000_000L)

        // Feed 2.0s of stereo audio covering [10.0, 12.0].
        repeat(48) { block ->
            val buf = ByteBuffer.allocateDirect(2000 * 8).order(ByteOrder.nativeOrder())
            repeat(2000) { i ->
                val sample = (0.4 * sin(2.0 * PI * 330.0 * (block * 2000 + i) / sampleRate)).toFloat()
                buf.putFloat(sample).putFloat(sample)
            }
            buf.flip()
            processor.queueInput(buf)
            processor.getOutput()
        }

        processor.queueEndOfStream()
        assertFalse("Smart 33 must hold EOS while reverb tail drains", processor.isEnded())

        var tailFrames = 0L
        var nonZeroTailSamples = 0
        var guard = 0
        while (!processor.isEnded() && guard++ < 500) {
            val tail = processor.getOutput()
            if (!tail.hasRemaining()) break
            tailFrames += tail.remaining() / 8
            while (tail.hasRemaining()) {
                if (abs(tail.float) > 1e-5f) nonZeroTailSamples++
            }
        }
        assertTrue("Smart 33 should finish cleanly", processor.isEnded())
        assertTrue("Smart 33 should mark tailFinished", deck.smartState.tailFinished)
        assertTrue("Smart 33 should synthesize multi-second reverb tail (got $tailFrames frames)", tailFrames > sampleRate * 2L)
        assertTrue("Smart 33 tail should contain audio energy", nonZeroTailSamples > 100)

        // Verify aborting Smart 44 mid-tail immediately completes isEnded().
        processor.flush()
        deck.armed = true
        deck.smartState.activate(44, 10.0, 12.0, 0.0, 2.0)
        deck.anchorIfNeeded(10_000_000L, 10_000_000L)
        repeat(48) {
            processor.queueInput(constantFloatStereo(2000, 0.25f))
            processor.getOutput()
        }
        processor.queueEndOfStream()
        assertFalse(processor.isEnded())
        deck.smartState.clear()
        assertTrue("clearing smartState must immediately release EOS", processor.isEnded())
    }

    @Test fun `pre-roll mute gate fades in smoothly over 64 frames without step spike on Float and PCM16`() {
        val sampleRate = 48_000
        val amp = 0.8
        val muteUntilSongUs = 10_000_000L
        // Offset chosen so muteUntil lands mid-block and the 64-frame ramp spans a 512-frame buffer boundary.
        val preRollFrames = 512 * 3 - 20 // 1516 frames -> muteUntil at offset 492 in block 2, ramp spans into block 3
        val anchorContentUs = muteUntilSongUs - (preRollFrames * 1_000_000L / sampleRate)

        // 1. PCM_FLOAT 48 kHz stereo 440 Hz sine (amplitude 0.8f)
        val (deckFloat, procFloat) = createProcessor()
        procFloat.configure(Format(sampleRate, 2, AutoMixDeckAudioProcessor.PCM_FLOAT))
        procFloat.flush()
        deckFloat.armed = true
        deckFloat.muteUntilSongUs = muteUntilSongUs
        deckFloat.anchorIfNeeded(5_000_000L, anchorContentUs)

        val totalFrames = 4096
        val floatOut = FloatArray(totalFrames * 2)
        var offset = 0
        while (offset < totalFrames) {
            val chunk = minOf(512, totalFrames - offset)
            val buf = ByteBuffer.allocateDirect(chunk * 8).order(ByteOrder.nativeOrder())
            repeat(chunk) { i ->
                val angle = 2.0 * PI * 440.0 * (offset + i) / sampleRate
                buf.putFloat((amp * sin(angle)).toFloat()).putFloat((amp * cos(angle)).toFloat())
            }
            buf.flip()
            procFloat.queueInput(buf)
            val out = procFloat.getOutput().order(ByteOrder.nativeOrder())
            for (i in 0 until chunk * 2) floatOut[offset * 2 + i] = out.float
            offset += chunk
        }
        // Strictly muted before muteUntil.
        for (frame in 0 until preRollFrames - 2) {
            assertEquals(0f, floatOut[frame * 2], 0f)
            assertEquals(0f, floatOut[frame * 2 + 1], 0f)
        }
        var maxFloatDiff = 0f
        var floatPeakAfter = 0f
        for (frame in 1 until totalFrames) {
            maxFloatDiff = maxOf(maxFloatDiff, abs(floatOut[frame * 2] - floatOut[(frame - 1) * 2]))
            maxFloatDiff = maxOf(maxFloatDiff, abs(floatOut[frame * 2 + 1] - floatOut[(frame - 1) * 2 + 1]))
            if (frame > preRollFrames + 128) floatPeakAfter = maxOf(floatPeakAfter, abs(floatOut[frame * 2]))
        }
        assertTrue("PCM_FLOAT peak after unmute should reach full amplitude, got $floatPeakAfter", floatPeakAfter > 0.75f)
        assertTrue("PCM_FLOAT pre-roll unmute maxDiff=$maxFloatDiff exceeded 0.10", maxFloatDiff < 0.10f)

        // 2. PCM_16BIT 48 kHz stereo 440 Hz sine (amplitude 0.8)
        val (deck16, proc16) = createProcessor()
        proc16.configure(Format(sampleRate, 2, AutoMixDeckAudioProcessor.PCM_16BIT))
        proc16.flush()
        deck16.armed = true
        deck16.muteUntilSongUs = muteUntilSongUs
        deck16.anchorIfNeeded(5_000_000L, anchorContentUs)

        val pcm16Out = FloatArray(totalFrames * 2)
        offset = 0
        while (offset < totalFrames) {
            val chunk = minOf(512, totalFrames - offset)
            val buf = ByteBuffer.allocateDirect(chunk * 4).order(ByteOrder.nativeOrder())
            repeat(chunk) { i ->
                val angle = 2.0 * PI * 440.0 * (offset + i) / sampleRate
                val l = (amp * 32767.0 * sin(angle)).toInt().toShort()
                val r = (amp * 32767.0 * cos(angle)).toInt().toShort()
                buf.putShort(l).putShort(r)
            }
            buf.flip()
            proc16.queueInput(buf)
            val out = proc16.getOutput().order(ByteOrder.nativeOrder())
            for (i in 0 until chunk * 2) pcm16Out[offset * 2 + i] = out.short / 32767f
            offset += chunk
        }
        for (frame in 0 until preRollFrames - 2) {
            assertEquals(0f, pcm16Out[frame * 2], 0f)
            assertEquals(0f, pcm16Out[frame * 2 + 1], 0f)
        }
        var max16Diff = 0f
        var pcm16PeakAfter = 0f
        for (frame in 1 until totalFrames) {
            max16Diff = maxOf(max16Diff, abs(pcm16Out[frame * 2] - pcm16Out[(frame - 1) * 2]))
            max16Diff = maxOf(max16Diff, abs(pcm16Out[frame * 2 + 1] - pcm16Out[(frame - 1) * 2 + 1]))
            if (frame > preRollFrames + 128) pcm16PeakAfter = maxOf(pcm16PeakAfter, abs(pcm16Out[frame * 2]))
        }
        assertTrue("PCM_16BIT peak after unmute should reach full amplitude, got $pcm16PeakAfter", pcm16PeakAfter > 0.75f)
        assertTrue("PCM_16BIT pre-roll unmute maxDiff=$max16Diff exceeded 0.10", max16Diff < 0.10f)
    }

    private fun sineFloatStereo(frames: Int, sampleRate: Int, frameOffset: Int): ByteBuffer {
        val buf = ByteBuffer.allocateDirect(frames * 8).order(ByteOrder.nativeOrder())
        repeat(frames) { i ->
            val sample = (0.5 * sin(2.0 * PI * 440.0 * (frameOffset + i) / sampleRate)).toFloat()
            buf.putFloat(sample).putFloat(sample)
        }
        buf.flip()
        return buf
    }

    private fun constantFloatStereo(frames: Int, value: Float): ByteBuffer {
        val buf = ByteBuffer.allocateDirect(frames * 8).order(ByteOrder.nativeOrder())
        repeat(frames) { buf.putFloat(value).putFloat(value) }
        buf.flip()
        return buf
    }

    internal fun createProcessor(): Pair<AutoMixDeckAudioProcessor, Processor> {
        val format = Format::class.java.name
        val processor = Processor::class.java
        val methods = mapOf(
            "processorConfigure" to mapOf(
                "owner" to processor.name, "name" to "configure", "parameters" to listOf(format),
                "returns" to format, "static" to false, "invocationOnly" to true,
            ),
        )
        val fields = mapOf(
            "processorEmpty" to mapOf(
                "owner" to processor.name, "name" to "EMPTY_BUFFER",
                "type" to ByteBuffer::class.java.name, "static" to true,
            ),
            "pcmChannels" to mapOf("owner" to format, "name" to "channels", "type" to "int"),
            "pcmEncoding" to mapOf("owner" to format, "name" to "encoding", "type" to "int"),
            "pcmRate" to mapOf("owner" to format, "name" to "rate", "type" to "int"),
        )
        val members = FragmentProfileMembers(
            processor.classLoader!!,
            JSONObject(mapOf("methods" to methods, "fields" to fields)),
            "testDeckProcessor",
            FragmentMemberRequirements(),
        )
        val deck = AutoMixDeckAudioProcessor(members)
        return deck to deck.proxy as Processor
    }

    interface Processor {
        fun configure(format: Format): Format
        fun isActive(): Boolean
        fun flush()
        fun reset()
        fun queueInput(input: ByteBuffer)
        fun getOutput(): ByteBuffer
        fun queueEndOfStream()
        fun isEnded(): Boolean

        companion object {
            @JvmField val EMPTY_BUFFER: ByteBuffer = ByteBuffer.allocateDirect(0)
        }
    }

    class Format(@JvmField val rate: Int, @JvmField val channels: Int, @JvmField val encoding: Int)
}
