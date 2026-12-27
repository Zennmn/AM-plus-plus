package dev.amenhancer.player

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import dev.amenhancer.player.contract.PlayerQueueItem
import dev.amenhancer.player.contract.PlayerQueueSnapshot
import dev.amenhancer.player.sheet.miniPlayerSwipeDirection
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class PlayerTrackSwipeTest {
    private val current = PlayerQueueItem(7, "current", "Current", "Artist")
    private val next = PlayerQueueItem(8, "next", "Next", "Other artist")
    private val queue = PlayerQueueSnapshot(currentQueueId = current.queueId, current = current, next = next)

    @Test fun miniSwipesAlwaysAddressTheNeighborWithoutUsingTheButtonOrClock() {
        val requests = mutableListOf<Triple<Long, Long, Boolean>>()
        val live = queue.copy(canSkipToQueueItem = true, previous = current.copy(queueId = 6))
        for (forward in listOf(false, true)) {
            live.miniSkip(forward) { from, to, direction -> requests.add(Triple(from, to, direction)) }!!.invoke()
        }
        assertEquals(listOf(Triple(7L, 6L, false), Triple(7L, 8L, true)), requests)
        assertNull(live.copy(previous = null).miniSkip(false) { _, _, _ -> fail() })
        assertNull(live.copy(canSkipToQueueItem = false).miniSkip(true) { _, _, _ -> fail() })
    }

    @Test fun halfWidthAndPhysicalVelocityChooseADirectionWithVelocityTakingPriority() {
        assertEquals(0, miniPlayerSwipeDirection(-99f, 200, -499f))
        assertEquals(1, miniPlayerSwipeDirection(-100f, 200, 0f))
        assertEquals(-1, miniPlayerSwipeDirection(100f, 200, 0f))
        assertEquals(1, miniPlayerSwipeDirection(0f, 200, -500f))
        assertEquals(-1, miniPlayerSwipeDirection(-100f, 200, 500f))
    }

    @Test fun dragFollowsTheFingerAndBothViewportsHoldThePageUntilPlaybackConfirms() = runBlocking(TestFrameClock()) {
        val swipe = PlayerTrackSwipeState(this)
        var live by mutableStateOf(queue)
        val requests = mutableListOf<Triple<Long, Long, Boolean>>()
        var confirmations = 0

        assertTrue(swipe.begin(live))
        assertFalse(swipe.drag(125f, 200)) // No previous item to trigger the haptic.
        assertFalse(swipe.drag(-75f, 200))
        assertEquals(-75f, swipe.offset(1, 200f), .001f)
        assertEquals(250f, swipe.offset(2, 400f), .001f)
        assertTrue(swipe.drag(-100f, 200))
        swipe.settle(1, { live }, { from, to, forward -> requests += Triple(from, to, forward) }) { confirmations++ }

        repeat(24) { yield() }
        assertEquals(listOf(Triple(7L, 8L, true)), requests)
        assertEquals(-1f, swipe.fraction, 0f)
        assertEquals(next, swipe.captured?.get(2))
        assertEquals(0, confirmations)
        assertFalse(swipe.begin(live))

        live = PlayerQueueSnapshot(currentQueueId = next.queueId, current = next, previous = current)
        Snapshot.sendApplyNotifications()
        withTimeout(1_000) { while (swipe.captured != null) yield() }
        assertEquals(0f, swipe.fraction, 0f)
        assertEquals(1, confirmations)
    }

    @Test fun missingAndReplacedTargetsCannotCommit() = runBlocking(TestFrameClock()) {
        val swipe = PlayerTrackSwipeState(this)
        val noSkip: (Long, Long, Boolean) -> Unit = { _, _, _ -> error("Unexpected skip") }
        val noConfirmation = { error("Unexpected confirmation") }
        assertTrue(swipe.begin(queue))
        swipe.drag(125f, 200)
        swipe.settle(-1, { queue }, noSkip, noConfirmation)
        repeat(24) { yield() }
        assertNull(swipe.captured)
        assertEquals(0f, swipe.fraction, 0f)

        assertTrue(swipe.begin(queue))
        swipe.drag(-125f, 200)
        val changed = queue.copy(next = next.copy(queueId = 9))
        swipe.reconcile(changed)
        assertTrue(swipe.dragging)
        assertNull(swipe.captured)
        swipe.settle(1, { changed }, noSkip, noConfirmation)
        assertFalse(swipe.dragging)
    }
}
