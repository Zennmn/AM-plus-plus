package dev.amautomix.automix.dsp
import dev.amautomix.automix.bridge.*

import kotlin.math.abs
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Pins AutoMixReverb2 to the And-Mix apple-schedule/reverb_stereo.c reference
 * (AUReverb2): Darwin random draws, prime ring lengths per sample rate, the
 * decay/mix state and the finite, decaying impulse response.
 */
class AutoMixReverb2Test {
    private fun energy(buffer: FloatArray, from: Int, to: Int): Double {
        var sum = 0.0
        for (index in from until to) sum += buffer[index] * buffer[index].toDouble()
        return sum
    }

    @Test
    fun darwinDrawsMatchTheReference() {
        val draws = AutoMixReverb2.draws(12345)
        assertEquals(14, draws.size)
        assertEquals(
            listOf(383100999, 858300821, 357768173, 455528251, 133005921, 116285904),
            draws.take(6),
        )
    }

    @Test
    fun ringLengthsMatchTheCoreAudioReference() {
        val expected = linkedMapOf(
            44100.0 to intArrayOf(443, 487, 557, 613, 701, 769, 877, 997, 1103, 1277, 1427, 1621, 1801, 2029, 2287, 2647),
            48000.0 to intArrayOf(487, 541, 607, 673, 757, 839, 947, 1087, 1201, 1399, 1553, 1777, 1973, 2213, 2503, 2887),
            22050.0 to intArrayOf(223, 241, 277, 307, 347, 389, 433, 499, 557, 641, 719, 811, 907, 1019, 1151, 1327),
        )
        val draws = AutoMixReverb2.draws(12345)
        for ((rate, want) in expected) {
            val out = IntArray(AutoMixReverb2.DELAY_COUNT)
            AutoMixReverb2.reverbLengths(out, rate, 0.01f, 0.06f, draws)
            assertArrayEquals(want, out, "rate " + rate)
            for (index in 1 until out.size) {
                assertTrue(out[index] > out[index - 1], "lengths must increase")
            }
        }
    }

    @Test
    fun ringLengthsScaleWithTheSampleRate() {
        val at44100 = IntArray(AutoMixReverb2.DELAY_COUNT)
        val at48000 = IntArray(AutoMixReverb2.DELAY_COUNT)
        val draws = AutoMixReverb2.draws(1)
        AutoMixReverb2.reverbLengths(at44100, 44100.0, 0.008f, 0.05f, draws)
        AutoMixReverb2.reverbLengths(at48000, 48000.0, 0.008f, 0.05f, draws)
        for (index in 0 until AutoMixReverb2.DELAY_COUNT) {
            val ratio = at48000[index].toDouble() / at44100[index]
            val expectedRatio = 48000.0 / 44100.0
            assertTrue(abs(ratio - expectedRatio) < expectedRatio * 0.03, "ring " + index + " ratio " + ratio + " vs " + expectedRatio)
        }
    }

    @Test
    fun impulseResponseIsFiniteAndDecays() {
        val rate = 44100.0
        val frames = (rate * 3.0).toInt()
        val left = FloatArray(frames)
        val right = FloatArray(frames)
        left[0] = 1f
        right[0] = 1f
        val outLeft = FloatArray(frames)
        val outRight = FloatArray(frames)

        val reverb = AutoMixReverb2(rate)
        reverb.initialize(
            minimumDelay = 0.008f,
            maximumDelay = 0.05f,
            seed = 1,
            lowDecay = 2.0f,
            highDecay = 1.0f,
            wetPercent = 100f,
            gainDb = 0f,
        )
        reverb.render(left, right, outLeft, outRight, frames)

        for (index in 0 until frames) {
            assertTrue(outLeft[index].isFinite(), "left NaN/inf at " + index)
            assertTrue(outRight[index].isFinite(), "right NaN/inf at " + index)
        }
        val early = energy(outLeft, (rate * 0.05).toInt(), (rate * 0.5).toInt())
        val late = energy(outLeft, (rate * 2.0).toInt(), frames)
        assertTrue(early > 1e-4, "early tail energy " + early)
        assertTrue(late > 0.0, "late " + late + " vs early " + early)
        assertTrue(late < early * 0.05, "late " + late + " should be well below early " + early)
    }

