package com.apple.android.music.model

/**
 * JVM stand-ins for Apple Music's model display items used by the title
 * correction seams: the MediaEntity -> model.Song converter return type, the
 * library conversion return type and the StorePlatform response getter.
 */
open class Song(
    title: String = "",
    artist: String = "",
    album: String = "",
    catalogId: String? = null,
    durationSeconds: Long = 0,
    queueId: Long = 0L,
    collectionId: String? = null,
) : BasePlaybackItem(title, artist, album, catalogId, durationSeconds, queueId, collectionId) {
    fun setTitle(title: String) {}
    fun setArtistName(name: String) {}
    fun setCollectionName(name: String) {}
}
/** JVM stand-ins for the native playback-item conversion contract. */
open class BasePlaybackItem(
    title: String = "",
    private val artist: String = "",
    private val album: String = "",
    private val catalogId: String? = null,
    private val durationSeconds: Long = 0,
    private val queueId: Long = 0L,
    private val collectionId: String? = null,
) : BaseContentItem(title = title) {
    override fun getArtistName() = artist
    fun getCollectionName() = album
    fun getSubscriptionStoreId() = catalogId
    fun getPlaybackDuration() = durationSeconds
    fun getQueueId() = queueId
    fun getCollectionId() = collectionId
}

/** JVM stand-in for the native entity album conversion return type. */
open class Album(
    title: String = "",
    artistName: String = "",
    id: String = "0",
    private val persistentId: String? = null,
    private val genreName: String? = null,
) : BaseContentItem(id, title, artistName) {
    fun getPersistentId() = persistentId
    fun getGenreName() = genreName
    fun getSubTitle() = getArtistName()
}

open class CollectionItemView {
    fun getId(): String = "0"
    fun getTitle(): String = ""
    fun setTitle(title: String) {}
    fun getArtistName(): String = ""
    fun setArtistName(name: String) {}
    fun getCollectionName(): String = ""
    fun setCollectionName(name: String) {}
}

open class BaseStorePlatformResponse {
    fun getStorePlatformData(): Map<String, Any> = emptyMap()
}
