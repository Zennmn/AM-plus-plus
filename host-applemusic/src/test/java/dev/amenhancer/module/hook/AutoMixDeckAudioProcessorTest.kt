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
                val song = 0.1 + mapped / rate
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
        // 4800 input frames of pre-roll: 4096 warmup frames at 1x + 704 frames at 1.125x = ~4722 output frames.
        // Strictly silent before rendered entry; unmutes right at entry without an extra ~75-84 ms latency hole.
        repeat(4700 * 2) { assertEquals(0f, samples.get(), 0f) }
        var peakJustAfterEntry = 0f
        for (frame in 4700 until 6400) {
            val l = abs(samples.get())
            val r = abs(samples.get())
            if (frame >= 4850) peakJustAfterEntry = maxOf(peakJustAfterEntry, l, r)
        }
        assertTrue(
            "expected signal immediately after rendered entry without extra latency mute hole (peak=$peakJustAfterEntry)",
            peakJustAfterEntry > 0.1f,
        )
        var peak = peakJustAfterEntry
        while (samples.hasRemaining()) peak = maxOf(peak, abs(samples.get()))
        assertTrue(peak > 0.1f)
    }

    @Test fun `TimePitch unmutes impulse right at incomingStartMs without extra latency hole`() {
        val sampleRate = 48_000
        val speed = 1.125f
        val decision = beat(
            listOf(ResolvedRamp("RECEIVE_MIXER", "out_gain", 0.2, 1.0, 1.0, 1.0, Curve.LINEAR)),
            speed = speed,
        ).let { base -> base.copy(plan = base.plan.copy(incomingStartMs = 200)) }

        val (deck, processor) = createProcessor()
        processor.configure(Format(sampleRate, 2, AutoMixPcmEncoding.PCM_FLOAT))
        processor.flush()
        deck.arm(decision, outgoing = false)
        deck.muteUntilSongUs = 200_000L
        deck.anchorIfNeeded(5_000_000L, 100_000L)

        // Feed silence before 200 ms (4800 input frames), then a 440 Hz burst starting at 200 ms.
        val rendered = ArrayList<Float>()
        repeat(16) { block ->
            val buf = ByteBuffer.allocateDirect(1024 * 8).order(ByteOrder.nativeOrder())
            repeat(1024) { i ->
                val inFrame = block * 1024 + i
                val s = if (inFrame < 4800) 0f else (0.6 * sin(2.0 * PI * 440.0 * (inFrame - 4800) / sampleRate)).toFloat()
                buf.putFloat(s).putFloat(s)
            }
            buf.flip()
            processor.queueInput(buf)
            val out = processor.getOutput().order(ByteOrder.nativeOrder())
            while (out.hasRemaining()) rendered.add(out.float)
        }
        assertTrue(deck.isTimePitchEngaged)
        val totalFrames = rendered.size / 2
        val entryOutFrame = (0 until totalFrames).first { f ->
            abs(rendered[f * 2]) > 1e-4f || abs(rendered[f * 2 + 1]) > 1e-4f
        }
        assertTrue("entryOutFrame=$entryOutFrame out of expected range", entryOutFrame in 4700..4760)
        // Within 25 ms (1200 frames) after incomingStartMs the burst must already be audible (old +84 ms bug muted this completely).
        var earlyPeak = 0f
        for (f in (entryOutFrame + 100) until (entryOutFrame + 1200)) {
            earlyPeak = maxOf(earlyPeak, abs(rendered[f * 2]), abs(rendered[f * 2 + 1]))
        }
        assertTrue("expected strong signal within 25 ms of incomingStartMs, got earlyPeak=$earlyPeak", earlyPeak > 0.25f)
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

    @Test fun `computePlayoutAlign matches real-device lag and enforces deadband and safety bounds`() {
        // Real-device log evidence: Style 17, 44.1 kHz lead vs 48 kHz follow -> lagSec ≈ +0.273 s.
        val real = AutoMixPlayback.computePlayoutAlign(
            leadHead = 936_684L,
            leadEntranceOutFrame = 908_681L,
            leadSampleRate = 44_100,
            followHead = 21_120L,
            followEntranceOutFrame = 3_744L,
            followSampleRate = 48_000,
        )!!
        assertEquals(28_003.0 / 44_100.0, real.leadElapsedSec, 1e-9)
        assertEquals(17_376.0 / 48_000.0, real.followElapsedSec, 1e-9)
        assertEquals(0.273, real.lagSec, 1e-3)
        assertEquals(13_103L, real.alignFrames)

        // Exact +0.273 s lag at 48 kHz schedules +13104 frames.
        val exact = AutoMixPlayback.computePlayoutAlign(
            leadHead = 44_100L,
            leadEntranceOutFrame = 0L,
            leadSampleRate = 44_100,
            followHead = 34_896L, // 0.727 s
            followEntranceOutFrame = 0L,
            followSampleRate = 48_000,
        )!!
        assertEquals(0.273, exact.lagSec, 1e-9)
        assertEquals(13_104L, exact.alignFrames)

        // Within ±8 ms deadband -> no drop/pad; just past 8 ms -> active.
        val deadPos = AutoMixPlayback.computePlayoutAlign(48_000L, 0L, 48_000, 47_616L, 0L, 48_000)!! // +0.008 s
        assertEquals(0L, deadPos.alignFrames)
        val deadNeg = AutoMixPlayback.computePlayoutAlign(48_000L, 0L, 48_000, 48_336L, 0L, 48_000)!! // -0.007 s
        assertEquals(0L, deadNeg.alignFrames)
        val justOutside = AutoMixPlayback.computePlayoutAlign(48_000L, 0L, 48_000, 47_615L, 0L, 48_000)!! // +8.02 ms
        assertEquals(385L, justOutside.alignFrames)

        // Exceeds |lagSec| > 1.5 s or |leadElapsedSec| >= 10.0 s -> rejected (0 frames).
        val lagTooLarge = AutoMixPlayback.computePlayoutAlign(96_000L, 0L, 48_000, 23_520L, 0L, 48_000)!! // +1.51 s
        assertEquals(0L, lagTooLarge.alignFrames)
        val lagTooNeg = AutoMixPlayback.computePlayoutAlign(48_000L, 0L, 48_000, 124_800L, 0L, 48_000)!! // -1.60 s
        assertEquals(0L, lagTooNeg.alignFrames)
        val leadTooFar = AutoMixPlayback.computePlayoutAlign(480_000L, 0L, 48_000, 470_400L, 0L, 48_000)!! // leadEl=10.0 s
        assertEquals(0L, leadTooFar.alignFrames)

        // Early B (lagSec < -0.008) -> negative alignFrames to insert zero padding.
        val earlyB = AutoMixPlayback.computePlayoutAlign(24_000L, 0L, 48_000, 26_400L, 0L, 48_000)!! // -0.050 s
        assertEquals(-0.050, earlyB.lagSec, 1e-9)
        assertEquals(-2_400L, earlyB.alignFrames)

        // Negative followEntranceOutFrame (first PCM slightly past planned start) is valid.
        val negEnt = AutoMixPlayback.computePlayoutAlign(24_000L, 0L, 48_000, 20_000L, -576L, 48_000)!!
        assertEquals(20_576.0 / 48_000.0, negEnt.followElapsedSec, 1e-9)
        assertEquals(3_424L, negEnt.alignFrames)

        // Unready inputs return null so caller retries.
        assertNull(AutoMixPlayback.computePlayoutAlign(100L, AutoMixDeckAudioProcessor.ENTRANCE_UNSET, 48_000, 100L, 0L, 48_000))
        assertNull(AutoMixPlayback.computePlayoutAlign(100L, 0L, 48_000, 100L, AutoMixDeckAudioProcessor.ENTRANCE_UNSET, 48_000))
        assertNull(AutoMixPlayback.computePlayoutAlign(100L, 0L, 48_000, 0L, 0L, 48_000))
    }

    @Test fun `computeLeadEntranceFromTimestamp recovers real-device DAC frame and rejects stale timestamps`() {
        // Real-device evidence (Style 17, 44.1 kHz lead vs 48 kHz follow):
        // tsF=764297, ageMs=28, aPosMs=125935 (entranceSec=125930 -> +0.005 s) -> tsLeadEnt ≈ 765312 (exact 765311).
        val tsNs = 10_000_000_000L
        val tsLeadEnt = AutoMixPlayback.computeLeadEntranceFromTimestamp(
            tsFramePosition = 764_297L,
            tsNanoTime = tsNs,
            nowNs = tsNs + 28_000_000L,
            leadSampleRate = 44_100,
            leadDacElapsedSec = 0.005,
        )
        assertEquals(765_311L, tsLeadEnt)
        assertTrue(abs(tsLeadEnt - 765_312L) <= 1L)

        // Plugged into computePlayoutAlign with the real-device head positions -> lagMs ≈ 244, alignFrames = 11712.
        val align = AutoMixPlayback.computePlayoutAlign(
            leadHead = 774_396L,
            leadEntranceOutFrame = tsLeadEnt,
            leadSampleRate = 44_100,
            followHead = 1_920L,
            followEntranceOutFrame = 3_744L,
            followSampleRate = 48_000,
        )!!
        assertEquals(0.244, align.lagSec, 1e-3)
        assertEquals(244L, Math.round(align.lagSec * 1_000.0))
        assertEquals(11_712L, align.alignFrames)

        // Pre-roll negative leadDacElapsedSec (aPosSec < entranceSec) projects forward cleanly.
        val preRollEnt = AutoMixPlayback.computeLeadEntranceFromTimestamp(
            tsFramePosition = 100_000L,
            tsNanoTime = tsNs,
            nowNs = tsNs,
            leadSampleRate = 44_100,
            leadDacElapsedSec = -0.050,
        )
        assertEquals(102_205L, preRollEnt)

        // Boundary ageSec = 0.5 s is accepted; negative ageSec, stale ageSec > 0.5 s, non-positive tsFrame,
        // non-positive sample rate, and non-finite elapsed all return ENTRANCE_UNSET to trigger proc fallback.
        assertNotEquals(
            AutoMixDeckAudioProcessor.ENTRANCE_UNSET,
            AutoMixPlayback.computeLeadEntranceFromTimestamp(10_000L, tsNs, tsNs + 500_000_000L, 44_100, 0.0),
        )
        assertEquals(
            AutoMixDeckAudioProcessor.ENTRANCE_UNSET,
            AutoMixPlayback.computeLeadEntranceFromTimestamp(10_000L, tsNs, tsNs - 1L, 44_100, 0.0),
        )
        assertEquals(
            AutoMixDeckAudioProcessor.ENTRANCE_UNSET,
            AutoMixPlayback.computeLeadEntranceFromTimestamp(10_000L, tsNs, tsNs + 500_000_001L, 44_100, 0.0),
        )
        assertEquals(
            AutoMixDeckAudioProcessor.ENTRANCE_UNSET,
            AutoMixPlayback.computeLeadEntranceFromTimestamp(0L, tsNs, tsNs + 10_000_000L, 44_100, 0.0),
        )
        assertEquals(
            AutoMixDeckAudioProcessor.ENTRANCE_UNSET,
            AutoMixPlayback.computeLeadEntranceFromTimestamp(-100L, tsNs, tsNs + 10_000_000L, 44_100, 0.0),
        )
        assertEquals(
            AutoMixDeckAudioProcessor.ENTRANCE_UNSET,
            AutoMixPlayback.computeLeadEntranceFromTimestamp(10_000L, tsNs, tsNs + 10_000_000L, 0, 0.0),
        )
        assertEquals(
            AutoMixDeckAudioProcessor.ENTRANCE_UNSET,
            AutoMixPlayback.computeLeadEntranceFromTimestamp(10_000L, tsNs, tsNs + 10_000_000L, 44_100, Double.NaN),
        )
    }

    @Test fun `lead-head-lock drops frames with 64-frame anti-pop fade and keeps clock locked after finish`() {
        val sampleRate = 48_000
        val anchorUs = 5_000_000L
        val dropFrames = 13_104L // 273 ms at 48 kHz; spans 12 full 1024-frame blocks + 816 frames

        // 1. Unity rate (1.0x) on PCM_FLOAT and PCM_16BIT: smooth 64-frame fade at drop join, piecewise clock,
        // and no clock jump-back after finishIncomingTransition() until flush().
        for (encoding in listOf(AutoMixDeckAudioProcessor.PCM_FLOAT, AutoMixDeckAudioProcessor.PCM_16BIT)) {
            val frameBytes = if (encoding == AutoMixDeckAudioProcessor.PCM_FLOAT) 8 else 4
            val (deck, processor) = createProcessor()
            val decision = beat(emptyList(), speed = 1f)
            processor.configure(Format(sampleRate, 2, encoding))
            processor.flush()
            deck.arm(decision, outgoing = false)
            deck.anchorIfNeeded(anchorUs, 0L)

            // Pre-cut: 2048 frames (2 blocks).
            val emittedBeforeCut = 2_048L
            repeat(2) { block ->
                processor.queueInput(sineStereo(1024, sampleRate, block * 1024, encoding))
                val out = processor.getOutput()
                assertEquals(1024 * frameBytes, out.remaining())
            }
            assertEquals(emittedBeforeCut, deck.emittedOutputFramesSinceFlush)
            assertEquals(0L, deck.entranceOutFrame)

            // Schedule drop of 13104 frames (273 ms) + feed 16 more 1024-frame blocks (16384 frames).
            // Remaining after drop: 16384 - 13104 = 3280 frames; block 12 leaves 208 frames (includes 64-frame fade).
            deck.schedulePlayoutAlignFrames(dropFrames)
            assertTrue(deck.hasClockCorrection)
            val postCutSamples = ArrayList<Float>()
            var totalEmittedAfterSchedule = 0L
            repeat(16) { idx ->
                val offset = (2 + idx) * 1024
                processor.queueInput(sineStereo(1024, sampleRate, offset, encoding))
                val out = processor.getOutput().order(ByteOrder.nativeOrder())
                val frames = out.remaining() / frameBytes
                totalEmittedAfterSchedule += frames
                repeat(frames) {
                    val l = if (encoding == AutoMixDeckAudioProcessor.PCM_FLOAT) out.float else out.short / 32767f
                    val r = if (encoding == AutoMixDeckAudioProcessor.PCM_FLOAT) out.float else out.short / 32767f
                    postCutSamples.add(l)
                    postCutSamples.add(r)
                }
            }
            assertEquals(16L * 1024L - dropFrames, totalEmittedAfterSchedule)
            assertEquals(dropFrames, deck.appliedAlignFrames)
            assertEquals(emittedBeforeCut + totalEmittedAfterSchedule, deck.emittedOutputFramesSinceFlush)

            // Verify 64-frame anti-pop fade-in right after the drop join (no abrupt jump, full peak afterwards).
            assertEquals(0f, postCutSamples[0], 1e-4f)
            assertEquals(0f, postCutSamples[1], 1e-4f)
            var maxStep = 0f
            var peakAfterFade = 0f
            val totalPostFrames = postCutSamples.size / 2
            for (f in 1 until totalPostFrames) {
                maxStep = maxOf(maxStep, abs(postCutSamples[f * 2] - postCutSamples[(f - 1) * 2]))
                maxStep = maxOf(maxStep, abs(postCutSamples[f * 2 + 1] - postCutSamples[(f - 1) * 2 + 1]))
                if (f > 128) peakAfterFade = maxOf(peakAfterFade, abs(postCutSamples[f * 2]))
            }
            assertTrue("encoding=$encoding fade-in maxStep=$maxStep exceeded 0.08", maxStep < 0.08f)
            assertTrue("encoding=$encoding post-fade peak=$peakAfterFade too low", peakAfterFade > 0.45f)

            // Piecewise clock mapping: unchanged before cut, +273 ms at/after cut.
            val beforeCutRaw = anchorUs + 1_000L * 1_000_000L / sampleRate
            assertEquals(beforeCutRaw, deck.correctRendererPositionUs(beforeCutRaw))
            val atCutRaw = anchorUs + Math.round(emittedBeforeCut * 1_000_000.0 / sampleRate)
            val expectedAtCut = anchorUs + Math.round((emittedBeforeCut + dropFrames) * 1_000_000.0 / sampleRate)
            assertTrue(abs(deck.correctRendererPositionUs(atCutRaw) - expectedAtCut) <= 1)
            val afterCutRaw = anchorUs + Math.round((emittedBeforeCut + 2_000L) * 1_000_000.0 / sampleRate)
            val expectedAfterCut = anchorUs + Math.round((emittedBeforeCut + 2_000L + dropFrames) * 1_000_000.0 / sampleRate)
            assertTrue(abs(deck.correctRendererPositionUs(afterCutRaw) - expectedAfterCut) <= 1)

            // Only flush() resets alignment and emitted counters.
            // First verify after finishIncomingTransition() (no flush): clock stays locked without jumping back,
            // and emittedOutputFramesSinceFlush continues tracking emitted frames without dropped frames.
            deck.finishIncomingTransition()
            assertTrue(deck.hasClockCorrection)
            assertEquals(dropFrames, deck.appliedAlignFrames)
            assertTrue(abs(deck.correctRendererPositionUs(afterCutRaw) - expectedAfterCut) <= 1)
            val beforeMore = deck.emittedOutputFramesSinceFlush
            processor.queueInput(sineStereo(512, sampleRate, 18 * 1024, encoding))
            assertEquals(512 * frameBytes, processor.getOutput().remaining())
            assertEquals(beforeMore + 512L, deck.emittedOutputFramesSinceFlush)
            assertTrue(abs(deck.correctRendererPositionUs(afterCutRaw) - expectedAfterCut) <= 1)

            processor.flush()
            assertFalse(deck.hasClockCorrection)
            assertEquals(0L, deck.appliedAlignFrames)
            assertEquals(0L, deck.emittedOutputFramesSinceFlush)
            assertEquals(afterCutRaw, deck.correctRendererPositionUs(afterCutRaw))

            // Cross-buffer 64-frame anti-pop fade: drop 1004 of 1024 leaves 20 frames in block 0 + 44 frames in block 1.
            deck.arm(decision, outgoing = false)
            deck.anchorIfNeeded(anchorUs, 0L)
            deck.schedulePlayoutAlignFrames(1_004L)
            val spanSamples = ArrayList<Float>()
            repeat(2) { block ->
                processor.queueInput(constantStereo(1024, 0.5f, encoding))
                val out = processor.getOutput().order(ByteOrder.nativeOrder())
                val frames = out.remaining() / frameBytes
                repeat(frames) {
                    val l = if (encoding == AutoMixDeckAudioProcessor.PCM_FLOAT) out.float else out.short / 32768f
                    if (encoding == AutoMixDeckAudioProcessor.PCM_FLOAT) out.float else out.short
                    spanSamples.add(l)
                }
            }
            assertEquals(20 + 1024, spanSamples.size)
            assertEquals(0f, spanSamples[0], 1e-4f)
            assertEquals(0.5f * 20f / 64f, spanSamples[20], 1e-3f)
            assertEquals(0.5f * 63f / 64f, spanSamples[63], 1e-3f)
            assertEquals(0.5f, spanSamples[64], 1e-3f)
        }

        // 2. Stretched rate (1.05x): dropped frames map accurately through TimePitch ledger.
        val stretchRate = 1.05f
        val (deck, processor) = createProcessor()
        val decision = beat(emptyList(), speed = stretchRate).let { base ->
            base.copy(plan = base.plan.copy(
                durationMs = 10_000,
                incomingRateLane = AutoMixRateLane(
                    0.0, 10.0, stretchRate.toDouble(), stretchRate.toDouble(),
                    listOf(AutoMixRateStep(0.0, 10.0, stretchRate, 0.0, 10.0 / stretchRate)),
                ),
            ))
        }
        val reference = AutoMixTimePitchEngine()
        reference.configure(sampleRate, 2, AutoMixPcmEncoding.PCM_FLOAT)
        reference.setSpeed(stretchRate)
        processor.configure(Format(sampleRate, 2, AutoMixPcmEncoding.PCM_FLOAT))
        processor.flush()
        deck.arm(decision, outgoing = false)
        deck.anchorIfNeeded(anchorUs, 0L)

        var emittedBefore = 0L
        repeat(16) { idx ->
            val input = sineFloatStereo(1024, sampleRate, idx * 1024)
            reference.queueInput(input.duplicate())
            reference.getOutput()
            processor.queueInput(input)
            emittedBefore += processor.getOutput().remaining() / 8
        }
        assertTrue(deck.isTimePitchEngaged)
        assertEquals(emittedBefore, deck.emittedOutputFramesSinceFlush)

        // Drop 4096 frames while stretched.
        val stretchDrop = 4_096L
        deck.schedulePlayoutAlignFrames(stretchDrop)
        repeat(16) { idx ->
            val input = sineFloatStereo(1024, sampleRate, (16 + idx) * 1024)
            reference.queueInput(input.duplicate())
            reference.getOutput()
            processor.queueInput(input)
            processor.getOutput()
        }
        assertEquals(stretchDrop, deck.appliedAlignFrames)
        assertTrue(deck.emittedOutputFramesSinceFlush > emittedBefore)

        // Before cut: matches unshifted TimePitch mapping; after cut: matches +stretchDrop shifted TimePitch mapping.
        val preCutPlayed = emittedBefore - 1_000L
        val preCutRaw = anchorUs + Math.round(preCutPlayed * 1_000_000.0 / sampleRate)
        val preCutExpected = anchorUs + Math.round(reference.inputFramesForOutput(preCutPlayed.toDouble()) * 1_000_000.0 / sampleRate)
        assertTrue(abs(deck.correctRendererPositionUs(preCutRaw) - preCutExpected) <= 2)

        val postCutPlayed = emittedBefore + 2_000L
        val postCutRaw = anchorUs + Math.round(postCutPlayed * 1_000_000.0 / sampleRate)
        val postCutExpected = anchorUs +
            Math.round(reference.inputFramesForOutput((postCutPlayed + stretchDrop).toDouble()) * 1_000_000.0 / sampleRate)
        assertTrue(abs(deck.correctRendererPositionUs(postCutRaw) - postCutExpected) <= 2)
    }

    @Test fun `negative lead-head-lock inserts zero padding and clamps renderer clock inside pad window`() {
        val sampleRate = 48_000
        val anchorUs = 10_000_000L
        val padFrames = 2_400L // 50 ms early B

        for (encoding in listOf(AutoMixDeckAudioProcessor.PCM_FLOAT, AutoMixDeckAudioProcessor.PCM_16BIT)) {
            val frameBytes = if (encoding == AutoMixDeckAudioProcessor.PCM_FLOAT) 8 else 4
            val (deck, processor) = createProcessor()
            processor.configure(Format(sampleRate, 2, encoding))
            processor.flush()
            deck.arm(beat(emptyList(), speed = 1f), outgoing = false)
            deck.anchorIfNeeded(anchorUs, 0L)

            val cut = 2_048L
            repeat(2) { idx ->
                processor.queueInput(sineStereo(1024, sampleRate, idx * 1024, encoding))
                assertEquals(1024 * frameBytes, processor.getOutput().remaining())
            }
            assertEquals(cut, deck.emittedOutputFramesSinceFlush)

            deck.schedulePlayoutAlignFrames(-padFrames)
            processor.queueInput(constantStereo(512, 0.5f, encoding))
            val out = processor.getOutput().order(ByteOrder.nativeOrder())
            assertEquals((padFrames + 512L).toInt() * frameBytes, out.remaining())
            assertEquals(-padFrames, deck.appliedAlignFrames)
            assertEquals(cut + padFrames + 512L, deck.emittedOutputFramesSinceFlush)

            // First padFrames frames are strictly silent zeros; following 512 frames carry the audio signal.
            repeat(padFrames.toInt()) {
                if (encoding == AutoMixDeckAudioProcessor.PCM_FLOAT) {
                    assertEquals(0f, out.float, 0f)
                    assertEquals(0f, out.float, 0f)
                } else {
                    assertEquals(0, out.short.toInt())
                    assertEquals(0, out.short.toInt())
                }
            }
            repeat(512) {
                if (encoding == AutoMixDeckAudioProcessor.PCM_FLOAT) {
                    assertEquals(0.5f, out.float, 1e-6f)
                    assertEquals(0.5f, out.float, 1e-6f)
                } else {
                    assertEquals(16_384, out.short.toInt())
                    assertEquals(16_384, out.short.toInt())
                }
            }

            // Clock mapping: unchanged before cut, clamped at cut during silence, shifted by -padFrames after.
            val beforeRaw = anchorUs + 1_000L * 1_000_000L / sampleRate
            assertEquals(beforeRaw, deck.correctRendererPositionUs(beforeRaw))

            val cutUs = anchorUs + Math.round(cut * 1_000_000.0 / sampleRate)
            val midSilenceRaw = anchorUs + (cut + 1_200L) * 1_000_000L / sampleRate
            assertTrue(abs(deck.correctRendererPositionUs(midSilenceRaw) - cutUs) <= 1)

            val afterSilenceRaw = anchorUs + (cut + padFrames + 512L) * 1_000_000L / sampleRate
            val expectedAfter = anchorUs + Math.round((cut + 512L) * 1_000_000.0 / sampleRate)
            assertTrue(abs(deck.correctRendererPositionUs(afterSilenceRaw) - expectedAfter) <= 1)
        }
    }

    @Test fun `entrance frame handles passthrough with inDelay, late preRoll-false start, and Mix1-to-Mix2 deck reuse`() {
        // 1. Outgoing deck with inDelaySec > 0 after idle passthrough: captures incomingTriggerSongSec (12.0s),
        // not outgoingStartMs (10.0s), and preserves all prior passthrough frames in emittedOutputFramesSinceFlush.
        run {
            val sr = 44_100
            val (deck, processor) = createProcessor()
            processor.configure(Format(sr, 2, AutoMixPcmEncoding.PCM_FLOAT))
            processor.flush()

            // Stream 5 seconds (220500 frames) in idle passthrough before arming.
            val passthroughFrames = 5L * sr
            var fed = 0L
            while (fed < passthroughFrames) {
                val chunk = minOf(1024L, passthroughFrames - fed).toInt()
                val buf = constantFloatStereo(chunk, 0.25f)
                processor.queueInput(buf)
                assertSame(buf, processor.getOutput())
                fed += chunk
            }
            assertEquals(passthroughFrames, deck.emittedOutputFramesSinceFlush)

            val outLane = AutoMixRateLane(10.0, 16.0, 1.0, 1.0, listOf(AutoMixRateStep(10.0, 16.0, 1f, 0.0, 6.0)))
            val inLane = AutoMixRateLane(0.0, 4.0, 1.0, 1.0, listOf(AutoMixRateStep(0.0, 4.0, 1f, 2.0, 6.0)))
            val plan = SmartAutoMixPlan(
                outgoingStartMs = 10_000L, incomingStartMs = 0L, durationMs = 6_000L,
                outgoingEndRate = 1f, incomingStartRate = 1f, confidence = 1.0,
                outgoingRateLane = outLane, incomingRateLane = inLane,
            )
            assertEquals(2.0, plan.incomingDelaySec, 1e-9)
            assertEquals(12.0, plan.incomingTriggerSongSec, 1e-9)
            val decision = CupertinoAutoMixDecision(plan, 18, "Beat", null, 1.0, 4, 1.0, core = PlannerCore.CORE27)
            deck.arm(decision, outgoing = true)
            deck.anchorIfNeeded(9_000_000L, 9_000_000L)

            // Process 2 seconds (song 9.0s -> 11.0s): passes outgoingStartMs=10.0s, must NOT capture yet.
            var armedFed = 0L
            while (armedFed < 2L * sr) {
                val chunk = minOf(1024L, 2L * sr - armedFed).toInt()
                processor.queueInput(constantFloatStereo(chunk, 0.25f))
                processor.getOutput()
                armedFed += chunk
            }
            assertEquals(AutoMixDeckAudioProcessor.ENTRANCE_UNSET, deck.entranceOutFrame)

            // Process 2 more seconds (song 11.0s -> 13.0s): crosses incomingTriggerSongSec=12.0s (3.0s after anchor).
            while (armedFed < 4L * sr) {
                val chunk = minOf(1024L, 4L * sr - armedFed).toInt()
                processor.queueInput(constantFloatStereo(chunk, 0.25f))
                processor.getOutput()
                armedFed += chunk
            }
            val expectedEnt = passthroughFrames + 3L * sr
            assertTrue(
                "expected entranceOutFrame near $expectedEnt, got ${deck.entranceOutFrame}",
                abs(deck.entranceOutFrame - expectedEnt) <= 1,
            )
            assertEquals(passthroughFrames + 4L * sr, deck.emittedOutputFramesSinceFlush)
        }

        // 2. preRoll = false with first buffer slightly past incomingStartMs -> valid negative entranceOutFrame.
        run {
            val sr = 48_000
            val (deck, processor) = createProcessor()
            val decision = beat(emptyList(), speed = 1f).let { base ->
                base.copy(plan = base.plan.copy(incomingStartMs = 10_000L))
            }
            processor.configure(Format(sr, 2, AutoMixPcmEncoding.PCM_FLOAT))
            processor.flush()
            deck.arm(decision, outgoing = false)
            deck.anchorIfNeeded(5_000_000L, 10_012_000L) // 12 ms late = 576 frames past 10.000 s
            processor.queueInput(constantFloatStereo(512, 0.5f))
            processor.getOutput()
            assertNotEquals(AutoMixDeckAudioProcessor.ENTRANCE_UNSET, deck.entranceOutFrame)
            assertEquals(-576L, deck.entranceOutFrame)
        }

        // 3. Mix 1 completes on Deck B (with 13104-frame drop, no flush) -> same Deck B becomes Mix 2 Deck A.
        run {
            val sr = 48_000
            val anchorUs = 2_000_000L
            val dropFrames = 13_104L
            val (deck, processor) = createProcessor()
            val mix1 = beat(emptyList(), speed = 1f)
            processor.configure(Format(sr, 2, AutoMixPcmEncoding.PCM_FLOAT))
            processor.flush()
            deck.arm(mix1, outgoing = false)
            deck.anchorIfNeeded(anchorUs, 0L)

            // Play 0.5 s, drop 13104 frames, continue to 2.0 s of Song 2.
            var fed = 0L
            while (fed < sr / 2) {
                val chunk = minOf(1024L, sr / 2 - fed).toInt()
                processor.queueInput(constantFloatStereo(chunk, 0.5f))
                processor.getOutput()
                fed += chunk
            }
            deck.schedulePlayoutAlignFrames(dropFrames)
            while (fed < 2L * sr) {
                val chunk = minOf(1024L, 2L * sr - fed).toInt()
                processor.queueInput(constantFloatStereo(chunk, 0.5f))
                processor.getOutput()
                fed += chunk
            }
            assertEquals(dropFrames, deck.appliedAlignFrames)
            assertEquals(2L * sr - dropFrames, deck.emittedOutputFramesSinceFlush)

            // Finish Mix 1 (no flush!), keep playing to 10.0 s of Song 2.
            deck.finishIncomingTransition()
            while (fed < 10L * sr) {
                val chunk = minOf(1024L, 10L * sr - fed).toInt()
                processor.queueInput(constantFloatStereo(chunk, 0.5f))
                processor.getOutput()
                fed += chunk
            }
            assertEquals(10L * sr - dropFrames, deck.emittedOutputFramesSinceFlush)

            // Arm the same deck as Mix 2's outgoing Deck A targeting incomingTriggerSongSec = 12.0 s.
            val mix2OutLane = AutoMixRateLane(10.5, 16.0, 1.0, 1.0, listOf(AutoMixRateStep(10.5, 16.0, 1f, 0.0, 5.5)))
            val mix2InLane = AutoMixRateLane(0.0, 4.0, 1.0, 1.0, listOf(AutoMixRateStep(0.0, 4.0, 1f, 1.5, 5.5)))
            val mix2Plan = SmartAutoMixPlan(
                outgoingStartMs = 10_500L, incomingStartMs = 0L, durationMs = 5_500L,
                outgoingEndRate = 1f, incomingStartRate = 1f, confidence = 1.0,
                outgoingRateLane = mix2OutLane, incomingRateLane = mix2InLane,
            )
            assertEquals(12.0, mix2Plan.incomingTriggerSongSec, 1e-9)
            val mix2 = CupertinoAutoMixDecision(mix2Plan, 18, "Beat", null, 1.0, 4, 1.0, core = PlannerCore.CORE27)
            deck.arm(mix2, outgoing = true)
            assertEquals(AutoMixDeckAudioProcessor.ENTRANCE_UNSET, deck.entranceOutFrame)

            // Play to 13.0 s of Song 2 -> Mix 2 entranceOutFrame must be 12*sr - dropFrames (exact hardware head!).
            while (fed < 13L * sr) {
                val chunk = minOf(1024L, 13L * sr - fed).toInt()
                processor.queueInput(constantFloatStereo(chunk, 0.5f))
                processor.getOutput()
                fed += chunk
            }
            val expectedMix2Ent = 12L * sr - dropFrames
            assertTrue(
                "expected Mix 2 entranceOutFrame near $expectedMix2Ent, got ${deck.entranceOutFrame}",
                abs(deck.entranceOutFrame - expectedMix2Ent) <= 1,
            )
            assertEquals(13L * sr - dropFrames, deck.emittedOutputFramesSinceFlush)

            // Clock at hardware frame (13*sr - dropFrames) still reports exact 13.0 s of Song 2.
            val rawAt13s = anchorUs + Math.round((13L * sr - dropFrames) * 1_000_000.0 / sr)
            assertTrue(abs(deck.correctRendererPositionUs(rawAt13s) - (anchorUs + 13_000_000L)) <= 1)
        }
    }

    @Test fun `leadHeadLock prefers trusted procLeadEnt, falls back on out-of-window, and uses dual AudioTimestamp with timeout fallback`() {
        val leadSr = 44_100
        val followSr = 48_000
        val nowNs = 50_000_000_000L

        // 1. Dual AudioTimestamp eliminates 40 ms playbackHeadPosition step jitter to <= 1 ms.
        val procLeadEnt = 900_000L
        val followEnt = 4_000L
        // True DAC state at nowNs: lead elapsed = 0.500 s (frame 922_050), follow elapsed = 0.250 s (frame 16_000) -> lag = +0.250 s (+12_000 frames).
        val leadTsFrame = AutoMixPlayback.interpolateTimestampFrame(
            tsFramePosition = 922_050L - Math.round(0.015 * leadSr),
            tsNanoTime = nowNs - 15_000_000L,
            nowNs = nowNs,
            sampleRate = leadSr,
        )
        val followTsFrame = AutoMixPlayback.interpolateTimestampFrame(
            tsFramePosition = 16_000L - Math.round(0.022 * followSr),
            tsNanoTime = nowNs - 22_000_000L,
            nowNs = nowNs,
            sampleRate = followSr,
        )
        // Inject +40 ms head step jitter on leadHead relative to followHead.
        val jitteredLeadHead = 922_050L + Math.round(0.040 * leadSr)
        val jitteredFollowHead = 16_000L
        val clock = AutoMixPlayback.selectPlayoutClock(
            leadHead = jitteredLeadHead,
            leadTsFrame = leadTsFrame,
            followHead = jitteredFollowHead,
            followTsFrame = followTsFrame,
            followSampleRate = followSr,
        )!!
        assertEquals("ts", clock.source)
        val aligned = AutoMixPlayback.computePlayoutAlign(
            leadHead = clock.leadFrame,
            leadEntranceOutFrame = procLeadEnt,
            leadSampleRate = leadSr,
            followHead = clock.followFrame,
            followEntranceOutFrame = followEnt,
            followSampleRate = followSr,
        )!!
        assertEquals(0.250, aligned.lagSec, 0.001)
        assertTrue(abs(aligned.alignFrames - 12_000L) <= 2L)

        // 2. followTs not ready yet: waits while followHead / followSr < 0.35, then locks once followTs arrives.
        assertNull(
            AutoMixPlayback.selectPlayoutClock(
                leadHead = jitteredLeadHead,
                leadTsFrame = leadTsFrame,
                followHead = 4_800L, // 0.10 s < 0.35 s
                followTsFrame = Double.NaN,
                followSampleRate = followSr,
            ),
        )
        assertNull(
            AutoMixPlayback.selectPlayoutClock(
                leadHead = jitteredLeadHead,
                leadTsFrame = leadTsFrame,
                followHead = 16_799L, // 0.34998 s < 0.35 s
                followTsFrame = Double.NaN,
                followSampleRate = followSr,
            ),
        )
        val readyLater = AutoMixPlayback.selectPlayoutClock(
            leadHead = jitteredLeadHead,
            leadTsFrame = leadTsFrame,
            followHead = 12_000L, // 0.25 s, followTs now valid
            followTsFrame = followTsFrame,
            followSampleRate = followSr,
        )!!
        assertEquals("ts", readyLater.source)

        // 3. followTs permanently unavailable times out at >= 0.35 s -> head fallback; unavailable leadTs falls back immediately.
        val timeoutHead = AutoMixPlayback.selectPlayoutClock(
            leadHead = jitteredLeadHead,
            leadTsFrame = leadTsFrame,
            followHead = 16_800L, // exact 0.35 s
            followTsFrame = Double.NaN,
            followSampleRate = followSr,
        )!!
        assertEquals("head", timeoutHead.source)
        assertEquals(jitteredLeadHead, timeoutHead.leadFrame)
        assertEquals(16_800L, timeoutHead.followFrame)

        val noLeadTsHead = AutoMixPlayback.selectPlayoutClock(
            leadHead = jitteredLeadHead,
            leadTsFrame = Double.NaN,
            followHead = 1_920L, // 0.04 s (< 0.35 s) must not wait when leadTs is unavailable
            followTsFrame = Double.NaN,
            followSampleRate = followSr,
        )!!
        assertEquals("head", noLeadTsHead.source)
        assertEquals(jitteredLeadHead, noLeadTsHead.leadFrame)
        assertEquals(1_920L, noLeadTsHead.followFrame)

        // Stale or invalid timestamp yields NaN from interpolateTimestampFrame.
        assertTrue(AutoMixPlayback.interpolateTimestampFrame(10_000L, nowNs - 600_000_000L, nowNs, followSr).isNaN())
        assertTrue(AutoMixPlayback.interpolateTimestampFrame(10_000L, nowNs + 1L, nowNs, followSr).isNaN())
        assertTrue(AutoMixPlayback.interpolateTimestampFrame(0L, nowNs, nowNs, followSr).isNaN())

        // 4. procLeadEnt buffer-window trust check: trusted inside [-4096, 2*leadSr], fallback to tsLeadEnt when unset or out of window.
        assertTrue(AutoMixPlayback.isProcLeadEntranceTrusted(procLeadEnt, jitteredLeadHead + 12_000L, jitteredLeadHead, leadSr))
        assertTrue(AutoMixPlayback.isProcLeadEntranceTrusted(procLeadEnt, jitteredLeadHead - 4_096L, jitteredLeadHead, leadSr))
        assertTrue(AutoMixPlayback.isProcLeadEntranceTrusted(procLeadEnt, jitteredLeadHead + leadSr * 2L, jitteredLeadHead, leadSr))
        assertFalse(AutoMixPlayback.isProcLeadEntranceTrusted(procLeadEnt, jitteredLeadHead - 4_097L, jitteredLeadHead, leadSr))
        assertFalse(AutoMixPlayback.isProcLeadEntranceTrusted(procLeadEnt, jitteredLeadHead + leadSr * 2L + 1L, jitteredLeadHead, leadSr))
        assertFalse(AutoMixPlayback.isProcLeadEntranceTrusted(AutoMixDeckAudioProcessor.ENTRANCE_UNSET, jitteredLeadHead + 8_000L, jitteredLeadHead, leadSr))
        assertFalse(AutoMixPlayback.isProcLeadEntranceTrusted(procLeadEnt, jitteredLeadHead + 8_000L, jitteredLeadHead, 0))
    }

    private fun sineStereo(frames: Int, sampleRate: Int, frameOffset: Int, encoding: Int): ByteBuffer {
        if (encoding == AutoMixDeckAudioProcessor.PCM_FLOAT) return sineFloatStereo(frames, sampleRate, frameOffset)
        val buf = ByteBuffer.allocateDirect(frames * 4).order(ByteOrder.nativeOrder())
        repeat(frames) { i ->
            val v = (0.5 * 32767.0 * sin(2.0 * PI * 440.0 * (frameOffset + i) / sampleRate)).toInt().toShort()
            buf.putShort(v).putShort(v)
        }
        buf.flip()
        return buf
    }

    private fun constantStereo(frames: Int, value: Float, encoding: Int): ByteBuffer {
        if (encoding == AutoMixDeckAudioProcessor.PCM_FLOAT) return constantFloatStereo(frames, value)
        val buf = ByteBuffer.allocateDirect(frames * 4).order(ByteOrder.nativeOrder())
        val s = Math.round(value * 32768f).coerceIn(-32768, 32767).toShort()
        repeat(frames) { buf.putShort(s).putShort(s) }
        buf.flip()
        return buf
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
