package dev.amautomix.automix.dsp
import dev.amautomix.automix.bridge.*

import dev.amautomix.automix.scheduler.AutomationPoint
import dev.amautomix.automix.scheduler.LaneTrack
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * AUX_REVERB routing parity with TahoeDsp27 L358-368 and L528-537:
 * - every block clamps minDelay .0001..1 (default .008), maxDelay min+.001..1 (default .05),
 *   randomize = fx_reverb_randomize_reflections >= 0.5 with fixed seed 1 (raw 333 is not a seed),
 *   low/high decay .1..20 (default 1/.5), wet 0..100 (default 0), gain -24..24 dB (default 0);
 * - the signal path is wet-only: AppleReverb2 output (already mixed by wetPercent) -> HP2 10 Hz
 *   -> LP2 22 kHz -> outer wetGain, with NO Smart wet-recovery and NO extra dry add.
 */
class AuxReverbRoutingTest {
    private val rate = 48_000

    private fun expectedRings(minimum: Float, maximum: Float, seed: Int = 1): IntArray {
        val lengths = IntArray(AutoMixReverb2.DELAY_COUNT)
        AutoMixReverb2.reverbLengths(lengths, rate.toDouble(), minimum, maximum, AutoMixReverb2.draws(seed))
        return lengths
    }

    /** Target randomize=false layout: geometric spacing with zero jitter. */
    private fun zeroJitterRings(minimum: Float, maximum: Float): IntArray {
        val lengths = IntArray(AutoMixReverb2.DELAY_COUNT)
        val rateD = rate.toDouble()
        val spacing = Math.pow((maximum / minimum).toDouble(), 1.0 / 15.0)
        lengths[0] = AutoMixReverb2.nextPrime(Math.fma(rateD, minimum.toDouble(), 0.5).toInt())
        lengths[15] = AutoMixReverb2.nextPrime(Math.fma(rateD, maximum.toDouble(), 0.5).toInt())
        var seconds = minimum.toDouble()
        for (index in 1 until 15) {
            seconds *= spacing
            lengths[index] = AutoMixReverb2.nextPrime(Math.fma(rateD, seconds.toFloat().toDouble(), 0.5).toInt())
        }
        for (index in 1 until 16) {
            if (lengths[index] == lengths[index - 1]) lengths[index] = AutoMixReverb2.nextPrime(lengths[index] + 1)
        }
        return lengths
    }

    /** The target HP2 (10 Hz) -> LP2 (22 kHz) wet-branch filter pair, one channel. */
    private class FilterChain(rate: Double) {
        private val hp = AutoMixStyle8Filter.coefficients(AutoMixFilterKind.HIGHPASS, 10f, 0f, rate)
        private val lp = AutoMixStyle8Filter.coefficients(AutoMixFilterKind.LOWPASS, 22000f, 0f, rate)
        private val hpIn = DoubleArray(2)
        private val hpOut = DoubleArray(2)
        private val lpIn = DoubleArray(2)
        private val lpOut = DoubleArray(2)
        private val input = FloatArray(1)
        private val output = FloatArray(1)

        fun process(value: Float): Float {
            input[0] = value
            AutoMixStyle8Filter.process(1, input, 1, output, 1, hp, hpIn, hpOut)
            AutoMixStyle8Filter.process(1, output, 1, input, 1, lp, lpIn, lpOut)
            return input[0]
        }
    }

    private fun auxDsp(settings: AutoMixEffectSettings): AutoMixEffectDsp {
        val dsp = AutoMixEffectDsp()
        dsp.configure(rate, 1)
        dsp.apply(settings)
        return dsp
    }

    private fun activeAux(settings: AutoMixEffectSettings = AutoMixEffectSettings()): AutoMixEffectSettings =
        settings.copy(
            dryGain = 0f,
            wetGain = 1f,
            sendGain = 1f,
            delayDryWet = 0f,
            delayFeedback = 0f,
            auxReverbDryWet = 1f,
            auxReverbSeconds = 2f,
            auxReverbHighDecay = 1f,
            auxReverbMinDelay = 0.008f,
            auxReverbMaxDelay = 0.05f,
            auxReverbGainDb = 0f,
        )

