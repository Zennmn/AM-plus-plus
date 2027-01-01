package dev.amenhancer.module.hook

import android.app.Application
import android.os.Looper
import dev.amenhancer.host.applemusic.AppleMusicHostProfile
import dev.amenhancer.module.config.TitleCorrectionMode
import io.github.libxposed.api.XposedModule
import io.github.proify.lyricon.amprovider.xposed.*
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.LocalizedEntityType
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.RequestPriority
import io.github.proify.lyricon.amprovider.xposed.hooks.AppleContentLocalizationHooks

/** Owns title correction in the host process. Artwork is installed independently. */
internal class HleMetadataRuntime(
    module: XposedModule,
    private val application: Application,
    private val classLoader: ClassLoader,
    private val profile: AppleMusicHostProfile,
    symbols: TargetSymbolResolver,
    private val libraryGenreIndex: AppleLibraryGenreIndex =
        AppleLibraryGenreIndex(application.getDatabasePath("MediaLibrary.sqlitedb")),
) {
    private val moduleInfo = runCatching { module.getModuleApplicationInfo() }.getOrNull()
    private val hookResolver = AppleMusicHookResolver(
        version = AppleMusicVersion(profile.versionName, profile.versionCode),
        application = application,
        nativeLibraryDir = moduleInfo?.nativeLibraryDir.orEmpty(),
        moduleApkPaths = listOfNotNull(moduleInfo?.sourceDir, moduleInfo?.publicSourceDir).distinct() +
            moduleInfo?.splitSourceDirs.orEmpty(),
    )
    private val runtime = AppleMusicProviderRuntime(module, classLoader).also { it.attach(application, hookResolver) }
    private val metadataStore = AppleMetadataOverrideStore(
        onAccountObserved = { _, account ->
            val active = resolution
            if (active?.mode == TitleCorrectionMode.ORIGINAL_HYPER) {
                active.catalogResolver.rememberOriginalRegionalEvidence(account)
            }
        },
        onArtistChanged = ::refreshArtist,
        libraryGenre = libraryGenreIndex::genre,
    )
    @Volatile private var resolution: AppleInAppMetadataResolutionCoordinator? = null
    private val bridge = HleMetadataSurfaceBridge(runtime, profile, symbols, metadataStore, ::effectiveAlias,
        correctionEnabled = { resolution != null }, request = ::request, requestCurrent = ::requestCurrentSong)
    private val resolvers = mutableMapOf<TitleCorrectionMode, AppleInternalCatalogResolver>()
    private val aliasLock = Any()
    private var installed: TargetCapabilityInstall? = null

    init {
        libraryGenreIndex.loadAsync {
            val changed = metadataStore.backfillLibraryGenres()
            if (!changed || resolution == null) return@loadAsync
            runtime.mainHandler.post {
                if (resolution != null) bridge.onConfigurationChanged()
            }
        }
    }

    fun installArtwork() {
        val artwork = AppleListenNowArtworkHooks(runtime)
        val installation = HleMetadataInstallation(runtime.hookRegistrar)
        installation.install("listen-now-artwork") { artwork.installArtworkContinuityHooks() }
        installation.install("in-app-artwork-continuity") {
            AppleInAppArtworkContinuityHooks(runtime, object : AppleInAppArtworkContinuityHost {
                override fun onArtworkDelegateResolved(delegate: Any, liveData: Any?, urls: List<String>) =
                    artwork.onArtworkDelegateResolved(delegate, liveData, urls)
                override fun logMetadataIdentity(event: String, details: String) = ProviderLogger.diagnostic("$event: $details")
            }).installHooks()
        }
        ProviderLogger.info(installation.result("Apple Music artwork continuity").message)
    }

    fun install(mode: TitleCorrectionMode): TargetCapabilityInstall {
        installed?.let { setMode(mode); return it }
        val installation = HleMetadataInstallation(runtime.hookRegistrar)
        try {
            val localization = AppleContentLocalizationHooks(runtime)
            installation.install("media-api-localization") { localization.installMediaApiLocalization() }
            installation.install("content-http-localization") { localization.installContentHttpLocalization() }
            bridge.install(installation)
            setMode(mode)
            return installation.result("HLE metadata runtime installed for ${profile.id}").also { installed = it }
        } catch (error: Throwable) {
            installation.close()
            throw error
        }
    }

    fun setMode(next: TitleCorrectionMode?) {
        if (Looper.myLooper() != runtime.mainHandler.looper) {
            runtime.mainHandler.post { setMode(next) }
            return
        }
        if (resolution?.mode == next) return
        val newResolution = if (next != null) {
            val resolver = resolvers.getOrPut(next) {
                AppleInternalCatalogResolver(application, classLoader, hookResolver, runtime.mainHandler,
                    cacheNamespace = next.cacheNamespace, accountMetadata = metadataStore::accountMetadata,
                    recordAccountMetadata = { id, account ->
                        metadataStore.record(id, LocalizedEntityType.SONG, account)
                    },
                    onPersistentCacheWarm = { selection ->
                        if (resolution?.mode?.contentUiLanguageSelection == selection) bridge.onConfigurationChanged()
                    },
                ).apply {
                    applyContentUiLanguage(next.contentUiLanguageSelection)
                    setPersistentLocalizedCacheEnabled(true)
                }
            }
            lateinit var active: AppleInAppMetadataResolutionCoordinator
            active = AppleInAppMetadataResolutionCoordinator(resolver, metadataStore, next,
                isActive = { resolution === active }, onResolved = bridge::onResolved)
            active
        } else null
        synchronized(aliasLock) {
            resolution = null
            metadataStore.clearAliases()
            resolution = newResolution
        }
        bridge.onConfigurationChanged()
    }

    private fun refreshArtist(id: String) {
        val active = resolution ?: return
        runtime.mainHandler.post { if (resolution === active) bridge.onResolved(id) }
    }

    fun effectiveAlias(mediaId: String): AppleInternalCatalogResolver.Alias? {
        val active = resolution ?: return null
        val original = active.mode == TitleCorrectionMode.ORIGINAL_HYPER
        val entityType = metadataStore.entityType(mediaId) ?: return null
        metadataStore.songAlias(mediaId, original)?.let { alias ->
            val usable = !original || if (entityType == LocalizedEntityType.SONG) {
                active.catalogResolver.isOriginalSongAliasUsable(active.mode, mediaId, alias, allowHostStorefrontLookup = false)
            } else {
                active.catalogResolver.matchesEntityTarget(
                    active.mode, mediaId, entityType, alias.language, allowHostStorefrontLookup = false,
                )
            }
            if (usable) return alias.takeIf { resolution === active }
        }
        if (original && entityType == LocalizedEntityType.ARTIST) {
            // A derived name must remain replaceable when more credits or a direct hit arrive.
            return active.catalogResolver.cachedLocalizedMetadata(
                active.mode, entityType, mediaId, metadataStore.derivedArtistAlias(mediaId),
            )?.takeIf { resolution === active }
        }
        val warmed = active.catalogResolver.cachedLocalizedMetadata(active.mode, entityType, mediaId) ?: return null
        return synchronized(aliasLock) {
            if (resolution === active) metadataStore.cacheAlias(mediaId, warmed, original) else null
        }
    }

    private fun request(
        ids: Collection<String>,
        priority: RequestPriority,
        allowAccountRegionLookup: Boolean,
    ) {
        if (resolution == null || ids.isEmpty()) return
        if (Looper.myLooper() == runtime.mainHandler.looper) {
            resolution?.ensureOverrides(ids, priority, allowAccountRegionLookup)
        } else {
            runtime.mainHandler.post { resolution?.ensureOverrides(ids, priority, allowAccountRegionLookup) }
        }
    }

    private fun requestCurrentSong(id: String) {
        if (resolution == null || id.isBlank()) return
        if (Looper.myLooper() == runtime.mainHandler.looper) resolution?.ensureCurrentSong(id)
        else runtime.mainHandler.post { resolution?.ensureCurrentSong(id) }
    }

    fun prefetchStandaloneQueue(tracks: Sequence<Pair<String, PlaybackTrack>>) {
        if (resolution == null) return
        val ids = tracks.filter { (id, track) -> track.catalogId == id || metadataStore.hasVerifiedCatalogId(id) }
            .distinctBy { it.first }.take(AppleInternalCatalogResolver.LOCALIZED_BATCH_SIZE)
            .map { (id, track) ->
                metadataStore.record(id, LocalizedEntityType.SONG, AccountMetadata(
                    title = track.title.takeIf(String::isNotBlank), artist = track.artist.takeIf(String::isNotBlank),
                    trackType = "songs",
                ))
                id
            }.toList()
        request(ids, RequestPriority.VISIBLE, allowAccountRegionLookup = false)
    }
}
