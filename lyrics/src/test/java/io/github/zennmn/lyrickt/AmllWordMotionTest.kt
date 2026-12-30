package io.github.zennmn.lyrickt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AmllWordMotionTest {
    @Test
    fun cadenceChangesTheEmphasisEnvelopeWithoutMovingItsOnsetOrPeakStrength() {
        fun timing(scale: Double) = AmllWordMotion.emphasisTiming(1_000, 3_000, 0, 2, 0, false, scale)
        val fast = timing(.82)
        val slow = timing(1.20)
        assertEquals(1_820.0, fast.durationMs, 1e-9)
        assertEquals(2_200.0, slow.durationMs, 1e-9)
        assertEquals(fast.wordDelayMs, slow.wordDelayMs, 0.0)
        assertTrue(fast.spacingMs < slow.spacingMs)
        assertTrue(fast.floatDurationMs < slow.floatDurationMs)
        fun sample(t: AmllWordMotion.EmphasisTiming, progress: Double) =
            AmllWordMotion.emphasis(1_000.0 + progress * t.durationMs, t, 0, 2, false)
        assertEquals(0f, sample(fast, 0.0).glowAlpha, 0f)
        assertEquals(sample(fast, .5).glowAlpha, sample(slow, .5).glowAlpha, .00001f)
        assertEquals(sample(fast, .5).glowRadiusEm, sample(slow, .5).glowRadiusEm, .00001f)
        assertEquals(sample(fast, .5).scale, sample(slow, .5).scale, .00001f)
        assertEquals(0f, sample(fast, 1.0).glowAlpha, 0f)
        assertEquals(0f, sample(slow, 1.0).glowAlpha, 0f)
    }

    @Test
    fun lineReturnScalesWithCadenceAndOnlyChangesTheVerticalPose() {
        for (cadence in listOf(.82, 1.0, 1.2)) {
            val duration = (2_400 * cadence).toLong()
            assertEquals(1f, LyricMotion.remainingLift(0, cadence), 0f)
            assertEquals(1f - AmllWordMotion.rowEase(.5f), LyricMotion.remainingLift(duration / 2, cadence), .001f)
            assertEquals(0f, LyricMotion.remainingLift(duration, cadence), .001f)
            val timing = AmllWordMotion.emphasisTiming(1_000, 3_000, 0, 2, 0, true, cadence)
            for (i in 0..1) for (step in 0..40) {
                val time = 3_000.0 + step * 25.0
                val original = AmllWordMotion.emphasis(time, timing, i, 2, false)
                val released = AmllWordMotion.emphasis(time, timing, i, 2, false, 3_000.0)
                val atEnd = AmllWordMotion.emphasis(3_000.0, timing, i, 2, false)
                assertEquals(atEnd.floatYEm, released.floatYEm, 0f)
                assertEquals(atEnd.translateYEm, released.translateYEm, 0f)
                assertEquals(original.copy(floatYEm = atEnd.floatYEm, translateYEm = atEnd.translateYEm), released)
            }
        }
    }

    @Test
    fun matchesCssAndBezierEasingReferenceValues() {
        assertEquals(.05197072f, AmllWordMotion.lineEaseOut(.03125f), 1e-6f)
        assertEquals(.37813813f, AmllWordMotion.lineEaseOut(.25f), 1e-6f)
        assertEquals(.6846432f, AmllWordMotion.lineEaseOut(.5f), 1e-6f)
        assertEquals(.9065353f, AmllWordMotion.lineEaseOut(.75f), 1e-6f)
        assertEquals(.4299863f, AmllWordMotion.cubicBezier(.25f, .2f, .4f, .58f, 1f), 1e-6f)
        assertEquals(.8840135f, AmllWordMotion.cubicBezier(.75f, .3f, 0f, .58f, 1f), 1e-6f)
        assertEquals(.5f, AmllWordMotion.cubicBezier(.5f, .1f, .1f, .9f, .9f), 1e-6f)
    }

    @Test
    fun ordinaryFloatUsesTheLineCursorAndBackgroundAmplitude() {
        val start = AmllWordMotion.normalFloatAtCursor(100L, 600L, 500L, 1_600L, false)
        val middle = AmllWordMotion.normalFloatAtCursor(600L, 600L, 500L, 1_600L, false)
        val end = AmllWordMotion.normalFloatAtCursor(1_200L, 600L, 500L, 1_600L, false)
        val background = AmllWordMotion.normalFloatAtCursor(600L, 600L, 500L, 1_600L, true)

        assertEquals(0f, start.translateYEm, .000001f)
        assertEquals(-.03423216f, middle.translateYEm, 1e-6f)
        assertEquals(-.05f, end.translateYEm, 1e-6f)
        assertEquals(middle.translateYEm * 2f, background.translateYEm, 1e-6f)
    }

    @Test
    fun ordinaryFloatHasOneSecondMinimumAndClampsAtBothEnds() {
        val before = AmllWordMotion.normalFloatAtCursor(90L, 300L, 100L, 300L, false)
        val after = AmllWordMotion.normalFloatAtCursor(1_501L, 300L, 100L, 300L, false)

        assertEquals(0f, before.translateYEm, 0f)
        assertEquals(-.05f, after.translateYEm, 1e-6f)
        assertEquals(0f, AmllWordMotion.normalFloatAtCursor(0L, 50L, 50L, 50L, false).translateYEm, 0f)
    }

    @Test
    fun fractionalSweepCrossingUsesTheSameOrdinaryFloatCurve() {
        assertEquals(
            -.0041121103f,
            AmllWordMotion.normalFloatYEm(350.0, 300.0, 100.0, background = false),
            1e-7f,
        )
        assertEquals(
            -.0082242205f,
            AmllWordMotion.normalFloatYEm(350.0, 300.0, 100.0, background = true),
            1e-7f,
        )
    }

    @Test
    fun onlyOrdinaryFloatReversesFromItsCurrentLineCursor() {
        assertEquals(300L, AmllWordMotion.reverseNormalFloatCursor(300L, 0L))
        assertEquals(200L, AmllWordMotion.reverseNormalFloatCursor(300L, 100L))
        assertEquals(0L, AmllWordMotion.reverseNormalFloatCursor(300L, 500L))
        assertEquals(300L, AmllWordMotion.reverseNormalFloatCursor(300L, -20L))
    }

    @Test
    fun emphasisEligibilityUsesDurationLengthCjkAndInlineReadingRules() {
        assertTrue(AmllWordMotion.isAmllCjk("中文"))
        assertTrue(AmllWordMotion.isAmllCjk("かな"))
        assertFalse(AmllWordMotion.isAmllCjk("word"))
        assertFalse(AmllWordMotion.isAmllCjk("中A"))
        assertTrue(AmllWordMotion.shouldEmphasize("中", 1_000L))
        assertFalse(AmllWordMotion.shouldEmphasize("中", 999L))
        assertTrue(AmllWordMotion.shouldEmphasize("word", 1_000L))
        assertFalse(AmllWordMotion.shouldEmphasize("a", 1_000L))
        assertFalse(AmllWordMotion.shouldEmphasize("12345678", 1_000L))
        assertTrue(AmllWordMotion.shouldEmphasize("中a", 1_000L))

        assertFalse(AmllWordMotion.shouldEmphasizeChunk("中文", 1_999L, hasInlineReading = true))
        assertTrue(AmllWordMotion.shouldEmphasizeChunk("中文", 2_000L, hasInlineReading = true))
        assertTrue(AmllWordMotion.shouldEmphasizeChunk("中文", 1_000L, hasInlineReading = false))

        assertFalse(AmllWordMotion.isAmllCjk(""))
        assertFalse(AmllWordMotion.isAmllCjk("   "))
        assertTrue(AmllWordMotion.isAmllCjk("哪 如今只剩无"))
        assertFalse(AmllWordMotion.isAmllCjk("中 A"))
        assertFalse(AmllWordMotion.shouldEmphasizeChunk("哪 如今只剩无", 1_500L, hasInlineReading = true))
        assertTrue(AmllWordMotion.shouldEmphasizeChunk("你 好", 2_000L, hasInlineReading = true))
        assertTrue(AmllWordMotion.shouldEmphasizeChunk(" 你 ", 1_200L, hasInlineReading = true))
    }

    @Test
    fun extendedTimingMatchesAttackShapeRubySpacingAndLastWordBoost() {
        val ordinary = AmllWordMotion.emphasisTiming(
            wordStartMs = 1_200L,
            wordEndMs = 2_200L,
            lineStartMs = 1_000L,
            characterCount = 4,
            rubyCharCount = 0,
            lastWord = false,
        )
        assertEquals(200.0, ordinary.wordDelayMs, 0.0)
        assertEquals(1_000.0, ordinary.durationMs, 0.0)
        assertEquals(1_400.0, ordinary.floatDurationMs, 0.0)
        assertEquals(100.0, ordinary.spacingMs, 0.0)
        assertEquals(.075f, ordinary.amount, 1e-6f)
        assertEquals(.0185185185f, ordinary.blur, 1e-8f)
        assertEquals(500.0, ordinary.delayForCharacter(3), 0.0)

        val ruby = AmllWordMotion.emphasisTiming(1_200L, 2_200L, 1_000L, 4, 6, true)
        assertEquals(1_200.0, ruby.durationMs, 0.0)
        assertEquals(1_680.0, ruby.floatDurationMs, 0.0)
        assertEquals(80.0, ruby.spacingMs, 0.0)
        assertEquals(.12f, ruby.amount, 1e-6f)
        assertEquals(.02777778f, ruby.blur, 1e-7f)
    }

    @Test
    fun haloGainProtectsWeakPeaksOnBrightArtworkAndPreservesTheirOrder() {
        for (last in listOf(false, true)) {
            var previousDark = 0f
            var previousLight = 0f
            for (ms in 1_000L..3_000L step 10L) {
                val timing = AmllWordMotion.emphasisTiming(0, ms, 0, 1, 0, last)
                val dark = timing.blur * timing.glowGain(0f)
                val light = timing.blur * timing.glowGain(1f)
                assertTrue(dark >= previousDark && light >= previousLight)
                assertTrue(light < dark)
                if (ms == 1_000L) {
                    assertTrue(dark in 0.25f..0.27f)
                    assertTrue(light in 0.17f..0.19f)
                }
                assertTrue(light <= .34f)
                if (last) {
                    val ordinary = AmllWordMotion.emphasisTiming(0, ms, 0, 1, 0, false)
                    assertTrue(dark >= ordinary.blur * ordinary.glowGain(0f))
                    assertTrue(light >= ordinary.blur * ordinary.glowGain(1f))
                }
                previousDark = dark
                previousLight = light
            }
        }
        val strong = AmllWordMotion.emphasisTiming(0, 4_000L, 0, 1, 0, true)
        assertEquals(1f, strong.glowGain(0f), 0f)
        assertTrue(strong.blur * strong.glowGain(1f) < .35f)
    }

    @Test
    fun extendedTimingCapsLongLastWordButKeepsBoostedDuration() {
        val timing = AmllWordMotion.emphasisTiming(0L, 5_000L, 0L, 2, 2, true)
        assertEquals(1.2f, timing.amount, 0f)
        assertEquals(.8f, timing.blur, 0f)
        assertEquals(6_000.0, timing.durationMs, 0.0)
        assertEquals(8_400.0, timing.floatDurationMs, 0.0)
    }

    @Test
    fun glowInterpolatesFromTheImplicitNeutralFrameAcrossTheFirstHalfFrame() {
        val timing = AmllWordMotion.emphasisTiming(1_200L, 2_200L, 1_000L, 4, 0, false)
        val neutral = AmllWordMotion.emphasis(300.0, timing, 1, 4, false)
        assertEquals(0f, neutral.progress, 0f)
        assertEquals(1f, neutral.scale, 0f)
        assertEquals(0f, neutral.glowAlpha, 0f)
        assertEquals(0f, neutral.floatYEm, 0f)

        val halfFrame = AmllWordMotion.emphasis(315.625, timing, 1, 4, false)
        assertEquals(.015625f, halfFrame.progress, 0f)
        assertEquals(1.0004504f, halfFrame.scale, 1e-6f)
        assertEquals(-.0001351227f, halfFrame.translateXEm, 1e-8f)
        assertEquals(-.00011260225f, halfFrame.translateYEm, 1e-8f)
        assertEquals(.0027777778f, halfFrame.glowRadiusEm, 1e-8f)
        assertEquals(.001112121f, halfFrame.glowAlpha, 1e-8f)
        assertEquals(-.0023083418f, halfFrame.floatYEm, 1e-7f)
    }

    @Test
    fun glowPeaksAtHalfAndReturnsToNeutralWhileExtendedFloatStaysRaised() {
        val timing = AmllWordMotion.emphasisTiming(1_000L, 2_000L, 1_000L, 4, 0, false)
        val peak = AmllWordMotion.emphasis(600.0, timing, 1, 4, false)
        assertEquals(1.0075f, peak.scale, 1e-6f)
        assertEquals(-.00225f, peak.translateXEm, 1e-7f)
        assertEquals(-.001875f, peak.translateYEm, 1e-7f)
        assertEquals(.0055555556f, peak.glowRadiusEm, 1e-8f)
        assertEquals(.0185185185f, peak.glowAlpha, 1e-8f)
        assertEquals(-.062852312f, peak.floatYEm, 1e-6f)

        val finished = AmllWordMotion.emphasis(1_500.0, timing, 1, 4, false)
        assertEquals(1f, finished.scale, 0f)
        assertEquals(0f, finished.glowAlpha, 0f)
        assertEquals(-.05f, finished.floatYEm, 1e-6f)
    }
}