    @Test
    fun auxDefaultsMatchTheTarget() {
        val defaults = AutoMixEffectSettings()
        assertEquals(0f, defaults.auxReverbGainDb, 0f, "RVga gain default 0.0 dB (not 1)")
        assertEquals(0f, defaults.auxReverbDryWet, 0f, "RVdw wet default 0")
        assertEquals(1f, defaults.auxReverbSeconds, 0f, "RVlf low decay default 1")
        assertEquals(0.5f, defaults.auxReverbHighDecay, 0f, "RVhf high decay default .5")
        assertEquals(0.008f, defaults.auxReverbMinDelay, 0f, "RVmi min delay default .008")
        assertEquals(0.05f, defaults.auxReverbMaxDelay, 0f, "RVma max delay default .05")
        assertEquals(1f, defaults.auxReverbRandomize, 0f, "RVrr raw default 1 (-> randomize true)")
    }

    @Test
    fun auxRandomizeIsABooleanThresholdNotASeed() {
        // TahoeDsp27 L361: eval(...) >= 0.5; the raw 333 in styles 33/44 is not a seed.
        assertFalse(auxReverbRandomizeEnabled(-1f))
        assertFalse(auxReverbRandomizeEnabled(0f))
        assertFalse(auxReverbRandomizeEnabled(0.499f))
        assertTrue(auxReverbRandomizeEnabled(0.5f))
        assertTrue(auxReverbRandomizeEnabled(1f))
        assertTrue(auxReverbRandomizeEnabled(333f))
    }

    @Test
    fun auxTransitionFallbacksAndTargetClamps() {
        fun track(id: String, start: Float, end: Float) =
            LaneTrack("AUX_REVERB", id, listOf(AutomationPoint(0.0, start.toDouble()), AutomationPoint(10.0, end.toDouble())))

        val effects = AutoMixStyleEffects(
            durationSeconds = 10.0,
            outgoing = AutoMixLaneEffect(
                auxReverbDryWet = track("fx_reverb_dry_wet", 0f, 100f),
                auxReverbSeconds = track("fx_reverb_low_frequency_decay_time", 0.001f, 30f),
                auxReverbHighDecaySeconds = track("fx_reverb_high_frequency_decay_time", 0.001f, 30f),
                auxReverbMinDelaySeconds = track("fx_reverb_min_delay_time", 0.9f, 0.9f),
                auxReverbMaxDelaySeconds = track("fx_reverb_max_delay_time", 0.0001f, 0.0001f),
                auxReverbRandomize = track("fx_reverb_randomize_reflections", 0f, 333f),
                auxReverbGainDb = track("fx_reverb_gain", -30f, 30f),
            ),
            incoming = AutoMixLaneEffect(),
        )
        val start = autoMixEffectAt(0f, effects, effects.outgoing)!!
        val end = autoMixEffectAt(1f, effects, effects.outgoing)!!
        assertTrue(start.wetBranchEnabled, "AUX_REVERB opens the wet branch")
        assertTrue(end.wetBranchEnabled)
        assertEquals(0f, start.auxReverbDryWet, 1e-4f)
        assertEquals(1f, end.auxReverbDryWet, 1e-4f)
        assertEquals(0.1f, start.auxReverbSeconds, 1e-5f, "RVlf low clamp .1 (L364)")
        assertEquals(20f, end.auxReverbSeconds, 1e-4f, "RVlf low clamp 20")
        assertEquals(0.1f, start.auxReverbHighDecay, 1e-5f, "RVhf low clamp .1 (L363)")
        assertEquals(20f, end.auxReverbHighDecay, 1e-4f, "RVhf high clamp 20")
        assertEquals(0.9f, start.auxReverbMinDelay, 1e-5f)
        // maxDelay = clamp(raw, min + .001, 1): the .0001 raw clamps up to .901.
        assertEquals(0.901f, start.auxReverbMaxDelay, 1e-5f, "RVma min+.001 guard")
        assertEquals(0.901f, end.auxReverbMaxDelay, 1e-5f)
        assertEquals(0f, start.auxReverbRandomize, 0f, "RVrr raw 0 kept (false, not clamped to 1)")
        assertEquals(333f, end.auxReverbRandomize, 0f, "RVrr raw 333 kept (boolean true in DSP)")
        assertEquals(-24f, start.auxReverbGainDb, 1e-4f, "RVga clamp -24")
        assertEquals(24f, end.auxReverbGainDb, 1e-4f, "RVga clamp +24")

        // A style that only mentions one AUX track keeps every target fallback, gain 0 (not 1).
        val partial = AutoMixStyleEffects(
            durationSeconds = 10.0,
            outgoing = AutoMixLaneEffect(auxReverbDryWet = track("fx_reverb_dry_wet", 100f, 100f)),
            incoming = AutoMixLaneEffect(),
        )
        val fallback = autoMixEffectAt(0f, partial, partial.outgoing)!!
        assertEquals(0f, fallback.auxReverbGainDb, 0f)
        assertEquals(1f, fallback.auxReverbSeconds, 0f)
        assertEquals(0.5f, fallback.auxReverbHighDecay, 0f)
        assertEquals(0.008f, fallback.auxReverbMinDelay, 0f)
        assertEquals(0.05f, fallback.auxReverbMaxDelay, 0f)
        assertEquals(1f, fallback.auxReverbRandomize, 0f)
        assertTrue(fallback.wetBranchEnabled)

        // A lane whose only effect track is dryGain never opens the wet branch.
        val dryOnly = AutoMixStyleEffects(
            durationSeconds = 10.0,
            outgoing = AutoMixLaneEffect(dryGain = track("fx_mixer_dry", 1f, 1f)),
            incoming = AutoMixLaneEffect(),
        )
        assertFalse(autoMixEffectAt(0f, dryOnly, dryOnly.outgoing)!!.wetBranchEnabled)

        // Style 5/7/14/16/17 pattern: fx_mixer_wet ramps 0 -> 1. The branch is open already at
        // progress 0 even though wetGain = 0.
        val ramp = AutoMixStyleEffects(
            durationSeconds = 10.0,
            outgoing = AutoMixLaneEffect(
                wetGain = track("fx_mixer_wet", 0f, 1f),
                auxReverbDryWet = track("fx_reverb_dry_wet", 0f, 100f),
            ),
            incoming = AutoMixLaneEffect(),
        )
        val rampStart = autoMixEffectAt(0f, ramp, ramp.outgoing)!!
        assertEquals(0f, rampStart.wetGain, 0f)
        assertTrue(rampStart.wetBranchEnabled, "wet branch open at wetGain 0")
    }

