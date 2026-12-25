package io.github.proify.lyricon.amprovider.xposed

import com.juren233.hyperlyricsenhanced.common.lyric.AppleOriginalMetadataPolicy
import dev.amenhancer.module.config.TitleCorrectionMode
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.Alias
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.CatalogPage
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.LocalizedEntityType
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.LocalizedRequest
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.Companion.localizedMetadataCacheKey
import io.github.proify.lyricon.amprovider.xposed.AppleMetadataResolutionEngine.fallbackIsrc
import io.github.proify.lyricon.amprovider.xposed.AppleMetadataResolutionEngine.isCompleteEntityAlias
import io.github.proify.lyricon.amprovider.xposed.AppleMetadataResolutionEngine.isCompleteSongAlias
import io.github.proify.lyricon.amprovider.xposed.AppleMetadataResolutionEngine.isEquivalentSongAlias

internal sealed interface CatalogResult<out T> {
    data class Hit<T>(val value: T) : CatalogResult<T>
    sealed interface Negative : CatalogResult<Nothing>
    data object Missing : Negative
    data object Ambiguous : Negative
    data object Unchanged : Negative
    data object Failed : Negative
}

/** Terminal negatives and transient backoff share the same bounded memory cache. */
internal class CatalogMissCache(private val now: () -> Long) {
    private data class Key(val request: String, val account: AccountMetadata?)
    private data class Entry(val result: CatalogResult.Negative, val expiresAt: Long)
    private val entries = object : LinkedHashMap<Key, Entry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, Entry>?): Boolean = size > 4096
    }

    @Synchronized
    fun get(request: String, account: AccountMetadata?): CatalogResult.Negative? {
        val failed = get(Key(request, null))
        if (failed == CatalogResult.Failed) return failed
        return get(Key(request, account))
    }

    private fun get(key: Key): CatalogResult.Negative? {
        val entry = entries[key] ?: return null
        if (now() < entry.expiresAt) return entry.result
        entries.remove(key)
        return null
    }

    @Synchronized
    fun put(request: String, account: AccountMetadata?, result: CatalogResult.Negative) {
        val failed = result == CatalogResult.Failed
        val ttl = if (failed) 5_000L else 24 * 60 * 60 * 1_000L
        entries[Key(request, if (failed) null else account)] = Entry(result, now() + ttl)
    }

    @Synchronized
    fun remove(request: String) {
        entries.keys.removeAll { it.request == request }
    }
}

internal fun directCatalogAlias(
    response: CatalogResult<CatalogPage>,
    lookupIds: List<String>,
    entityType: LocalizedEntityType,
): CatalogResult<Alias> = when (response) {
    CatalogResult.Failed -> CatalogResult.Failed
    CatalogResult.Missing -> CatalogResult.Missing
    CatalogResult.Ambiguous, CatalogResult.Unchanged -> CatalogResult.Ambiguous
    is CatalogResult.Hit -> {
        val page = response.value
        val matches = lookupIds.flatMap { page.entitiesById[it].orEmpty() }
        val entity = matches.singleOrNull()
        when {
            matches.size > 1 -> CatalogResult.Ambiguous
            entity == null -> if (page.complete) CatalogResult.Missing else CatalogResult.Ambiguous
            entity.metadata.trackType != entityType.path -> CatalogResult.Ambiguous
            !isCompleteEntityAlias(entityType, entity.alias) -> CatalogResult.Ambiguous
            else -> CatalogResult.Hit(entity.alias)
        }
    }
}

internal fun AppleInternalCatalogResolver.createRegionalRequest(
    lookup: AppleInternalCatalogResolver.LocalizedLookup,
    selection: Int,
    target: AppleInternalCatalogResolver.CatalogRequestLocalization,
    priority: AppleInternalCatalogResolver.RequestPriority,
): LocalizedRequest? {
    val mediaId = catalogEntityId(lookup.mediaId, lookup.entityType.path) ?: return null
    val ids = if (lookup.entityType == LocalizedEntityType.SONG) listOf(mediaId) else
        (listOf(mediaId) + lookup.lookupIds).mapNotNull { catalogEntityId(it, lookup.entityType.path) }.distinct()
            .take(AppleInternalCatalogResolver.LOCALIZED_BATCH_SIZE)
    val cacheKey = localizedMetadataCacheKey(selection, lookup.entityType, mediaId, target.language)
    return LocalizedRequest(
        cacheKey = cacheKey,
        requestKey = if (ids.size == 1) cacheKey else "$cacheKey:" + ids.joinToString(","),
        mediaId = mediaId,
        lookupIds = ids,
        entityType = lookup.entityType,
        storefront = target.storefront,
        language = target.language,
        priority = priority,
        selection = selection,
    )
}

