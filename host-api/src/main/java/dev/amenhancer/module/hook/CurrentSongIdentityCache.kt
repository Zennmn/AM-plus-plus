package dev.amenhancer.module.hook

import dev.amenhancer.module.CurrentSongDetails
import dev.amenhancer.module.model.LyricsTextMatch
import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicReference

data class TargetCurrentSong @JvmOverloads constructor(
    val item: Any,
    val details: CurrentSongDetails,
    val persistentId: Long? = null,
)

/** Shared target-process state from Apple's player-level metadata funnel. */
class CurrentSongIdentityCache {
    private val current = AtomicReference<TargetCurrentSong?>(null)
    // A library item can carry a signed persistent ID instead of a usable Adam ID.
    @Volatile private var libraryItem: Pair<Long, Any>? = null
    private val playbackListeners = CopyOnWriteArraySet<(Any?) -> Unit>()
    @Volatile private var playbackItem: Any? = null
    private val listeners = CopyOnWriteArraySet<(TargetCurrentSong?) -> Unit>()
    private val recentIds = ArrayDeque<Long>()
    private val recentIdsLock = Any()

    @JvmOverloads
    fun publish(item: Any?, details: CurrentSongDetails?, persistentId: Long? = null) {
        val published = if (item != null && details != null && details.appleMusicId > 0L) {
            TargetCurrentSong(item, details, persistentId?.takeIf { it != 0L })
        } else {
            null
        }
        libraryItem = if (published == null && item != null && persistentId != null && persistentId != 0L) {
            persistentId to item
        } else null
        current.set(published)
        playbackItem = item
        playbackListeners.forEach { listener -> runCatching { listener(item) } }
        synchronized(recentIdsLock) {
            if (published == null) {
                recentIds.clear()
            } else {
                recentIds.remove(published.details.appleMusicId)
                recentIds.addLast(published.details.appleMusicId)
                while (recentIds.size > MAX_RECENT_IDS) recentIds.removeFirst()
            }
        }
        listeners.forEach { listener ->
            runCatching { listener(published) }
        }
    }

    // Editorial metadata can arrive on a queue item without a usable lyrics identity.
    fun observePlaybackItem(listener: (Any?) -> Unit): HostSubscription {
        playbackListeners += listener
        playbackItem?.let(listener)
        return HostSubscription { playbackListeners -= listener }
    }

    fun addListener(listener: (TargetCurrentSong?) -> Unit): HostSubscription {
        listeners += listener
        current.get()?.let { published ->
            runCatching { listener(published) }
        }
        return HostSubscription { listeners -= listener }
    }

    fun current(): TargetCurrentSong? = current.get()

    /** Read an already resolved title without changing the identity or triggering a catalog request. */
    @Volatile var lyricsCorrection: ((Long) -> LyricsTextMatch?)? = null
    @Volatile var lyricsAlbumCorrection: ((Long) -> String?)? = null

    fun lyricsDetails(appleMusicId: Long): CurrentSongDetails? {
        val song = current.get()?.details?.takeIf { it.appleMusicId == appleMusicId } ?: return null
        val corrected = lyricsCorrection?.invoke(appleMusicId)
        val correctedAlbum = lyricsAlbumCorrection?.invoke(appleMusicId)?.trim()?.takeIf(String::isNotEmpty)
        return if (corrected == null && correctedAlbum == null) song
        else song.copy(
            corrected = corrected ?: song.corrected,
            correctedAlbum = correctedAlbum ?: song.correctedAlbum,
        )
    }

    fun libraryItemWithoutAdamId(persistentId: Long): Any? = libraryItem?.takeIf { it.first == persistentId }?.second

    /** Allows a stale fragment ID only when it was recently observed as current. */
    fun canRebind(fragmentAdamId: Long?, publishedAdamId: Long?): Boolean {
        if (publishedAdamId == null || publishedAdamId <= 0L) return false
        if (fragmentAdamId == null) return true
        return synchronized(recentIdsLock) { fragmentAdamId in recentIds }
    }

    private companion object {
        const val MAX_RECENT_IDS = 8
    }
}

