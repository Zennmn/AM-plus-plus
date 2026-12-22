package dev.amenhancer.glass

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GlassTextContrastTest {
    @Test fun darkThemeKeepsWhiteUntilTheUpperHysteresisBand() {
        assertTrue(glassTextContrastDark(previous = false, isDark = true, luminance = .59f))
        assertTrue(glassTextContrastDark(previous = true, isDark = true, luminance = .9f))
        assertFalse(glassTextContrastDark(previous = true, isDark = true, luminance = .91f))
        assertTrue(glassTextContrastDark(previous = null, isDark = true, luminance = .7f))
    }

    @Test fun lightThemeKeepsBlackUntilTheLowerHysteresisBand() {
        assertTrue(glassTextContrastDark(previous = true, isDark = false, luminance = .5f))
        assertFalse(glassTextContrastDark(previous = true, isDark = false, luminance = .51f))
        assertTrue(glassTextContrastDark(previous = false, isDark = false, luminance = .19f))
        assertFalse(glassTextContrastDark(previous = false, isDark = false, luminance = .21f))
        assertFalse(glassTextContrastDark(previous = null, isDark = false, luminance = .35f))
    }

    @Test fun nonFiniteLuminanceRetainsTheCurrentChoice() {
        assertTrue(glassTextContrastDark(previous = true, isDark = false, luminance = Float.NaN))
        assertFalse(glassTextContrastDark(previous = false, isDark = true, luminance = Float.POSITIVE_INFINITY))
    }
}
