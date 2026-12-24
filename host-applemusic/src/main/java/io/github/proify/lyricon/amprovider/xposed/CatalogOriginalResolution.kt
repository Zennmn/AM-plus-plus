package io.github.proify.lyricon.amprovider.xposed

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

internal fun AppleInternalCatalogResolver.tryIsrcFallback(request: LocalizedRequest): Boolean {
    if (request.entityType != LocalizedEntityType.SONG) return false
    val account = accountMetadata(request.mediaId) ?: return false
    val isrc = fallbackIsrc(account) ?: return false
    enqueueLockedIsrcFallback(request) { done ->
        queryByIsrc(isrc, request.storefront, request.language, account) { outcome ->
            val result = if (outcome is CatalogResult.Hit && accountMetadata(request.mediaId) != account) {
                CatalogResult.Ambiguous
            } else {
                outcome
            }
            finishRegionalRequest(request, result, fromNetwork = true, account = account)
            done()
        }
    }
    return true
}
