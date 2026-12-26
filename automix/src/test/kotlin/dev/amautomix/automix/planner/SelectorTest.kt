package dev.amautomix.automix.planner

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class SelectorTest {
    private data class Weighted(
        override val score: Double,
        val id: String
    ) : WeightedCandidate

    @Test
    fun djb2KnownVectors() {
        assertEquals(5381L, Selector.djb2(""))
        assertEquals(177670L, Selector.djb2("a"))
        assertEquals(193485963L, Selector.djb2("abc"))
    }

    @Test
    fun pairSelectorSeedConcatenatesRoundedMilliseconds() {
        assertEquals(8243770299672670536L, Selector.pairSelectorSeed(10.0, 20.0))
        assertEquals(Selector.djb2("1000020000"), Selector.pairSelectorSeed(10.0, 20.0))
    }

    @Test
    fun zeroDrawPicksHighestScore() {
        val candidates = listOf(Weighted(50.0, "low"), Weighted(100.0, "high"))
        assertEquals("high", Selector.select(0L, candidates)?.id)
        assertEquals("high", Selector.select(5L, candidates)?.id)
    }

    @Test
    fun drawWalksTruncatedMillipointsInDescendingOrder() {
        val candidates = listOf(Weighted(100.0, "high"), Weighted(50.0, "low"))
        // weights 100000 + 50000 = 150000; draw 149999 lands in the second bucket
        assertEquals("low", Selector.select(149999L, candidates)?.id)
        assertEquals("high", Selector.select(99999L, candidates)?.id)
    }

    @Test
    fun equalScoresKeepInsertionOrder() {
        val candidates = listOf(Weighted(10.0, "first"), Weighted(10.0, "second"))
        assertEquals("first", Selector.select(0L, candidates)?.id)
        assertEquals("second", Selector.select(19999L, candidates)?.id)
    }

    @Test
    fun filtersNonPositiveAndNonFiniteScores() {
        val candidates = listOf(
            Weighted(0.0, "zero"),
            Weighted(-1.0, "negative"),
            Weighted(Double.NaN, "nan"),
            Weighted(1.0, "valid")
        )
        assertEquals("valid", Selector.select(0L, candidates)?.id)
        assertNull(Selector.select(0L, listOf(Weighted(0.0, "zero"))))
        assertNull(Selector.select(0L, emptyList<Weighted>()))
    }
}
