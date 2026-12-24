package io.github.proify.lyricon.amprovider.xposed

import com.apple.android.music.playback.controller.LocalMediaPlayerController
import com.apple.android.music.playback.player.MediaPlayer
import com.apple.android.music.playback.model.PlayerQueueItem
import com.apple.android.music.playback.model.PlayerMediaItem
import com.apple.android.music.playback.model.LibraryMediaItem
import org.junit.Assert.*
import org.junit.Test

class AppleMusic700MetadataBootstrapTest {
    private fun resolver(controller: Class<*> = LocalMediaPlayerController::class.java) = AppleMusicHookResolver(
        version = AppleMusicVersion("7.0.0", 1614),
        classLookup = { name -> if (name == LocalMediaPlayerController::class.java.name) controller else Class.forName(name) },
    )

    @Test fun `complete bootstrap chooses exact index and state signatures despite decoys`() {
        val callbacks = resolvePlaybackMetadataCallbacks(resolver())
        assertEquals("onMetadataUpdated", callbacks.metadata.method.name)
        assertEquals("onPlaybackIndexChanged", callbacks.index.method.name)
        assertEquals("onPlaybackStateChanged", callbacks.state.method.name)
        for (callback in listOf(callbacks.index, callbacks.state)) {
            assertArrayEquals(arrayOf(MediaPlayer::class.java, Integer.TYPE, Integer.TYPE), callback.method.parameterTypes)
            assertFalse(callback.compatibilityFallback)
        }
        assertEquals("getType", callbacks.state.target.runtimeMemberName(AppleMusicRuntimeMember.PLAYBACK_MEDIA_ITEM_TYPE_METHOD))
        assertEquals(9, callbacks.state.target.runtimeMemberNames.size)
    }

    @Test fun `missing native index signature rejects bootstrap instead of accepting same name`() {
        assertThrows(NoSuchMethodException::class.java) { resolvePlaybackMetadataCallbacks(resolver(WrongIndex::class.java)) }
    }

    @Test fun `wrong native state player type rejects complete bootstrap`() {
        assertThrows(NoSuchMethodException::class.java) { resolvePlaybackMetadataCallbacks(resolver(WrongState::class.java)) }
    }

    @Test fun `profile playback getters follow the active item after a song changes`() {
        val target = resolvePlaybackMetadataCallbacks(resolver()).state.target
        val first = queue("77", "第一首", 100L)
        val second = queue("88", "第二首", 200L)
        var current = first
        val player = object : MediaPlayer { override fun getCurrentItem() = current }
        val updates = mutableListOf<PlaybackMetadataKey?>()
        val store = AppleMetadataOverrideStore()
        val playback = ApplePlaybackMetadataCoordinator(store) { updates += it }.apply { attach(target) }
        playback.onPlayerCallback(player, replacePlayer = false)
        assertEquals(PlaybackMetadataKey("77", 100L), updates.single())
        assertEquals("第一首", store.accountMetadata("77")?.title)

        current = second
        assertEquals(PlaybackMetadataKey("88", 200L), playback.currentKey())
        playback.onPlayerCallback(player, replacePlayer = true)
        assertEquals(PlaybackMetadataKey("88", 200L), updates.last())
        assertEquals(AccountMetadata("第二首", "艺人", "专辑", genres = listOf("Pop"), durationMillis = 180000L, trackType = "songs"),
            store.accountMetadata("88"))
        val other = object : MediaPlayer { override fun getCurrentItem() = first }
        playback.onPlayerCallback(other, replacePlayer = false)
        assertEquals(2, updates.size)
        playback.onPlayerCallback(player, replacePlayer = false, changedItem = first)
        assertEquals(2, updates.size)
    }

    @Test fun libraryPlaybackKeysRequireSongTypeAndSubscriptionStoreId() {
        val target = resolvePlaybackMetadataCallbacks(resolver()).state.target
        var current = LibraryMediaItem("80", 990L, "Library Song", albumCatalogId = "100")
        var queueId = 99L
        val queue = object : PlayerQueueItem {
            override fun getItem() = current
            override fun getPlaybackQueueId() = queueId
        }
        val player = object : MediaPlayer { override fun getCurrentItem() = queue }
        val store = AppleMetadataOverrideStore()
        val playback = ApplePlaybackMetadataCoordinator(store) {}.apply { attach(target) }
        playback.onPlayerCallback(player, replacePlayer = true)
        assertEquals(PlaybackMetadataKey("80", 99L), playback.currentKey())
        assertEquals(AccountMetadata("Library Song", "艺人", "专辑", durationMillis = 180_000L,
            trackType = "songs", albumCatalogId = "100"),
            store.accountMetadata("80"))

        current = LibraryMediaItem(null, 990L, "Local Song")
        playback.onPlayerCallback(player, replacePlayer = true)
        assertNull(playback.currentKey())
        assertFalse(store.hasVerifiedCatalogId("990"))
        current = LibraryMediaItem("81", 991L, "Library Video", type = 2)
        assertNull(playback.currentKey())
        current = LibraryMediaItem("82", 992L, "Song Without Queue ID")
        queueId = 0L
        assertNull(playback.currentKey())
    }

