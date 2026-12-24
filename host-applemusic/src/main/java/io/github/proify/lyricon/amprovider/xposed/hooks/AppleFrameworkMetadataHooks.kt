package io.github.proify.lyricon.amprovider.xposed.hooks

import android.media.MediaDescription
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.os.Bundle
import io.github.proify.lyricon.amprovider.xposed.*
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.Alias
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.LocalizedEntityType
import io.github.proify.lyricon.amprovider.xposed.internal.ThreadLocalReentryGuard
import java.lang.ref.WeakReference

internal class AppleFrameworkMetadataHooks(
    private val runtime: AppleMusicProviderRuntime,
    private val metadataStore: AppleMetadataOverrideStore,
    private val effectiveAlias: (String) -> Alias?,
) {
    @Volatile private var currentMetadata: FrameworkMediaSessionRefresh? = null
    @Volatile private var currentQueue: FrameworkMediaQueueRefresh? = null
    private val republishing = ThreadLocalReentryGuard()

    fun installMediaSessionMetadata() {
        val method = MediaSession::class.java.getDeclaredMethod("setMetadata", MediaMetadata::class.java)
        runtime.hookRegistrar.installArgumentRewriteHook(method) { chain ->
            if (republishing.isActive) return@installArgumentRewriteHook null
            val metadata = chain.args[0] as MediaMetadata?
            val id = metadata?.let(::mediaMetadataId)
            if (id == null) {
                currentMetadata = null
                return@installArgumentRewriteHook null
            }
            checkNotNull(metadata)
            currentMetadata = FrameworkMediaSessionRefresh(id, WeakReference(chain.thisObject as MediaSession), metadata)
            effectiveAlias(id)?.let { rewriteMetadata(metadata, it) }?.let { arrayOf(it) }
        }
    }

    fun installMediaSessionQueue() {
        val method = MediaSession::class.java.getDeclaredMethod("setQueue", List::class.java)
        runtime.hookRegistrar.installArgumentRewriteHook(method) { chain ->
            if (republishing.isActive) return@installArgumentRewriteHook null
            @Suppress("UNCHECKED_CAST")
            val queue = chain.args[0] as List<MediaSession.QueueItem>?
            val captured = queue?.map { item -> item to queueItemMediaId(item) }
            currentQueue = captured?.let { FrameworkMediaQueueRefresh(WeakReference(chain.thisObject as MediaSession), it) }
            captured?.let(::rewriteQueue)?.let { arrayOf(it) }
        }
    }

    fun refresh(mediaId: String? = null) {
        val metadata = currentMetadata?.takeIf { mediaId == null || mediaId == it.mediaId }
        val queue = currentQueue?.takeIf { mediaId == null || it.items.any { (_, id) -> id == mediaId } }
        runtime.mainHandler.post {
            republishing.run {
                if (metadata != null && currentMetadata === metadata) {
                    runCatching {
                        val output = effectiveAlias(metadata.mediaId)?.let { rewriteMetadata(metadata.metadata, it) }
                        metadata.session.get()?.setMetadata(output ?: metadata.metadata)
                    }.onFailure { ProviderLogger.error("Apple MediaSession 元数据刷新失败", it) }
                }
                if (queue != null && currentQueue === queue) {
                    runCatching {
                        queue.session.get()?.setQueue(rewriteQueue(queue.items) ?: queue.items.map { it.first })
                    }.onFailure { ProviderLogger.error("Apple MediaSession 队列刷新失败", it) }
                }
            }
        }
    }

    private fun mediaMetadataId(metadata: MediaMetadata): String? = selectTrustworthyMediaId(
        metadata.getString(MediaMetadata.METADATA_KEY_MEDIA_ID),
    ) {
        val title = metadata.getString(MediaMetadata.METADATA_KEY_TITLE)
            ?: metadata.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
        val artist = metadata.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: metadata.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
        matchingAccounts(title, artist)
    }

    private fun queueItemMediaId(item: MediaSession.QueueItem): String? {
        val description = item.description
        val explicitId = sequenceOf(description.mediaId,
            description.extras?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID),
            description.extras?.getString(Constants.APPLE_MEDIA3_METADATA_ID_KEY)).firstNotNullOfOrNull(::catalogNumericId)
        return selectTrustworthyMediaId(explicitId) {
            matchingAccounts(description.title?.toString(), description.subtitle?.toString())
        }
    }

    private fun matchingAccounts(title: String?, artist: String?): Sequence<String> {
        if (title == null || artist == null) return emptySequence()
        return metadataStore.verifiedAccountMetadata().mapNotNull { (id, account) ->
            if (metadataStore.entityType(id) != LocalizedEntityType.SONG) return@mapNotNull null
            val alias = effectiveAlias(id)
            id.takeIf { (title == account.title && artist == account.artist) ||
                (title == alias?.title && artist == alias.artist) }
        }
    }

    private fun rewriteMetadata(raw: MediaMetadata, alias: Alias): MediaMetadata = MediaMetadata.Builder(raw).apply {
        putString(MediaMetadata.METADATA_KEY_TITLE, alias.title)
        putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, alias.title)
        putString(MediaMetadata.METADATA_KEY_ARTIST, alias.artist)
        putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, alias.artist)
        putString(MediaMetadata.METADATA_KEY_ALBUM, alias.album)
    }.build()

    private fun rewriteQueue(items: List<Pair<MediaSession.QueueItem, String?>>): List<MediaSession.QueueItem>? {
        var changed = false
        val rewritten = items.map { (item, id) ->
            val alias = id?.let(effectiveAlias) ?: return@map item
            val raw = item.description
            val description = MediaDescription.Builder().apply {
                setMediaId(raw.mediaId)
                setTitle(alias.title)
                setSubtitle(alias.artist)
                setDescription(raw.description)
                setIconBitmap(raw.iconBitmap)
                setIconUri(raw.iconUri)
                setExtras(Bundle(raw.extras ?: Bundle.EMPTY).apply { putString(MediaMetadata.METADATA_KEY_ALBUM, alias.album) })
                setMediaUri(raw.mediaUri)
            }.build()
            changed = true
            MediaSession.QueueItem(description, item.queueId)
        }
        return rewritten.takeIf { changed }
    }
}
