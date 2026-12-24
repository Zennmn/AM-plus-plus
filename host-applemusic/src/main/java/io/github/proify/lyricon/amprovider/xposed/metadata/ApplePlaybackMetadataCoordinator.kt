package io.github.proify.lyricon.amprovider.xposed

import io.github.proify.lyricon.amprovider.xposed.AppleMusicRuntimeMember.*

/** Native player identity used only for the title correction publication. */
internal data class PlaybackMetadataKey(val mediaId: String, val queueId: Long)

internal const val PLAYBACK_SONG_TYPE = 1

internal class ApplePlaybackMetadataCoordinator(
    private val metadataStore: AppleMetadataOverrideStore,
    private val onCurrentChanged: (PlaybackMetadataKey?) -> Unit,
) {
    private lateinit var target: AppleMusicHookTarget
    @Volatile private var player: Any? = null
    @Volatile private var observedKey: PlaybackMetadataKey? = null

    fun attach(target: AppleMusicHookTarget) { this.target = target }

    fun currentMetadataId(): String? = observedKey?.mediaId

    /** Read the live player again before an asynchronous publication. */
    fun currentKey(): PlaybackMetadataKey? = player?.let(::currentItem)?.let(::key)

    fun onPlayerCallback(callbackPlayer: Any, replacePlayer: Boolean, changedItem: Any? = null) {
        if (replacePlayer || player == null) player = callbackPlayer
        if (player !== callbackPlayer) return
        val item = currentItem(callbackPlayer)
        val key = item?.let(::key)
        if (key == null) {
            observedKey = null
            onCurrentChanged(null)
            return
        }
        // Metadata callbacks may describe a preloaded queue item.
        if (changedItem != null && key(changedItem) != key && observedKey == key) return
        val mediaItem = itemMedia(checkNotNull(item)) ?: return
        metadataStore.record(key.mediaId, AppleInternalCatalogResolver.LocalizedEntityType.SONG,
            AppleMediaApiAttributeSnapshots.readOriginal {
            AccountMetadata(
                title = AppleReflection.call(mediaItem, member(PLAYBACK_MEDIA_ITEM_TITLE_METHOD)) as? String,
                artist = AppleReflection.call(mediaItem, member(PLAYBACK_MEDIA_ITEM_ARTIST_NAME_METHOD)) as? String,
                album = AppleReflection.call(mediaItem, "getAlbumTitle") as? String,
                genres = listOfNotNull(AppleReflection.call(mediaItem, member(PLAYBACK_MEDIA_ITEM_GENRE_NAME_METHOD)) as? String),
                durationMillis = (AppleReflection.call(mediaItem, member(PLAYBACK_MEDIA_ITEM_DURATION_METHOD)) as? Long)
                    ?.takeIf { it > 0L },
                trackType = "songs",
                albumCatalogId = catalogNumericId(AppleReflection.call(mediaItem, "getAlbumSubscriptionStoreId")),
            )
        })
        observedKey = key
        onCurrentChanged(key)
    }

    private fun currentItem(player: Any): Any? =
        AppleReflection.call(player, member(PLAYBACK_PLAYER_CURRENT_ITEM_METHOD))

    private fun itemMedia(item: Any): Any? = AppleReflection.call(item, member(PLAYBACK_QUEUE_ITEM_ITEM_METHOD))

    private fun key(item: Any): PlaybackMetadataKey? {
        val media = itemMedia(item) ?: return null
        if (AppleReflection.call(media, member(PLAYBACK_MEDIA_ITEM_TYPE_METHOD)) != PLAYBACK_SONG_TYPE) return null
        val id = catalogNumericId(AppleReflection.call(media, member(PLAYBACK_MEDIA_ITEM_SUBSCRIPTION_STORE_ID_METHOD)))
            ?: return null
        val queueId = AppleReflection.call(item, member(PLAYBACK_QUEUE_ITEM_ID_METHOD)) as Long
        return PlaybackMetadataKey(id, queueId).takeIf { queueId != 0L }
    }

    private fun member(member: AppleMusicRuntimeMember): String = target.runtimeMemberName(member)
}
