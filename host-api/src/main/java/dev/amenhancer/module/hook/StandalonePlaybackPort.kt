package dev.amenhancer.module.hook

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.view.View
import dev.amenhancer.module.automix.AutoMixProgressMorph.Stamp
import io.github.zennmn.lyrickt.LyricSong
import io.github.zennmn.lyrickt.LyricInkTheme
import kotlin.math.abs

/** Main-thread facade. The service queue and the UI controller have different loopers. */
interface StandalonePlaybackPort : AutoCloseable {
    val coordinator: View
    /** Process-local generation of the current playback service, when present. */
    val serviceGeneration: Long?
    val expanded: Boolean
    val collapsedOrHidden: Boolean
    val nativeLyricsSelected: Boolean get() = false
    val collapsedTop: Int
    val expandedTop: Int
    fun ownMotion(onMix: (AutoMixVisualSample) -> Unit, onTarget: (Boolean) -> Unit)
    fun syncMotion(progress: Float, state: Int)
    fun releaseMotion()
    fun ownEditorialArtwork(owned: Boolean) {}
    fun prepareEditorialArtwork(): Boolean = false
    val supportsMusicVideo: Boolean get() = false
    val musicVideoFullScreen: Boolean get() = false
    fun ownMusicVideoCard(resuming: Boolean = false) {}
    fun releaseMusicVideoCard(restoreMini: Boolean = false) {}
    fun musicVideoTextureChanged(texture: SurfaceTexture, available: Boolean) {}
    fun launchMusicVideoFullScreen() {}
    fun start(update: (PlaybackSnapshot) -> Unit, failure: (Throwable) -> Unit)
    fun foreground(active: Boolean)
    fun refresh()
    val lyricsTheme: LyricInkTheme
    fun observeTypeface(refresh: () -> Unit): AutoCloseable
    val canSetAutoMix: Boolean
    val canOpenAudioQualitySettings: Boolean get() = false
    fun showQueue(visible: Boolean)
    fun setAutoMix(enabled: Boolean): Boolean
    fun setVocalAttenuationEnabled(queueId: Long, enabled: Boolean) {}
    fun setVocalAttenuationLevel(queueId: Long, level: Float) {}
    fun cachedQueueArtwork(uri: String): Bitmap? = null
    suspend fun queueArtwork(uri: String): Bitmap?
    suspend fun editorialPreviewArtwork(uri: String): Bitmap? = null
    val miniArtworkRadius: Float
    fun miniArtwork(content: View): View?
    /** Whole thumbnail slot, including its clipping and decoration, in the native Mini. */
    fun miniArtworkSlot(content: View): View?
    fun onExpand(request: (lyrics: Boolean) -> Boolean)
    fun restoreNativeOpen() = Unit
    fun positionMs(): Long
    fun durationMs(): Long?
    fun moveQueueItem(id: Long, target: Long)
    fun removeQueueItem(queueId: Long) {}
    fun perform(action: PlaybackAction, value: Long = 0)
    fun swipeTrack(currentId: Long, targetId: Long, forward: Boolean)
    /** Returns popup rows when the host has multiple destinations. Single and native actions are handled here. */
    fun openTitleNavigation(queueId: Long): List<PlaybackTitleAction> = emptyList()
    fun openMoreActions(onReady: (List<PlaybackMoreAction>?) -> Unit)
    fun selectMoreAction(position: Int)
    fun closeMoreActions()
    fun performLyricsMenuAction(queueId: Long, songId: Long?, action: TabletTranslationAction)
}

data class PlaybackMoreAction(
    val position: Int,
    val title: String?,
    val iconResourceId: Int,
    val enabled: Boolean,
    val collapsesPlayer: Boolean,
    val isAlbum: Boolean = false,
)

enum class PlaybackTitleDestination { Artist, Album, Playlist }

data class PlaybackTitleAction(
    val destination: PlaybackTitleDestination,
    val subtitle: String?,
    val select: () -> Unit,
)

