package dev.amenhancer.player.contract

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.amenhancer.module.hook.AutoMixVisualSample
import dev.amenhancer.module.hook.PlaybackEditorialArtwork
import dev.amenhancer.module.hook.PlaybackMoreAction
import dev.amenhancer.module.hook.PlaybackTitleAction
import dev.amenhancer.module.hook.PlaybackVocalAttenuation
import dev.amenhancer.module.hook.TabletTranslationAction
import dev.amenhancer.module.hook.TabletTranslationMenu

/** Publish a new snapshot on changes. Position ticks belong to StandalonePlayerClock. */
data class StandalonePlayerState(
    val mediaId: String? = null,
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val queue: PlayerQueueSnapshot = PlayerQueueSnapshot(),
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val shuffleEnabled: Boolean = false,
    val repeatMode: RepeatMode = RepeatMode.Off,
    val isFavorite: Boolean? = null,
    val capabilities: PlayerCapabilities = PlayerCapabilities(),
    val artwork: PlayerArtworkState = PlayerArtworkState(),
    val nextArtwork: PlayerArtworkState? = null,
    val page: PlayerPageState = PlayerPageState(),
    val audioQuality: PlayerAudioQualityState = PlayerAudioQualityState(),
    val autoMixEnabled: Boolean? = null,
    val autoplay: Boolean? = null,
    val autoMix: PlayerAutoMix? = null,
    val isVideo: Boolean = false,
    val videoAspectRatio: Float? = null,
    val lyricsMenu: TabletTranslationMenu? = null,
    val moreActions: List<PlaybackMoreAction>? = null,
    val explicit: Boolean = false,
    val vocalAttenuation: PlaybackVocalAttenuation? = null,
    val titleActions: List<PlaybackTitleAction> = emptyList(),
) {
    val currentQueueId get() = queue.currentQueueId

    internal fun titleNavigationTarget(displayedQueueId: Long?): Long? =
        displayedQueueId?.takeIf { capabilities.canNavigateTitle && it == currentQueueId }

    // The queue can promote the follow deck before the playback thread publishes its handoff.
    val awaitingArtworkHandoff: Boolean get() = autoMix?.let {
        currentQueueId != null && currentQueueId == it.followId && it.sample.handoffMs == null
    } == true

    val editorialPlaybackArtwork: PlayerArtworkState? get() =
        if (awaitingArtworkHandoff) autoMix?.leadArtwork else artwork.takeIf { it.queueId == currentQueueId }
}

/** Keep the pair across queue promotion. Only consumers of the deck clocks observe each tick. */
class PlayerAutoMix(
    initial: AutoMixVisualSample,
    outgoing: PlayerQueueItem?,
    incoming: PlayerQueueItem?,
    leadArtwork: PlayerArtworkState? = null,
) {
    val serial = initial.stamp.serial
    val leadId = initial.leadId
    val followId = initial.followId
    var sample by mutableStateOf(initial)
    var outgoing by mutableStateOf(outgoing)
    var incoming by mutableStateOf(incoming)
    var leadArtwork by mutableStateOf(leadArtwork)
}

enum class RepeatMode { Off, All, One }

data class PlayerCapabilities(
    val canPlayPause: Boolean = false,
    val canPrevious: Boolean = false,
    val canNext: Boolean = false,
    val canSeek: Boolean = false,
    val canShuffle: Boolean = false,
    val canRepeat: Boolean = false,
    val canFavorite: Boolean = false,
    val canShowMore: Boolean = false,
    val canSelectOutput: Boolean = false,
    val canShowQualityDetails: Boolean = false,
    val canOpenAudioQualitySettings: Boolean = false,
    val canNavigateTitle: Boolean = false,
    val canToggleFavorite: Boolean = canFavorite,
)

enum class PlayerDetail { Lyrics, Queue }
enum class LyricsAvailability { Pending, Available, Missing }
enum class PlayerOverlay { QualityDetails, More, Output, TitleNavigation }

