package dev.amenhancer.module.hook

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class HlePageWideMetadataPrefetchStructuralTest {
    @Test fun generalListsScheduleOnlyMissingIdsObservedInTheirOwnBind() {
        val source = metadata("AppleRecyclerMetadataHooks.kt")
        assertTrue(source.contains("if (result != true) return@installScopedHook"))
        assertTrue(source.contains("ids.filter { effectiveAlias(it) == null }"))
        assertTrue(source.contains("if (isCurrent(binding)) request(missing)"))
        assertTrue(source.contains("exit = { bindIds.pop() }"))
        assertFalse(source.contains("requestForcedModelBuild"))
    }

    @Test fun queuePrefetchIsBoundedAndIgnoresEntriesWithoutVerifiedMetadata() {
        val source = metadata("AppleQueueMetadataHooks.kt")
        assertTrue(source.contains("items.asSequence().take(PREFETCH_LIMIT)"))
        assertTrue(source.contains("media3.key(metadata) ?: return@mapNotNull null"))
        assertTrue(source.contains("if (ids.isNotEmpty()) request(ids, RequestPriority.BACKGROUND)"))
    }

    private fun metadata(name: String): String {
        val relative = "host-applemusic/src/main/java/io/github/proify/lyricon/amprovider/xposed/metadata/$name"
        return listOf(File(relative), File("../$relative")).first(File::isFile).readText()
    }
}
