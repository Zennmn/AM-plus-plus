package io.github.kid141252010.fantastic.lyrics

import org.junit.Assert.assertEquals
import org.junit.Test

class LyricLineBreaksTest {
    @Test
    fun balancesTheMeasuredWidthsWithoutAddingARow() {
        assertEquals(listOf(2, 4), balanceLyricRows(
            floatArrayOf(25f, 25f, 25f, 25f), floatArrayOf(3f, 3f, 3f, 0f),
            booleanArrayOf(true, true, true, true), 90f,
        ))
    }

    @Test
    fun preservesGroupedSyllablesWhenNearbyBreaksAreAvailable() {
        assertEquals(listOf(1, 4), balanceLyricRows(
            floatArrayOf(30f, 30f, 15f, 10f), floatArrayOf(2f, 2f, 2f, 0f),
            booleanArrayOf(true, false, false, true), 61f,
        ))
    }

    @Test
    fun keepsAnOversizedUnbreakableGroupMovingThroughTheLayout() {
        assertEquals(listOf(2, 3), balanceLyricRows(
            floatArrayOf(40f, 40f, 20f), floatArrayOf(2f, 2f, 0f),
            booleanArrayOf(false, true, true), 70f,
        ))
    }
}