    @Test
    fun wetPercentZeroLeavesTheDrySignalUntouched() {
        val rate = 44100.0
        val frames = 128
        val left = FloatArray(frames) { 0.5f + it * 0.001f }
        val right = FloatArray(frames) { -0.25f - it * 0.001f }
        val outLeft = FloatArray(frames)
        val outRight = FloatArray(frames)
        val reverb = AutoMixReverb2(rate)
        reverb.initialize(0.008f, 0.05f, 1, 2.0f, 1.0f, wetPercent = 0f, gainDb = 0f)
        reverb.render(left, right, outLeft, outRight, frames)
        for (index in 0 until frames) {
            assertEquals(left[index], outLeft[index], 1e-6f)
            assertEquals(right[index], outRight[index], 1e-6f)
        }
    }

    @Test
    fun bypassCopiesTheInputWithoutTouchingTheState() {
        val frames = 32
        val left = FloatArray(frames) { it * 0.01f }
        val right = FloatArray(frames) { -it * 0.01f }
        val outLeft = FloatArray(frames)
        val outRight = FloatArray(frames)
        val reverb = AutoMixReverb2(44100.0)
        val ok = reverb.processBlock(
            left, right, outLeft, outRight, frames,
            bypass = true, generation = 7,
            minimumDelay = 0.008f, maximumDelay = 0.05f, seed = 1,
            lowDecay = 2f, highDecay = 1f, wetPercent = 100f, gainDb = 0f,
        )
        assertTrue(ok)
        assertArrayEquals(left, outLeft, 0f)
        assertArrayEquals(right, outRight, 0f)
        // bypass does not consume the pending generation: the reverb is still unprepared
        assertTrue(!reverb.isInitialized)
    }

    @Test
    fun processBlockPreparesAndStaysFiniteOnNoise() {
        val rate = 48000.0
        val frames = 4096
        val left = FloatArray(frames) { index -> ((index * 37) % 100 - 50) / 50f * 0.3f }
        val right = FloatArray(frames) { index -> ((index * 53) % 100 - 50) / 50f * 0.3f }
        val outLeft = FloatArray(frames)
        val outRight = FloatArray(frames)
        val reverb = AutoMixReverb2(rate)
        val ok = reverb.processBlock(
            left, right, outLeft, outRight, frames,
            bypass = false, generation = 0,
            minimumDelay = 0.008f, maximumDelay = 0.05f, seed = 2,
            lowDecay = 3.0f, highDecay = 2.0f, wetPercent = 60f, gainDb = 1.0f,
        )
        assertTrue(ok)
        assertTrue(reverb.isInitialized)
        for (index in 0 until frames) {
            assertTrue(outLeft[index].isFinite())
            assertTrue(outRight[index].isFinite())
        }
        assertEquals(0.6f, reverb.wetFraction, 1e-6f)
        // ring lengths are allocated as the next power of two of the prime length
        val lengths = reverb.ringFrames
        val seconds = reverb.ringSeconds
        for (index in 0 until AutoMixReverb2.DELAY_COUNT) {
            assertEquals(lengths[index] / rate, seconds[index], 1e-12)
        }
    }

    private fun lengthsFor(
        rate: Double,
        minimum: Float,
        maximum: Float,
        seed: Int = 1,
        randomize: Boolean = true,
    ): IntArray {
        val out = IntArray(AutoMixReverb2.DELAY_COUNT)
        val draws = if (randomize) AutoMixReverb2.draws(seed) else IntArray(AutoMixReverb2.DELAY_COUNT - 2)
        AutoMixReverb2.reverbLengths(out, rate, minimum, maximum, draws, randomize)
        return out
    }

    @Test
    fun targetConfigureDelayLinesUsesFixedSeedOneAndNoJitterMode() {
        val rate = 44100.0
        val seedOne = lengthsFor(rate, 0.008f, 0.05f, seed = 1, randomize = true)
        val noJitter = lengthsFor(rate, 0.008f, 0.05f, randomize = false)
        // randomize=false must differ from the jittered layout (the jitter is real).
        assertFalse(seedOne.contentEquals(noJitter))

        val reverb = AutoMixReverb2(rate)
        // TahoeDsp27 AppleReverb2's constructor configures .008/.05 with randomize=true.
        assertArrayEquals(seedOne, reverb.ringFrames)
        assertTrue(reverb.delayJitterEnabled)
        // Same minimum/maximum/randomize is a no-op (target configureDelayLines early-return).
        assertFalse(reverb.configureDelayLines(0.008f, 0.05f, true))

        assertTrue(reverb.configureDelayLines(0.008f, 0.05f, false))
        assertArrayEquals(noJitter, reverb.ringFrames)
        assertFalse(reverb.delayJitterEnabled)
        assertFalse(reverb.configureDelayLines(0.008f, 0.05f, false))

        assertTrue(reverb.configureDelayLines(0.008f, 0.05f, true))
        assertArrayEquals(seedOne, reverb.ringFrames)
        assertTrue(reverb.delayJitterEnabled)

        // A legacy prepare with another seed is rebuilt into the fixed seed-1 layout.
        val seeded = AutoMixReverb2(rate)
        seeded.prepare(0.008f, 0.05f, 12345, randomize = true)
        assertArrayEquals(lengthsFor(rate, 0.008f, 0.05f, seed = 12345), seeded.ringFrames)
        assertTrue(seeded.configureDelayLines(0.008f, 0.05f, true))
        assertArrayEquals(seedOne, seeded.ringFrames)

        // initialize(randomize=false) is the zero-jitter mode as well.
        val initializedNoJitter = AutoMixReverb2(rate)
        initializedNoJitter.initialize(
            0.008f, 0.05f, 12345, 2f, 1f, 100f, 0f, randomize = false,
        )
        assertArrayEquals(noJitter, initializedNoJitter.ringFrames)
    }