    @Test
    fun auxSampleAppliesTargetClampsAndFixedSeedOne() {
        val dsp = AutoMixEffectDsp()
        dsp.configure(rate, 1)

        fun reverbFor(settings: AutoMixEffectSettings) = run {
            dsp.apply(settings)
            val sample = dsp.currentAuxSample
            assertNotNull(sample, "AUX sample while wet path is open")
            sample!!.reverb
        }

        val defaults = reverbFor(activeAux())
        assertEquals(100f, defaults.wetPercent, 0f)
        assertEquals(0f, defaults.gainDb, 0f)
        assertEquals(0.008f, defaults.minimumDelay, 0f)
        assertEquals(0.05f, defaults.maximumDelay, 0f)
        assertEquals(2f, defaults.lowDecay, 0f)
        assertEquals(1f, defaults.highDecay, 0f)
        assertEquals(1f, defaults.seed, 0f, "fixed seed 1 (not the raw 333)")

        // Raw randomize 333 and raw 0 both use the fixed seed 1; only the boolean flag differs.
        val raw333 = reverbFor(activeAux().copy(auxReverbRandomize = 333f))
        val raw0 = reverbFor(activeAux().copy(auxReverbRandomize = 0f))
        assertEquals(1f, raw333.seed, 0f)
        assertEquals(1f, raw0.seed, 0f)
        assertTrue(raw333.randomize, "raw 333 >= 0.5 -> randomize true")
        assertFalse(raw0.randomize, "raw 0 < 0.5 -> randomize false")
        assertFalse(reverbFor(activeAux().copy(auxReverbRandomize = 0.499f)).randomize)
        assertTrue(reverbFor(activeAux().copy(auxReverbRandomize = 0.5f)).randomize)

        val lowClamp = reverbFor(
            activeAux().copy(
                auxReverbSeconds = 0.001f,
                auxReverbHighDecay = 0.001f,
                auxReverbGainDb = -30f,
                auxReverbMinDelay = 0.00001f,
                auxReverbMaxDelay = 0.0001f,
                auxReverbDryWet = 2f,
            ),
        )
        assertEquals(0.1f, lowClamp.lowDecay, 1e-6f, "RVlf .1 clamp")
        assertEquals(0.1f, lowClamp.highDecay, 1e-6f, "RVhf .1 clamp")
        assertEquals(-24f, lowClamp.gainDb, 1e-6f, "RVga -24 clamp")
        assertEquals(0.0001f, lowClamp.minimumDelay, 1e-7f, "RVmi .0001 clamp")
        assertEquals(0.0011f, lowClamp.maximumDelay, 1e-6f, "RVma min+.001 guard")
        assertEquals(100f, lowClamp.wetPercent, 0f, "RVdw 0..100 clamp")

        val highClamp = reverbFor(
            activeAux().copy(
                auxReverbSeconds = 30f,
                auxReverbHighDecay = 30f,
                auxReverbGainDb = 30f,
                auxReverbMinDelay = 2f,
                auxReverbMaxDelay = 2f,
            ),
        )
        assertEquals(20f, highClamp.lowDecay, 1e-5f)
        assertEquals(20f, highClamp.highDecay, 1e-5f)
        assertEquals(24f, highClamp.gainDb, 1e-5f)
        assertEquals(1f, highClamp.minimumDelay, 1e-6f)
        // Target clamp(raw, min + .001, 1) with min = 1 yields 1.001.
        assertEquals(1.001f, highClamp.maximumDelay, 1e-5f)
    }

