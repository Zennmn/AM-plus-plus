package io.github.proify.lyricon.amprovider.xposed

import com.juren233.hyperlyricsenhanced.common.lyric.AppleOriginalMetadataPolicy
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.Alias
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.LocalizedEntityType
import java.util.concurrent.ConcurrentHashMap

/** Host evidence survives mode changes. The published overlay belongs to the active mode. */
internal class AppleMetadataOverrideStore(
    private val onAccountObserved: ((String, AccountMetadata) -> Unit)? = null,
) {
    private data class Override(val alias: Alias, val published: Boolean)

    private val catalogTypes = ConcurrentHashMap<String, LocalizedEntityType>()
    private val accountValues = ConcurrentHashMap<String, AccountMetadata>()
    private val configured = ConcurrentHashMap<String, Override>()
    private val original = ConcurrentHashMap<String, Override>()
    private val albumSongLanguages = ConcurrentHashMap<String, Set<String>>()

    fun record(id: String, type: LocalizedEntityType, account: AccountMetadata) {
        catalogTypes.putIfAbsent(id, type)
        val merged = accountValues.merge(id, account) { previous, incoming ->
            // Catalog Attributes carry stronger evidence than a queue or playback text snapshot.
            val (first, second) = if (incoming.isrc != null) incoming to previous else previous to incoming
            AccountMetadata(
                title = first.title ?: second.title,
                artist = first.artist ?: second.artist,
                album = first.album ?: second.album,
                genres = (first.genres + second.genres).distinct(),
                isrc = first.isrc ?: second.isrc,
                durationMillis = first.durationMillis ?: second.durationMillis,
                trackType = first.trackType ?: second.trackType,
                explicit = first.explicit ?: second.explicit,
                albumCatalogId = first.albumCatalogId ?: second.albumCatalogId,
            )
        }
        if (type == LocalizedEntityType.SONG && merged != null) {
            onAccountObserved?.invoke(id, merged)
            val albumId = merged.albumCatalogId ?: return
            val language = AppleOriginalMetadataPolicy.originalLanguage(merged.genres, merged.isrc) ?: return
            albumSongLanguages.merge(albumId, setOf(language)) { previous, incoming ->
                if (previous.containsAll(incoming)) previous else previous + incoming
            }
        }
    }

    fun accountMetadata(mediaId: String): AccountMetadata? {
        val account = accountValues[mediaId] ?: return null
        val inheritedGenres = if (catalogTypes[mediaId] == LocalizedEntityType.SONG && account.genres.isEmpty()) {
            account.albumCatalogId?.let(accountValues::get)?.genres.orEmpty()
        } else emptyList()
        val withGenres = if (inheritedGenres.isEmpty()) account else account.copy(genres = inheritedGenres)
        val languages = if (catalogTypes[mediaId] == LocalizedEntityType.ALBUM) albumSongLanguages[mediaId] else null
        return if (languages == null) withGenres else withGenres.copy(relatedSongLanguages = languages)
    }
    fun verifiedAccountMetadata(): Sequence<Map.Entry<String, AccountMetadata>> = accountValues.entries.asSequence()
    fun hasVerifiedCatalogId(mediaId: String): Boolean = catalogTypes.containsKey(mediaId)
    fun entityType(mediaId: String): LocalizedEntityType? = catalogTypes[mediaId]
    private fun aliases(original: Boolean) = if (original) this.original else configured
    fun songAlias(mediaId: String, original: Boolean): Alias? = aliases(original)[mediaId]?.alias
    fun hasPublishedAlias(mediaId: String, original: Boolean): Boolean = aliases(original)[mediaId]?.published == true

    // A synchronous display read may seed the overlay while a cold consumer is waiting for publication.
    fun cacheAlias(mediaId: String, alias: Alias, original: Boolean): Alias =
        aliases(original).putIfAbsent(mediaId, Override(alias, published = false))?.alias ?: alias

    fun commitSongAlias(mediaId: String, alias: Alias, original: Boolean): Boolean =
        AppleMetadataResolutionEngine.isCompleteSongAlias(alias) && commitAlias(mediaId, alias, original)

    fun commitAlias(mediaId: String, alias: Alias, original: Boolean): Boolean {
        val type = entityType(mediaId) ?: return false
        if (!AppleMetadataResolutionEngine.isCompleteEntityAlias(type, alias)) return false
        val published = Override(alias, published = true)
        return aliases(original).put(mediaId, published) != published
    }

    fun clearAliases() {
        configured.clear()
        original.clear()
    }
}