internal fun AppleInternalCatalogResolver.resolveRegionalRequests(
    requests: List<LocalizedRequest>,
    onResolved: (String, Alias?) -> Unit,
) {
    val uncached = ArrayList<LocalizedRequest>()
    requests.distinctBy(LocalizedRequest::requestKey).forEach { request ->
        val account = accountMetadata(request.mediaId)
        if (catalogMisses.get(request.requestKey, account) != null) {
            onResolved(request.mediaId, null)
            return@forEach
        }
        val cached = synchronized(localizedCache) { localizedCache[request.cacheKey] }
            ?.takeIf { request.entityType != LocalizedEntityType.ALBUM || isCompleteEntityAlias(request.entityType, it) }
        if (cached != null) {
            val result = regionalAliasForDisplay(request, cached, account)
            if (result == CatalogResult.Unchanged) catalogMisses.put(request.requestKey, account, CatalogResult.Unchanged)
            onResolved(request.mediaId, (result as? CatalogResult.Hit)?.value)
            return@forEach
        }
        rememberRequestPriority(request.mediaId, request.priority)
        val ownsRequest = synchronized(localizedInFlight) {
            val callbacks = localizedInFlight.getOrPut(request.requestKey) { mutableListOf() }
            callbacks.add { alias -> onResolved(request.mediaId, alias) }
            callbacks.size == 1
        }
        if (ownsRequest) uncached += request
        else promotePendingRequests(listOf(request.mediaId), request.priority)
    }
    if (uncached.isEmpty()) return
    persistentLocalizedCache.getMany(uncached.map(LocalizedRequest::cacheKey)) { cached ->
        uncached.forEach { request ->
            val alias = cached[request.cacheKey]
                ?.takeIf { request.entityType != LocalizedEntityType.ALBUM || isCompleteEntityAlias(request.entityType, it) }
            if (alias != null) finishRegionalRequest(request, CatalogResult.Hit(alias))
            else enqueueLocalizedRequest(request)
        }
    }
}

private fun regionalAliasForDisplay(
    request: LocalizedRequest,
    alias: Alias,
    account: AccountMetadata?,
): CatalogResult<Alias> = when {
    request.entityType != LocalizedEntityType.SONG -> CatalogResult.Hit(alias)
    !isCompleteSongAlias(alias) -> CatalogResult.Ambiguous
    isEquivalentSongAlias(alias, account) -> CatalogResult.Unchanged
    else -> CatalogResult.Hit(alias)
}

internal fun AppleInternalCatalogResolver.finishRegionalRequest(
    request: LocalizedRequest,
    outcome: CatalogResult<Alias>,
    fromNetwork: Boolean = false,
    account: AccountMetadata? = accountMetadata(request.mediaId),
) {
    val result = if (outcome is CatalogResult.Hit) regionalAliasForDisplay(request, outcome.value, account) else outcome
    val alias = (result as? CatalogResult.Hit)?.value
    when (result) {
        is CatalogResult.Hit -> {
            synchronized(localizedCache) { localizedCache[request.cacheKey] = result.value }
            if (fromNetwork) persistentLocalizedCache.put(request.cacheKey, result.value)
        }
        is CatalogResult.Negative -> catalogMisses.put(request.requestKey, account, result)
    }
    val callbacks = synchronized(localizedInFlight) { localizedInFlight.remove(request.requestKey).orEmpty() }
    callbacks.forEach { callback -> callback(alias) }
}

internal fun AppleInternalCatalogResolver.tryGlobalAlbumFallback(request: LocalizedRequest): Boolean {
    if (request.entityType != LocalizedEntityType.ALBUM) return false
    if (request.storefront.equals(GLOBAL_FALLBACK_STOREFRONT, ignoreCase = true)) return false
    enqueueLocalizedRequest(request.copy(storefront = GLOBAL_FALLBACK_STOREFRONT))
    return true
}

internal fun AppleInternalCatalogResolver.tryGlobalSongFallback(request: LocalizedRequest): Boolean {
    if (request.entityType != LocalizedEntityType.SONG) return false
    if (request.storefront.equals(GLOBAL_FALLBACK_STOREFRONT, ignoreCase = true)) return false
    enqueueLocalizedRequest(request.copy(storefront = GLOBAL_FALLBACK_STOREFRONT, isGlobalSongFallback = true))
    return true
}

internal fun AppleInternalCatalogResolver.filterGlobalAlbumFallbackResult(
    request: LocalizedRequest,
    result: CatalogResult<Alias>,
): CatalogResult<Alias> {
    if (request.entityType != LocalizedEntityType.ALBUM ||
        !request.storefront.equals(GLOBAL_FALLBACK_STOREFRONT, ignoreCase = true) ||
        result !is CatalogResult.Hit
    ) return result
    val account = accountMetadata(request.mediaId) ?: return result
    val sameTitle = account.title?.trim().orEmpty() == result.value.title.trim()
    val sameArtist = account.artist?.trim().orEmpty() == result.value.artist.trim()
    return if (sameTitle && sameArtist) CatalogResult.Missing else result
}

private const val GLOBAL_FALLBACK_STOREFRONT = "us"

internal fun AppleInternalCatalogResolver.tryIsrcFallback(request: LocalizedRequest): Boolean {
    if (request.entityType != LocalizedEntityType.SONG) return false
    val account = accountMetadata(request.mediaId) ?: return false
    val isrc = fallbackIsrc(account)
    if (isrc == null && account.trackType != null && account.trackType != LocalizedEntityType.SONG.path) {
        return false
    }
    enqueueLockedIsrcFallback(request) { done ->
        if (isrc != null) {
            queryLocalizedIsrc(request, isrc, account, account, done)
        } else {
            queryAccountRegionSong(request.mediaId) { result ->
                handleAccountRegionIsrcSupplement(request, account, result, done)
            }
        }
    }
    return true
}

