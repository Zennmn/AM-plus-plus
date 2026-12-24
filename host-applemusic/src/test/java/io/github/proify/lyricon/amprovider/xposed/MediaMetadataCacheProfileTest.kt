package io.github.proify.lyricon.amprovider.xposed

import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.Alias
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.LocalizedEntityType.SONG
import org.junit.Assert.*
import org.junit.Test

class MediaMetadataCacheProfileTest {
    @Test fun modeChangeKeepsOriginalEvidenceAndDropsThePreviousAlias() {
        val store = AppleMetadataOverrideStore()
        val raw = AccountMetadata("Song", "Artist", "Album", isrc = "TWABC2400001", trackType = "songs")
        store.record("42", SONG, raw)
        val cn = Alias("歌曲", "艺人", "zh-Hans-CN", "专辑")
        assertTrue(store.commitSongAlias("42", cn, original = false))
        assertEquals(cn, store.songAlias("42", original = false))
        assertNull(store.songAlias("42", original = true))

        store.clearAliases()
        assertNull(store.songAlias("42", original = false))
        assertEquals(raw, store.accountMetadata("42"))
        assertTrue(store.hasVerifiedCatalogId("42"))
        val jp = Alias("曲", "歌手", "ja-JP", "アルバム")
        assertTrue(store.commitSongAlias("42", jp, original = false))
        assertEquals(jp, store.songAlias("42", original = false))
        assertEquals(raw, store.accountMetadata("42"))
    }
}
