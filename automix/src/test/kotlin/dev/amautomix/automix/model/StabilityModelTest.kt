package dev.amautomix.automix.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class StabilityModelTest {
    @Test
    fun thresholdsMatchDigReport() {
        assertEquals(8, StabilityModel.MIN_COMPATIBLE_MATCHING_BARS)
        assertEquals(8, StabilityModel.MIN_BAR_COUNT_FLOOR)
        assertEquals(2, StabilityModel.MAX_INSIGNIFICANT_SKIPPED_BEATS)
        assertTrue(StabilityModel.isMatchingBarCountCompatible(8))
        assertFalse(StabilityModel.isMatchingBarCountCompatible(7))
        assertFalse(StabilityModel.isSkippedBeatCountSignificant(2))
        assertTrue(StabilityModel.isSkippedBeatCountSignificant(3))
    }

    @Test
    fun stabilityRequirementFollowsWitnessTableMapping() {
        listOf(8, 9, 12, 17, 19).forEach { assertTrue(StabilityModel.requiresBeatStability(it), "style $it") }
        listOf(15, 16, 18, 20).forEach { assertFalse(StabilityModel.requiresBeatStability(it), "style $it") }
    }

    @Test
    fun vocalKindDefaultsButIsCarried() {
        val r = VocalActivityRegion(1.0, 2.0, 4)
        assertEquals(VocalActivityKind.SINGING, r.kind)
        assertEquals(VocalActivityKind.SPEECH, VocalActivityRegion(1.0, 2.0, 4, VocalActivityKind.SPEECH).kind)
        assertEquals(0, VocalActivityKind.SINGING.raw)
        assertEquals(1, VocalActivityKind.SPEECH.raw)
        assertEquals(2, VocalActivityKind.RAPPING.raw)
    }
}