    @Test
    fun smartGoldenRingLengthsAt44k1MatchTargetSmoke() {
        val reverb = AutoMixReverb2(44100.0)
        assertTrue(reverb.configureDelayLines(0.9f, 0.05f, true))
        // Target Smart 33/44 post-step min=.9 / max=.05 (min > max), fixed seed 1:
        // C golden from reverb_stereo.c tahoe_reverb_stereo_layout(44100, .9, .05, seed 1).
        assertArrayEquals(
            intArrayOf(
                39703, 31063, 27449, 21317, 17539, 14221, 13093, 10567,
                8161, 7253, 5737, 4783, 3853, 3313, 2671, 2207,
            ),
            reverb.ringFrames,
        )
    }

    @Test
    fun configureDelayLinesRebuildsRingsAndMarksTheBlockUninitialized() {
        val rate = 8000.0
        val frames = 512
        val impulse = FloatArray(frames).also { it[0] = 0.5f }
        val outLeft = FloatArray(frames)
        val outRight = FloatArray(frames)
        val reverb = AutoMixReverb2(rate)
        assertTrue(
            reverb.processDynamicBlock(
                impulse, impulse, outLeft, outRight, frames,
                0.008f, 0.05f, randomize = true,
                lowDecay = 6f, highDecay = 5f, wetPercent = 100f, gainDb = 0f,
            )
        )
        assertTrue(reverb.isInitialized)
        val before = reverb.ringFrames

        assertTrue(reverb.configureDelayLines(0.02f, 0.06f, true))
        assertFalse(reverb.isInitialized)
        assertFalse(before.contentEquals(reverb.ringFrames))

        // Reconfigured rings are reset: with wet=100 and zero input the first frame is silent.
        val zero = FloatArray(1)
        val first = FloatArray(1)
        val second = FloatArray(1)
        assertTrue(
            reverb.processDynamicBlock(
                zero, zero, first, second, 1,
                0.02f, 0.06f, randomize = true,
                lowDecay = 6f, highDecay = 5f, wetPercent = 100f, gainDb = 0f,
            )
        )
        assertEquals(0f, first[0], 1e-7f)
        assertEquals(0f, second[0], 1e-7f)
        assertTrue(reverb.isInitialized)
    }

    @Test
    fun decayChangeKeepsRingHistoryWhileDelayChangeResetsIt() {
        val rate = 8000.0
        val block = 1024
        val impulse = FloatArray(block).also { it[0] = 0.5f }
        val zeros = FloatArray(block)
        val outLeft = FloatArray(block)
        val outRight = FloatArray(block)
        val reverb = AutoMixReverb2(rate)
        assertTrue(
            reverb.processDynamicBlock(
                impulse, impulse, outLeft, outRight, block,
                0.008f, 0.05f, randomize = true,
                lowDecay = 6f, highDecay = 5f, wetPercent = 100f, gainDb = 0f,
            )
        )
        val configured = reverb.ringFrames

        // Decay-only change: target generation bump preserves the delay-line history.
        val changedDecayLeft = FloatArray(block)
        val changedDecayRight = FloatArray(block)
        assertTrue(
            reverb.processDynamicBlock(
                zeros, zeros, changedDecayLeft, changedDecayRight, block,
                0.008f, 0.05f, randomize = true,
                lowDecay = 3f, highDecay = 2f, wetPercent = 100f, gainDb = 0f,
            )
        )
        assertArrayEquals(configured, reverb.ringFrames)
        var carried = 0.0
        for (index in 0 until block) carried += changedDecayLeft[index] * changedDecayLeft[index].toDouble()
        assertTrue(carried > 1e-6, "decay change must not clear the tail (energy " + carried + ")")

        // Minimum/maximum change: target rebuilds/reset the rings, so the zero-input
        // block starts from silence (the decay change above also becomes a fresh prepare).
        val resetLeft = FloatArray(block)
        val resetRight = FloatArray(block)
        assertTrue(
            reverb.processDynamicBlock(
                zeros, zeros, resetLeft, resetRight, block,
                0.02f, 0.06f, randomize = true,
                lowDecay = 3f, highDecay = 2f, wetPercent = 100f, gainDb = 0f,
            )
        )
        assertFalse(configured.contentEquals(reverb.ringFrames))
        var resetEnergy = 0.0
        for (index in 0 until block) resetEnergy += resetLeft[index] * resetLeft[index].toDouble()
        assertEquals(0.0, resetEnergy, 1e-12)
    }

