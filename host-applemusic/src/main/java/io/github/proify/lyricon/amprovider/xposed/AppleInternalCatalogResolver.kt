package io.github.proify.lyricon.amprovider.xposed

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.juren233.hyperlyricsenhanced.BuildConfig
import com.juren233.hyperlyricsenhanced.common.RootConstants
import com.juren233.hyperlyricsenhanced.common.lyric.AppleOriginalMetadataPolicy
import dev.amenhancer.module.config.TitleCorrectionMode
import java.lang.reflect.Method
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

private fun sanitizeCacheNamespace(raw: String): String = raw
    .trim()
    .lowercase()
    .replace(Regex("[^a-z0-9_-]"), "_")
    .trim('_')
    .ifBlank { "default_v1" }

internal class AppleInternalCatalogResolver(
    context: Context,
    internal val classLoader: ClassLoader,
    internal val hookResolver: AppleMusicHookResolver,
    internal val mainHandler: Handler,
    cacheNamespace: String = "original_hyper_v1",
    internal val accountMetadata: (String) -> AccountMetadata? = { null },
    internal val recordAccountMetadata: (String, AccountMetadata) -> Unit = { _, _ -> },
    internal val onPersistentCacheWarm: (Int) -> Unit = {},
) {
    /**
     * Catalog response parsing is pure CPU work once the host response has been snapshotted.
     * Keep this executor private to the resolver so no host object or UI callback escapes the
     * explicit main/CPU boundary.
     */
    internal val catalogBackgroundExecutor: Executor = Executors.newFixedThreadPool(
        2,
    ) { task ->
        Thread(task, "AM++ Catalog CPU").apply { isDaemon = true }
    }
    internal val catalogResponseDispatcher = AppleCatalogResponseWorkDispatcher(
        mainExecutor = Executor { runnable ->
            mainHandler.post(runnable)
        },
        backgroundExecutor = catalogBackgroundExecutor,
        isMainThread = { Looper.myLooper() == Looper.getMainLooper() },
    )
    internal val cacheNamespace = sanitizeCacheNamespace(cacheNamespace)
    internal val persistentLocalizedCache = AppleLocalizedMetadataCache(
        context = context,
        mainHandler = mainHandler,
        databaseName = "hyperlyricsenhanced_apple_metadata_${this.cacheNamespace}.db",
    )
    internal val persistentOriginalCache = AppleOriginalMetadataCache(
        context = context,
        mainHandler = mainHandler,
        databaseName = "hyperlyricsenhanced_apple_original_metadata_${this.cacheNamespace}.db",
        artistRegionPreferencesName =
            "hyperlyricsenhanced_apple_original_artist_regions_${this.cacheNamespace}",
    )
    internal val resolvedCatalogHolder by lazy {
        hookResolver.resolveClass(AppleMusicHookPoint.MEDIA_API_REPOSITORY_HOLDER_CLASS)
    }
    internal val catalogMisses = CatalogMissCache(android.os.SystemClock::elapsedRealtime)
    /**
     * Artist-region evidence is shared only after a confirmed song resolution.
     * Storefront-localized artist display names are not original-region evidence.
     */
    internal val originalArtistLanguageCache = Collections.synchronizedMap(
        object : LinkedHashMap<String, String>(128, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > 2_048
        })
    internal val originalEntityPending = LinkedHashMap<String, OriginalEntityRequest>()
    internal var originalEntityBatchScheduled = false
    internal var originalEntityBatchesRunning = 0
    internal var originalEntityBackgroundBatchesRunning = 0
    internal val localizedCache = object : LinkedHashMap<String, Alias>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Alias>?): Boolean =
            size > LOCALIZED_CACHE_SIZE
    }
    internal val localizedArtistAliasCache =
        object : LinkedHashMap<String, Alias>(32, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, Alias>?,
            ): Boolean = size > LOCALIZED_ARTIST_ALIAS_CACHE_SIZE
        }
    internal val localizedInFlight =
        mutableMapOf<String, MutableList<(Alias?) -> Unit>>()
    internal val localizedPending = LinkedHashMap<String, LocalizedRequest>()
    internal var localizedBatchScheduled = false
    internal var localizedBatchesRunning = 0
    internal var localizedBackgroundBatchesRunning = 0
    internal val accountRegionPending = LinkedHashMap<Long, AccountRegionLookupRequest>()
    internal var accountRegionBatchScheduled = false
    internal var accountRegionBatchesRunning = 0
    internal var accountRegionRequestSequence = 0L
    internal val lockedIsrcFallbackPending = mutableListOf<LockedIsrcFallbackTask>()
    internal var lockedIsrcFallbackRunning = 0
    internal val requestPriorityByMediaId =
        object : LinkedHashMap<String, RequestPriority>(256, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, RequestPriority>?,
            ): Boolean = size > REQUEST_PRIORITY_CACHE_SIZE
        }
    internal val warmedSelections = mutableSetOf<Int>()
    internal val warmingSelections = mutableSetOf<Int>()
    @Volatile
    internal var persistentLocalizedCacheEnabled = true
    internal var catalogAccess: CatalogAccess? = null
    @Volatile
    internal var contentUiLanguageSelection =
        RootConstants.DEFAULT_HOOK_APPLE_MUSIC_CONTENT_UI_LANGUAGE

    /**
     * Prepares the selected metadata profile without changing Apple Music's account storefront.
     *
     * Fixed-region requests are scoped by [CatalogRequestLocalization] inside [queryResponse]
     * and are tagged with [CATALOG_REQUEST_TOKEN_PARAM].  Mutating MediaApi here would affect
     * ordinary Apple Music catalog traffic, so this method intentionally only records the
     * selection and warms the profile's display cache.
     */
    fun applyContentUiLanguage(selection: Int) {
        contentUiLanguageSelection = selection
        warmPersistentLocalizedCache(selection)
    }

    fun setPersistentLocalizedCacheEnabled(enabled: Boolean) {
        val wasEnabled = persistentLocalizedCacheEnabled
        persistentLocalizedCacheEnabled = enabled
        persistentLocalizedCache.setEnabled(enabled)
        persistentOriginalCache.setEnabled(enabled)
        if (enabled) {
            warmPersistentOriginalCache()
            if (!wasEnabled) {
                synchronized(warmedSelections) {
                    warmedSelections.remove(contentUiLanguageSelection)
                }
                synchronized(warmingSelections) {
                    warmingSelections.remove(contentUiLanguageSelection)
                }
            }
            warmPersistentLocalizedCache(contentUiLanguageSelection)
        }
    }

    fun cachedLocalizedArtist(selection: Int, artistKeys: Collection<String>): Alias? {
        val languageTags = languageTagsForContentUiLanguage(selection)
        val keys = artistKeys.flatMap { key ->
            languageTags.map { language -> artistCacheKey(selection, key, language) } +
                if (languageTags.size == 1) listOf(artistCacheKey(selection, key)) else emptyList()
        }
        return synchronized(localizedArtistAliasCache) {
            keys.firstNotNullOfOrNull(localizedArtistAliasCache::get)
        }
    }

    /** Reads the current mode's warmed entries without consulting the host or SQLite. */
    internal fun cachedLocalizedMetadata(
        mode: TitleCorrectionMode,
        entityType: LocalizedEntityType,
        mediaId: String,
        derivedArtist: Alias? = null,
    ): Alias? {
        val id = catalogEntityId(mediaId, entityType.path) ?: return null
        val song = entityType == LocalizedEntityType.SONG
        val account = accountMetadata(id)
        if (mode == TitleCorrectionMode.ORIGINAL_HYPER && entityType == LocalizedEntityType.ARTIST) {
            return cachedOriginalArtist(id, account ?: return null, derivedArtist)
        }
        val language = entityTarget(mode, id, entityType, account, allowHostStorefrontLookup = false)?.language
        if (language == null) {
            return if (song) cachedOriginalLocalizedMetadata(mode, id, account) else null
        }
        val key = localizedMetadataCacheKey(mode.contentUiLanguageSelection, entityType, id, language)
        val alias = synchronized(localizedCache) { localizedCache[key] } ?: return null
        if (alias.language != language || !AppleMetadataResolutionEngine.isCompleteEntityAlias(entityType, alias)) return null
        if (!song) return alias
        return alias.takeUnless { AppleMetadataResolutionEngine.isEquivalentSongAlias(it, account) }
    }

    private fun cachedOriginalArtist(id: String, account: AccountMetadata, derived: Alias?): Alias? {
        if (AppleOriginalMetadataPolicy.hasConflictingRegionalEvidence(account.genres, null)) return null
        val target = AppleOriginalMetadataPolicy.originalLanguage(account.genres, null)
        val languages = target?.let(::listOf) ?: AppleMetadataResolutionEngine.ORIGINAL_CACHE_LANGUAGES
        val selection = TitleCorrectionMode.ORIGINAL_HYPER.contentUiLanguageSelection
        val type = LocalizedEntityType.ARTIST
        val current = synchronized(localizedCache) {
            languages.mapNotNull { language ->
                localizedCache[localizedMetadataCacheKey(selection, type, id, language)]
                    ?.takeIf { it.language == language && it.title.isNotBlank() }
            }
        }
        if (current.size > 1) return null
        // Older Original builds stored artist entities directly by catalog ID.
        val alias = current.singleOrNull() ?: persistentOriginalCache.cached(originalDirectEntityCacheKey(type, id))
            ?: derived ?: return null
        if (alias.language !in languages || alias.title.isBlank()) return null
        val storefront = storefrontForOriginalLanguage(alias.language) ?: return null
        if (AppleMetadataResolutionEngine.accountLocaleMatches(alias.language, storefront, accountLocale(false))) return null
        return alias
    }

    internal fun isAlbumTargetMissing(
        mode: TitleCorrectionMode,
        albumId: String,
        account: AccountMetadata?,
    ): String? {
        val id = catalogEntityId(albumId, LocalizedEntityType.ALBUM.path) ?: return null
        val target = entityTarget(mode, id, LocalizedEntityType.ALBUM, account) ?: return null
        val key = localizedMetadataCacheKey(mode.contentUiLanguageSelection, LocalizedEntityType.ALBUM, id, target.language)
        return target.language.takeIf { catalogMisses.get(key, account) == CatalogResult.Missing }
    }

    internal fun resolveCachedAlbumAlias(selection: Int, albumId: String, language: String, onResult: (Alias?) -> Unit) {
        val key = localizedMetadataCacheKey(selection, LocalizedEntityType.ALBUM, albumId, language)
        fun usable(alias: Alias?) = alias?.takeIf {
            it.language == language && AppleMetadataResolutionEngine.isCompleteEntityAlias(LocalizedEntityType.ALBUM, it)
        }
        val alias = synchronized(localizedCache) { usable(localizedCache[key]) }
        if (alias != null) onResult(alias)
        else persistentLocalizedCache.getMany(listOf(key)) { entries ->
            val cached = synchronized(localizedCache) {
                usable(localizedCache[key]) ?: usable(entries[key])?.also { localizedCache[key] = it }
            }
            onResult(cached)
        }
    }

    internal fun cacheLocalizedAlias(
        mode: TitleCorrectionMode,
        entityType: LocalizedEntityType,
        mediaId: String,
        alias: Alias,
    ) {
        val key = localizedMetadataCacheKey(mode.contentUiLanguageSelection, entityType, mediaId, alias.language)
        catalogMisses.remove(key)
        synchronized(localizedCache) { localizedCache[key] = alias }
        persistentLocalizedCache.put(key, alias)
    }

    internal fun canUseOriginalLocalizedCache(
        mode: TitleCorrectionMode,
        mediaId: String,
        entityType: LocalizedEntityType,
    ): Boolean {
        if (mode != TitleCorrectionMode.ORIGINAL_HYPER || entityType != LocalizedEntityType.SONG) return false
        val id = catalogEntityId(mediaId, entityType.path) ?: return false
        val account = accountMetadata(id) ?: return false
        return AppleOriginalMetadataPolicy.originalLanguage(account.genres, account.isrc) == null &&
            !AppleOriginalMetadataPolicy.hasConflictingRegionalEvidence(account.genres, account.isrc)
    }

    internal fun isOriginalSongAliasUsable(
        mode: TitleCorrectionMode,
        mediaId: String,
        alias: Alias,
        allowHostStorefrontLookup: Boolean = true,
    ): Boolean {
        if (mode != TitleCorrectionMode.ORIGINAL_HYPER) return false
        val id = catalogEntityId(mediaId, LocalizedEntityType.SONG.path) ?: return false
        val account = accountMetadata(id)
        val target = entityTarget(mode, id, LocalizedEntityType.SONG, account, allowHostStorefrontLookup = allowHostStorefrontLookup)
        if (target != null) {
            return alias.language == target.language && AppleMetadataResolutionEngine.isCompleteSongAlias(alias) &&
                !AppleMetadataResolutionEngine.isEquivalentSongAlias(alias, account)
        }
        return AppleMetadataResolutionEngine.originalCacheAliasUsable(alias, account, accountLocale(allowHostStorefrontLookup))
    }

    internal fun resolveCachedOriginalLocalizedMetadata(
        mode: TitleCorrectionMode,
        mediaId: String,
        onResolved: (Alias?) -> Unit,
    ) {
        val id = catalogEntityId(mediaId, LocalizedEntityType.SONG.path)
        if (id == null || !canUseOriginalLocalizedCache(mode, id, LocalizedEntityType.SONG)) {
            onResolved(null)
            return
        }
        val keys = AppleMetadataResolutionEngine.ORIGINAL_CACHE_LANGUAGES.map { language ->
            localizedMetadataCacheKey(mode.contentUiLanguageSelection, LocalizedEntityType.SONG, id, language)
        }
        persistentLocalizedCache.getMany(keys) { entries ->
            val account = accountMetadata(id)
            val alias = originalLocalizedAlias(id, mode, account, allowHostStorefrontLookup = true) { key -> entries[key] }
            onResolved(alias)
        }
    }

    internal fun resolveCachedOriginalLocalizedMetadataBatch(
        mode: TitleCorrectionMode,
        mediaIds: Collection<String>,
        onResolved: (Map<String, Alias?>) -> Unit,
    ) {
        val requested = mediaIds.asSequence()
            .map(String::trim)
            .filter(String::isNotEmpty)
            .distinct()
            .toList()
        if (requested.isEmpty()) {
            onResolved(emptyMap())
            return
        }
        val normalized = requested.mapNotNull { raw ->
            catalogEntityId(raw, LocalizedEntityType.SONG.path)?.let { raw to it }
        }.toMap()
        val eligible = normalized.filter { (_, id) ->
            canUseOriginalLocalizedCache(mode, id, LocalizedEntityType.SONG)
        }
        if (eligible.isEmpty()) {
            onResolved(requested.associateWith { null })
            return
        }
        val keysByRaw = eligible.mapValues { (_, id) ->
            AppleMetadataResolutionEngine.ORIGINAL_CACHE_LANGUAGES.map { language ->
                localizedMetadataCacheKey(mode.contentUiLanguageSelection, LocalizedEntityType.SONG, id, language)
            }
        }
        persistentLocalizedCache.getMany(keysByRaw.values.flatten().distinct()) { entries ->
            val aliases = requested.associateWith { raw ->
                val id = normalized[raw]
                val keys = keysByRaw[raw]
                if (id == null || keys == null ||
                    !canUseOriginalLocalizedCache(mode, id, LocalizedEntityType.SONG)
                ) {
                    null
                } else {
                    val account = accountMetadata(id)
                    originalLocalizedAlias(id, mode, account, allowHostStorefrontLookup = true) { key ->
                        entries[key]
                    }
                }
            }
            onResolved(aliases)
        }
    }

    private fun cachedOriginalLocalizedMetadata(
        mode: TitleCorrectionMode,
        mediaId: String,
        account: AccountMetadata?,
    ): Alias? {
        if (!canUseOriginalLocalizedCache(mode, mediaId, LocalizedEntityType.SONG)) return null
        return originalLocalizedAlias(mediaId, mode, account, allowHostStorefrontLookup = false) { key ->
            synchronized(localizedCache) { localizedCache[key] }
        }
    }

    private fun originalLocalizedAlias(
        mediaId: String,
        mode: TitleCorrectionMode,
        account: AccountMetadata?,
        allowHostStorefrontLookup: Boolean,
        read: (String) -> Alias?,
    ): Alias? {
        val accountLocale = accountLocale(allowHostStorefrontLookup)
        val candidates = AppleMetadataResolutionEngine.ORIGINAL_CACHE_LANGUAGES.mapNotNull { language ->
            val key = localizedMetadataCacheKey(mode.contentUiLanguageSelection, LocalizedEntityType.SONG, mediaId, language)
            read(key)?.takeIf {
                it.language == language && AppleMetadataResolutionEngine.originalCacheAliasUsable(it, account, accountLocale)
            }
        }
        return candidates.singleOrNull()
    }

    fun rememberLocalizedArtist(
        selection: Int,
        artistKeys: Collection<String>,
        localizedArtist: String,
        language: String? = null,
    ) {
        if (localizedArtist.isBlank()) return
        val alias = Alias(title = "", artist = localizedArtist, language = "", album = "")
        val entries = artistKeys
            .map { artistCacheKey(selection, it, language) }
            .distinct()
            .associateWith { alias }
        if (entries.isEmpty()) return
        val changedEntries = synchronized(localizedArtistAliasCache) {
            entries.filter { (key, value) -> localizedArtistAliasCache[key] != value }
                .also(localizedArtistAliasCache::putAll)
        }
        persistentLocalizedCache.putMany(changedEntries)
    }

    internal fun entityTarget(
        mode: TitleCorrectionMode,
        mediaId: String,
        entityType: LocalizedEntityType,
        account: AccountMetadata? = accountMetadata(mediaId),
        allowHostStorefrontLookup: Boolean = true,
    ): CatalogRequestLocalization? =
        AppleMetadataResolutionEngine.entityTarget(
            mode = mode,
            catalogId = mediaId,
            type = entityType,
            account = account,
            originalRegionalLanguage = { originalRegionalLanguage(it) },
        ) {
            accountLocale(allowHostStorefrontLookup)
        }

    internal fun originalRegionalLanguage(account: AccountMetadata?): String? {
        if (account == null) return null
        if (!AppleOriginalMetadataPolicy.isOriginalRegionalFallbackEligible(account.genres, account.isrc)) return null
        val keys = OriginalRegionalEvidence.keys(account)
        val album = keys.album?.let(persistentOriginalCache::cachedRegionalEvidence)
        if (album != null) return regionalEvidenceLanguage(album)
        val artist = keys.artist?.let(persistentOriginalCache::cachedRegionalEvidence) ?: return null
        return regionalEvidenceLanguage(artist)
    }

    internal fun rememberOriginalRegionalEvidence(account: AccountMetadata) {
        val entries = OriginalRegionalEvidence.entries(account)
        if (entries.isNotEmpty()) persistentOriginalCache.rememberRegionalEvidence(entries)
    }

    private fun regionalEvidenceLanguage(evidence: String): String? =
        evidence.takeIf { it != ORIGINAL_REGION_CONFLICT && it in AppleMetadataResolutionEngine.ORIGINAL_CACHE_LANGUAGES }

    private fun accountLocale(allowHostStorefrontLookup: Boolean): Pair<String?, String?> {
        val observed = observedAccountLocalization
        val storefront = observed?.first ?: if (allowHostStorefrontLookup && Looper.myLooper() == Looper.getMainLooper()) {
            readAccountStorefront()
        } else null
        return storefront to (observed?.second ?: Locale.getDefault().toLanguageTag())
    }

    private fun regionalRequest(
        lookup: LocalizedLookup,
        selection: Int,
        priority: RequestPriority,
    ): LocalizedRequest? {
        val mode = TitleCorrectionMode.entries.firstOrNull { it.contentUiLanguageSelection == selection }
        val target = if (mode != null) {
            entityTarget(mode, lookup.mediaId, lookup.entityType)
        } else {
            val storefront = storefrontForContentUiLanguage(selection) ?: return null
            val language = languageTagForContentUiLanguage(selection) ?: return null
            CatalogRequestLocalization(storefront, language)
        } ?: return null
        return createRegionalRequest(lookup, selection, target, priority)
    }

    fun matchesEntityTarget(
        mode: TitleCorrectionMode,
        mediaId: String,
        entityType: LocalizedEntityType,
        language: String,
        allowHostStorefrontLookup: Boolean = true,
    ): Boolean = entityTarget(mode, mediaId, entityType, allowHostStorefrontLookup = allowHostStorefrontLookup)?.language == language

    fun resolveOriginalEntityForLanguage(
        mediaId: String,
        lookupIds: Collection<String>,
        entityType: LocalizedEntityType,
        language: String,
        priority: RequestPriority = RequestPriority.ACTIVE_PAGE,
        onResolved: (Alias?) -> Unit,
    ) {
        if (entityType == LocalizedEntityType.SONG) {
            onResolved(null)
            return
        }
        rememberRequestPriority(mediaId, priority)
        val targetLanguage = supportedOriginalLanguageOrNull(language)
        if (targetLanguage == null) {
            ProviderLogger.info(
                "Apple 原地区元数据查询忽略: id=$mediaId, entityType=$entityType, " +
                    "reason=unsupported_language, language=$language"
            )
            onResolved(null)
            return
        }
        val storefront = requireNotNull(storefrontForOriginalLanguage(targetLanguage))
        val ids = (listOf(mediaId) + lookupIds)
            .map(String::trim)
            .filter { it.isNotEmpty() && it.all(Char::isDigit) }
            .distinct()
        if (ids.isEmpty()) {
            onResolved(null)
            return
        }
        val requestKey = "$entityType:$targetLanguage:$mediaId:${ids.joinToString(",")}"
        if (catalogMisses.get(requestKey, null) != null) {
            onResolved(null)
            return
        }
        val directCacheKey = originalDirectEntityCacheKey(entityType, mediaId)
        persistentOriginalCache.getFirst(
            keys = originalEntityCacheLookupKeys(
                entityType = entityType,
                mediaId = mediaId,
                lookupIds = ids,
                languages = listOf(targetLanguage),
            ),
            accept = { alias -> alias.language == targetLanguage && alias.title.isNotBlank() },
            onResult = { hit ->
                if (hit != null) {
                    if (hit.key != directCacheKey) {
                        // Promote verified alternate keys to the current direct key.
                        persistentOriginalCache.put(directCacheKey, hit.alias)
                    }
                    onResolved(hit.alias)
                    return@getFirst
                }
                enqueueOriginalEntityRequest(
                    OriginalEntityRequest(
                        requestKey = requestKey,
                        mediaId = mediaId,
                        lookupIds = ids,
                        entityType = entityType,
                        language = targetLanguage,
                        storefront = storefront,
                        directCacheKey = directCacheKey,
                        priority = currentRequestPriority(mediaId, priority),
                        callbacks = listOf(onResolved),
                    )
                )
            },
        )
    }

    fun resolveCachedOriginalEntity(
        mediaId: String,
        entityType: LocalizedEntityType,
        onResolved: (Alias?) -> Unit,
        lookupIds: Collection<String> = emptyList(),
    ) {
        val normalizedId = mediaId.trim()
        if (entityType == LocalizedEntityType.SONG || catalogNumericId(normalizedId) == null) {
            onResolved(null)
            return
        }
        val directKey = originalDirectEntityCacheKey(entityType, normalizedId)
        persistentOriginalCache.getFirst(
            keys = originalEntityCacheLookupKeys(
                entityType = entityType,
                mediaId = normalizedId,
                lookupIds = lookupIds,
            ),
            onResult = { hit ->
                val validAlias = hit?.alias
                if (validAlias != null && hit.key != directKey) {
                    // Promote compatibility/alternate-ID hits so subsequent home builders use the
                    // same fast direct path as the library page.
                    persistentOriginalCache.put(directKey, validAlias)
                }
                onResolved(validAlias)
            },
        )
    }

    /**
     * Reads only the warmed/visited memory entries for the current ID and compatibility IDs.
     * SQLite remains asynchronous in [resolveCachedOriginalEntity].
     */
    fun cachedOriginalEntity(
        mediaId: String,
        entityType: LocalizedEntityType,
        lookupIds: Collection<String> = emptyList(),
    ): Alias? {
        val normalizedId = mediaId.trim()
        if (entityType == LocalizedEntityType.SONG || catalogNumericId(normalizedId) == null) return null
        val keys = originalEntityCacheLookupKeys(
            entityType = entityType,
            mediaId = normalizedId,
            lookupIds = lookupIds,
        )
        val directKey = originalDirectEntityCacheKey(entityType, normalizedId)
        val hit = keys.firstNotNullOfOrNull { key ->
            persistentOriginalCache.cached(key)?.let { alias -> AppleOriginalMetadataCache.CacheHit(key, alias) }
        }
        if (hit != null && hit.key != directKey) {
            persistentOriginalCache.put(directKey, hit.alias)
        }
        return hit?.alias
    }

    fun cachedOriginalArtistRegion(artistKeys: Collection<String>): String? {
        val keys = artistKeys.map(String::trim).filter(String::isNotEmpty).distinct()
        keys.firstNotNullOfOrNull(originalArtistLanguageCache::get)?.let { return it }
        val persisted = persistentOriginalCache.cachedArtistRegion(keys) ?: return null
        val canonical = supportedOriginalLanguageOrNull(persisted) ?: return null
        keys.forEach { key -> originalArtistLanguageCache[key] = canonical }
        return canonical
    }

    fun rememberOriginalArtistRegion(artistKeys: Collection<String>, language: String) {
        val canonical = supportedOriginalLanguageOrNull(language) ?: return
        val keys = artistKeys.map(String::trim).filter(String::isNotEmpty).distinct()
        if (keys.isEmpty()) return
        keys.forEach { key -> originalArtistLanguageCache[key] = canonical }
        persistentOriginalCache.rememberArtistRegion(keys, canonical)
    }

    internal fun accountRegionLookupBackedOff(catalogId: String): Boolean =
        catalogMisses.get(accountRegionLookupBackoffKey(catalogId), null) != null

    internal fun rememberAccountRegionLookupFailure(catalogId: String) {
        catalogMisses.put(accountRegionLookupBackoffKey(catalogId), null, CatalogResult.Failed)
    }

    internal fun checkAccountRegionLookupNegative(
        catalogId: String,
        onResult: (Boolean) -> Unit,
    ) = persistentOriginalCache.checkAccountLookupNegative(catalogId, onResult)

    internal fun checkAccountRegionLookupNegatives(
        catalogIds: Collection<String>,
        onResult: (Set<String>) -> Unit,
    ) = persistentOriginalCache.checkAccountLookupNegatives(catalogIds, onResult)

    internal fun markAccountRegionLookupNegative(catalogId: String) =
        persistentOriginalCache.rememberAccountLookupNegative(catalogId)

    internal fun markAccountRegionLookupsNegative(catalogIds: Collection<String>) =
        persistentOriginalCache.rememberAccountLookupNegatives(catalogIds)

    fun resolveForContentUiLanguage(
        mediaId: String,
        selection: Int,
        priority: RequestPriority = RequestPriority.ACTIVE_PAGE,
        onResolved: (Alias?) -> Unit,
    ) = resolveForContentUiLanguage(
        mediaId = mediaId,
        lookupIds = listOf(mediaId),
        entityType = LocalizedEntityType.SONG,
        selection = selection,
        priority = priority,
        onResolved = onResolved,
    )

    fun resolveForContentUiLanguage(
        mediaId: String,
        lookupIds: Collection<String>,
        entityType: LocalizedEntityType,
        selection: Int,
        priority: RequestPriority = RequestPriority.ACTIVE_PAGE,
        onResolved: (Alias?) -> Unit,
    ) {
        resolveManyForContentUiLanguage(
            lookups = listOf(LocalizedLookup(mediaId, lookupIds, entityType)),
            selection = selection,
            priority = priority,
        ) { resolvedId, alias ->
            if (resolvedId == mediaId) onResolved(alias)
        }
    }

    fun resolveManyForContentUiLanguage(
        lookups: Collection<LocalizedLookup>,
        selection: Int,
        priority: RequestPriority = RequestPriority.ACTIVE_PAGE,
        onResolved: (mediaId: String, alias: Alias?) -> Unit,
    ) {
        val requests = lookups.distinctBy { it.mediaId to it.entityType }.mapNotNull { lookup ->
            regionalRequest(lookup, selection, priority) ?: run {
                onResolved(lookup.mediaId, null)
                null
            }
        }
        resolveRegionalRequests(requests, onResolved)
    }

    fun promotePendingRequests(
        mediaIds: Collection<String>,
        priority: RequestPriority,
    ) {
        val normalizedIds = mediaIds.asSequence()
            .map(String::trim)
            .filter(String::isNotEmpty)
            .toSet()
        if (normalizedIds.isEmpty()) return
        if (priority == RequestPriority.BACKGROUND) return
        normalizedIds.forEach { mediaId -> rememberRequestPriority(mediaId, priority) }
        var localizedPromoted = 0
        synchronized(localizedPending) {
            localizedPending.entries.forEach { entry ->
                val request = entry.value
                if (request.mediaId in normalizedIds && request.priority.ordinal < priority.ordinal) {
                    entry.setValue(request.copy(priority = priority))
                    localizedPromoted += 1
                }
            }
        }
        var originalPromoted = 0
        synchronized(originalEntityPending) {
            originalEntityPending.entries.forEach { entry ->
                val request = entry.value
                if (request.mediaId in normalizedIds && request.priority.ordinal < priority.ordinal) {
                    entry.setValue(request.copy(priority = priority))
                    originalPromoted += 1
                }
            }
        }
        if (BuildConfig.DEBUG && (localizedPromoted > 0 || originalPromoted > 0)) {
            ProviderLogger.info(
                "Apple 元数据请求优先级提升: priority=$priority, ids=$normalizedIds, " +
                    "localized=$localizedPromoted, original=$originalPromoted"
            )
        }
        scheduleLocalizedBatchIfCapacity()
        scheduleOriginalEntityBatchIfCapacity()
    }

    internal data class CatalogAccess(
        val mediaApi: Any,
        val directQueryMethod: Method,
        val continuationType: Class<*>,
        val emptyCoroutineContext: Any,
    )

    /** Immutable values copied from the host response on the main thread. */
    internal data class CatalogResponseSnapshot(
        val entities: List<CatalogEntitySnapshot>,
        val complete: Boolean,
    )

    internal data class CatalogEntitySnapshot(
        val id: String?,
        val metadata: AccountMetadata,
    )

    internal data class CatalogPage(val entities: List<CatalogSong>, val complete: Boolean) {
        val entitiesById = entities.groupBy(CatalogSong::id)
    }

    internal data class CatalogSong(val id: String?, val alias: Alias, val metadata: AccountMetadata)

    internal data class LocalizedRequest(
        val cacheKey: String,
        val requestKey: String,
        val mediaId: String,
        val lookupIds: List<String>,
        val entityType: LocalizedEntityType,
        val storefront: String,
        val language: String,
        val priority: RequestPriority,
        val selection: Int,
        val isGlobalSongFallback: Boolean = false,
    )

    internal data class LockedIsrcFallbackTask(
        val request: LocalizedRequest,
        val start: (() -> Unit) -> Unit,
    )

    internal data class AccountRegionLookupRequest(
        val key: Long,
        val mediaIds: List<String>,
        val priority: RequestPriority,
        val callback: (List<String>, CatalogResult<CatalogPage>) -> Unit,
    )

    internal data class OriginalEntityRequest(
        val requestKey: String,
        val mediaId: String,
        val lookupIds: List<String>,
        val entityType: LocalizedEntityType,
        val language: String,
        val storefront: String,
        val directCacheKey: String,
        val priority: RequestPriority,
        val callbacks: List<(Alias?) -> Unit>,
    )

    data class CatalogRequestLocalization(val storefront: String, val language: String) {
        @Volatile internal var httpStatus: Int? = null
    }

    data class Alias(
        val title: String,
        val artist: String,
        val language: String,
        val album: String = "",
    )

    data class LocalizedLookup(
        val mediaId: String,
        val lookupIds: Collection<String>,
        val entityType: LocalizedEntityType,
    )

    enum class RequestPriority {
        BACKGROUND,
        ACTIVE_PAGE,
        VISIBLE,
    }

    enum class LocalizedEntityType(val path: String) {
        SONG("songs"),
        ALBUM("albums"),
        ARTIST("artists"),
        PLAYLIST("playlists"),
    }

    companion object {
        internal const val LOCALIZED_CACHE_SIZE = 4_096
        internal const val LOCALIZED_ARTIST_ALIAS_CACHE_SIZE = 2_048
        internal const val REQUEST_PRIORITY_CACHE_SIZE = 2_048
        internal const val ORIGINAL_METADATA_CACHE_SCHEMA = "V2"

        internal fun isCoroutineSuspended(value: Any?): Boolean =
            value is Enum<*> && value.name == "COROUTINE_SUSPENDED"

        internal fun originalDirectEntityCacheKey(
            entityType: LocalizedEntityType,
            mediaId: String,
        ): String = "$ORIGINAL_METADATA_CACHE_SCHEMA:$entityType:${mediaId.trim()}"

        internal fun accountRegionLookupBackoffKey(catalogId: String): String =
            "account-region:" + catalogId.trim()

        internal fun originalEntityCacheKey(
            entityType: LocalizedEntityType,
            language: String,
            mediaId: String,
        ): String =
            "$ORIGINAL_METADATA_CACHE_SCHEMA:$entityType:${language.trim()}:${mediaId.trim()}"

        /**
         * Direct keys are always tried first. The remaining keys cover aliases written before
         * direct entity keys were introduced and equivalent catalog IDs collected from the same
         * Media API object.
         */
        internal fun originalEntityCacheLookupKeys(
            entityType: LocalizedEntityType,
            mediaId: String,
            lookupIds: Collection<String> = emptyList(),
            languages: Collection<String> = ORIGINAL_LANGUAGE_PROBE_ORDER,
        ): List<String> {
            val ids = sequenceOf(mediaId)
                .plus(lookupIds.asSequence())
                .map(String::trim)
                .filter { it.isNotEmpty() && it.all(Char::isDigit) }
                .distinct()
                .toList()
            if (ids.isEmpty()) return emptyList()
            val directKeys = ids.map { id ->
                originalDirectEntityCacheKey(entityType, id)
            }
            val legacyKeys = ids.flatMap { id ->
                languages.flatMap { language ->
                    originalLanguageCacheKeyVariants(language).map { variant ->
                        originalEntityCacheKey(entityType, variant, id)
                    }
                }
            }
            return (directKeys + legacyKeys).distinct()
        }

        internal fun localizedMetadataCacheKey(
            selection: Int,
            entityType: LocalizedEntityType,
            mediaId: String,
            language: String? = null,
        ): String {
            val normalizedLanguage = language
                ?.trim()
                ?.takeIf(String::isNotEmpty)
                ?.replace('_', '-')
                ?.lowercase()
            val prefix = if (entityType == LocalizedEntityType.SONG) "$selection:SONG:V3" else "$selection:$entityType"
            return listOfNotNull(prefix, normalizedLanguage, mediaId.trim()).joinToString(":")
        }

        internal fun isLocalizedArtistAliasCacheKey(key: String): Boolean =
            ":ARTIST_ALIAS:" in key

        internal const val LOCALIZED_BATCH_SIZE = 50
        internal const val MAX_LOCALIZED_BATCHES_RUNNING = 4
        internal const val MAX_BACKGROUND_LOCALIZED_BATCHES_RUNNING = 2
        internal const val MAX_LOCKED_ISRC_FALLBACK_RUNNING = 2
        internal const val LOCALIZED_BATCH_DELAY_MS = 32L
        internal const val ACCOUNT_REGION_BATCH_SIZE = 50
        internal const val MAX_ACCOUNT_REGION_BATCHES_RUNNING = 2
        internal const val ACCOUNT_REGION_BATCH_DELAY_MS = LOCALIZED_BATCH_DELAY_MS
        internal const val ORIGINAL_ENTITY_BATCH_SIZE = 50
        internal const val MAX_ORIGINAL_ENTITY_BATCHES_RUNNING = 3
        internal const val MAX_BACKGROUND_ORIGINAL_ENTITY_BATCHES_RUNNING = 2
        internal const val ORIGINAL_ENTITY_BATCH_DELAY_MS = 32L
        internal const val QUERY_TIMEOUT_MS = 30_000L
        internal const val ARTIST_ALIAS_CACHE_SCHEMA = "V2"
        internal const val CATALOG_REQUEST_TOKEN_PARAM = "ampp_catalog_request"
        // Request tokens and observed account traffic belong to the host process across mode changes.
        internal val catalogRequestSequence = AtomicLong()
        internal val pendingCatalogRequests = ConcurrentHashMap<String, CatalogRequestLocalization>()
        @Volatile private var observedAccountLocalization: Pair<String, String?>? = null

        internal fun observedAccountStorefront(): String? = observedAccountLocalization?.first
        internal fun catalogRequestLocalization(token: String): CatalogRequestLocalization? = pendingCatalogRequests[token]
        internal fun pendingCatalogRequestCount(): Int = pendingCatalogRequests.size
        internal fun observeAccountCatalogRequest(storefront: String, language: String?) {
            observedAccountLocalization = storefront to language
        }
        internal val ORIGINAL_LANGUAGE_PROBE_ORDER = listOf(
            "ja-JP",
            "ko-KR",
            "zh-Hans-CN",
            "th-TH",
            "ru-RU",
            "uk-UA",
            "ar-SA",
            "he-IL",
            "hi-IN",
            "el-GR",
            "bg-BG",
        )

        internal fun originalLanguageCacheKeyVariants(language: String): List<String> = when (
            canonicalOriginalLanguage(language)
        ) {
            "zh-Hans-CN" -> listOf("zh-Hans-CN", "zh-CN", "zh-cn", "zh-hans-cn")
            else -> listOf(language, language.lowercase())
        }.distinct()

        internal fun selectNextRequestIndex(
            priorities: List<RequestPriority>,
        ): Int? {
            var selectedIndex: Int? = null
            var selectedPriority = RequestPriority.BACKGROUND
            priorities.forEachIndexed { index, priority ->
                if (selectedIndex == null || priority.ordinal > selectedPriority.ordinal) {
                    selectedIndex = index
                    selectedPriority = priority
                }
            }
            return selectedIndex
        }

        internal fun canStartRequest(
            priority: RequestPriority,
            totalRunning: Int,
            backgroundRunning: Int,
            maxRunning: Int,
            maxBackgroundRunning: Int,
        ): Boolean = totalRunning < maxRunning &&
            (
                priority != RequestPriority.BACKGROUND ||
                    backgroundRunning < maxBackgroundRunning
                )

        internal fun higherPriority(
            first: RequestPriority,
            second: RequestPriority,
        ): RequestPriority = if (first.ordinal >= second.ordinal) first else second

        internal fun canonicalOriginalLanguage(language: String): String {
            val normalized = language.trim()
            return when (normalized.lowercase()) {
                "zh-hans-cn", "zh-hant-hk", "zh-hant-tw", "zh-hk", "zh-mo", "zh-tw", "zh-cn" ->
                    "zh-Hans-CN"
                else -> normalized
            }
        }

        internal fun supportedOriginalLanguageOrNull(language: String): String? =
            canonicalOriginalLanguage(language).takeIf { canonical ->
                storefrontForOriginalLanguage(canonical) != null
            }

        internal fun storefrontForOriginalLanguage(language: String): String? = when (
            canonicalOriginalLanguage(language)
        ) {
            "ja-JP" -> "jp"
            "ko-KR" -> "kr"
            "zh-Hans-CN" -> "cn"
            "th-TH" -> "th"
            "ru-RU" -> "ru"
            "uk-UA" -> "ua"
            "ar-SA" -> "sa"
            "he-IL" -> "il"
            "hi-IN" -> "in"
            "el-GR" -> "gr"
            "bg-BG" -> "bg"
            else -> null
        }

        internal fun isLegacyTraditionalChineseLanguage(language: String): Boolean =
            language.trim().lowercase() in setOf(
                "zh-hant-hk",
                "zh-hant-tw",
                "zh-hk",
                "zh-mo",
                "zh-tw",
            )

        internal fun canonicalCachedOriginalAlias(alias: Alias): Alias? {
            if (isLegacyTraditionalChineseLanguage(alias.language)) return null
            val canonicalLanguage = supportedOriginalLanguageOrNull(alias.language) ?: return null
            if (alias.title.isBlank() && alias.artist.isBlank()) return null
            return if (canonicalLanguage == alias.language) alias
            else alias.copy(language = canonicalLanguage)
        }

        internal fun storefrontForContentUiLanguage(selection: Int): String? = when (selection) {
            RootConstants.APPLE_MUSIC_CONTENT_UI_LANGUAGE_ZH_HANS_CN -> "cn"
            RootConstants.APPLE_MUSIC_CONTENT_UI_LANGUAGE_ZH_HANS_US -> "us"
            RootConstants.APPLE_MUSIC_CONTENT_UI_LANGUAGE_ZH_HANT_HK -> "hk"
            RootConstants.APPLE_MUSIC_CONTENT_UI_LANGUAGE_ZH_HANT_TW -> "tw"
            RootConstants.APPLE_MUSIC_CONTENT_UI_LANGUAGE_KO_KR -> "kr"
            RootConstants.APPLE_MUSIC_CONTENT_UI_LANGUAGE_JA_JP -> "jp"
            RootConstants.APPLE_MUSIC_CONTENT_UI_LANGUAGE_NONE -> null
            else -> null
        }

        internal fun languageTagsForContentUiLanguage(selection: Int): List<String> = when (selection) {
            RootConstants.APPLE_MUSIC_CONTENT_UI_LANGUAGE_ZH_HANS_CN -> listOf("zh-Hans-CN")
            RootConstants.APPLE_MUSIC_CONTENT_UI_LANGUAGE_ZH_HANS_US ->
                listOf("zh-Hans", "zh-CN")
            RootConstants.APPLE_MUSIC_CONTENT_UI_LANGUAGE_ZH_HANT_HK -> listOf("zh-HK")
            RootConstants.APPLE_MUSIC_CONTENT_UI_LANGUAGE_ZH_HANT_TW -> listOf("zh-TW")
            RootConstants.APPLE_MUSIC_CONTENT_UI_LANGUAGE_KO_KR -> listOf("ko-KR")
            RootConstants.APPLE_MUSIC_CONTENT_UI_LANGUAGE_JA_JP -> listOf("ja-JP")
            else -> emptyList()
        }

        internal fun languageTagForContentUiLanguage(selection: Int): String? =
            languageTagsForContentUiLanguage(selection).firstOrNull()

        internal fun localizedStorefrontHeaderValue(
            storefront: String,
            currentValue: String?,
        ): String? {
            val storefrontId = when (storefront.trim().lowercase()) {
                "us" -> "143441"
                "gr" -> "143448"
                "jp" -> "143462"
                "hk" -> "143463"
                "cn" -> "143465"
                "kr" -> "143466"
                "in" -> "143467"
                "ru" -> "143469"
                "tw" -> "143470"
                "th" -> "143475"
                "sa" -> "143479"
                "il" -> "143491"
                "ua" -> "143492"
                "bg" -> "143526"
                else -> null
            } ?: return null
            val suffix = currentValue.orEmpty().dropWhile(Char::isDigit)
            return storefrontId + suffix
        }

        internal fun normalizedArtistNameKey(value: String): String = value
            .trim()
            .lowercase()
            .replace(Regex("\\s+"), " ")

        internal fun artistCacheKey(
            selection: Int,
            key: String,
            language: String? = null,
        ): String {
            val normalizedLanguage = language
                ?.trim()
                ?.takeIf(String::isNotEmpty)
                ?.replace('_', '-')
                ?.lowercase()
            return if (normalizedLanguage == null) {
                "$selection:ARTIST_ALIAS:$ARTIST_ALIAS_CACHE_SCHEMA:${key.trim()}"
            } else {
                "$selection:ARTIST_ALIAS:$ARTIST_ALIAS_CACHE_SCHEMA:" +
                    "$normalizedLanguage:${key.trim()}"
            }
        }

        internal fun storefrontFromContentPath(pathSegments: List<String>): String? = when {
            pathSegments.size >= 3 && pathSegments[0] == "v1" &&
                pathSegments[1] in setOf("catalog", "editorial", "recommendations") ->
                pathSegments[2].takeIf { it.length == 2 }
            else -> null
        }

        internal fun isCollaborationArtistName(artist: String): Boolean =
            collaborationArtistCache.isCollaboration(artist)

        internal val COLLABORATION_ARTIST_PATTERNS = listOf(
            Regex(
                "(?:^|[\\s(\\[])(?:feat\\.?|ft\\.?|featuring|with)(?:\\s|[:.)\\]])",
                RegexOption.IGNORE_CASE,
            ),
            Regex("\\s[&×]\\s"),
            Regex("\\s[xX]\\s"),
            Regex("[,、;/／]"),
        )

        internal val collaborationArtistCache = AppleCollaborationArtistCache { credit ->
            COLLABORATION_ARTIST_PATTERNS.any { pattern -> pattern.containsMatchIn(credit) }
        }

    }
}
