package dev.amenhancer.module.automix

import dev.amenhancer.module.config.ModuleSettingsSchema
import dev.amenhancer.module.automix.AutoMixProgressMorph.Phase
import dev.amenhancer.module.automix.AutoMixProgressMorph.Stamp
import dev.amenhancer.module.model.ModuleSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoMixTest {
    @Test fun `cover holds for 400 ms from handoff and gives a late bitmap its own fade clock`() {
        val dissolve = AutoMixCoverDissolve
        assertEquals(0f, dissolve.progress(1_000, 1_050, 1_399), 0f)
        assertEquals(0f, dissolve.progress(1_000, 1_050, 1_400), 0f)
        assertEquals(.5f, dissolve.progress(1_000, 1_050, 2_050), 0f)
        assertEquals(1f, dissolve.progress(1_000, 1_050, 2_700), 0f)
        assertEquals(0f, dissolve.progress(1_000, null, 2_699), 0f)
        assertEquals(1f, dissolve.progress(1_000, null, 2_700), 0f)
        assertEquals(0f, dissolve.progress(1_000, 1_700, 1_700), 0f)
        assertEquals(.5f, dissolve.progress(1_000, 1_700, 2_350), 0f)
    }

    @Test fun `dissolve reveals shadows first and only faint highlights survive the late stage`() {
        val dissolve = AutoMixCoverDissolve
        assertEquals(1f, dissolve.opacity(0f, 0f), 0f)
        assertEquals(1f, dissolve.opacity(0f, 1f), 0f)
        assertTrue(dissolve.opacity(.25f, .05f) < .3f)
        assertTrue(dissolve.opacity(.25f, .9f) > .95f)
        assertTrue(dissolve.opacity(.55f, .4f) < dissolve.opacity(.55f, .8f))
        assertEquals(0f, dissolve.opacity(.8f, .5f), 0f)
        assertTrue(dissolve.opacity(.8f, 1f) in 0.05f..0.15f)
        assertEquals(0f, dissolve.opacity(1f, 1f), 0f)
        assertTrue(dissolve.highlight(.5f) <= .061f)
        assertEquals(0f, dissolve.highlight(1f), 0f)
        assertEquals(1f, dissolve.crossfadeOpacity(0f), 0f)
        assertEquals(.5f, dissolve.crossfadeOpacity(.5f), 0f)
        assertEquals(0f, dissolve.crossfadeOpacity(1f), 0f)
    }

    @Test fun `inactive progress passes through and active follow uses elapsed time`() {
        val morph = AutoMixProgressMorph()
        assertEquals(.79f, morph.frame(Stamp(1, Phase.Idle, 0), .79f, 0f, null, 0).fraction, 0f)
        val active = Stamp(2, Phase.Active, 100)
        assertEquals(.8f, morph.frame(active, .8f, .1f, null, 100).fraction, 0f)
        val frame = morph.frame(active, .5f, .1f, null, 117)
        assertEquals(.693f, frame.fraction, .002f)
        assertEquals(0f, frame.fusion, 0f)
    }

    @Test fun `confirmed handoff slides to the live incoming fraction even without a large jump`() {
        val morph = AutoMixProgressMorph()
        morph.frame(Stamp(1, Phase.Active, 0), .31f, .22f, null, 0)
        val handoff = Stamp(1, Phase.HandedOff, 100)
        assertEquals(.31f, morph.frame(handoff, .32f, .23f, 100, 100).fraction, 0f)
        val midpoint = morph.frame(handoff, .35f, .25f, 100, 525)
        assertEquals(.28f, midpoint.fraction, .0001f)
        assertEquals(1f, midpoint.fusion, .0001f)
        val done = morph.frame(handoff, .38f, .27f, 100, 950)
        assertEquals(.27f, done.fraction, .0001f)
        assertEquals(0f, done.fusion, 0f)
        assertEquals(.29f, morph.frame(handoff, .42f, .29f, 100, 980).fraction, .0001f)
    }

    @Test fun `terminal state and detach reset the animation and a recreated view keeps the true handoff time`() {
        val morph = AutoMixProgressMorph()
        val handoff = Stamp(1, Phase.HandedOff, 300)
        assertEquals(1f, morph.frame(handoff, .9f, .2f, 300, 725).fusion, .0001f)
        assertEquals(.23f, morph.frame(Stamp(1, Phase.Abort, 730), .93f, .23f, 300, 730).fraction, 0f)
        assertEquals(.72f, morph.frame(Stamp(2, Phase.Active, 900), .72f, .04f, null, 900).fraction, 0f)
        morph.reset()
        val replay = morph.frame(Stamp(2, Phase.HandedOff, 1000), .83f, .05f, 1000, 1900)
        assertEquals(.05f, replay.fraction, .0001f)
        assertEquals(0f, replay.fusion, 0f)
        assertEquals(.22f, morph.frame(Stamp(3, Phase.Complete, 2000), .97f, .22f, 1000, 2000).fraction, 0f)
    }

    @Test fun `snapshot ordering rejects former mixes stale timestamps and updates after a terminal phase`() {
        val active = Stamp(3, Phase.Active, 100)
        val handoff = Stamp(3, Phase.HandedOff, 120)
        val complete = Stamp(3, Phase.Complete, 130)
        assertFalse(Stamp(2, Phase.Active, 200).follows(active))
        assertFalse(Stamp(3, Phase.Active, 99).follows(active))
        assertTrue(handoff.follows(active))
        assertFalse(Stamp(3, Phase.Active, 125).follows(handoff))
        assertTrue(complete.follows(handoff))
        assertFalse(Stamp(3, Phase.HandedOff, 140).follows(complete))
        assertFalse(Stamp(3, Phase.Abort, 140).follows(complete))
        assertTrue(Stamp(4, Phase.Active, 150).follows(complete))
        assertFalse(Stamp(4, Phase.Active, 160).follows(Stamp(4, Phase.Abort, 155)))
    }

    @Test fun `cloud timestamps and fades use seconds and the measured curve grid`() {
        val analysis = AutoMixAnalysis.fromCloud(10.0, arrayOf(0, 500, 500, null, 1000, 12_000),
            arrayOf(0, 740), 120, 121, 119, Array(21) { -20f }, 500, 8_500)
        assertEquals(listOf(0.0, .5, 1.0), analysis.beats)
        assertEquals(listOf(0.0), analysis.bars)
        assertEquals(21, analysis.loudness.size)
        assertEquals(.5, requireNotNull(analysis.fadeInEnd), 0.0)
        assertEquals(8.5, requireNotNull(analysis.fadeOutStart), 0.0)
    }

    @Test fun `bad curve preserves valid grid but unordered beats cannot drive smart timing`() {
        val partial = AutoMixAnalysis.fromCloud(120.0, Array(240) { it * 500 }, Array(60) { it * 2_000 },
            120, null, null, Array(80) { -20 }, null, null)
        assertTrue(partial.loudness.isEmpty())
        assertTrue(requireNotNull(AutoMixPlanner.plan(120.0, 120.0, partial, partial)).duration > 8)
        val unordered = AutoMixAnalysis.fromCloud(120.0, arrayOf(0, 1000, 500), null, 120, null, null, null, null, null)
        assertTrue(unordered.beats.isEmpty())
        assertEquals(AutoMixPlan(112.0, 0.0, 8.0), AutoMixPlanner.plan(120.0, 120.0, partial, unordered))
    }

    @Test fun `quiet intro yields to a later downbeat within the content budget`() {
        val a = cloud(120.0, 120.0)
        val b = cloud(120.0, 120.0, quietUntil = 8.0)
        val plan = requireNotNull(AutoMixPlanner.plan(120.0, 120.0, a, b))
        assertEquals(16.0, plan.duration, 0.0)
        assertTrue("$plan", plan.incomingStart >= 6.0)
        assertTrue(plan.incomingStart <= 30.0)
        assertTrue(plan.incomingStart in b.beats)
        assertTrue(plan.outgoingStart + plan.duration <= 112.0)
    }

    @Test fun `regional tempo and half time match without exceeding either rate bound`() {
        val a = cloud(180.0, 120.0).copy(mainBpm = 110.0, endingBpm = 120.0)
        val b = cloud(180.0, 61.0).copy(mainBpm = 64.0, beginningBpm = 61.0)
        val plan = requireNotNull(AutoMixPlanner.plan(180.0, 180.0, a, b))
        assertEquals(120.0 / 122.0, plan.incomingStartRate, .0001)
        assertEquals(122.0 / 120.0, plan.outgoingEndRate, .0001)
        val distant = requireNotNull(AutoMixPlanner.plan(180.0, 180.0, a, cloud(180.0, 100.0)))
        assertEquals(1.0, distant.incomingStartRate, 0.0)
        assertEquals(1.0, distant.outgoingEndRate, 0.0)
    }

    @Test fun `incoming limit observes all three bounds and missing analysis uses fixed fade`() {
        assertEquals(25.0, AutoMixPlanner.incomingLimit(100.0, 10.0), 0.0)
        assertEquals(48.0, AutoMixPlanner.incomingLimit(240.0, 10.0), 0.0)
        assertEquals(1.75, AutoMixPlanner.incomingLimit(10.0, 8.0), 0.0)
        assertEquals(AutoMixPlan(92.0, 0.0, 8.0), AutoMixPlanner.plan(100.0, 90.0, null, null))
        assertNull(AutoMixPlanner.plan(0.0, 90.0, null, null))
    }

    @Test fun `late seek shortens the overlap and keeps the actual prepared entry at unity`() {
        assertEquals(AutoMixPlan(94.0, 12.0, 5.75),
            AutoMixPlanner.lateOverlap(100.0, 80.0, 94.0, 12.0, 16.0))
        assertEquals(AutoMixPlan(88.0, 0.0, 8.0),
            AutoMixPlanner.lateOverlap(100.0, 80.0, 88.0, 0.0, 16.0))
        assertEquals(AutoMixPlan(88.0, 0.0, 4.0),
            AutoMixPlanner.lateOverlap(100.0, 80.0, 88.0, 0.0, 4.0))
        assertNull(AutoMixPlanner.lateOverlap(100.0, 80.0, 97.0, 0.0, 8.0))
        assertNull(AutoMixPlanner.lateOverlap(100.0, 80.0, 94.0, 21.0, 8.0))
        assertNull(AutoMixPlanner.lateOverlap(100.0, 3.0, 94.0, 0.0, 8.0))
    }

    @Test fun `smart plan budgets media even when a sink cannot apply its planned rate`() {
        val a = cloud(120.0, 120.0)
        val b = cloud(19.0, 61.0, quietUntil = 7.0)
        val plan = requireNotNull(AutoMixPlanner.smartPlan(120.0, 19.0, a, b))
        assertTrue(plan.incomingStartRate < 1.0)
        assertTrue(plan.incomingStart <= AutoMixPlanner.incomingLimit(19.0, plan.duration))
        assertTrue(plan.outgoingStart + plan.duration <= 112.0)
        val unity = requireNotNull(AutoMixPlanner.smartPlan(120.0, 19.0, a, b, allowTempo = false))
        assertEquals(1.0, unity.outgoingEndRate, 0.0)
        assertEquals(1.0, unity.incomingStartRate, 0.0)
        assertTrue(unity.incomingStart in b.beats)
    }

    @Test fun `equal power fade and three band envelope preserve neutral ends`() {
        for (step in 0..10) {
            val (a, b) = AutoMixEnvelope.gains(step / 10.0)
            assertEquals(1.0, (a * a + b * b).toDouble(), .00001)
        }
        assertEquals(AutoMixEq() to AutoMixEq(-12f, -2.5f, -1f), AutoMixEnvelope.equalizer(0.0).let { (a, b) ->
            AutoMixEq(a.low + 0f, a.mid + 0f, a.high + 0f) to b
        })
        val (a, b) = AutoMixEnvelope.equalizer(1.0)
        assertEquals(-12f, a.low, 0f)
        assertEquals(-3.5f, a.mid, 0f)
        assertEquals(-1.5f, a.high, 0f)
        assertTrue(listOf(b.low, b.mid, b.high).all { it == 0f })
    }

    @Test fun `tempo progress inverts integrated rate under both independent ramps`() {
        for ((start, end) in listOf(1.0 to .96, 1.04 to 1.0)) {
            assertEquals(start, AutoMixEnvelope.rate(0.0, start, end), .00001)
            assertEquals(end, AutoMixEnvelope.rate(1.0, start, end), .00001)
            assertEquals((start + end) / 2 * 16, AutoMixEnvelope.content(16.0, start, end), .0001)
            for (step in 0..20) {
                val progress = step / 20.0
                val consumed = AutoMixEnvelope.content(16.0, start, end, progress)
                assertEquals(progress, AutoMixEnvelope.progress(consumed, 16.0, start, end), .00001)
            }
        }
    }

    @Test fun `ordinary settings default off and persist exactly one AutoMix key`() {
        assertFalse(ModuleSettingsSchema.decodeOrdinarySettings(emptyMap<String, Any>()).autoMixEnabled)
        val values = ModuleSettingsSchema.encodeOrdinarySettings(ModuleSettings(autoMixEnabled = true))
        assertEquals(listOf("auto_mix_enabled"), values.keys.filter { "auto_mix" in it })
        assertTrue(ModuleSettingsSchema.decodeOrdinarySettings(values).autoMixEnabled)
    }

    private fun cloud(duration: Double, bpm: Double, quietUntil: Double = 0.0): AutoMixAnalysis {
        val beatCount = (duration * bpm / 60).toInt()
        val spacing = 60_000 / bpm
        return AutoMixAnalysis.fromCloud(duration, Array(beatCount) { (it * spacing).toInt() },
            Array(beatCount / 4) { (it * 4 * spacing).toInt() }, bpm, bpm, bpm,
            Array((duration * 2).toInt() + 1) { if (it / 2.0 < quietUntil) -55f else -14f }, null, null)
    }
}