    @Test
    fun auxWetOnlyMatchesAppleReverb2ThenHp2Lp2() {
        val settings = activeAux()
        val dsp = auxDsp(settings)
        val reverb = AutoMixReverb2(rate.toDouble(), clampRingWrite = true).also {
            it.initialize(0.008f, 0.05f, 1, 2f, 1f, 100f, 0f)
        }
        val filter = FilterChain(rate.toDouble())
        val scratch = FloatArray(16)
        val out = FloatArray(2)
        for (index in 0 until 12_000) {
            val input = if (index == 0) 1f else 0f
            val actual = dsp.process(input, 0)
            reverb.renderFrame(input, input, out, scratch)
            // TahoeDsp27 L528-537: reverb output -> HP2 -> LP2 -> outer wetGain (dryGain 0 here).
            val expected = filter.process(out[0]) * settings.wetGain
            assertEquals(expected, actual, 1e-6f, "wet-only AUX frame " + index)
        }
    }

    @Test
    fun auxDoesNotUseSmartWetRecoveryOrAddDry() {
        // The old code ran AutoMixSmartReverbReturn: recover wet from (out - send*(1-wf))/wf,
        // filter it, then add the delay/send dry back. Target AUX adds the main dry only once.
        val settings = activeAux()
        val dsp = auxDsp(settings)
        val reverb = AutoMixReverb2(rate.toDouble(), clampRingWrite = true).also {
            it.initialize(0.008f, 0.05f, 1, 2f, 1f, 100f, 0f)
        }
        val filter = FilterChain(rate.toDouble())
        val scratch = FloatArray(16)
        val out = FloatArray(2)
        var maxDifference = 0f
        for (index in 0 until 2_000) {
            val input = if (index == 0) 1f else 0f
            val actual = dsp.process(input, 0)
            reverb.renderFrame(input, input, out, scratch)
            val wetFraction = 1f
            val recovered = (out[0] - input * (1f - wetFraction)) / wetFraction
            val legacySmart = input + filter.process(recovered) // dry add + recovered wet
            maxDifference = kotlin.math.max(maxDifference, kotlin.math.abs(legacySmart - actual))
        }
        assertTrue(maxDifference > 0.5f, "AUX must not use Smart wet recovery + dry add: max diff " + maxDifference)
    }