data class PlayerPageState(
    val detail: PlayerDetail = PlayerDetail.Lyrics,
    val detailVisible: Boolean = false,
    val lyrics: LyricsAvailability = LyricsAvailability.Pending,
    val controlsVisible: Boolean = true,
    val overlay: PlayerOverlay? = null,
    val tabletDetailOpen: Boolean = true,
) {
    /** null returns to the song. A split pane can keep controls while switching details. */
    fun selectDetail(target: PlayerDetail?, keepControls: Boolean) = copy(
        detail = target ?: detail,
        detailVisible = target != null,
        controlsVisible = true,
        tabletDetailOpen = if (keepControls) target != null else tabletDetailOpen,
    )
}

data class PlayerAudioQualityState(
    val variant: Variant? = null,
    val bitDepth: Int? = null,
    val sampleRateHz: Int? = null,
    val codecMimeType: String? = null,
    val hiResAvailable: Boolean = false,
) {
    enum class Variant { Lossless, HiResLossless, DolbyAtmos, DolbyAudio }
}

/** Bitmap is borrowed. The host keeps it valid while published or being sampled. */
data class PlayerArtworkState(
    val queueId: Long? = null,
    val mediaId: String? = null,
    val artworkKey: String? = null,
    val generation: Long = 0,
    val bitmap: Bitmap? = null,
    val backgroundColor: Int? = null,
    val load: (suspend (sizePx: Int) -> Bitmap?)? = null,
    val pending: Boolean = false,
    val peek: (() -> Bitmap?)? = null,
    val editorialArtwork: PlaybackEditorialArtwork? = null,
) {
    /** Drop stale local deliveries without cancelling shared host work. */
    fun matches(other: PlayerArtworkState) =
        generation == other.generation && queueId == other.queueId &&
            mediaId == other.mediaId && artworkKey == other.artworkKey
}

data class PlayerQueueItem(
    val queueId: Long?,
    val mediaId: String?,
    val title: String,
    val artist: String,
    val artwork: PlayerArtworkState? = null,
    val explicit: Boolean = false,
)

/** Publish immutable section lists. The playback index refers to the host queue, not these slices. */
data class PlayerQueueSnapshot(
    val generation: Long = 0,
    val currentQueueId: Long? = null,
    val playbackQueueIndex: Int? = null,
    val totalItemCount: Int? = null,
    val history: List<PlayerQueueItem> = emptyList(),
    val queued: List<PlayerQueueItem> = emptyList(),
    val upNext: List<PlayerQueueItem> = emptyList(),
    val autoplay: List<PlayerQueueItem> = emptyList(),
    val canSkipToQueueItem: Boolean = false,
    val isTruncated: Boolean = false,
    val canMove: Boolean = false,
    val current: PlayerQueueItem? = null,
    val previous: PlayerQueueItem? = null,
    val next: PlayerQueueItem? = null,
    val canRemove: Boolean = false,
    val serviceGeneration: Long? = null,
) {
    fun canPlay(item: PlayerQueueItem) = canSkipToQueueItem && item.queueId != null
}

interface StandalonePlayerClock {
    fun positionMs(): Long
    fun durationMs(): Long?
}

interface StandalonePlayerActions {
    fun musicVideoTextureChanged(texture: SurfaceTexture, available: Boolean) {}
    fun launchMusicVideoFullScreen() {}
    fun togglePlayPause()
    fun previous()
    fun next()
    fun swipeTrack(currentId: Long, targetId: Long, forward: Boolean)
    fun seekTo(positionMs: Long)
    fun toggleShuffle()
    fun cycleRepeat()
    fun toggleAutoMix()
    fun setVocalAttenuationEnabled(queueId: Long, enabled: Boolean) {}
    fun setVocalAttenuationLevel(queueId: Long, level: Float) {}
    fun toggleAutoplay()
    fun toggleFavorite()
    fun openTitleNavigation(queueId: Long) {}
    fun selectTitleAction(position: Int) {}
    fun showMore()
    fun selectMoreAction(position: Int)
    fun selectOutput()
    fun showQualityDetails()
    fun openAudioQualitySettings() {}
    fun moveQueueItem(id: Long, target: Long)
    fun removeQueueItem(queueId: Long) {}
    fun playQueueItem(queueId: Long)
    fun selectDetail(detail: PlayerDetail?)
    fun setControlsVisible(visible: Boolean)
    fun requestExpand()
    fun requestCollapse()
    fun closeOverlay()
    fun performLyricsMenuAction(queueId: Long, songId: Long?, action: TabletTranslationAction)
}
