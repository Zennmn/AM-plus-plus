package io.github.proify.lyricon.amprovider.xposed

import android.media.MediaMetadata
import android.media.session.MediaSession
import java.lang.ref.WeakReference

internal data class FrameworkMediaSessionRefresh(
    val mediaId: String,
    val session: WeakReference<MediaSession>,
    val metadata: MediaMetadata,
)

internal data class FrameworkMediaQueueRefresh(
    val session: WeakReference<MediaSession>,
    val items: List<Pair<MediaSession.QueueItem, String?>>,
)
