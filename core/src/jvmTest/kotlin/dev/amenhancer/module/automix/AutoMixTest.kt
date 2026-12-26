package dev.amenhancer.module.automix

import dev.amenhancer.module.automix.AutoMixProgressMorph.Phase
import dev.amenhancer.module.automix.AutoMixProgressMorph.Stamp
import dev.amenhancer.module.config.ModuleSettingsSchema
import dev.amenhancer.module.model.AutoMixAlgorithm
import dev.amenhancer.module.model.ModuleSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    @Test fun `AutoMix defaults off with Core 27 and remembers the algorithm independently`() {
        val schema = ModuleSettingsSchema
        assertFalse(schema.decodeOrdinarySettings(emptyMap<String, Any>()).autoMixEnabled)
        val legacy = schema.decodeOrdinarySettings(mapOf("auto_mix_enabled" to true))
        assertTrue(legacy.autoMixEnabled)
        assertEquals(AutoMixAlgorithm.CORE27, legacy.autoMixAlgorithm)
        assertEquals(AutoMixAlgorithm.CORE27,
            schema.decodeOrdinarySettings(mapOf("auto_mix_algorithm" to "unknown")).autoMixAlgorithm)
        val values = schema.encodeOrdinarySettings(ModuleSettings(autoMixAlgorithm = AutoMixAlgorithm.CORE26))
        assertEquals(listOf("auto_mix_enabled", "auto_mix_algorithm"), values.keys.filter { "auto_mix" in it })
        assertEquals("core26", values["auto_mix_algorithm"])
        val restored = schema.decodeOrdinarySettings(values)
        assertFalse(restored.autoMixEnabled)
        assertEquals(AutoMixAlgorithm.CORE26, restored.autoMixAlgorithm)
    }
}
