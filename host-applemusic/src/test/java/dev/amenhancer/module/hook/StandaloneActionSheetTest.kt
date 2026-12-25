package dev.amenhancer.module.hook

import org.junit.Assert.assertEquals
import org.junit.Test

class StandaloneActionSheetTest {
    @Test fun onlyInsertsAnEligibleSleepTimerAndKeepsExistingRowsInOrder() {
        val actions = mutableListOf("SHARE", "FAVORITE_ITEM", "DOWNLOAD")

        insertSleepTimer(actions, "SLEEP_TIMER") { listOf("SHARE", "FAVORITE_ITEM") }
        assertEquals(listOf("SHARE", "FAVORITE_ITEM", "DOWNLOAD"), actions)

        insertSleepTimer(actions, "SLEEP_TIMER") { listOf("SHARE", "MORE_FROM_ARTIST", "SLEEP_TIMER", "FAVORITE_ITEM") }
        assertEquals(listOf("SHARE", "SLEEP_TIMER", "FAVORITE_ITEM", "DOWNLOAD"), actions)

        insertSleepTimer(actions, "SLEEP_TIMER") { error("The original menu already has a sleep timer") }
        assertEquals(listOf("SHARE", "SLEEP_TIMER", "FAVORITE_ITEM", "DOWNLOAD"), actions)
    }
}
