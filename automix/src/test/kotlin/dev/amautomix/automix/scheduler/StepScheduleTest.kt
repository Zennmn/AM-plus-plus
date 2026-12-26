package dev.amautomix.automix.scheduler

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class StepScheduleTest {
    private val tolerance = 1e-12

    @Test
    fun halfSecondSplitsIntoPointTwoGrid() {
        assertEquals(listOf(0.0, 0.2, 0.5), StepSchedule.boundaries(listOf(0.0, 0.5)))
    }

    @Test
    fun oneSecondUsesFullGrid() {
        val grid = StepSchedule.boundaries(listOf(0.0, 1.0))
        assertEquals(6, grid.size)
        for (index in grid.indices) {
            assertEquals(index * 0.2, grid[index], 1e-9)
        }
    }

    @Test
    fun existingStepAnchorIsNotDuplicated() {
        assertEquals(listOf(0.0, 0.2, 0.5), StepSchedule.boundaries(listOf(0.0, 0.2, 0.5)))
    }

    @Test
    fun finalAnchorIsAlwaysPreserved() {
        val result = StepSchedule.boundaries(listOf(0.0, 1.1, 2.0))
        assertEquals(0.0, result.first(), tolerance)
        assertEquals(2.0, result.last(), tolerance)
        assertTrue(result.zipWithNext().all { (left, right) -> right > left })
    }

    @Test
    fun rejectsInvalidInput() {
        assertTrue(StepSchedule.boundaries(emptyList()).isEmpty())
        assertTrue(StepSchedule.boundaries(listOf(0.0, 0.15)).isEmpty())
        assertTrue(StepSchedule.boundaries(listOf(0.5, 0.5)).isEmpty())
        assertTrue(StepSchedule.boundaries(listOf(0.0, 1.0), 0.0).isEmpty())
        assertTrue(StepSchedule.boundaries(listOf(0.0, Double.NaN)).isEmpty())
    }
}
