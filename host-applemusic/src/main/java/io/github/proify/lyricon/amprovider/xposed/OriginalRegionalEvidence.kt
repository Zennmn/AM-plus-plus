package io.github.proify.lyricon.amprovider.xposed

import com.juren233.hyperlyricsenhanced.common.lyric.AppleOriginalMetadataPolicy
import java.text.Normalizer
import java.util.Locale

internal const val ORIGINAL_REGION_CONFLICT = "conflict"

internal data class OriginalRegionalEvidenceKeys(
    val album: String?,
    val artist: String?,
)

internal sealed interface AccountRegionSongResult {
    data class Strong(val language: String, val metadata: AccountMetadata) : AccountRegionSongResult
    data class Negative(val metadata: AccountMetadata?) : AccountRegionSongResult
    data object Inconclusive : AccountRegionSongResult
}

/** Confirmed original-region evidence keyed by account-side album/artist text. */
internal object OriginalRegionalEvidence {
    private val whitespace = Regex("\\s+")
    private val compilationArtists = setOf("various artists", "various artist", "va", "群星", "合辑", "合輯")

    fun normalize(value: String?): String? {
        val trimmed = value?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        return Normalizer.normalize(trimmed, Normalizer.Form.NFC)
            .lowercase(Locale.ROOT)
            .replace(whitespace, " ")
            .trim()
            .takeIf(String::isNotEmpty)
    }

    fun isSoloArtist(artist: String?): Boolean {
        val text = artist ?: return false
        val normalized = normalize(text) ?: return false
        if (normalized in compilationArtists) return false
        return !AppleInternalCatalogResolver.isCollaborationArtistName(text)
    }

    fun keys(account: AccountMetadata): OriginalRegionalEvidenceKeys {
        val artist = normalize(account.artist)
        val album = normalize(account.album)
        val albumKey = if (album != null && artist != null) {
            "album:" + album + "\u001E" + artist
        } else null
        val artistKey = if (isSoloArtist(account.artist)) "artist:" + artist else null
        return OriginalRegionalEvidenceKeys(albumKey, artistKey)
    }

    fun observation(genres: Collection<String>, isrc: String?): String? {
        AppleOriginalMetadataPolicy.originalLanguage(genres, isrc)?.let { return it }
        if (AppleOriginalMetadataPolicy.normalizeIsrc(isrc) != null ||
            AppleOriginalMetadataPolicy.hasConflictingRegionalEvidence(genres, isrc)
        ) return ORIGINAL_REGION_CONFLICT
        return null
    }

    fun entries(account: AccountMetadata): Map<String, String> {
        val observation = observation(account.genres, account.isrc) ?: return emptyMap()
        val keys = keys(account)
        val entries = LinkedHashMap<String, String>(2)
        keys.album?.let { entries[it] = observation }
        keys.artist?.let { entries[it] = observation }
        return entries
    }

    fun merge(previous: String?, incoming: String): String =
        if (previous == null || previous == incoming) incoming else ORIGINAL_REGION_CONFLICT
}

internal fun evaluateAccountRegionSong(
    catalogId: String,
    result: CatalogResult<AppleInternalCatalogResolver.CatalogPage>,
): AccountRegionSongResult {
    val page = (result as? CatalogResult.Hit)?.value ?: return AccountRegionSongResult.Inconclusive
    val entity = page.entities.firstOrNull { it.id == catalogId }
    if (entity == null) {
        return if (page.complete) AccountRegionSongResult.Negative(null) else AccountRegionSongResult.Inconclusive
    }
    val metadata = entity.metadata
    if (metadata.trackType != AppleInternalCatalogResolver.LocalizedEntityType.SONG.path) {
        return AccountRegionSongResult.Inconclusive
    }
    AppleOriginalMetadataPolicy.originalLanguage(metadata.genres, metadata.isrc)?.let { language ->
        if (language in AppleMetadataResolutionEngine.ORIGINAL_CACHE_LANGUAGES) {
            return AccountRegionSongResult.Strong(language, metadata)
        }
    }
    val completeEntity = metadata.title != null || metadata.artist != null || metadata.album != null ||
        metadata.genres.isNotEmpty() || metadata.isrc != null
    return if (page.complete && completeEntity) {
        AccountRegionSongResult.Negative(metadata)
    } else {
        AccountRegionSongResult.Inconclusive
    }
}
