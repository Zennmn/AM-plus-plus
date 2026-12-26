package dev.amautomix.automix.dsp
import dev.amautomix.automix.bridge.*

import kotlin.math.abs
import kotlin.math.sin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Pins the smart reverb return (And-Mix apple-schedule/smart_reverb_return.c):
 * AUReverb2 -> wet recovery -> HP2 (10 Hz) -> LP2 (22 kHz) -> Gain4 + dry.
 */
class AutoMixSmartReverbReturnTest {
    private val defaults = AutoMixSmartReverbDefaults()

    private fun energy(buffer: FloatArray, from: Int, to: Int): Double {
        var sum = 0.0
        for (index in from until to) sum += buffer[index] * buffer[index].toDouble()
        return sum
    }

    @Test
    fun defaultsMatchTheCatalogueValues() {
        assertEquals(0.0f, defaults.wetPercent, 0f)
        assertEquals(1.0f, defaults.gainDb, 0f)
        assertEquals(0.008f, defaults.minimumDelay, 0f)
        assertEquals(0.05f, defaults.maximumDelay, 0f)
        assertEquals(1.0f, defaults.lowDecay, 0f)
        assertEquals(0.5f, defaults.highDecay, 0f)
        assertEquals(1.0f, defaults.seed, 0f)
        assertTrue(defaults.randomize)
    }

    @Test
    fun wetZeroReturnsTheDrySignalOnly() {
        val rate = 44100.0
        val frames = 256
        val returnStage = AutoMixSmartReverbReturn(rate)
        val sample = AutoMixSmartReverbSample(
            reverb = defaults.copy(wetPercent = 0f),
            sendGain = 1f,
            returnGain = 1f,
        )
        val sendLeft = FloatArray(frames)
        val sendRight = FloatArray(frames)
        val dryLeft = FloatArray(frames) { 0.25f * sin(it * 0.1).toFloat() }
        val dryRight = FloatArray(frames) { -0.2f * sin(it * 0.11).toFloat() }
        val outLeft = FloatArray(frames)
        val outRight = FloatArray(frames)

        assertTrue(returnStage.processReturn(sample, sendLeft, sendRight, dryLeft, dryRight, outLeft, outRight, frames))
        for (index in 0 until frames) {
            assertEquals(dryLeft[index], outLeft[index], 1e-6f)
            assertEquals(dryRight[index], outRight[index], 1e-6f)
        }
    }

    @Test
    fun wetFullEmitsAFiniteDecayingFilteredTail() {
        val rate = 44100.0
        val frames = (rate * 3.0).toInt()
        val returnStage = AutoMixSmartReverbReturn(rate)
        val sample = AutoMixSmartReverbSample(
            reverb = defaults.copy(wetPercent = 100f, lowDecay = 2.0f, highDecay = 1.0f, gainDb = 0f),
            sendGain = 1f,
            returnGain = 1f,
        )
        val sendLeft = FloatArray(frames)
        val sendRight = FloatArray(frames)
        sendLeft[0] = 1f
        sendRight[0] = 1f
        val dryLeft = FloatArray(frames)
        val dryRight = FloatArray(frames)
        val outLeft = FloatArray(frames)
        val outRight = FloatArray(frames)

        assertTrue(returnStage.processReturn(sample, sendLeft, sendRight, dryLeft, dryRight, outLeft, outRight, frames))
        for (index in 0 until frames) {
            assertTrue(outLeft[index].isFinite(), "left " + index)
            assertTrue(outRight[index].isFinite(), "right " + index)
        }
        val early = energy(outLeft, (rate * 0.05).toInt(), (rate * 0.5).toInt())
        val late = energy(outLeft, (rate * 2.0).toInt(), frames)
        assertTrue(early > 1e-6, "early tail energy " + early)
        assertTrue(late < early * 0.05, "late " + late + " vs early " + early)
    }

