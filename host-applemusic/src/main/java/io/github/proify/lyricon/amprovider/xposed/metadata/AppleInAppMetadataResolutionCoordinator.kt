package io.github.proify.lyricon.amprovider.xposed

import com.juren233.hyperlyricsenhanced.common.lyric.AppleOriginalMetadataPolicy
import dev.amenhancer.module.config.TitleCorrectionMode
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.CatalogPage
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.LocalizedEntityType
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.RequestPriority

/** Resolves verified catalog rows outside their bind and commits one alias per ID. */
internal class AppleInAppMetadataResolutionCoordinator(
    val catalogResolver: AppleInternalCatalogResolver,
    private val metadataStore: AppleMetadataOverrideStore,
    val mode: TitleCorrectionMode,
    private val isActive: () -> Boolean,
    private val onResolved: (String) -> Unit,
    private val accountRegionQuery: (String, (CatalogResult<CatalogPage>) -> Unit) -> Unit =
        catalogResolver::queryAccountRegionSong,
) {
    private val selection = mode.contentUiLanguageSelection
    private val original = mode == TitleCorrectionMode.ORIGINAL_HYPER
    private val pending = mutableSetOf<String>()
    private val currentRequested = mutableSetOf<String>()
    private val accountLookupInFlight = mutableSetOf<String>()

    init {
        if (original) {
            metadataStore.verifiedAccountMetadata().forEach { (id, account) ->
                if (metadataStore.entityType(id) == LocalizedEntityType.SONG) {
                    catalogResolver.rememberOriginalRegionalEvidence(account)
                }
            }
        }
    }

    fun ensureOverrides(mediaIds: Collection<String>, priority: RequestPriority) {
        ensure(mediaIds, priority, allowAccountRegionLookup = false)
    }

    fun ensureCurrentSong(
        mediaId: String,
        priority: RequestPriority = RequestPriority.VISIBLE,
    ) {
        val id = mediaId.trim()
        if (id.isEmpty()) return
        ensure(listOf(id), priority, allowAccountRegionLookup = true)
    }

    private fun ensure(
        mediaIds: Collection<String>,
        priority: RequestPriority,
        allowAccountRegionLookup: Boolean,
    ) {
        val ids = mediaIds.filterTo(linkedSetOf(), metadataStore::hasVerifiedCatalogId)
        if (ids.isEmpty()) return
        if (original) {
            ids.forEach { id ->
                metadataStore.accountMetadata(id)?.let(catalogResolver::rememberOriginalRegionalEvidence)
            }
        }
        catalogResolver.promotePendingRequests(ids, priority)
        val lookups = mutableListOf<AppleInternalCatalogResolver.LocalizedLookup>()
        ids.forEach { id ->
            val type = metadataStore.entityType(id) ?: return@forEach
            if (metadataStore.hasPublishedAlias(id, original)) return@forEach
            if (id in pending) {
                if (allowAccountRegionLookup) currentRequested.add(id)
                return@forEach
            }
            pending.add(id)
            if (allowAccountRegionLookup) currentRequested.add(id)
            register(id, type, priority, lookups)
        }
        if (lookups.isNotEmpty()) resolveLookups(lookups, priority)
    }

    private fun register(
        id: String,
        type: LocalizedEntityType,
        priority: RequestPriority,
        lookups: MutableList<AppleInternalCatalogResolver.LocalizedLookup>,
    ) {
        if (!original || type != LocalizedEntityType.SONG) {
            lookups += AppleInternalCatalogResolver.LocalizedLookup(id, emptyList(), type)
            return
        }
        val account = metadataStore.accountMetadata(id)
        if (account != null && AppleOriginalMetadataPolicy.originalLanguage(account.genres, account.isrc) != null) {
            lookups += AppleInternalCatalogResolver.LocalizedLookup(id, emptyList(), type)
            return
        }
        val fallbackEligible = account != null &&
            AppleOriginalMetadataPolicy.isOriginalRegionalFallbackEligible(account.genres, account.isrc)
        if (fallbackEligible) {
            resolveCachedOrFallback(id, priority)
            return
        }
        if (catalogResolver.canUseOriginalLocalizedCache(mode, id, type)) {
            catalogResolver.resolveCachedOriginalLocalizedMetadata(mode, id) { alias ->
                finishPending(id)
                commitCachedAlias(id, alias)
            }
            return
        }
        lookups += AppleInternalCatalogResolver.LocalizedLookup(id, emptyList(), type)
    }

    private fun resolveCachedOrFallback(id: String, priority: RequestPriority) {
        catalogResolver.resolveCachedOriginalLocalizedMetadata(mode, id) { alias ->
            val current = currentRequested.remove(id)
            if (!isActive()) {
                finishPending(id)
                return@resolveCachedOriginalLocalizedMetadata
            }
            if (alias != null && catalogResolver.isOriginalSongAliasUsable(mode, id, alias)) {
                finishPending(id)
                if (metadataStore.commitSongAlias(id, alias, original)) onResolved(id)
                return@resolveCachedOriginalLocalizedMetadata
            }
            val latest = metadataStore.accountMetadata(id)
            if (latest != null && AppleOriginalMetadataPolicy.originalLanguage(latest.genres, latest.isrc) != null) {
                resolveLookups(
                    listOf(AppleInternalCatalogResolver.LocalizedLookup(id, emptyList(), LocalizedEntityType.SONG)),
                    priority,
                )
                return@resolveCachedOriginalLocalizedMetadata
            }
            if (latest == null || !AppleOriginalMetadataPolicy.isOriginalRegionalFallbackEligible(latest.genres, latest.isrc)) {
                finishPending(id)
                return@resolveCachedOriginalLocalizedMetadata
            }
            if (catalogResolver.originalRegionalLanguage(latest) != null) {
                resolveLookups(
                    listOf(AppleInternalCatalogResolver.LocalizedLookup(id, emptyList(), LocalizedEntityType.SONG)),
                    priority,
                )
                return@resolveCachedOriginalLocalizedMetadata
            }
            if (!current) {
                finishPending(id)
                return@resolveCachedOriginalLocalizedMetadata
            }
            requestAccountRegionLookup(id, priority)
        }
    }

    private fun commitCachedAlias(id: String, alias: AppleInternalCatalogResolver.Alias?) {
        if (!isActive() || alias == null || !catalogResolver.isOriginalSongAliasUsable(mode, id, alias)) return
        if (metadataStore.commitSongAlias(id, alias, original)) onResolved(id)
    }

    private fun requestAccountRegionLookup(id: String, priority: RequestPriority) {
        if (!accountLookupInFlight.add(id)) return
        val account = metadataStore.accountMetadata(id)
        if (account == null ||
            !AppleOriginalMetadataPolicy.isOriginalRegionalFallbackEligible(account.genres, account.isrc) ||
            catalogResolver.accountRegionLookupBackedOff(id)
        ) {
            accountLookupInFlight.remove(id)
            finishPending(id)
            return
        }
        catalogResolver.checkAccountRegionLookupNegative(id) { negative ->
            if (!isActive() || negative) {
                accountLookupInFlight.remove(id)
                finishPending(id)
                return@checkAccountRegionLookupNegative
            }
            accountRegionQuery(id) { result ->
                if (!isActive()) {
                    accountLookupInFlight.remove(id)
                    finishPending(id)
                    return@accountRegionQuery
                }
                accountLookupInFlight.remove(id)
                handleAccountRegionResult(id, priority, result)
            }
        }
    }

    private fun handleAccountRegionResult(
        id: String,
        priority: RequestPriority,
        result: CatalogResult<CatalogPage>,
    ) {
        when (val outcome = evaluateAccountRegionSong(id, result)) {
            is AccountRegionSongResult.Strong -> {
                val account = metadataStore.accountMetadata(id) ?: return finishPending(id)
                val confirmed = account.copy(
                    title = account.title ?: outcome.metadata.title,
                    artist = account.artist ?: outcome.metadata.artist,
                    album = account.album ?: outcome.metadata.album,
                    genres = (outcome.metadata.genres + account.genres).distinct(),
                    isrc = outcome.metadata.isrc ?: account.isrc,
                    durationMillis = outcome.metadata.durationMillis ?: account.durationMillis,
                    trackType = LocalizedEntityType.SONG.path,
                    explicit = outcome.metadata.explicit ?: account.explicit,
                    albumCatalogId = account.albumCatalogId ?: outcome.metadata.albumCatalogId,
                )
                metadataStore.record(id, LocalizedEntityType.SONG, confirmed)
                catalogResolver.rememberOriginalRegionalEvidence(metadataStore.accountMetadata(id) ?: confirmed)
                resolveLookups(
                    listOf(AppleInternalCatalogResolver.LocalizedLookup(id, emptyList(), LocalizedEntityType.SONG)),
                    priority,
                )
            }
            is AccountRegionSongResult.Negative -> {
                outcome.metadata?.let { metadata ->
                    val account = metadataStore.accountMetadata(id)
                    if (account != null) {
                        catalogResolver.rememberOriginalRegionalEvidence(
                            account.copy(
                                genres = (metadata.genres + account.genres).distinct(),
                                isrc = metadata.isrc,
                                trackType = LocalizedEntityType.SONG.path,
                            )
                        )
                    }
                }
                catalogResolver.markAccountRegionLookupNegative(id)
                finishPending(id)
            }
            AccountRegionSongResult.Inconclusive -> {
                catalogResolver.rememberAccountRegionLookupFailure(id)
                finishPending(id)
            }
        }
    }

    private fun resolveLookups(
        lookups: List<AppleInternalCatalogResolver.LocalizedLookup>,
        priority: RequestPriority,
    ) {
        catalogResolver.resolveManyForContentUiLanguage(lookups, selection, priority) { id, alias ->
            finishPending(id)
            if (isActive() && alias != null) {
                val type = metadataStore.entityType(id) ?: return@resolveManyForContentUiLanguage
                if (catalogResolver.matchesEntityTarget(mode, id, type, alias.language)) {
                    val committed = if (type == LocalizedEntityType.SONG) {
                        metadataStore.commitSongAlias(id, alias, original)
                    } else {
                        metadataStore.commitAlias(id, alias, original)
                    }
                    if (committed) onResolved(id)
                }
            }
        }
    }

    private fun finishPending(id: String) {
        pending.remove(id)
        currentRequested.remove(id)
    }
}