private fun AppleInternalCatalogResolver.queryLocalizedIsrc(
    request: LocalizedRequest,
    isrc: String,
    account: AccountMetadata,
    previousAccount: AccountMetadata,
    done: () -> Unit,
) {
    fun query(localizedAlbum: String?) {
        queryByIsrc(isrc, request.storefront, request.language, account, localizedAlbum) { outcome ->
            completeIsrcFallback(request, account, previousAccount, outcome, done)
        }
    }
    val albumId = account.albumCatalogId
    if (albumId == null) query(null)
    else resolveCachedAlbumAlias(request.selection, albumId, request.language) { query(it?.title) }
}

private fun AppleInternalCatalogResolver.completeIsrcFallback(
    request: LocalizedRequest,
    account: AccountMetadata,
    previousAccount: AccountMetadata,
    outcome: CatalogResult<Alias>,
    done: () -> Unit,
) {
    if ((outcome == CatalogResult.Missing || outcome == CatalogResult.Ambiguous) && tryGlobalSongFallback(request)) {
        done()
        return
    }
    val current = accountMetadata(request.mediaId)
    val result = if (outcome is CatalogResult.Hit && current != account && current != previousAccount) {
        CatalogResult.Ambiguous
    } else {
        outcome
    }
    finishRegionalRequest(request, result, fromNetwork = true, account = account)
    done()
}

private fun AppleInternalCatalogResolver.handleAccountRegionIsrcSupplement(
    request: LocalizedRequest,
    account: AccountMetadata,
    result: CatalogResult<CatalogPage>,
    done: () -> Unit,
) {
    val page = when (result) {
        is CatalogResult.Hit -> result.value
        CatalogResult.Failed -> {
            finishRegionalRequest(request, CatalogResult.Failed, fromNetwork = true, account = account)
            done()
            return
        }
        CatalogResult.Missing -> {
            completeIsrcFallback(request, account, account, CatalogResult.Missing, done)
            return
        }
        CatalogResult.Ambiguous, CatalogResult.Unchanged -> {
            finishRegionalRequest(request, CatalogResult.Failed, fromNetwork = true, account = account)
            done()
            return
        }
    }
    val entity = page.entities.firstOrNull { it.id == request.mediaId }
    if (entity == null) {
        val outcome = if (page.complete) CatalogResult.Missing else CatalogResult.Failed
        completeIsrcFallback(request, account, account, outcome, done)
        return
    }
    val remote = entity.metadata
    if (remote.trackType != LocalizedEntityType.SONG.path) {
        finishRegionalRequest(request, CatalogResult.Failed, fromNetwork = true, account = account)
        done()
        return
    }

    val supplemented = mergeFallbackAccountMetadata(account, remote)
    if (supplemented != account) recordAccountMetadata(request.mediaId, supplemented)
    val originalMode = contentUiLanguageSelection == TitleCorrectionMode.ORIGINAL_HYPER.contentUiLanguageSelection
    if (originalMode && !originalFallbackMetadataSafe(supplemented, request.language)) {
        rememberOriginalRegionalEvidence(supplemented)
        finishRegionalRequest(request, CatalogResult.Missing, fromNetwork = true, account = supplemented)
        done()
        return
    }

    val isrc = fallbackIsrc(supplemented)
    if (isrc == null) {
        if (originalMode) rememberOriginalRegionalEvidence(supplemented)
        completeIsrcFallback(request, supplemented, account, CatalogResult.Missing, done)
        return
    }
    queryLocalizedIsrc(request, isrc, supplemented, account, done)
}

internal fun mergeFallbackAccountMetadata(
    account: AccountMetadata,
    remote: AccountMetadata,
): AccountMetadata = account.copy(
    title = account.title?.takeIf(String::isNotBlank) ?: remote.title,
    artist = account.artist?.takeIf(String::isNotBlank) ?: remote.artist,
    album = account.album?.takeIf(String::isNotBlank) ?: remote.album,
    genres = (account.genres + remote.genres).distinct(),
    isrc = remote.isrc?.takeIf { AppleOriginalMetadataPolicy.normalizeIsrc(it) != null } ?: account.isrc,
    durationMillis = account.durationMillis?.takeIf { it > 0L } ?: remote.durationMillis,
    trackType = account.trackType ?: LocalizedEntityType.SONG.path,
    explicit = account.explicit ?: remote.explicit,
    albumCatalogId = account.albumCatalogId ?: remote.albumCatalogId,
)

internal fun originalFallbackMetadataSafe(account: AccountMetadata, targetLanguage: String): Boolean =
    !AppleOriginalMetadataPolicy.hasConflictingRegionalEvidence(account.genres, account.isrc) &&
        AppleOriginalMetadataPolicy.originalLanguage(account.genres, account.isrc) == targetLanguage
