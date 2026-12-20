package dev.amenhancer.module.hook

import android.graphics.Bitmap
import android.view.View
import io.github.zennmn.lyrickt.LyricSong
import io.github.zennmn.lyrickt.LyricTypography

/** Main-thread facade. The service queue and the UI controller have different loopers. */
interface StandalonePlaybackPort : AutoCloseable {
    val coordinator: View
    val expanded: Boolean
    val collapsedTop: Int
    val expandedTop: Int
    fun ownMotion(onTarget: (Boolean) -> Unit)
    fun syncMotion(progress: Float, state: Int)
    fun releaseMotion()
    fun start(update: (PlaybackSnapshot) -> Unit, failure: (Throwable) -> Unit)
    fun foreground(active: Boolean)
    fun refresh()
    suspend fun queueArtwork(uri: String): Bitmap?
    val miniArtworkRadius: Float
    fun miniArtwork(content: View): View?
    fun onExpand(request: (lyrics: Boolean) -> Boolean)
    fun positionMs(): Long
    fun durationMs(): Long?
    fun perform(action: PlaybackAction, value: Long = 0)
}

enum class PlaybackAction { TOGGLE, PREVIOUS, NEXT, SEEK, SHUFFLE, REPEAT, FAVORITE, MORE, OUTPUT, PLAY_QUEUE }
enum class PlaybackVariant { LOSSLESS, HI_RES, ATMOS, DOLBY_AUDIO }

data class PlaybackTrack(
    val queueId: Long, val mediaId: String?, val title: String, val artist: String,
    val queued: Boolean, val continuous: Boolean, val artworkUri: String? = null,
)

data class PlaybackQueue(
    val index: Int, val count: Int, val currentId: Long?, val tracks: List<PlaybackTrack>,
    val canSkip: Boolean, val truncated: Boolean,
)

sealed interface PlaybackLyrics {
    data object Pending : PlaybackLyrics
    data object Missing : PlaybackLyrics
    data class Available(
        val song: LyricSong, val typography: LyricTypography, val offsetMs: Long,
        val translation: Boolean, val pronunciation: Boolean,
    ) : PlaybackLyrics
}

data class PlaybackSnapshot(
    val queue: PlaybackQueue, val title: String, val artist: String, val album: String,
    val mediaId: String?, val playing: Boolean, val buffering: Boolean,
    val shuffle: Boolean?, val repeat: Int?, val favorite: Boolean?, val more: Boolean,
    val canToggle: Boolean, val canSeek: Boolean, val previous: Boolean, val next: Boolean,
    val variant: PlaybackVariant?, val bitDepth: Int?, val sampleRate: Int?, val codec: String?,
    val hiResAvailable: Boolean, val artworkKey: String?, val generation: Long,
    val bitmap: Bitmap?, val color: Int?, val lyrics: PlaybackLyrics, val artworkPending: Boolean = false,
    val canFavorite: Boolean = favorite != null,
)
