package dev.amautomix.automix.dsp

import dev.amautomix.automix.catalog.Curve
import dev.amautomix.automix.catalog.StyleCatalog
import dev.amautomix.automix.scheduler.LaneExpander
import dev.amautomix.automix.scheduler.ResolvedRamp
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

class Core27StereoDspTest {
    private fun constant(name: String, value: Double) =
        ResolvedRamp("REMIX_FX", "remixfx_$name", 0.0, 1.0, value, value, Curve.LINEAR)

    @Test
    fun stereoRecipesMatchBeta42AcrossDelayRepeaterGaterAndFreezeReverb() {
        // Reference energies from TahoeDsp27.processStereo for the same deterministic test signal.
        val energies = mapOf(
            15 to 7237.9761236, 16 to 3178.9109799, 17 to 48438.9960874,
            18 to 10812.2118628, 19 to 9686.9406748, 20 to 5520.1481722,
        )
        val catalog = checkNotNull(StyleCatalog.loadFromClasspath())
        val pcm = FloatArray(1024)
        for ((id, expected) in energies) {
            val style = catalog.byId(id)!!
            val span = style.durationBars!! * 2.0
            val ramps = LaneExpander.resolveRamps(style, true, 0.0, span, 120.0, 0.5, true)
            val dsp = Core27StereoDsp(16000, ramps)
            var energy = 0.0
            var pos = 0
            while (pos < span * 16000) {
                for (i in pcm.indices) pcm[i] = ((i + pos * 2) * 73 % 103 - 51) / 128f
                dsp.processStereo(pcm, 0, 512, pos / 16000.0, 1.0)
                for (v in pcm) energy += v * v
                pos += 512
            }
            assertEquals(expected, energy, 0.001, "style $id")
            dsp.reset()
            pcm.fill(0f)
            dsp.processStereo(pcm, 0, 512, 0.0, 1.0)
            assertTrue(pcm.all { it == 0f }, "residual audio after reset for style $id")
        }
    }

    @Test
    fun subBlockMidpointsUseRenderedSongAndBlockRate() {
        val gain = ResolvedRamp("RECEIVE_MIXER", "out_gain", 0.0, 1.0, 0.0, 1.0, Curve.LINEAR)
        val pcm = FloatArray(164) { 1f }
        Core27StereoDsp(8000, listOf(gain)).processStereo(pcm, 2, 80, 0.25, 1.25)
        assertEquals(1f, pcm[0])
        assertEquals(1f, pcm.last())
        for (i in 2..129) assertEquals(0.255f, pcm[i], 1e-6f)
        for (i in 130..161) assertEquals(0.26125f, pcm[i], 1e-6f)
    }

    @Test
    fun gateNoiseGainIsIndependentOfCutoffAndResetsDeterministically() {
        fun noise(cutoff: Double): FloatArray {
            val dsp = Core27StereoDsp(16000, listOf(
                constant("gater_on", 1.0), constant("gater_depth", 0.0),
                constant("gater_noise_level", 1.0), constant("gater_noise_cutoff", cutoff),
            ))
            fun render() = FloatArray(128).also { dsp.processStereo(it, 0, 64, 0.0, 1.0) }
            val first = render()
            dsp.reset()
            assertArrayEquals(first, render())
            return first
        }
        val full = noise(1.0)
        assertTrue(abs(full[0]) > 0.01)
        assertEquals(full[0] * 0.5f, noise(0.5)[0], 1e-6f)
    }

    @Test
    fun freezeReverbProducesTailAndResetRemovesEveryHistory() {
        val dsp = Core27StereoDsp(44100, listOf(
            constant("reverb_on", 1.0), constant("reverb_time", 4.0),
            constant("reverb_send", 1.0), constant("reverb_dry", 0.0), constant("reverb_wet", 1.0),
        ))
        val pcm = FloatArray(44100)
        pcm[0] = 1f
        pcm[1] = 1f
        dsp.processStereo(pcm, 0, pcm.size / 2, 0.0, 1.0)
        assertTrue(pcm.drop(2000).sumOf { abs(it.toDouble()) } > 0.01)
        dsp.reset()
        pcm.fill(0f)
        dsp.processStereo(pcm, 0, pcm.size / 2, 0.0, 1.0)
        assertTrue(pcm.all { it == 0f })
    }

    @Test
    fun pitchLatencyIsMeasuredInPlayoutFramesAndScalesIntoSongSeconds() {
        val engine = AutoMixTimePitchEngine()
        engine.configure(48000, 2, AutoMixPcmEncoding.PCM_FLOAT)
        val block = ByteBuffer.allocateDirect(4096 * 8).order(ByteOrder.nativeOrder())
        engine.queueInput(block)
        engine.getOutput()
        assertEquals(0, engine.latencyFrames)
        engine.setSpeed(1.125f)
        engine.queueInput(block.clear())
        assertEquals(3584, engine.latencyFrames)
        assertEquals(0.084, engine.latencySec(1.125), 1e-10)
        engine.flush()
        assertEquals(0, engine.latencyFrames)
    }