    @Test
    fun processFiltersTheInputIntoTheDryPath() {
        val rate = 44100.0
        // 1 s: the 10 Hz HP2 takes ~16 ms to settle its DC offset, so the DC check
        // looks at the second half of the block.
        val frames = 44100
        val inputLeft = FloatArray(frames) { index -> (0.4f * sin(2.0 * Math.PI * 220.0 * index / rate)).toFloat() }
        val inputRight = FloatArray(frames) { index -> (0.4f * sin(2.0 * Math.PI * 330.0 * index / rate)).toFloat() }
        val reference = AutoMixSmartReverbReturn(rate)
        val (dryLeft, dryRight) = reference.filterInput(inputLeft, inputRight, frames)

        val returnStage = AutoMixSmartReverbReturn(rate)
        val sample = AutoMixSmartReverbSample(
            reverb = defaults.copy(wetPercent = 100f),
            sendGain = 0f,
            returnGain = 0f,
        )
        val outLeft = FloatArray(frames)
        val outRight = FloatArray(frames)
        assertTrue(returnStage.process(sample, inputLeft, inputRight, outLeft, outRight, frames))

        for (index in 0 until frames) {
            assertEquals(dryLeft[index], outLeft[index], 1e-5f, "dry left " + index)
            assertEquals(dryRight[index], outRight[index], 1e-5f, "dry right " + index)
        }
        // HP2 removes any DC offset; after the ~16 ms settling the second half is centred
        var sum = 0.0
        for (index in frames / 2 until frames) sum += dryLeft[index]
        val mean = sum / (frames / 2)
        assertTrue(abs(mean) < 1e-3, "mean " + mean)
    }

    @Test
    fun processStaysFiniteOnNoiseAndUsesTheSendCallback() {
        val rate = 48000.0
        val frames = 2048
        val inputLeft = FloatArray(frames) { index -> ((index * 37) % 100 - 50) / 50f * 0.3f }
        val inputRight = FloatArray(frames) { index -> ((index * 53) % 100 - 50) / 50f * 0.3f }
        val outLeft = FloatArray(frames)
        val outRight = FloatArray(frames)
        val returnStage = AutoMixSmartReverbReturn(rate)
        val sample = AutoMixSmartReverbSample(
            reverb = defaults.copy(wetPercent = 80f, lowDecay = 2.5f, highDecay = 1.5f),
            sendGain = 1f,
            returnGain = 0.8f,
        )
        var calls = 0
        val ok = returnStage.process(
            sample = sample,
            inputLeft = inputLeft,
            inputRight = inputRight,
            outputLeft = outLeft,
            outputRight = outRight,
            frames = frames,
            songTime = 10.0,
            sendGainAt = { time ->
                calls++
                if (time < 10.02) 1f else 0.25f
            },
        )
        assertTrue(ok)
        assertEquals(frames, calls)
        for (index in 0 until frames) {
            assertTrue(outLeft[index].isFinite())
            assertTrue(outRight[index].isFinite())
        }
        // the reverb ring lengths are the catalogue 0.008..0.05 s at 48 kHz
        val lengths = returnStage.reverbDelayFrames
        assertEquals(16, lengths.size)
        for (index in 1 until lengths.size) assertTrue(lengths[index] > lengths[index - 1])
    }

