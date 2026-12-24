package io.github.proify.lyricon.amprovider.xposed

import com.juren233.hyperlyricsenhanced.common.lyric.AppleOriginalMetadataPolicy
import dev.amenhancer.module.config.TitleCorrectionMode.ORIGINAL_HYPER
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.LocalizedEntityType.SONG
import org.junit.Assert.*
import org.junit.Test

class OriginalArtistLanguageEvidenceTest {
    @Test fun artistAndTitleScriptsDoNotContributeRegionEvidence() {
        val account = AccountMetadata("かな曲", "華語藝人", "曲集", trackType = "songs")
        fun target(song: AccountMetadata) = AppleMetadataResolutionEngine.entityTarget(ORIGINAL_HYPER, "42", SONG, song) { "us" to "en-US" }
        assertNull(target(account))
        assertNull(target(account.copy(genres = listOf("Pop"))))
        assertEquals("cn", target(account.copy(isrc = "TWABC2400001"))?.storefront)
        assertEquals("jp", target(account.copy(isrc = "JPABC2400001"))?.storefront)
        assertNull(target(account.copy(genres = listOf("J-Pop"), isrc = "TWABC2400001")))
    }

    @Test fun conflictingRegionalEvidenceIsDistinctFromMissingEvidence() {
        assertFalse(AppleOriginalMetadataPolicy.hasConflictingRegionalEvidence(emptyList(), null))
        assertTrue(AppleOriginalMetadataPolicy.hasConflictingRegionalEvidence(listOf("J-Pop", "K-Pop"), null))
        assertTrue(AppleOriginalMetadataPolicy.hasConflictingRegionalEvidence(listOf("Britpop"), null))
        assertTrue(AppleOriginalMetadataPolicy.hasConflictingRegionalEvidence(listOf("J-Pop"), "TWABC2400001"))
    }
}