    @Test
    fun clampRingWriteMatchesTargetAppleReverb2Branch() {
        val rate = 8000.0
        val frames = 1024
        val left = FloatArray(frames).also { it[0] = 10f }
        val right = FloatArray(frames).also { it[0] = 10f }
        val clampedLeft = FloatArray(frames)
        val clampedRight = FloatArray(frames)
        val openLeft = FloatArray(frames)
        val openRight = FloatArray(frames)

        val clamped = AutoMixReverb2(rate, clampRingWrite = true)
        val open = AutoMixReverb2(rate, clampRingWrite = false)
        assertTrue(
            clamped.processDynamicBlock(
                left, right, clampedLeft, clampedRight, frames,
                0.008f, 0.05f, randomize = true,
                lowDecay = 2f, highDecay = 1f, wetPercent = 100f, gainDb = 0f,
            )
        )
        assertTrue(
            open.processDynamicBlock(
                left, right, openLeft, openRight, frames,
                0.008f, 0.05f, randomize = true,
                lowDecay = 2f, highDecay = 1f, wetPercent = 100f, gainDb = 0f,
            )
        )
        var maxClamped = 0f
        var maxOpen = 0f
        var differs = false
        for (index in 0 until frames) {
            assertTrue(clampedLeft[index].isFinite())
            assertTrue(clampedRight[index].isFinite())
            maxClamped = maxOf(maxClamped, abs(clampedLeft[index]))
            maxOpen = maxOf(maxOpen, abs(openLeft[index]))
            if (clampedLeft[index] != openLeft[index]) differs = true
        }
        assertTrue(differs, "clamp must change the saturated ring feedback")
        assertTrue(maxClamped < maxOpen, "clamped peak $maxClamped should stay below open peak $maxOpen")

        // TahoeDsp27.clampAudio maps non-finite ring writes to zero, while the C Smart
        // path leaves them in the ring. Frame 0 output may still be NaN via the dry mix;
        // later zero-input frames must stay finite only in the clamped branch.
        val poisoned = FloatArray(frames).also { it[1] = Float.NaN }
        val silent = FloatArray(frames)
        val poisonedClampedLeft = FloatArray(frames)
        val poisonedClampedRight = FloatArray(frames)
        val poisonedOpenLeft = FloatArray(frames)
        val poisonedOpenRight = FloatArray(frames)
        val clampPoison = AutoMixReverb2(rate, clampRingWrite = true)
        val openPoison = AutoMixReverb2(rate, clampRingWrite = false)
        assertTrue(
            clampPoison.processDynamicBlock(
                poisoned, silent, poisonedClampedLeft, poisonedClampedRight, frames,
                0.008f, 0.05f, randomize = true,
                lowDecay = 2f, highDecay = 1f, wetPercent = 100f, gainDb = 0f,
            )
        )
        assertTrue(
            openPoison.processDynamicBlock(
                poisoned, silent, poisonedOpenLeft, poisonedOpenRight, frames,
                0.008f, 0.05f, randomize = true,
                lowDecay = 2f, highDecay = 1f, wetPercent = 100f, gainDb = 0f,
            )
        )
        for (index in 2 until frames) {
            assertTrue(poisonedClampedLeft[index].isFinite(), "clamped frame " + index + " must be finite")
        }
        var openHasNonFinite = false
        for (index in 0 until frames) {
            if (!poisonedOpenLeft[index].isFinite()) {
                openHasNonFinite = true
                break
            }
        }
        assertTrue(openHasNonFinite, "unclamped ring write must carry the non-finite value")
    }
}
