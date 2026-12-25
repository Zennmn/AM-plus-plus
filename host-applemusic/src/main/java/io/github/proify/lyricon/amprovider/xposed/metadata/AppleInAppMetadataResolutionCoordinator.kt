package io.github.proify.lyricon.amprovider.xposed

import com.juren233.hyperlyricsenhanced.common.lyric.AppleOriginalMetadataPolicy
import dev.amenhancer.module.config.TitleCorrectionMode
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.CatalogPage
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.LocalizedEntityType
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.RequestPriority
import io.github.proify.lyricon.amprovider.xposed.AppleMetadataResolutionEngine.isCompleteEntityAlias
import io.github.proify.lyricon.amprovider.xposed.AppleMetadataResolutionEngine.sameText

/** Resolves verified catalog rows outside their bind and commits one alias per ID. */
internal class AppleInAppMetadataResolutionCoordinator(
    val catalogResolver: AppleInternalCatalogResolver,
    private val metadataStore: AppleMetadataOverrideStore,
    val mode: TitleCorrectionMode,
    private val isActive: () -> Boolean,
    private val onResolved: (String) -> Unit,
    private val accountRegionQuery: (
        Collection<String>,
        RequestPriority,
        (List<String>, CatalogResult<CatalogPage>) -> Unit,
    ) -> Unit = { ids, priority, callback ->
        catalogResolver.queryAccountRegionSongs(ids, priority, callback)
    },
) {
    private val selection = mode.contentUiLanguageSelection
    private val original = mode == TitleCorrectionMode.ORIGINAL_HYPER
    private val pending = mutableSetOf<String>()
    private val currentRequested = mutableSetOf<String>()
    private val accountLookupInFlight = mutableSetOf<String>()
    private val missingAlbums = mutableSetOf<String>()
    private val missingSongs = mutableSetOf<String>()

    init {
        if (original) {
            metadataStore.verifiedAccountMetadata().forEach { (id, account) ->
                if (metadataStore.entityType(id) == LocalizedEntityType.SONG) {
                    catalogResolver.rememberOriginalRegionalEvidence(account)
                }
            }
        }
    }

    fun ensureOverrides(
        mediaIds: Collection<String>,
        priority: RequestPriority,
        allowAccountRegionLookup: Boolean = priority == RequestPriority.VISIBLE,
    ) {
        ensure(mediaIds, priority, allowAccountRegionLookup)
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
        val fallbackIds = mutableListOf<String>()
        ids.forEach { id ->
            val type = metadataStore.entityType(id) ?: return@forEach
            if (metadataStore.hasPublishedAlias(id, original)) return@forEach
            if (id in pending) {
                if (allowAccountRegionLookup) currentRequested.add(id)
                return@forEach
            }
            pending.add(id)
            if (allowAccountRegionLookup) currentRequested.add(id)
            register(id, type, lookups, fallbackIds)
        }
        if (lookups.isNotEmpty()) resolveLookups(lookups, priority)
        if (fallbackIds.isNotEmpty()) resolveCachedOrFallbacks(fallbackIds, priority)
    }

    private fun register(
        id: String,
        type: LocalizedEntityType,
        lookups: MutableList<AppleInternalCatalogResolver.LocalizedLookup>,
        fallbackIds: MutableList<String>,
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
            fallbackIds += id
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

    private fun resolveCachedOrFallbacks(ids: List<String>, priority: RequestPriority) {
        catalogResolver.resolveCachedOriginalLocalizedMetadataBatch(mode, ids) { aliases ->
            if (!isActive()) {
                ids.forEach(::finishPending)
                return@resolveCachedOriginalLocalizedMetadataBatch
            }
            val lookups = mutableListOf<AppleInternalCatalogResolver.LocalizedLookup>()
            val accountLookupIds = mutableListOf<String>()
            ids.forEach { id ->
                val current = currentRequested.remove(id)
                val alias = aliases[id]
                if (alias != null && catalogResolver.isOriginalSongAliasUsable(mode, id, alias)) {
                    finishPending(id)
                    commitSong(id, alias)
                    return@forEach
                }
                val latest = metadataStore.accountMetadata(id)
                if (latest != null && AppleOriginalMetadataPolicy.originalLanguage(latest.genres, latest.isrc) != null) {
                    lookups += AppleInternalCatalogResolver.LocalizedLookup(id, emptyList(), LocalizedEntityType.SONG)
                    return@forEach
                }
                if (latest == null ||
                    !AppleOriginalMetadataPolicy.isOriginalRegionalFallbackEligible(latest.genres, latest.isrc)
                ) {
                    finishPending(id)
                    return@forEach
                }
                if (catalogResolver.originalRegionalLanguage(latest) != null) {
                    lookups += AppleInternalCatalogResolver.LocalizedLookup(id, emptyList(), LocalizedEntityType.SONG)
                    return@forEach
                }
                if (!current) {
                    finishPending(id)
                    return@forEach
                }
                accountLookupIds += id
            }
            if (lookups.isNotEmpty()) resolveLookups(lookups, priority)
            if (accountLookupIds.isNotEmpty()) requestAccountRegionLookups(accountLookupIds, priority)
        }
    }

    private fun commitCachedAlias(id: String, alias: AppleInternalCatalogResolver.Alias?) {
        if (!isActive() || alias == null || !catalogResolver.isOriginalSongAliasUsable(mode, id, alias)) return
        commitSong(id, alias)
    }

    private fun commitSong(id: String, alias: AppleInternalCatalogResolver.Alias) {
        missingSongs.remove(id)
        if (!metadataStore.commitSongAlias(id, alias, original)) return
        onResolved(id)
        metadataStore.albumIdForSong(id)?.let(::tryCommitDerivedAlbumIfEligible)
        val account = metadataStore.accountMetadata(id)
        if (sameText(alias.album, account?.album) || sameText(alias.artist, account?.artist)) {
            tryCommitSongFromCachedAlbum(id, alias.language)
        }
    }

    private fun requestAccountRegionLookups(ids: Collection<String>, priority: RequestPriority) {
        val eligible = ids.filterTo(linkedSetOf()) { id ->
            if (!accountLookupInFlight.add(id)) return@filterTo false
            val account = metadataStore.accountMetadata(id)
            if (account == null ||
                !AppleOriginalMetadataPolicy.isOriginalRegionalFallbackEligible(account.genres, account.isrc) ||
                catalogResolver.accountRegionLookupBackedOff(id)
            ) {
                accountLookupInFlight.remove(id)
                finishPending(id)
                false
            } else {
                true
            }
        }
        if (eligible.isEmpty()) return
        catalogResolver.checkAccountRegionLookupNegatives(eligible) { negatives ->
            if (!isActive()) {
                eligible.forEach { id ->
                    accountLookupInFlight.remove(id)
                    finishPending(id)
                }
                return@checkAccountRegionLookupNegatives
            }
            negatives.forEach { id ->
                accountLookupInFlight.remove(id)
                finishPending(id)
            }
            val pendingIds = eligible.filterNot(negatives::contains)
            if (pendingIds.isEmpty()) return@checkAccountRegionLookupNegatives
            accountRegionQuery(pendingIds, priority) { resultIds, result ->
                handleAccountRegionResults(resultIds, priority, result)
            }
        }
    }

    private fun handleAccountRegionResults(
        ids: List<String>,
        priority: RequestPriority,
        result: CatalogResult<CatalogPage>,
    ) {
        val lookups = mutableListOf<AppleInternalCatalogResolver.LocalizedLookup>()
        val negativeIds = mutableListOf<String>()
        ids.forEach { id ->
            accountLookupInFlight.remove(id)
            if (!isActive()) {
                finishPending(id)
                return@forEach
            }
            if (result == CatalogResult.Missing) {
                finishPending(id)
                return@forEach
            }
            val latest = metadataStore.accountMetadata(id)
            if (latest != null &&
                AppleOriginalMetadataPolicy.originalLanguage(latest.genres, latest.isrc) != null
            ) {
                lookups += AppleInternalCatalogResolver.LocalizedLookup(id, emptyList(), LocalizedEntityType.SONG)
                return@forEach
            }
            when (val outcome = evaluateAccountRegionSong(id, result)) {
                is AccountRegionSongResult.Strong -> {
                    val account = latest
                    if (account == null) {
                        finishPending(id)
                        return@forEach
                    }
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
                    lookups += AppleInternalCatalogResolver.LocalizedLookup(id, emptyList(), LocalizedEntityType.SONG)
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
                    negativeIds += id
                    finishPending(id)
                }
                AccountRegionSongResult.Inconclusive -> {
                    catalogResolver.rememberAccountRegionLookupFailure(id)
                    finishPending(id)
                }
            }
        }
        if (lookups.isNotEmpty()) resolveLookups(lookups, priority)
        if (negativeIds.isNotEmpty()) catalogResolver.markAccountRegionLookupsNegative(negativeIds)
    }

    private fun resolveLookups(
        lookups: List<AppleInternalCatalogResolver.LocalizedLookup>,
        priority: RequestPriority,
    ) {
        catalogResolver.resolveManyForContentUiLanguage(lookups, selection, priority) { id, alias ->
            finishPending(id)
            if (!isActive()) return@resolveManyForContentUiLanguage
            val type = metadataStore.entityType(id) ?: return@resolveManyForContentUiLanguage
            if (alias != null) {
                if (!catalogResolver.matchesEntityTarget(mode, id, type, alias.language)) return@resolveManyForContentUiLanguage
                when (type) {
                    LocalizedEntityType.SONG -> commitSong(id, alias)
                    LocalizedEntityType.ALBUM -> {
                        commitAlbum(id, alias)
                        if (hasUntranslatedAlbumTitle(id, alias)) tryCommitDerivedAlbum(id, alias.language)
                    }
                    else -> if (metadataStore.commitAlias(id, alias, original)) onResolved(id)
                }
            } else if (type == LocalizedEntityType.SONG) {
                val language = catalogResolver.entityTarget(mode, id, type)?.language
                    ?: return@resolveManyForContentUiLanguage
                missingSongs.add(id)
                tryCommitSongFromCachedAlbum(id, language)
            } else if (type == LocalizedEntityType.ALBUM) {
                val language = catalogResolver.isAlbumTargetMissing(mode, id, metadataStore.accountMetadata(id))
                if (language != null) {
                    missingAlbums.add(id)
                    tryCommitDerivedAlbum(id, language)
                }
            }
        }
    }

    private fun tryCommitSongFromCachedAlbum(id: String, language: String) {
        val albumId = metadataStore.albumIdForSong(id) ?: return
        fun currentAlbum() = metadataStore.songAlias(albumId, original)?.takeIf { it.language == language }
        val album = currentAlbum()
        if (album != null) {
            tryCommitSongFromAlbum(id, albumId, album)
        } else {
            catalogResolver.resolveCachedAlbumAlias(selection, albumId, language) { cached ->
                val resolved = currentAlbum() ?: cached ?: return@resolveCachedAlbumAlias
                tryCommitSongFromAlbum(id, albumId, resolved)
            }
        }
    }

    private fun tryCommitSongFromAlbum(songId: String, albumId: String, album: AppleInternalCatalogResolver.Alias) {
        // Keep account evidence, the album link and the cache write consistent with record().
        val changed = synchronized(metadataStore) {
            if (!isActive() || metadataStore.albumIdForSong(songId) != albumId) return
            val current = metadataStore.resolvedSongAlias(songId, original)
            val matchesTarget = when {
                current == null && songId !in missingSongs -> false
                current != null && current.language != album.language -> false
                current != null && original -> catalogResolver.isOriginalSongAliasUsable(mode, songId, current)
                else -> catalogResolver.matchesEntityTarget(mode, songId, LocalizedEntityType.SONG, album.language)
            }
            if (!matchesTarget) return
            val upgraded = metadataStore.songAliasFromAlbum(songId, albumId, album, current) ?: return
            if (current == null) {
                metadataStore.commitSongAlbumFallback(songId, upgraded, original)
            } else {
                val committed = metadataStore.commitSongAlias(songId, upgraded, original)
                if (committed) catalogResolver.cacheLocalizedAlias(mode, LocalizedEntityType.SONG, songId, upgraded)
                committed
            }
        }
        if (changed) onResolved(songId)
    }

    private fun commitAlbum(albumId: String, alias: AppleInternalCatalogResolver.Alias) {
        if (metadataStore.commitAlias(albumId, alias, original)) onResolved(albumId)
        metadataStore.songIdsForAlbum(albumId).forEach { tryCommitSongFromAlbum(it, albumId, alias) }
    }

    private fun hasUntranslatedAlbumTitle(albumId: String, alias: AppleInternalCatalogResolver.Alias?): Boolean {
        val accountTitle = metadataStore.accountMetadata(albumId)?.title?.trim().orEmpty()
        return alias != null && accountTitle.isNotEmpty() && alias.title.trim() == accountTitle
    }

    private fun tryCommitDerivedAlbumIfEligible(albumId: String) {
        if (albumId in missingAlbums) {
            tryCommitDerivedAlbum(albumId)
            return
        }
        val current = metadataStore.songAlias(albumId, original)
        if (hasUntranslatedAlbumTitle(albumId, current)) {
            tryCommitDerivedAlbum(albumId, current?.language)
        }
    }

    private fun tryCommitDerivedAlbum(albumId: String, knownLanguage: String? = null) {
        if (!isActive()) return
        val current = metadataStore.songAlias(albumId, original)
        if (metadataStore.hasPublishedAlias(albumId, original) && !hasUntranslatedAlbumTitle(albumId, current)) return
        val language = knownLanguage
            ?: catalogResolver.isAlbumTargetMissing(mode, albumId, metadataStore.accountMetadata(albumId))
            ?: return
        val derived = metadataStore.derivedAlbumAlias(albumId, language, original) { songId ->
            catalogResolver.cachedLocalizedMetadata(mode, LocalizedEntityType.SONG, songId)
        } ?: return
        if (!isCompleteEntityAlias(LocalizedEntityType.ALBUM, derived)) return
        if (!catalogResolver.matchesEntityTarget(mode, albumId, LocalizedEntityType.ALBUM, derived.language)) return
        catalogResolver.cacheLocalizedAlias(mode, LocalizedEntityType.ALBUM, albumId, derived)
        missingAlbums.remove(albumId)
        commitAlbum(albumId, derived)
    }

    private fun finishPending(id: String) {
        pending.remove(id)
        currentRequested.remove(id)
    }
}
