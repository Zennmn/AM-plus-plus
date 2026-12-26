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
}
