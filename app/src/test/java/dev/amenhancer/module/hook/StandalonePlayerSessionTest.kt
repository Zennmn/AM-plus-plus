package dev.amenhancer.module.hook

import org.junit.Assert.*
import org.junit.Test

class StandalonePlayerSessionTest {
    @Test fun repeatedSongsKeepDistinctQueueIdsAndServiceOrderWithinSections() {
        val entries = listOf(8L, 3L, 5L, 1L).map { id ->
            PlaybackTrack(id, "same", "Track", "Artist", queued = id == 3L, continuous = id == 1L)
        }
        val queue = PlaybackQueue(33, 201, 8, entries, canSkip = true, truncated = true).playerQueue(2)
        assertEquals(listOf(8L, 5L), queue.upNext.map { it.queueId })
        assertEquals(3L, queue.queued.single().queueId)
        assertEquals(1L, queue.autoplay.single().queueId)
        assertEquals(8L, queue.currentQueueId)
        assertTrue(queue.canPlay(queue.queued.single()))
        assertTrue(queue.history.isEmpty())
        assertTrue(queue.isTruncated)
    }
}
