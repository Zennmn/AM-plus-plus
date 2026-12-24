package dev.amenhancer.module.hook

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HleArtistLanguageStructuralTest {
    private fun source(relative: String): String = sequenceOf(
        File(relative),
        File("../$relative"),
    ).firstOrNull(File::isFile)?.readRefactorComponent()
        ?: error("Missing $relative")

    @Test
    fun resolverNeverTreatsStorefrontLocalizedArtistNamesAsOriginalRegionEvidence() {
        val engine = source(
            "host-applemusic/src/main/java/io/github/proify/lyricon/amprovider/xposed/metadata/AppleMetadataResolutionEngine.kt",
        )
        val target = engine.substringAfter("fun entityTarget(").substringBefore("fun isCompleteSongAlias(")
        assertTrue(target.contains("AppleOriginalMetadataPolicy.originalLanguage(it.genres, it.isrc)"))
        assertTrue(target.contains("AppleOriginalMetadataPolicy.originalLanguage(it.genres, isrc = null)"))
        assertFalse(target.contains("it.artist"))
    }

    @Test
    fun originalModeUsesSharedRegionalRequests() {
        val coordinator = source(
            "host-applemusic/src/main/java/io/github/proify/lyricon/amprovider/xposed/metadata/AppleInAppMetadataResolutionCoordinator.kt",
        )
        assertTrue(coordinator.contains("catalogResolver.resolveManyForContentUiLanguage(lookups, selection, priority)"))
        assertTrue(coordinator.contains("catalogResolver.matchesEntityTarget(mode, id, type, alias.language)"))
        assertFalse(coordinator.contains("rememberOriginalLanguageForArtist"))
    }
}