data class AutoMixVisualSample(
    val stamp: Stamp,
    val lead: Float = 0f,
    val follow: Float = 0f,
    val leadColor: Int = 0,
    val followColor: Int = 0,
    val startMs: Long = 0L,
    val handoffMs: Long? = null,
    val remainingMs: Float = 0f,
    val progress: Float = 0f,
    val durationMs: Long = 0,
    val leadId: Long? = null,
    val followId: Long? = null,
    val leadDurationMs: Long = 0,
    val followDurationMs: Long = 0,
    val fallback: Boolean = false,
) {
    fun appliesTo(queueId: Long?) = stamp.phase.visible && queueId != null &&
        (queueId == leadId || queueId == followId)
}

enum class PlaybackAction { TOGGLE, PREVIOUS, NEXT, SEEK, SHUFFLE, REPEAT, AUTOPLAY, FAVORITE, OUTPUT, PLAY_QUEUE, AUDIO_QUALITY_SETTINGS }
enum class PlaybackVariant { LOSSLESS, HI_RES, ATMOS, DOLBY_AUDIO }

data class PlaybackTrack(
    val queueId: Long, val mediaId: String?, val title: String, val artist: String,
    val queued: Boolean, val continuous: Boolean, val artworkUri: String? = null,
    val explicit: Boolean = false,
    val catalogId: String? = null,
)

/** tracks contains upcoming items in host order. Neighbors are the host's playable skip targets. */
data class PlaybackQueue(
    val index: Int, val count: Int, val currentId: Long?, val tracks: List<PlaybackTrack>,
    val canSkip: Boolean, val truncated: Boolean, val history: List<PlaybackTrack> = emptyList(),
    val canMove: Boolean = false,
    val current: PlaybackTrack? = null,
    val previous: PlaybackTrack? = null,
    val next: PlaybackTrack? = null,
    val canRemove: Boolean = false,
)

/** Keep the tap preview until the host acknowledges the latest lyric seek. */
data class PendingLyricSeek(val targetMs: Long, val originMs: Long, val requestedAt: Long) {
    fun expired(now: Long) = now - requestedAt >= 2_500L

    fun landed(positionMs: Long, playing: Boolean, discontinuity: Boolean, now: Long): Boolean {
        val tolerance = 350L
        val error = positionMs - targetMs
        if (abs(error) <= tolerance) {
            return discontinuity || abs(positionMs - originMs) > tolerance || targetMs == originMs
        }
        return discontinuity && playing && error in 0L..(now - requestedAt + tolerance)
    }
}

sealed interface PlaybackLyrics {
    data object Pending : PlaybackLyrics
    data object Missing : PlaybackLyrics
    data class Available(
        val song: LyricSong, val offsetMs: Long,
        val translation: Boolean, val pronunciation: Boolean, val pronunciationAsPrimary: Boolean,
    ) : PlaybackLyrics
}

data class PlaybackEditorialArtwork(
    val tallUrl: String?, val squareUrl: String?, val bgColor: Int? = null, val tallPreviewUrl: String? = null,
    val updatedTallUrl: String? = null, val updatedSquareUrl: String? = null,
) {
    fun containsUrl(url: String) = url == tallUrl || url == squareUrl || url == updatedTallUrl || url == updatedSquareUrl
}

/** A null snapshot field means the host has no Sing control for the current playback. */
data class PlaybackVocalAttenuation(val enabled: Boolean, val level: Float) {
    companion object {
        const val MIN_LEVEL = 0.064f
        const val DEFAULT_LEVEL = 0.1f
    }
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
    val autoplay: Boolean? = null,
    val isVideo: Boolean = false,
    val editorialArtwork: PlaybackEditorialArtwork? = null,
    val videoAspectRatio: Float? = null,
    val lyricsMenu: TabletTranslationMenu? = null,
    val explicit: Boolean = false,
    val canNavigateTitle: Boolean = false,
    val vocalAttenuation: PlaybackVocalAttenuation? = null,
    val serviceGeneration: Long? = null,
    val canToggleFavorite: Boolean = canFavorite,
)