    @Test
    fun auxMinMaxChangeRebuildsRingsAndResetsTailButKeepsWetFilters() {
        val base = activeAux().copy(
            auxReverbMinDelay = 0.01f,
            auxReverbMaxDelay = 0.1f,
            auxReverbSeconds = 2f,
            auxReverbHighDecay = 1f,
            auxReverbRandomize = 333f,
        )
        val dsp = auxDsp(base)
        val referenceFilter = FilterChain(rate.toDouble())
        var referenceReverb = AutoMixReverb2(rate.toDouble(), clampRingWrite = true).also {
            it.initialize(0.01f, 0.1f, 1, 2f, 1f, 100f, 0f, randomize = true)
        }
        val scratch = FloatArray(16)
        val out = FloatArray(2)
        fun step(input: Float): Float {
            referenceReverb.renderFrame(input, input, out, scratch)
            return referenceFilter.process(out[0])
        }

        for (index in 0 until 600) {
            val input = if (index == 0) 1f else 0f
            assertEquals(step(input), dsp.process(input, 0), 1e-6f, "pre-change frame $index")
        }
        assertEquals(expectedRings(0.01f, 0.1f, 1).toList(), dsp.auxReverbRingFrames!!.toList(), "AUX ring layout seed 1 (raw 333 is the boolean true)")

        val changed = base.copy(auxReverbMinDelay = 0.02f, auxReverbMaxDelay = 0.08f)
        dsp.apply(changed)
        // The reverb reconfigures on the first frame of the new block (target configureDelayLines
        // is called from the per-block update before rendering).
        // configureDelayLines resets the reverb rings (tail dropped); the HP2/LP2 wet-branch
        // filters are separate nodes and keep their state, so the reference keeps its chain too.
        referenceReverb = AutoMixReverb2(rate.toDouble(), clampRingWrite = true).also {
            it.initialize(0.02f, 0.08f, 1, 2f, 1f, 100f, 0f, randomize = true)
        }
        for (index in 600 until 4_000) {
            assertEquals(step(0f), dsp.process(0f, 0), 1e-6f, "post-reconfigure frame $index")
            if (index == 600) {
                assertEquals(expectedRings(0.02f, 0.08f, 1).toList(), dsp.auxReverbRingFrames!!.toList(), "min/max change rebuilds rings")
            }
        }
    }

    @Test
    fun wetBranchRunsAtZeroWetGainSoReverbAndFilterHistoryAdvances() {
        // Styles 5/7/14/16/17 ramp fx_mixer_wet from 0. Target hasWetBranch runs the AUX_REVERB,
        // HP2/LP2 and dry mix from the start; the output is dry-only while wetGain = 0, but the
        // reverb/filter history built during that time is audible when wetGain opens.
        val base = AutoMixEffectSettings(
            dryGain = 1f,
            wetGain = 0f,
            sendGain = 1f,
            delayDryWet = 0f,
            delayFeedback = 0f,
            auxReverbDryWet = 1f,
            auxReverbSeconds = 2f,
            auxReverbHighDecay = 1f,
            auxReverbMinDelay = 0.008f,
            auxReverbMaxDelay = 0.05f,
            auxReverbRandomize = 333f,
            auxReverbGainDb = 0f,
            wetBranchEnabled = true,
        )
        val history = auxDsp(base)
        val noHistory = auxDsp(base.copy(wetBranchEnabled = false))
        val filter = FilterChain(rate.toDouble())
        val reverb = AutoMixReverb2(rate.toDouble(), clampRingWrite = true).also {
            it.initialize(0.008f, 0.05f, 1, 2f, 1f, 100f, 0f, randomize = true)
        }
        val scratch = FloatArray(16)
        val out = FloatArray(2)

        for (index in 0 until 1_000) {
            val input = if (index == 0) 1f else 0f
            // While wetGain = 0 the output is the dry path only, even though the wet branch runs.
            assertEquals(input, history.process(input, 0), 1e-6f, "dry-only at wetGain 0 frame $index")
            assertEquals(input, noHistory.process(input, 0), 1e-6f, "control dry-only frame $index")
            reverb.renderFrame(input, input, out, scratch)
            filter.process(out[0]) // keeps the reference HP2/LP2 state in sync
        }

        // Open the wet gain: the history-advanced chain must equal the reference that processed
        // every frame; the chain that skipped the zero-gain block has no tail to emit yet.
        history.apply(base.copy(wetGain = 1f))
        noHistory.apply(base.copy(wetGain = 1f))
        var maxDifference = 0f
        for (index in 0 until 4_000) {
            val actual = history.process(0f, 0)
            val withoutHistory = noHistory.process(0f, 0)
            reverb.renderFrame(0f, 0f, out, scratch)
            val expected = filter.process(out[0])
            assertEquals(expected, actual, 1e-6f, "history frame $index")
            maxDifference = kotlin.math.max(maxDifference, kotlin.math.abs(actual - withoutHistory))
        }
        assertTrue(maxDifference > 1e-3f, "zero-wetGain wet branch must build audible history: max diff " + maxDifference)
    }