    private fun targetLengths(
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

    private fun referenceFilter(buffer: FloatArray, rate: Double): FloatArray {
        val hp = AutoMixStyle8Filter.coefficients(AutoMixFilterKind.HIGHPASS, 10.0f, 0.0f, rate)
        val lp = AutoMixStyle8Filter.coefficients(AutoMixFilterKind.LOWPASS, 22000.0f, 0.0f, rate)
        val out = FloatArray(buffer.size)
        AutoMixStyle8Filter.process(
            buffer.size, buffer, 1, out, 1, hp, DoubleArray(2), DoubleArray(2),
        )
        val lpOut = FloatArray(buffer.size)
        AutoMixStyle8Filter.process(
            out.size, out, 1, lpOut, 1, lp, DoubleArray(2), DoubleArray(2),
        )
        return lpOut
    }

    @Test
    fun processReturnBlockAndFrameApplyDecayChangesIdentically() {
        val rate = 8000.0
        val block = 256
        val first = AutoMixSmartReverbSample(
            reverb = defaults.copy(
                wetPercent = 100f, lowDecay = 2f, highDecay = 1f, gainDb = 0f,
            ),
            sendGain = 1f,
            returnGain = 1f,
        )
        val second = first.copy(reverb = first.reverb.copy(lowDecay = 6f, highDecay = 5f))
        val impulse = FloatArray(block).also { it[0] = 1f }
        val zeros = FloatArray(block)

        val blockStage = AutoMixSmartReverbReturn(rate)
        val firstLeft = FloatArray(block)
        val firstRight = FloatArray(block)
        val secondLeft = FloatArray(block)
        val secondRight = FloatArray(block)
        assertTrue(
            blockStage.processReturn(
                first, impulse, impulse, zeros, zeros, firstLeft, firstRight, block,
            )
        )
        assertTrue(
            blockStage.processReturn(
                second, zeros, zeros, zeros, zeros, secondLeft, secondRight, block,
            )
        )

        val frameStage = AutoMixSmartReverbReturn(rate)
        val frameLeft = FloatArray(block)
        val frameRight = FloatArray(block)
        val frameOut = FloatArray(2)
        for (index in 0 until block) {
            val send = if (index == 0) 1f else 0f
            frameStage.processReturnFrame(first, send, send, 0f, 0f, frameOut)
            frameLeft[index] = frameOut[0]
            frameRight[index] = frameOut[1]
        }
        for (index in 0 until block) {
            frameStage.processReturnFrame(second, 0f, 0f, 0f, 0f, frameOut)
            frameLeft[index] = frameOut[0]
            frameRight[index] = frameOut[1]
        }
        // The block path must pick up the decay-only generation change without resetting rings,
        // exactly like the per-frame path (the old processReturn kept generation=0 and never
        // re-derived the feedback gains).
        for (index in 0 until block) {
            assertEquals(frameLeft[index].toDouble(), secondLeft[index].toDouble(), 1e-5, "left frame " + index)
            assertEquals(frameRight[index].toDouble(), secondRight[index].toDouble(), 1e-5, "right frame " + index)
        }
    }

    @Test
    fun processReturnFrameReconfiguresRingsOnlyWhenDelayRangeChanges() {
        val rate = 8000.0
        val stage = AutoMixSmartReverbReturn(rate)
        val out = FloatArray(2)
        val first = AutoMixSmartReverbSample(
            reverb = defaults.copy(
                wetPercent = 100f, lowDecay = 2f, highDecay = 1f, gainDb = 0f,
                minimumDelay = 0.008f, maximumDelay = 0.05f, randomize = true,
            ),
            sendGain = 1f,
            returnGain = 1f,
        )
        stage.processReturnFrame(first, 1f, 1f, 0f, 0f, out)
        val initialRings = stage.reverbDelayFrames
        assertTrue(initialRings.contentEquals(targetLengths(rate, 0.008f, 0.05f)))

        // Decay-only change: target generation bump keeps the ring layout/history.
        val changedDecay = first.copy(
            reverb = first.reverb.copy(lowDecay = 6f, highDecay = 5f),
        )
        stage.processReturnFrame(changedDecay, 0f, 0f, 0f, 0f, out)
        assertTrue(initialRings.contentEquals(stage.reverbDelayFrames))

        // Min/max change: configureDelayLines rebuilds/reset the rings.
        val changedDelay = changedDecay.copy(
            reverb = changedDecay.reverb.copy(minimumDelay = 0.02f, maximumDelay = 0.06f),
        )
        stage.processReturnFrame(changedDelay, 0f, 0f, 0f, 0f, out)
        val rebuilt = stage.reverbDelayFrames
        assertFalse(initialRings.contentEquals(rebuilt))
        assertTrue(rebuilt.contentEquals(targetLengths(rate, 0.02f, 0.06f)))
    }

    @Test
    fun randomizeFlagControlsJitterAndSeedFieldIsNotARandomizeSeed() {
        val rate = 44100.0
        val seedOne = targetLengths(rate, 0.008f, 0.05f, seed = 1, randomize = true)
        val noJitter = targetLengths(rate, 0.008f, 0.05f, randomize = false)
        assertFalse(seedOne.contentEquals(noJitter))

        val stage = AutoMixSmartReverbReturn(rate, clampRingWrite = true)
        val out = FloatArray(2)
        val randomized = AutoMixSmartReverbSample(
            reverb = defaults.copy(
                wetPercent = 100f, lowDecay = 2f, highDecay = 1f, gainDb = 0f,
                seed = 333f, randomize = true,
            ),
            sendGain = 1f,
            returnGain = 1f,
        )
        stage.processReturnFrame(randomized, 0f, 0f, 0f, 0f, out)
        // Target ignores the raw fx_reverb_randomize_reflections value as a seed: fixed seed 1.
        assertTrue(seedOne.contentEquals(stage.reverbDelayFrames))

        val unrandomized = randomized.copy(reverb = randomized.reverb.copy(randomize = false))
        stage.processReturnFrame(unrandomized, 0f, 0f, 0f, 0f, out)
        assertTrue(noJitter.contentEquals(stage.reverbDelayFrames))
    }

    @Test
    fun auxWetPathIsRawAppleReverb2ThenHp2Lp2WithoutRecoveryOrDryAdd() {
        val rate = 8000.0
        val frames = 512
        val left = FloatArray(frames).also { it[0] = 1f }
        val right = FloatArray(frames).also { it[0] = -0.5f }
        val sample = AutoMixSmartReverbSample(
            reverb = defaults.copy(
                wetPercent = 50f, gainDb = 0f, lowDecay = 2f, highDecay = 1f,
                minimumDelay = 0.008f, maximumDelay = 0.05f, randomize = true,
            ),
            sendGain = 1f,
            returnGain = 1f,
        )

        val raw = AutoMixReverb2(rate, clampRingWrite = true)
        val rawLeft = FloatArray(frames)
        val rawRight = FloatArray(frames)
        assertTrue(
            raw.processDynamicBlock(
                left, right, rawLeft, rawRight, frames,
                sample.reverb.minimumDelay, sample.reverb.maximumDelay,
                sample.reverb.randomize, sample.reverb.lowDecay, sample.reverb.highDecay,
                sample.reverb.wetPercent, sample.reverb.gainDb,
            )
        )
        val expectedLeft = referenceFilter(rawLeft, rate)
        val expectedRight = referenceFilter(rawRight, rate)

        val auxStage = AutoMixSmartReverbReturn(rate, clampRingWrite = true)
        val actualLeft = FloatArray(frames)
        val actualRight = FloatArray(frames)
        assertTrue(
            auxStage.processAuxBlock(sample, left, right, actualLeft, actualRight, frames)
        )
        for (index in 0 until frames) {
            assertEquals(expectedLeft[index].toDouble(), actualLeft[index].toDouble(), 1e-5, "aux left " + index)
            assertEquals(expectedRight[index].toDouble(), actualRight[index].toDouble(), 1e-5, "aux right " + index)
        }

        // The per-frame AUX API used by AutoMixEffectDsp must match the block path.
        val frameStage = AutoMixSmartReverbReturn(rate, clampRingWrite = true)
        val frameOut = FloatArray(2)
        for (index in 0 until frames) {
            frameStage.processAuxFrame(sample, left[index], right[index], frameOut)
            assertEquals(actualLeft[index].toDouble(), frameOut[0].toDouble(), 1e-5, "aux frame left " + index)
            assertEquals(actualRight[index].toDouble(), frameOut[1].toDouble(), 1e-5, "aux frame right " + index)
        }
    }

    @Test
    fun auxWetZeroIsFilteredInputWhileSmartReturnRecoversToZero() {
        val rate = 8000.0
        val wetZero = AutoMixSmartReverbSample(
            reverb = defaults.copy(
                wetPercent = 0f, lowDecay = 2f, highDecay = 1f, gainDb = 0f,
            ),
            sendGain = 1f,
            returnGain = 1f,
        )
        val aux = AutoMixSmartReverbReturn(rate, clampRingWrite = true)
        val auxOut = FloatArray(2)
        aux.processAuxFrame(wetZero, 1f, 1f, auxOut)
        // AppleReverb2 at wet 0 outputs its dry input; AUX then HP2/LP2 filters it.
        // There is no wet recovery, so this is not zero.
        assertTrue(abs(auxOut[0]) > 1e-3f, "AUX wet=0 must emit filtered input")
        assertTrue(abs(auxOut[1]) > 1e-3f, "AUX wet=0 right channel")

        val smart = AutoMixSmartReverbReturn(rate)
        val smartOut = FloatArray(2)
        // Smart return recovers wet-only and adds dry (here 0), so send-only wet=0 yields 0.
        smart.processReturnFrame(wetZero, 1f, 1f, 0f, 0f, smartOut)
        assertEquals(0f, smartOut[0], 1e-7f)
        assertEquals(0f, smartOut[1], 1e-7f)
    }
}
