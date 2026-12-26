package dev.amautomix.automix.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LoudnessModelTest {
    private fun samples(vararg pairs: Pair<Double, Double>) =
        pairs.map { LoudnessSample(it.first, it.second) }

    @Test
    fun ratioIsRegionOverTrailing() {
        // region [-20,-20] mean -20 ; trailing [-10,-10] mean -10 -> ratio 2.0
        val s = samples(-20.0 to 1.0, -20.0 to 2.0, -10.0 to 3.0, -10.0 to 4.0)
        val r = LoudnessModel.trailingLoudnessRatio(s, 0.5, 2.5, 2.5, 4.5)
        assertEquals(2.0, r!!, 1e-12)
    }

    @Test
    fun ratioRequiresBothMeansNegative() {
        val s = samples(-20.0 to 1.0, 5.0 to 3.0)
        assertNull(LoudnessModel.trailingLoudnessRatio(s, 0.0, 1.5, 2.0, 4.0))
        assertNull(LoudnessModel.trailingLoudnessRatio(s, 1.5, 2.0, 2.0, 4.0))
    }

    @Test
    fun meanIsClosedIntervalArithmetic() {
        val s = samples(-10.0 to 0.0, -20.0 to 1.0, -30.0 to 2.0)
        assertEquals(-15.0, LoudnessModel.mean(s, 0.0, 1.0)!!, 1e-12)
        assertNull(LoudnessModel.mean(s, 5.0, 6.0))
    }

    @Test
    fun significanceThresholds() {
        assertTrue(LoudnessModel.isAverageLoudnessSignificant(-29.0))
        assertFalse(LoudnessModel.isAverageLoudnessSignificant(-30.0))
        assertTrue(LoudnessModel.isFadeRateSignificant(-1.0))
        assertFalse(LoudnessModel.isFadeRateSignificant(0.99))
    }

    @Test
    fun vocalSignificanceAndLeadingRule() {
        val regions = listOf(
            VocalActivityRegion(1.0, 2.0, 3),   // significant
            VocalActivityRegion(2.0, 3.0, 5),   // unknown bucket -> not significant
            VocalActivityRegion(4.0, 5.0, 2)    // below threshold
        )
        assertTrue(LoudnessModel.leadingVocals(regions, 1.5))
        assertFalse(LoudnessModel.leadingVocals(regions, 0.5))

        // strongest vote wins: a later strength-5 veto beats an earlier strength-3 region.
        val vetoed = listOf(
            VocalActivityRegion(0.0, 2.0, 3),
            VocalActivityRegion(0.0, 2.0, 5),
        )
        assertFalse(LoudnessModel.leadingVocals(vetoed, 1.5))
        val strongest = listOf(
            VocalActivityRegion(0.0, 1.0, 2),
            VocalActivityRegion(0.5, 2.0, 4),
        )
        assertTrue(LoudnessModel.leadingVocals(strongest, 1.5))
    }

    @Test
    fun windowMappingDefaults() {
        val t = LoudnessModel.windowTimes(10.0, 30.0)
        assertEquals(10.0, t[0], 1e-12)
        assertEquals(30.0, t[1], 1e-12)
        assertEquals(50.0, t[2], 1e-12)
    }

    @Test
    fun samplingFrequencyRule() {
        assertEquals(2.0, LoudnessModel.samplingFrequency(100, 50.0)!!, 1e-12)
        assertEquals(2.0, LoudnessModel.samplingFrequency(201, 100.0)!!, 1e-12) // 2.01 -> rint 2.0 -> forced 2.0
        assertEquals(4.0, LoudnessModel.samplingFrequency(100, 25.0)!!, 1e-12)
        assertNull(LoudnessModel.samplingFrequency(0, 10.0))
        assertNull(LoudnessModel.samplingFrequency(10, 0.0))
    }

    @Test
    fun outgoingStartSampleUsesCeilingThenFallsBack() {
        val s = samples(-40.0 to 88.0, -31.0 to 92.0, -10.0 to 96.0, -20.0 to 99.0)
        // window [89, 99]: first sample above -30 is the -10 dB one at 96
        assertEquals(96.0, LoudnessModel.outgoingStartSample(s, 99.0)!!.songTime, 1e-12)
        // no sample above -30 -> last sample in range
        val quiet = samples(-40.0 to 88.0, -35.0 to 92.0, -31.0 to 96.0, -33.0 to 99.0)
        assertEquals(99.0, LoudnessModel.outgoingStartSample(quiet, 99.0)!!.songTime, 1e-12)
        // no samples inside [0, end-10 .. end] -> null
        assertNull(LoudnessModel.outgoingStartSample(samples(-10.0 to 20.0), 5.0))
    }

    @Test
    fun vocalCrossingFollowsOverlapRule() {
        // both sing on the same aligned beat -> crossing
        assertTrue(LoudnessModel.vocalCrossing(intArrayOf(0, 3, 0), intArrayOf(0, 4, 0)))
        // sentinel 5 ("no region") is skipped
        assertFalse(LoudnessModel.vocalCrossing(intArrayOf(0, 5), intArrayOf(0, 4)))
        // no aligned overlap -> no crossing
        assertFalse(LoudnessModel.vocalCrossing(intArrayOf(0, 2), intArrayOf(2, 0)))
    }

    @Test
    fun windowVariants() {
        assertEquals(-0.25, LoudnessModel.WINDOW_LEAD_25[0], 1e-12)
        assertEquals(-0.5, LoudnessModel.WINDOW_LEAD_50[0], 1e-12)
    }

    @Test
    fun outgoingLoudnessGateUsesAverageAndFadeRate() {
        // 21 samples at 2 Hz, flat -20 dB over 0..10 s -> average above -30, zero fade -> pass
        val flat = (-1..20).map { LoudnessSample(-20.0, it * 0.5) }
        assertTrue(LoudnessModel.outgoingLoudnessGate(flat, 0.0, 10.0))
        // a flat -35 dB region fails the average floor
        assertFalse(LoudnessModel.outgoingLoudnessGate(flat.map { it.copy(value = -35.0) }, 0.0, 10.0))
        // a 2 dB/s fade (-15 -> +5 dB over 10 s) fails |fadeRate| < 1.0 even though it is loud
        val fade = (-1..20).map { LoudnessSample(-15.0 + 2.0 * it * 0.5, it * 0.5) }
        assertEquals(2.0, LoudnessModel.fadeRate(fade), 1e-9)
        assertFalse(LoudnessModel.outgoingLoudnessGate(fade, 0.0, 10.0))
        // no samples in the region fails (native: samples == 0)
        assertFalse(LoudnessModel.outgoingLoudnessGate(flat, 20.0, 30.0))
        // an empty range passes (native: non-finite / reversed bounds pass)
        assertTrue(LoudnessModel.outgoingLoudnessGate(flat, 5.0, 5.0))
        // a single sample has no defined slope (NaN is not a significant fade) -> pass
        assertTrue(LoudnessModel.fadeRate(listOf(LoudnessSample(-20.0, 1.0))).isNaN())
        assertTrue(LoudnessModel.outgoingLoudnessGate(listOf(LoudnessSample(-20.0, 1.0)), 0.0, 2.0))
    }

    @Test
    fun vocalActivitySequenceSamplesIntervalsAndEveryOther() {
        val regions = listOf(
            VocalActivityRegion(0.0, 1.0, 3),
            VocalActivityRegion(3.0, 5.0, 2),
        )
        // downbeats at 0, 2, 4, 6 s: pairs (0,2)->3, (2,4)->2, (4,6)->2 (a4310 max intersection)
        assertEquals(
            listOf(3, 2, 2),
            LoudnessModel.vocalActivitySequence(listOf(0.0, 2.0, 4.0, 6.0), false, regions).toList()
        )
        // every other downbeat kept: a single pair (0,4) -> max(3, 2) = 3
        assertEquals(
            listOf(3),
            LoudnessModel.vocalActivitySequence(listOf(0.0, 2.0, 4.0, 6.0), true, regions).toList()
        )
        // no region in the interval -> the 5 sentinel
        assertEquals(5, LoudnessModel.vocalStrengthBetween(10.0, 12.0, regions))
    }
}