    @Test
    fun style17RepeaterTracksVariableTempoWithoutDriftOrDoubleKick() {
        val catalog = checkNotNull(StyleCatalog.loadFromClasspath())
        val style17 = catalog.byId(17)!!
        val sampleRate = 48_000
        val blockSize = 512

        data class Scenario(val name: String, val startBpm: Double, val endBpm: Double)
        val scenarios = listOf(
            Scenario("accelerate 124->128", 124.0, 128.0),
            Scenario("decelerate 128->122", 128.0, 122.0),
        )

        for (scenario in scenarios) {
            val beatSec = 60.0 / scenario.startBpm
            val totalBeats = 64 // Style 17 duration = 16 bars
            val spanSec = totalBeats * beatSec
            val ramps = LaneExpander.resolveRamps(style17, true, 0.0, spanSec, scenario.startBpm, 0.5, true)
                .filter { it.parameterId == "remixfx_beats_per_minute" || it.parameterId.startsWith("remixfx_repeater_") }
            val dsp = Core27StereoDsp(sampleRate, ramps)

            // Generate stereo signal in rendered playout time while ramping blockRate linearly across 16 bars.
            // Kicks in Bar 8 (beats 32..35) are positive impulses (+1f); beat 36 (Bar 9 Beat 1) is negative (-1f)
            // so any over-capture at the end of Bar 8 would show up as a negative double-kick in Bars 9..11.
            val endRate = scenario.endBpm / scenario.startBpm
            val outLeft = ArrayList<Float>()
            val outRight = ArrayList<Float>()
            val beatPlayoutFrame = DoubleArray(totalBeats + 1) { Double.NaN }
            val pcm = FloatArray(blockSize * 2)

            var songSec = 0.0
            var playoutFrame = 0
            var nextBeat = 0
            while (songSec < spanSec) {
                val progress = (songSec / spanSec).coerceIn(0.0, 1.0)
                val blockRate = 1.0 + (endRate - 1.0) * progress
                val stepSec = blockRate / sampleRate
                for (i in 0 until blockSize) {
                    val frameSong = songSec + i * stepSec
                    val frameBeat = frameSong / beatSec
                    while (nextBeat <= totalBeats && frameBeat >= nextBeat) {
                        val frac = if (stepSec > 0.0) (nextBeat * beatSec - (frameSong - stepSec)) / stepSec else 0.0
                        beatPlayoutFrame[nextBeat] = (playoutFrame + i - 1) + frac.coerceIn(0.0, 1.0)
                        nextBeat++
                    }
                    // 5-sample symmetric triangular kick centered ~2 samples after each beat boundary.
                    val localFrames = (frameSong - kotlin.math.floor(frameBeat) * beatSec) / stepSec
                    val beatIdx = kotlin.math.floor(frameBeat).toInt()
                    val env = if (localFrames in 0.0..6.0) {
                        (1.0 - abs(localFrames - 3.0) / 3.0).coerceAtLeast(0.0).toFloat()
                    } else 0f
                    val sample = if (beatIdx == 36) -env else env
                    pcm[2 * i] = sample
                    pcm[2 * i + 1] = sample
                }
                dsp.processStereo(pcm, 0, blockSize, songSec, blockRate)
                for (i in 0 until blockSize) {
                    outLeft.add(pcm[2 * i])
                    outRight.add(pcm[2 * i + 1])
                }
                songSec += blockSize * stepSec
                playoutFrame += blockSize
            }

            // Stereo symmetry: both channels must read the exact same repeater position.
            for (i in outLeft.indices) {
                assertEquals(outLeft[i], outRight[i], 1e-6f, "${scenario.name} stereo mismatch at frame $i")
            }

            // Verify zero over-capture double-kick (Bar 9 Beat 1 negative pulse must NOT leak into Bar 9..15 playback).
            val bar9Start = (beatPlayoutFrame[36] + 200).toInt()
            val bar15End = (beatPlayoutFrame[60] - 200).toInt().coerceAtMost(outLeft.size - 1)
            var minBar9To15 = 0f
            for (i in bar9Start..bar15End) {
                if (outLeft[i] < minBar9To15) minBar9To15 = outLeft[i]
            }
            assertTrue(
                minBar9To15 > -0.05f,
                "${scenario.name}: Bar 8 over-captured Bar 9 Beat 1 (minSample=$minBar9To15)",
            )

            // Verify Bars 9..15 (beats 36..63: 4-beat, 2-beat, 1-beat, 1/2-beat, and 1/4-beat repeater sections)
            // kick peaks align with the true variable-tempo beat grid within <= 3.0 ms.
            var maxErrorMs = 0.0
            for (beat in 36..63) {
                val expectedCenter = beatPlayoutFrame[beat] + 3.0 // matches 3-sample kick peak offset
                val searchRadius = if (beat >= 60) (sampleRate * 0.04).toInt() else (sampleRate * 0.15).toInt()
                val lo = (expectedCenter.toInt() - searchRadius).coerceAtLeast(0)
                val hi = (expectedCenter.toInt() + searchRadius).coerceAtMost(outLeft.size - 1)
                var bestIdx = lo
                var bestVal = -1f
                for (i in lo..hi) {
                    if (outLeft[i] > bestVal) {
                        bestVal = outLeft[i]
                        bestIdx = i
                    }
                }
                assertTrue(bestVal > 0.5f, "${scenario.name} beat $beat missing repeated kick (peak=$bestVal)")
                val errMs = abs(bestIdx - expectedCenter) * 1000.0 / sampleRate
                if (errMs > maxErrorMs) maxErrorMs = errMs
                assertTrue(
                    errMs <= 3.0,
                    "${scenario.name} beat $beat drifted by ${"%.2f".format(errMs)} ms (> 3.0 ms)",
                )
            }
            assertTrue(maxErrorMs <= 3.0, "${scenario.name} maxErrorMs=$maxErrorMs")
        }
    }

