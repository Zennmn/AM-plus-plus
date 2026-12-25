package dev.amenhancer.module.hook

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class HleMetadataIntegrationStructuralTest {
    @Test fun moduleInfoCanBeUnavailableWithTheApkLibraryPathsStillSupported() {
        val runtime = hostHook("HleMetadataRuntime.kt")
        assertTrue(runtime.contains("runCatching { module.getModuleApplicationInfo() }.getOrNull()"))
        assertTrue(runtime.contains("nativeLibraryDir = moduleInfo?.nativeLibraryDir.orEmpty()"))
        assertTrue(runtime.contains("moduleApkPaths = listOfNotNull("))
        assertTrue(runtime.contains("moduleInfo?.splitSourceDirs.orEmpty()"))
    }

    @Test fun artworkAndSongIdentityAreInstalledOutsideTheTitleModeGate() {
        val factory = hostHook("AppleMusicHostFactory.kt")
        val runtime = hostHook("HleMetadataRuntime.kt")
        val feature = source("app/src/main/java/dev/amenhancer/module/hook/TitleCorrectionFeature.kt")
        assertTrue(factory.indexOf("runtime.installArtwork()") in 1 until factory.indexOf("hleMetadata ="))
        assertTrue(factory.contains("currentSongIdentity = AppleMusicCurrentSongIdentityTarget("))
        assertTrue(feature.contains("titleCorrectionEnabled"))
        assertTrue(feature.contains("hleMetadata.install()"))
        val artwork = runtime.substringAfter("fun installArtwork()").substringBefore("fun install(mode:")
        assertTrue(artwork.contains("listen-now-artwork"))
        assertTrue(artwork.contains("in-app-artwork-continuity"))
        assertFalse(artwork.contains("effectiveAlias"))
        assertFalse(artwork.contains("setMode("))
        assertFalse(File(projectFile("app/src/main/java/dev/amenhancer/module/hook"), "CatalogLanguageFeature.kt").exists())
    }

    @Test fun theFinalAliasReachesThePlaybackEndpointsAndGeneralListSeams() {
        val bridge = hostHook("HleMetadataSurfaceBridge.kt")
        val commit = metadata("AppleInAppMetadataResolutionCoordinator.kt")
        val resolved = bridge.substringAfter("fun onResolved(").substringBefore("fun onConfigurationChanged(")
        listOf("native.refresh(mediaId)", "queue?.refresh(mediaId)", "framework.refresh(mediaId)",
            "PlaybackManager.onCatalogMetadataResolved(mediaId)", "activeRecycler?.refresh(mediaId)",
            "activeEpoxy?.refresh(mediaId)", "activeCollection?.refresh(mediaId)",
            "activeCompose?.refresh(mediaId)").forEach { assertTrue(it, resolved.contains(it)) }
        assertTrue(commit.indexOf("commitSongAlias(") in 1 until commit.indexOf("onResolved(id)"))
        assertTrue(commit.indexOf("if (!isActive()) return@resolveManyForContentUiLanguage") in 1 until commit.indexOf("if (alias != null)"))
        assertFalse(commit.contains("onCandidate"))
        val native = metadata("AppleMedia3MetadataCoordinator.kt")
        assertTrue(native.contains("AppleMusicSymbols.PlayerMetadataPublishMethod"))
        assertTrue(bridge.contains("native.installOriginalReads()"))
        assertTrue(native.contains("installScopedHook(assemble, enter = { AppleMediaApiAttributeSnapshots.enterOriginal()"))
        assertTrue(bridge.contains("native.installMiniPlayerHooks(presentation)"))
        assertTrue(native.contains("val key = publication.key"))
        assertTrue(native.contains("val activeKey = current ?: pending.maxByOrNull"))
        assertTrue(native.contains("publication.key != activeKey"))
        assertTrue(native.contains("method.invoke(receiver, publication.raw)"))
        assertTrue(native.contains("copyBuilder.invoke(raw)"))
        assertTrue(native.contains("constructor.newInstance(builder)"))
        assertFalse(native.contains("AppleReflection.setField"))
    }

    @Test fun gettersOnlyReadVerifiedAliasAndConvertersCollectRawValues() {
        val getters = metadata("AppleContentItemMetadataHooks.kt")
        assertTrue(getters.contains("AppleMusicSymbols.MediaEntityToSongConverterMethod"))
        assertTrue(getters.contains("AppleMusicSymbols.NativeLibrarySongConverterMethod"))
        assertTrue(getters.contains("AppleMusicSymbols.NativeLibraryAlbumConverterMethod"))
        assertTrue(getters.contains("AppleMediaApiAttributeSnapshots.enterOriginal()"))
        assertTrue(getters.contains("exit = AppleMediaApiAttributeSnapshots::exitOriginal"))
        assertTrue(getters.contains("fun installAlbumReads()"))
        assertTrue(getters.contains("fun installTitleNavigation("))
        assertTrue(getters.contains("Alias::album"))
        assertTrue(getters.contains("fun associateNativeAlbum(item: Any)"))
        assertTrue(getters.contains("AppleReflection.call(item, \"getPersistentId\").toString()"))
        val read = getters.substringAfter("private fun hookText(")
        assertTrue(read.contains("AppleMediaApiAttributeSnapshots.readingOriginal"))
        assertTrue(read.contains("displayText(identify(item), original as String?, text)"))
        assertFalse(read.contains("resolveMany"))
        assertFalse(getters.contains("setField("))
        assertFalse(getters.contains("setTitle"))
        assertTrue(hostHook("HleMetadataRuntime.kt").contains("metadataStore.songAlias(mediaId,"))
        val bridge = hostHook("HleMetadataSurfaceBridge.kt")
        assertTrue(bridge.contains("installation.install(\"epoxy\")"))
        assertTrue(bridge.contains("contentReads.installTitleNavigation(titleNavigation, playback::currentKey)"))
        val epoxy = metadata("AppleEpoxyMetadataHooks.kt")
        assertTrue(epoxy.contains("AppleMetadataRefreshKind.EPOXY_MODEL_BUILD"))
        assertTrue(epoxy.contains("views.any { isVisible(controller, it) }"))
        assertTrue(epoxy.contains("requestDelayedModelBuild"))
        val compose = metadata("AppleComposeLockupMetadataHooks.kt")
        assertTrue(compose.contains("\"lockupOverride\""))
        assertTrue(compose.contains("write.invoke(state, effectiveAlias(mediaId))"))
        assertTrue(bridge.contains("activeCollection?.record(id, alias) == true"))
        assertTrue(bridge.indexOf("activeCollection?.record(id, alias) == true") in
            1 until bridge.indexOf("activeCompose?.observe(id, alias, allowOutsideLockup"))
        assertTrue(bridge.contains("installation.install(\"collection\")"))
        val collection = metadata("AppleCollectionMetadataHooks.kt")
        assertTrue(collection.contains("AppleMetadataRefreshKind.COLLECTION_MODEL_REFRESH"))
        assertTrue(collection.contains("publishHeader(viewModel)"))
        assertTrue(collection.contains("publishFooter(viewModel)"))
        assertTrue(collection.contains("refreshTracks(viewModel)"))
        assertFalse(collection.contains("reloadData"))
        assertFalse(collection.contains("refreshData"))
    }

    @Test fun requestRegionIsExplicitAndFormerSessionsCannotPublish() {
        val runtime = hostHook("HleMetadataRuntime.kt")
        val localization = source("$provider/hooks/AppleContentLocalizationHooks.kt")
        val resolver = source("$provider/AppleInternalCatalogResolver.kt")
        val actions = source("$provider/CatalogOriginalResolution.kt")
        val snapshot = source("$provider/CatalogResponseSnapshotAccess.kt")
        assertTrue(snapshot.indexOf("AppleMediaApiAttributeSnapshots.readOriginal") in
            1 until snapshot.indexOf("CATALOG_ENTITY_ATTRIBUTES_METHOD"))
        assertTrue(runtime.contains("cacheNamespace = next.cacheNamespace"))
        assertTrue(runtime.contains("isActive = { resolution === active }"))
        assertTrue(runtime.contains("metadataStore.clearAliases()"))
        assertTrue(localization.contains("AppleInternalCatalogResolver.catalogRequestLocalization(requestToken) ?: return@installHook"))
        assertTrue(localization.contains("Accept-Language"))
        assertFalse(resolver.contains("storefrontField.set("))
        assertFalse(resolver.contains("onCandidate"))
        assertTrue(resolver.contains("resolveRegionalRequests(requests, onResolved)"))
        val scheduling = source("$provider/CatalogRequestScheduling.kt")
        assertTrue(scheduling.contains("result == CatalogResult.Missing && !request.isGlobalSongFallback"))
        assertTrue(scheduling.contains("tryIsrcFallback(request) || tryGlobalSongFallback(request) || tryGlobalAlbumFallback(request)"))
        assertTrue(actions.contains("queryByIsrc(isrc, request.storefront, request.language, account, localizedAlbum)"))
    }

    @Test fun queueAndRecyclerOnlyRebindRecordedPositions() {
        val queue = metadata("AppleQueueMetadataHooks.kt")
        val recycler = metadata("AppleRecyclerMetadataHooks.kt")
        assertTrue(queue.contains("AppleMusicHookPoint.IN_APP_QUEUE_ADAPTER_SUBMIT"))
        assertTrue(queue.contains("AppleMusicHookPoint.IN_APP_QUEUE_ADAPTER_BIND"))
        assertTrue(queue.contains("metadataAt(adapter, binding.position)?.let(media3::key) == binding.key"))
        assertTrue(queue.contains("bound[holder] === binding"))
        assertFalse(queue.contains("itemCount"))
        assertTrue(recycler.contains("holderPosition.invoke(holder) == position"))
        assertTrue(recycler.contains("bindings[holder] === binding"))
        assertFalse(recycler.contains("findViewById"))
        assertFalse(recycler.contains("DataBinding"))
    }

    private val provider = "host-applemusic/src/main/java/io/github/proify/lyricon/amprovider/xposed"
    private fun metadata(name: String) = source("$provider/metadata/$name")
    private fun hostHook(name: String) = source("host-applemusic/src/main/java/dev/amenhancer/module/hook/$name")
    private fun source(path: String) = projectFile(path).readText()
    private fun projectFile(path: String) = sequenceOf(File(path), File("../$path")).first(File::exists)
}
