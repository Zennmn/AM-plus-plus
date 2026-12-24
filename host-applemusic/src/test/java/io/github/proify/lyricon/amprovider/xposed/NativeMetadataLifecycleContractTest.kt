package io.github.proify.lyricon.amprovider.xposed

import org.junit.Assert.*
import org.junit.Test

class NativeMetadataLifecycleContractTest {
    @Test fun rawReadGuardRemainsActiveThroughNestedReadsAndRestoresAfterFailure() {
        assertFalse(AppleMediaApiAttributeSnapshots.readingOriginal)
        assertThrows(IllegalStateException::class.java) {
            AppleMediaApiAttributeSnapshots.readOriginal {
                assertTrue(AppleMediaApiAttributeSnapshots.readingOriginal)
                AppleMediaApiAttributeSnapshots.enterOriginal()
                try {
                    assertTrue(AppleMediaApiAttributeSnapshots.readingOriginal)
                } finally {
                    AppleMediaApiAttributeSnapshots.exitOriginal()
                }
                assertTrue(AppleMediaApiAttributeSnapshots.readingOriginal)
                error("native converter failed")
            }
        }
        assertFalse(AppleMediaApiAttributeSnapshots.readingOriginal)
    }

    @Test fun switchingModeRefreshesEveryActiveStandaloneConsumerAndSkipsClosedSessions() {
        val pending = ArrayDeque<() -> Unit>()
        var first = 0
        var second = 0
        val a = PlaybackManager.observeCatalogMetadata({ pending.addLast(it) }, { it == "11" }) { first++ }
        val b = PlaybackManager.observeCatalogMetadata({ pending.addLast(it) }, { it == "22" }) { second++ }
        try {
            fun deliver() { while (pending.isNotEmpty()) pending.removeFirst()() }
            PlaybackManager.onCatalogMetadataResolved("11")
            deliver()
            assertEquals(1, first)
            assertEquals(0, second)
            PlaybackManager.onCatalogConfigurationChanged()
            deliver()
            assertEquals(2, first)
            assertEquals(1, second)
            PlaybackManager.onCatalogConfigurationChanged()
            b.close()
            deliver()
            assertEquals(3, first)
            assertEquals(1, second)
        } finally {
            a.close()
            b.close()
        }
    }
}