    @Test fun allProductionProfilesDeclareExactlyTheirLiveHookInventory() {
        val correction = setOf(
            "MEDIA_API_REPOSITORY_HOLDER_CLASS", "MEDIA_API_LOCALIZATION", "CONTENT_HTTP_LOCALIZATION",
            "LOCAL_MEDIA_PLAYER_METADATA_UPDATED", "LOCAL_MEDIA_PLAYER_INDEX_CHANGED", "LOCAL_MEDIA_PLAYER_CONTROLLER_STATE",
            "IN_APP_QUEUE_ADAPTER_SUBMIT", "IN_APP_QUEUE_ADAPTER_BIND",
        )
        val artwork = setOf(
            "LISTEN_NOW_CUSTOM_IMAGE_VIEW", "LISTEN_NOW_COLLECTION_ITEM_VIEW", "LISTEN_NOW_ARTWORK_RESOLVER",
            "LISTEN_NOW_MEDIA_ENTITY", "LISTEN_NOW_DELEGATING_ITEM", "LISTEN_NOW_MODEL", "LISTEN_NOW_MODEL_BUILDER",
        )
        val declared = AppleMusicHookPoint.entries.map { it.name }.toSet()
        assertEquals(correction, declared.filter {
            it.startsWith("MEDIA_API_") || it.startsWith("CONTENT_HTTP_") || it.startsWith("IN_APP_QUEUE_") ||
                it in setOf("LOCAL_MEDIA_PLAYER_METADATA_UPDATED", "LOCAL_MEDIA_PLAYER_INDEX_CHANGED", "LOCAL_MEDIA_PLAYER_CONTROLLER_STATE")
        }.toSet())
        assertEquals(artwork, declared.filter { it.startsWith("LISTEN_NOW_") }.toSet())
        val profiles = dev.amenhancer.host.applemusic.AppleMusicHostProfiles.all
        assertTrue(profiles.isNotEmpty())
        for (profile in profiles) {
            assertTrue(profile.versionCode >= 1614)
            val points = profile.document.getJSONObject("hookTargets")
            assertEquals(profile.id, declared, points.keys().asSequence().toSet())
            for (key in correction + artwork) assertTrue("${profile.id} $key", points.getJSONArray(key).length() > 0)
            val present = profile.document.getJSONObject("metadataPresentation")
            assertEquals(setOf("createState", "readState", "writeState", "lockup", "lockupOverride",
                "miniPlayerMetadata", "removeBrowserListener", "mainPlayerMetadata", "removeGlobalPlayerListener"),
                present.getJSONObject("methods").keys().asSequence().toSet())
            assertEquals(setOf("buildModelsDispatch"),
                present.getJSONObject("epoxy").getJSONObject("methods").keys().asSequence().toSet())
            assertEquals(setOf("bindingAdapterPosition", "notifyItemChanged"),
                present.getJSONObject("recycler").getJSONObject("methods").keys().asSequence().toSet())
            assertEquals(setOf("refreshState", "publishHeader", "publishFooter", "getData", "distinct",
                "trackTransform", "onCleared"),
                present.getJSONObject("collection").getJSONObject("methods").keys().asSequence().toSet())
            assertFalse(profile.document.has("artistComposeProfile"))
        }
    }

    private fun queue(id: String, title: String, queueId: Long) = object : PlayerQueueItem {
        override fun getPlaybackQueueId() = queueId
        override fun getItem() = object : PlayerMediaItem {
            override fun getGenreName() = "Pop"
            override fun getDuration() = 180000L
            override fun getTitle() = title
            override fun getSubscriptionStoreId() = id
            override fun getPersistentId() = id.toLong()
            override fun getArtistName() = "艺人"
        }
    }
    class WrongIndex {
        fun onMetadataUpdated(player: MediaPlayer, item: PlayerQueueItem?) = Unit
        fun onPlaybackIndexChanged(player: MediaPlayer, new: Int) = Unit
        fun onPlaybackStateChanged(player: MediaPlayer, old: Int, new: Int) = Unit
    }
    class WrongState {
        fun onMetadataUpdated(player: MediaPlayer, item: PlayerQueueItem?) = Unit
        fun onPlaybackIndexChanged(player: MediaPlayer, old: Int, new: Int) = Unit
        fun onPlaybackStateChanged(player: Any, old: Int, new: Int) = Unit
    }
}
