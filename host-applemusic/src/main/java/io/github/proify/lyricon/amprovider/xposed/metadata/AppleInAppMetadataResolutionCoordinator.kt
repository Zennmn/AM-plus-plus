package io.github.proify.lyricon.amprovider.xposed

import dev.amenhancer.module.config.TitleCorrectionMode
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.LocalizedEntityType
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.RequestPriority

/** Resolves verified catalog rows outside their bind and commits one alias per ID. */
internal class AppleInAppMetadataResolutionCoordinator(
    val catalogResolver: AppleInternalCatalogResolver,
    private val metadataStore: AppleMetadataOverrideStore,
    val mode: TitleCorrectionMode,
    private val isActive: () -> Boolean,
    private val onResolved: (String) -> Unit,
) {
    private val selection = mode.contentUiLanguageSelection
    private val original = mode == TitleCorrectionMode.ORIGINAL_HYPER
    private val pending = mutableSetOf<String>()

    fun ensureOverrides(mediaIds: Collection<String>, priority: RequestPriority) {
        val ids = mediaIds.filterTo(linkedSetOf(), metadataStore::hasVerifiedCatalogId)
        if (ids.isEmpty()) return
        catalogResolver.promotePendingRequests(ids, priority)
        val lookups = mutableListOf<AppleInternalCatalogResolver.LocalizedLookup>()
        ids.forEach { id ->
            val type = metadataStore.entityType(id) ?: return@forEach
            if (metadataStore.hasPublishedAlias(id, original) || !pending.add(id)) return@forEach
            if (catalogResolver.canUseOriginalLocalizedCache(mode, id, type)) {
                catalogResolver.resolveCachedOriginalLocalizedMetadata(mode, id) { alias ->
                    pending.remove(id)
                    if (!isActive() || alias == null || !catalogResolver.isOriginalSongAliasUsable(mode, id, alias)) return@resolveCachedOriginalLocalizedMetadata
                    if (metadataStore.commitSongAlias(id, alias, original)) onResolved(id)
                }
            } else {
                lookups += AppleInternalCatalogResolver.LocalizedLookup(id, emptyList(), type)
            }
        }
        if (lookups.isEmpty()) return
        catalogResolver.resolveManyForContentUiLanguage(lookups, selection, priority) { id, alias ->
            pending.remove(id)
            if (isActive() && alias != null) {
                val type = checkNotNull(metadataStore.entityType(id))
                if (!catalogResolver.matchesEntityTarget(mode, id, type, alias.language)) return@resolveManyForContentUiLanguage
                val committed = if (type == LocalizedEntityType.SONG) metadataStore.commitSongAlias(id, alias, original)
                    else metadataStore.commitAlias(id, alias, original)
                if (committed) onResolved(id)
            }
        }
    }
}
