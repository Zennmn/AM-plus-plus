package dev.amautomix.automix.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TonalityTest {
    private fun t(tonic: TonalityTonic, mode: TonalityMode = TonalityMode.MAJOR) = Tonality(tonic, mode)

    @Test
    fun relativeKeysAreSimilar() {
        // C major and A minor share circle position 8
        assertEquals(
            TonalityCompatibility.SIMILAR,
            TonalityRules.relationship(t(TonalityTonic.C), t(TonalityTonic.A, TonalityMode.MINOR))
        )
        // G major and E minor share circle position 9
        assertEquals(
            TonalityCompatibility.SIMILAR,
            TonalityRules.relationship(t(TonalityTonic.G), t(TonalityTonic.E, TonalityMode.MINOR))
        )
    }

    @Test
    fun adjacentMajorKeysAreCompatible() {
        assertEquals(
            TonalityCompatibility.COMPATIBLE,
            TonalityRules.relationship(t(TonalityTonic.C), t(TonalityTonic.G))
        )
        assertEquals(
            TonalityCompatibility.COMPATIBLE,
            TonalityRules.relationship(t(TonalityTonic.C), t(TonalityTonic.F))
        )
        // wrap-around 11 <-> 0
        assertEquals(
            TonalityCompatibility.COMPATIBLE,
            TonalityRules.relationship(t(TonalityTonic.B), t(TonalityTonic.G_FLAT))
        )
    }

    @Test
    fun parallelMajorMinorIsIncompatible() {
        assertEquals(
            TonalityCompatibility.INCOMPATIBLE,
            TonalityRules.relationship(t(TonalityTonic.C), t(TonalityTonic.C, TonalityMode.MINOR))
        )
    }

    @Test
    fun neutralNeverCompatibleExceptIdentical() {
        val neutral = t(TonalityTonic.C, TonalityMode.NEUTRAL)
        assertEquals(TonalityCompatibility.IDENTICAL, TonalityRules.relationship(neutral, neutral))
        assertEquals(
            TonalityCompatibility.INCOMPATIBLE,
            TonalityRules.relationship(neutral, t(TonalityTonic.C))
        )
    }

    @Test
    fun melodicnessOverridesIncompatibility() {
        assertFalse(TonalityRules.isCompatible(t(TonalityTonic.C), t(TonalityTonic.C, TonalityMode.MINOR)))
        assertTrue(
            TonalityRules.isCompatible(
                t(TonalityTonic.C), t(TonalityTonic.C, TonalityMode.MINOR),
                melodicnessInsignificant = true
            )
        )
    }

    @Test
    fun tagEncodingRoundTrip() {
        val c = t(TonalityTonic.C)
        val f = TonalityTag.fieldOf(c)
        assertEquals(c, TonalityTag.tonalityOf(f))
        assertNull(TonalityTag.tonalityOf(TonalityTag.ABSENT_FIELD))
        assertEquals(1, TonalityTag.gateValue(TonalityCompatibility.COMPATIBLE, false))
        assertEquals(-1, TonalityTag.gateValue(TonalityCompatibility.INCOMPATIBLE, false))
        assertEquals(1, TonalityTag.gateValue(TonalityCompatibility.INCOMPATIBLE, true))
    }
}
