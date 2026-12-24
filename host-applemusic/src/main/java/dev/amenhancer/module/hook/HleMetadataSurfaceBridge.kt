package dev.amenhancer.module.hook

import dev.amenhancer.host.applemusic.AppleMusicHostProfile
import io.github.proify.lyricon.amprovider.xposed.*
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.Alias
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.LocalizedEntityType
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.RequestPriority
import io.github.proify.lyricon.amprovider.xposed.hooks.AppleFrameworkMetadataHooks

internal class HleMetadataSurfaceBridge(
    private val runtime: AppleMusicProviderRuntime,
    profile: AppleMusicHostProfile,
    symbols: TargetSymbolResolver,
    private val store: AppleMetadataOverrideStore,
    private val effectiveAlias: (String) -> Alias?,
    private val correctionEnabled: () -> Boolean,
    private val request: (Collection<String>, RequestPriority, Boolean) -> Unit,
    private val requestCurrent: (String) -> Unit,
) {
    private val refreshQueue = AppleInAppMetadataRefreshQueue(postToMain = { callback -> runtime.mainHandler.post { callback() } })
    private val presentation by lazy { profile.document.getJSONObject("metadataPresentation") }
    private val titleNavigation by lazy { profile.document.getJSONObject("standalonePlayer").getJSONObject("titleNavigation") }
    private val mediaApi by lazy { AppleMediaApiMetadataCoordinator(runtime, store::linkAlbumSongs, store::record) }
    private val recycler by lazy {
        AppleRecyclerMetadataHooks(runtime, presentation.getJSONObject("recycler"), effectiveAlias, ::requestVisible, refreshQueue)
    }
    private val compose by lazy { AppleComposeLockupMetadataHooks(runtime, presentation, effectiveAlias, ::requestVisible, refreshQueue) }
    private val contentReads by lazy {
        AppleContentItemMetadataHooks(
            runtime, symbols, mediaApi, store::record, effectiveAlias, ::onDisplayRead, store::accountMetadata,
        )
    }
    private val playback: ApplePlaybackMetadataCoordinator = ApplePlaybackMetadataCoordinator(store) { key ->
        if (key != null) {
            requestCurrent(key.mediaId)
            native.refresh(key.mediaId)
        }
    }
    private val native = AppleMedia3MetadataCoordinator(
        runtime, symbols, playback, effectiveAlias, request = { requestVisible(listOf(it)) }, record = ::recordSong,
    )
    private val framework = AppleFrameworkMetadataHooks(runtime, store, effectiveAlias)
    private var activeRecycler: AppleRecyclerMetadataHooks? = null
    @Volatile private var activeEpoxy: AppleEpoxyMetadataHooks? = null
    @Volatile private var activeCollection: AppleCollectionMetadataHooks? = null
    private var activeCompose: AppleComposeLockupMetadataHooks? = null
    private var queue: AppleQueueMetadataHooks? = null

    fun install(installation: HleMetadataInstallation) {
        installation.install("local-media-player") { ApplePlaybackMetadataHooks(runtime, playback).installHooks() }
        installation.install("media3-original-reads") { native.installOriginalReads() }
        installation.install("player-metadata-publish") { native.installHooks() }
        installation.install("mini-player-metadata") { native.installMiniPlayerHooks(presentation) }
        installation.install("media-session-metadata") { framework.installMediaSessionMetadata() }
        installation.install("media-session-queue") { framework.installMediaSessionQueue() }
        installation.install("media-entity-reads") { contentReads.installMediaApiReads() }
        installation.install("song-model-reads") { contentReads.installModelReads() }
        installation.install("media-entity-song-conversion") { contentReads.installMediaEntityConversion() }
        installation.install("native-library-song-conversion") { contentReads.installNativeLibraryConversion() }
        installation.install("album-model-reads") { contentReads.installAlbumReads() }
        installation.install("album-conversions") { contentReads.installAlbumConversions() }
        installation.install("title-navigation") { contentReads.installTitleNavigation(titleNavigation, playback::currentKey) }
        installation.install("recycler") { recycler.installHooks(); activeRecycler = recycler }
        installation.install("epoxy") {
            activeEpoxy = AppleEpoxyMetadataHooks.install(runtime, presentation.getJSONObject("epoxy"),
                refreshQueue, effectiveAlias, ::requestDisplay)
        }
        installation.install("collection") {
            activeCollection = AppleCollectionMetadataHooks.install(runtime, presentation.getJSONObject("collection"),
                refreshQueue, effectiveAlias, ::requestDisplay)
        }
        installation.install("metadata-presentation") { compose.installHooks(); activeCompose = compose }
        installation.install("queue") {
            val hooks = AppleQueueMetadataHooks(runtime, recycler, native, ::recordSong, effectiveAlias) { ids, priority ->
                this@HleMetadataSurfaceBridge.request(ids, priority, priority == RequestPriority.VISIBLE)
            }
            hooks.installHooks()
            queue = hooks
        }
    }

    internal fun onDisplayRead(id: String, alias: Alias?) {
        if (activeCollection?.record(id, alias) == true) return
        val inEpoxy = activeEpoxy?.record(id, alias) == true
        val inBind = activeRecycler?.record(id) == true
        val inCompose = activeCompose?.observe(id, alias, allowOutsideLockup = !inEpoxy && !inBind) == true
        if (!correctionEnabled() || alias != null || inBind || inCompose || inEpoxy) return
        refreshQueue.enqueue(AppleMetadataRefreshIntent(
            kind = AppleMetadataRefreshKind.PAGE_RESOLUTION,
            mediaIds = setOf(id),
            action = { page -> requestDisplay(page.mediaIds.filter { effectiveAlias(it) == null }) },
        ))
    }

    fun onResolved(mediaId: String) {
        native.refresh(mediaId)
        queue?.refresh(mediaId)
        framework.refresh(mediaId)
        PlaybackManager.onCatalogMetadataResolved(mediaId)
        activeRecycler?.refresh(mediaId)
        activeEpoxy?.refresh(mediaId)
        activeCollection?.refresh(mediaId)
        activeCompose?.refresh(mediaId)
    }

    fun onConfigurationChanged() {
        refreshQueue.clearPending()
        val mediaId = playback.currentMetadataId()
        native.refresh()
        PlaybackManager.onCatalogConfigurationChanged()
        framework.refresh()
        queue?.refreshAll()
        activeRecycler?.refreshAll()
        activeEpoxy?.refreshAll()
        activeCollection?.refreshAll()
        activeCompose?.refreshAll()
        mediaId?.let { requestCurrent(it) }
    }

    private fun requestVisible(ids: Collection<String>) {
        if (correctionEnabled() && ids.isNotEmpty()) request(ids, RequestPriority.VISIBLE, true)
    }
    private fun requestDisplay(ids: Collection<String>) {
        if (correctionEnabled() && ids.isNotEmpty()) request(ids, RequestPriority.BACKGROUND, true)
    }
    private fun recordSong(id: String, account: AccountMetadata) = store.record(id, LocalizedEntityType.SONG, account)
}