    @Test
    fun auxRandomizeFalseUsesZeroJitterAndRebuildsRings() {
        val base = activeAux().copy(
            auxReverbMinDelay = 0.01f,
            auxReverbMaxDelay = 0.1f,
            auxReverbRandomize = 0f,
        )
        val dsp = auxDsp(base)
        assertFalse(dsp.currentAuxSample!!.reverb.randomize)
        dsp.process(0f, 0)
        assertEquals(zeroJitterRings(0.01f, 0.1f).toList(), dsp.auxReverbRingFrames!!.toList(), "randomize=false -> zero-jitter ring lengths")
        assertFalse(zeroJitterRings(0.01f, 0.1f).toList() == expectedRings(0.01f, 0.1f, 1).toList(), "zero-jitter layout differs from the fixed seed-1 jittered layout")

        // raw 0.5 flips the boolean -> fixed seed 1 jitter and rebuilds the rings.
        dsp.apply(base.copy(auxReverbRandomize = 0.5f))
        assertTrue(dsp.currentAuxSample!!.reverb.randomize)
        dsp.process(0f, 0)
        assertEquals(expectedRings(0.01f, 0.1f, 1).toList(), dsp.auxReverbRingFrames!!.toList(), "randomize=true -> fixed seed-1 jittered ring lengths")
    }

    @Test
    fun auxDecayWetGainUpdateKeepsTailHistory() {
        val base = activeAux().copy(
            auxReverbSeconds = 2f,
            auxReverbHighDecay = 1f,
            auxReverbDryWet = 1f,
            auxReverbGainDb = 0f,
        )
        val dsp = auxDsp(base)
        val rings = dsp.auxReverbRingFrames!!.copyOf()
        val filter = FilterChain(rate.toDouble())
        val reference = AutoMixReverb2(rate.toDouble(), clampRingWrite = true).also {
            it.initialize(0.008f, 0.05f, 1, 2f, 1f, 100f, 0f, randomize = true)
        }
        val scratch = FloatArray(16)
        val out = FloatArray(2)
        fun step(input: Float): Float {
            reference.renderFrame(input, input, out, scratch)
            return filter.process(out[0])
        }

        for (index in 0 until 500) {
            val input = if (index == 0) 1f else 0f
            assertEquals(step(input), dsp.process(input, 0), 1e-6f, "pre-update frame $index")
        }

        // Decay + wet + gain change: update in place, no ring reset.
        val decayChanged = base.copy(
            auxReverbSeconds = 5f,
            auxReverbHighDecay = 6f,
            auxReverbDryWet = 0.8f,
            auxReverbGainDb = -6f,
        )
        dsp.apply(decayChanged)
        assertEquals(rings.toList(), dsp.auxReverbRingFrames!!.toList())
        reference.update(5f, 6f, 80f, -6f)
        for (index in 500 until 3_000) {
            assertEquals(step(0f), dsp.process(0f, 0), 1e-6f, "decay update frame $index")
        }

        // Wet/gain only change: another in-place update, still no ring reset.
        val mixChanged = decayChanged.copy(auxReverbDryWet = 0.4f, auxReverbGainDb = 3f)
        dsp.apply(mixChanged)
        assertEquals(rings.toList(), dsp.auxReverbRingFrames!!.toList())
        reference.mix(40f, 3f)
        for (index in 3_000 until 5_000) {
            assertEquals(step(0f), dsp.process(0f, 0), 1e-6f, "mix update frame $index")
        }
    }
}