    @Test
    fun repeaterHandlesShortToLongResumeCaptureDecelerationBoundsAndFlush() {
        val sampleRate = 16_000

        // 1. Short-to-long rate switch resumes capture cleanly and keeps stereo channels aligned.
        val resume = AutoMixRepeaterDsp(core27 = true)
        resume.configure(sampleRate, 2, sampleRate * 4)
        resume.setMix(1.0)
        // Rate 3 = 1 beat = 8000 frames at 120 BPM. Capture 1 beat accelerating slightly (120 -> 124 BPM),
        // play 4000 frames, then switch to Rate 2 (2 beats = 16000 logical frames) -> must resume capturing.
        resume.updateLoop(120.0, 3f, true)
        for (f in 0 until 12_000) {
            val bpm = 120.0 + 4.0 * (f / 12_000.0)
            resume.updateLoop(bpm, 3f, true)
            val v = if (f == 100) 0.9f else 0.1f
            val l = resume.process(v, 0)
            val r = resume.process(v, 1)
            assertEquals(l, r, 1e-6f, "stereo mismatch before switch at $f")
        }
        // Switch to 2-beat loop: live marker 0.77f must pass through during resumed capture and replay later.
        resume.updateLoop(124.0, 2f, true)
        val passL = resume.process(0.77f, 0)
        val passR = resume.process(0.77f, 1)
        assertEquals(0.77f, passL, 1e-5f, "short->long switch should resume live capture")
        assertEquals(passL, passR, 1e-6f)
        var sawReplayedMarker = false
        for (f in 0 until 24_000) {
            resume.updateLoop(124.0, 2f, true)
            val l = resume.process(0f, 0)
            val r = resume.process(0f, 1)
            assertEquals(l, r, 1e-6f, "stereo mismatch after switch at $f")
            assertTrue(l.isFinite())
            if (f > 9_000 && abs(l - 0.77f) < 0.15f) sawReplayedMarker = true
        }
        assertTrue(sawReplayedMarker, "resumed capture prefix/suffix should replay cleanly")

        // 2. Deceleration hitting tight buffer capacity must not throw or produce non-finite audio.
        val tight = AutoMixRepeaterDsp(core27 = true)
        // Rate 0 = 8 beats = 64000 frames at 120 BPM (> 2.5s base capacity of 40000).
        tight.configure(sampleRate, 2, 64_000)
        tight.setMix(1.0)
        tight.updateLoop(120.0, 0f, true)
        for (f in 0 until 140_000) {
            // Severe deceleration (120 -> 90 BPM) forces capturePos to hit 64000 before capturePhase reaches 64000.
            val bpm = if (f < 70_000) 120.0 - 30.0 * (f / 70_000.0) else 90.0
            tight.updateLoop(bpm, 0f, true)
            val x = if (f % 1000 == 0) 0.5f else 0f
            val l = tight.process(x, 0)
            val r = tight.process(x, 1)
            assertTrue(l.isFinite() && r.isFinite(), "non-finite sample at $f")
            assertEquals(l, r, 1e-6f)
        }

        // 3. flush() clears all variable-tempo state so subsequent constant-speed pass matches a fresh unit bit-for-bit.
        tight.flush()
        val fresh = AutoMixRepeaterDsp(core27 = true)
        fresh.configure(sampleRate, 2, 64_000)
        tight.setMix(1.0)
        fresh.setMix(1.0)
        tight.updateLoop(120.0, 3f, true)
        fresh.updateLoop(120.0, 3f, true)
        for (f in 0 until 20_000) {
            val x = ((f * 37 % 97) - 48) / 100f
            assertEquals(fresh.process(x, 0), tight.process(x, 0), 0f, "L mismatch after flush at $f")
            assertEquals(fresh.process(x, 1), tight.process(x, 1), 0f, "R mismatch after flush at $f")
        }
    }
}
