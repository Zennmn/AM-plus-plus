package com.apple.android.music.playback.model

interface PlayerQueueItem {
    fun getItem(): PlayerMediaItem
    fun getPlaybackQueueId(): Long
}

interface PlayerMediaItem {
    fun getType(): Int = 1
    fun getGenreName(): String?
    fun getDuration(): Long
    fun getTitle(): String
    fun getSubscriptionStoreId(): String?
    fun getAlbumSubscriptionStoreId(): String? = null
    fun getPersistentId(): Long
    fun getArtistName(): String
    fun getAlbumTitle(): String = "专辑"
}

/** The native library implementation has no getMediaType method. */
class LibraryMediaItem(
    private val catalogId: String?,
    private val persistentId: Long,
    private val title: String,
    private val type: Int = 1,
    private val albumCatalogId: String? = null,
) : PlayerMediaItem {
    override fun getType() = type
    override fun getGenreName(): String? = null
    override fun getDuration() = 180_000L
    override fun getTitle() = title
    override fun getArtistName() = "艺人"
    override fun getSubscriptionStoreId() = catalogId
    override fun getAlbumSubscriptionStoreId() = albumCatalogId
    override fun getPersistentId() = persistentId
}
