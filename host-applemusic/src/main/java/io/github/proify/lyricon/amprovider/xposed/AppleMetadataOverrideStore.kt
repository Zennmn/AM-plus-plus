package io.github.proify.lyricon.amprovider.xposed

import com.juren233.hyperlyricsenhanced.common.lyric.AppleOriginalMetadataPolicy
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.Alias
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.LocalizedEntityType
import io.github.proify.lyricon.amprovider.xposed.AppleMetadataResolutionEngine.sameText
import java.util.concurrent.ConcurrentHashMap

/** Host evidence survives mode changes. The published overlay belongs to the active mode. */
internal class AppleMetadataOverrideStore(
    private val onAccountObserved: ((String, AccountMetadata) -> Unit)? = null,
    private val onArtistChanged: (String) -> Unit = {},
    private val libraryGenre: (String) -> String? = { null },
) {
    private data class Override(val alias: Alias, val published: Boolean, val albumFallback: Boolean = false)

    private val catalogTypes = ConcurrentHashMap<String, LocalizedEntityType>()
    private val accountValues = ConcurrentHashMap<String, AccountMetadata>()
    private val configured = ConcurrentHashMap<String, Override>()
    private val original = ConcurrentHashMap<String, Override>()
    private val albumSongLanguages = ConcurrentHashMap<String, Set<String>>()
    private val songAlbumIds = ConcurrentHashMap<String, String>()
    private val albumSongIds = ConcurrentHashMap<String, Set<String>>()
    private val artistCredits = mutableMapOf<String, MutableMap<String, Alias>>()
    private val derivedArtists = ConcurrentHashMap<String, Alias>()

    @Synchronized
    fun record(id: String, type: LocalizedEntityType, account: AccountMetadata) {
        catalogTypes.putIfAbsent(id, type)
        val merged = accountValues.compute(id) { _, previous ->
            val combined = if (previous == null) account else mergeAccounts(previous, account)
            withLibraryGenre(id, type, combined)
        } ?: return
        observe(id, type, merged)
        // Playback may resolve a song before its catalog relationship arrives.
        if (merged.artistCatalogId != null) resolvedSongAlias(id, original = true)?.let { updateArtist(id, it) }
    }

    fun accountMetadata(mediaId: String): AccountMetadata? {
        val account = accountValues[mediaId] ?: return null
        val isSong = catalogTypes[mediaId] == LocalizedEntityType.SONG
        val inheritedGenres = if (isSong && account.genres.isEmpty()) {
            account.albumCatalogId?.takeIf { it != mediaId }?.let(accountValues::get)?.genres.orEmpty()
        } else emptyList()
        val resolvedGenres = when {
            account.genres.isNotEmpty() -> account.genres
            inheritedGenres.isNotEmpty() -> inheritedGenres
            isSong -> libraryGenre(mediaId)?.trim()?.takeIf(String::isNotEmpty)?.let(::listOf).orEmpty()
            else -> emptyList()
        }
        val withGenres = if (resolvedGenres == account.genres) account else account.copy(genres = resolvedGenres)
        val languages = if (catalogTypes[mediaId] == LocalizedEntityType.ALBUM) albumSongLanguages[mediaId] else null
        return if (languages == null) withGenres else withGenres.copy(relatedSongLanguages = languages)
    }

    @Synchronized
    fun backfillLibraryGenres(): Boolean {
        var changed = false
        accountValues.keys.toList().forEach { id ->
            if (catalogTypes[id] != LocalizedEntityType.SONG) return@forEach
            var updated: AccountMetadata? = null
            accountValues.computeIfPresent(id) { _, account ->
                val genre = emptySongLibraryGenre(id, account) ?: return@computeIfPresent account
                account.copy(genres = listOf(genre)).also { updated = it }
            }
            updated?.let { merged ->
                changed = true
                observe(id, LocalizedEntityType.SONG, merged)
            }
        }
        return changed
    }

    private fun mergeAccounts(previous: AccountMetadata, incoming: AccountMetadata): AccountMetadata {
        // Catalog Attributes carry stronger evidence than a queue or playback text snapshot.
        val (first, second) = if (incoming.isrc != null) incoming to previous else previous to incoming
        return AccountMetadata(
            title = first.title ?: second.title,
            artist = first.artist ?: second.artist,
            album = first.album ?: second.album,
            genres = (first.genres + second.genres).distinct(),
            isrc = first.isrc ?: second.isrc,
            durationMillis = first.durationMillis ?: second.durationMillis,
            trackType = first.trackType ?: second.trackType,
            explicit = first.explicit ?: second.explicit,
            albumCatalogId = first.albumCatalogId ?: second.albumCatalogId,
            artistCatalogId = first.artistCatalogId ?: second.artistCatalogId,
        )
    }

    private fun withLibraryGenre(
        id: String,
        type: LocalizedEntityType,
        account: AccountMetadata,
    ): AccountMetadata {
        if (type != LocalizedEntityType.SONG) return account
        val genre = emptySongLibraryGenre(id, account) ?: return account
        return account.copy(genres = listOf(genre))
    }

    private fun emptySongLibraryGenre(id: String, account: AccountMetadata): String? {
        if (account.genres.isNotEmpty()) return null
        val albumGenres = account.albumCatalogId?.takeIf { it != id }
            ?.let(accountValues::get)?.genres.orEmpty()
        if (albumGenres.isNotEmpty()) return null
        return libraryGenre(id)?.trim()?.takeIf(String::isNotEmpty)
    }

    fun linkAlbumSongs(albumId: String, songIds: Collection<String>) {
        val valid = songIds.filter { it.isNotBlank() && it != albumId }.distinct()
        if (albumId.isBlank() || valid.isEmpty()) return
        valid.forEach { songId -> songAlbumIds.putIfAbsent(songId, albumId) }
        albumSongIds.merge(albumId, valid.toSet()) { previous, incoming ->
            if (previous.containsAll(incoming)) previous else previous + incoming
        }
    }

    fun albumIdForSong(songId: String): String? =
        accountValues[songId]?.albumCatalogId ?: songAlbumIds[songId]

    fun songIdsForAlbum(albumId: String): Set<String> = albumSongIds[albumId].orEmpty()

    private fun observe(id: String, type: LocalizedEntityType, merged: AccountMetadata) {
        if (type != LocalizedEntityType.SONG) return
        onAccountObserved?.invoke(id, merged)
        val albumId = merged.albumCatalogId ?: return
        linkAlbumSongs(albumId, listOf(id))
        val language = AppleOriginalMetadataPolicy.originalLanguage(merged.genres, merged.isrc) ?: return
        albumSongLanguages.merge(albumId, setOf(language)) { previous, incoming ->
            if (previous.containsAll(incoming)) previous else previous + incoming
        }
    }

    fun derivedAlbumAlias(
        albumId: String,
        targetLanguage: String,
        original: Boolean,
        fallbackSongAlias: (String) -> Alias? = { null },
    ): Alias? {
        if (catalogTypes[albumId] != LocalizedEntityType.ALBUM) return null
        val songIds = albumSongIds[albumId].orEmpty()
        if (songIds.isEmpty()) return null
        val resolvedSongs = songIds.mapNotNull { songId ->
            val alias = (resolvedSongAlias(songId, original) ?: fallbackSongAlias(songId))
                ?.takeIf { it.language == targetLanguage && it.album.isNotBlank() }
                ?: return@mapNotNull null
            songId to alias
        }
        if (resolvedSongs.isEmpty()) return null
        val albumTitle = resolvedSongs.map { it.second.album.trim() }.distinct().singleOrNull() ?: return null
        val albumAccount = accountValues[albumId]
        val accountArtist = albumAccount?.artist?.trim().orEmpty()
        val matchingSongArtists = if (accountArtist.isNotEmpty()) {
            resolvedSongs.mapNotNull { (songId, alias) ->
                val songAccountArtist = accountValues[songId]?.artist?.trim()
                if (songAccountArtist.equals(accountArtist, ignoreCase = true)) {
                    alias.artist.trim().takeIf(String::isNotEmpty)
                } else null
            }.distinct()
        } else emptyList()
        val existing = aliases(original)[albumId]?.alias?.takeIf { it.language == targetLanguage }
        val existingArtist = existing?.artist?.trim().orEmpty()
        val derivedArtist = matchingSongArtists.singleOrNull()
            ?: existingArtist.takeIf(String::isNotEmpty)
            ?: accountArtist
        val accountTitle = albumAccount?.title?.trim().orEmpty()
        if (albumTitle == accountTitle && derivedArtist == accountArtist) return null
        if (existing != null && albumTitle == existing.title.trim() && derivedArtist == existingArtist) return null
        return Alias(title = albumTitle, artist = derivedArtist, language = targetLanguage, album = albumTitle)
    }

    fun songAliasFromAlbum(songId: String, albumId: String, album: Alias, current: Alias?): Alias? {
        val account = accountValues[songId] ?: return null
        val albumAccount = accountValues[albumId]
        val base = current ?: Alias(account.title.orEmpty(), account.artist.orEmpty(), album.language, account.album.orEmpty())
        val albumTitle = album.title.takeUnless { sameText(it, account.album) }
        val albumArtist = album.artist.takeIf {
            sameText(account.artist, albumAccount?.artist, ignoreCase = true) &&
                !sameText(it, account.artist, ignoreCase = true)
        }
        val upgraded = base.copy(
            album = if (current == null || sameText(base.album, account.album)) albumTitle ?: base.album else base.album,
            artist = if (current == null || sameText(base.artist, account.artist)) albumArtist ?: base.artist else base.artist,
        )
        return upgraded.takeIf {
            it != current && AppleMetadataResolutionEngine.isCompleteSongAlias(it) &&
                !AppleMetadataResolutionEngine.isEquivalentSongAlias(it, account)
        }
    }

    fun verifiedAccountMetadata(): Sequence<Map.Entry<String, AccountMetadata>> = accountValues.entries.asSequence()
    fun hasVerifiedCatalogId(mediaId: String): Boolean = catalogTypes.containsKey(mediaId)
    fun entityType(mediaId: String): LocalizedEntityType? = catalogTypes[mediaId]
    private fun aliases(original: Boolean) = if (original) this.original else configured
    fun songAlias(mediaId: String, original: Boolean): Alias? = aliases(original)[mediaId]?.alias
    fun resolvedSongAlias(mediaId: String, original: Boolean): Alias? =
        aliases(original)[mediaId]?.takeUnless { it.albumFallback }?.alias
    fun hasPublishedAlias(mediaId: String, original: Boolean): Boolean = aliases(original)[mediaId]?.published == true

    // A synchronous display read may seed the overlay while a cold consumer is waiting for publication.
    fun cacheAlias(mediaId: String, alias: Alias, original: Boolean): Alias {
        aliases(original).putIfAbsent(mediaId, Override(alias, published = false))?.let { return it.alias }
        if (original) updateArtist(mediaId, alias)
        return alias
    }

    fun commitSongAlias(mediaId: String, alias: Alias, original: Boolean): Boolean =
        AppleMetadataResolutionEngine.isCompleteSongAlias(alias) && commitAlias(mediaId, alias, original)

    // Display the fallback without blocking a later song lookup or feeding it back into album derivation.
    fun commitSongAlbumFallback(mediaId: String, alias: Alias, original: Boolean): Boolean {
        val fallback = Override(alias, published = false, albumFallback = true)
        return aliases(original).put(mediaId, fallback) != fallback
    }

    fun commitAlias(mediaId: String, alias: Alias, original: Boolean): Boolean {
        val type = entityType(mediaId) ?: return false
        if (!AppleMetadataResolutionEngine.isCompleteEntityAlias(type, alias)) return false
        val published = Override(alias, published = true)
        if (aliases(original).put(mediaId, published) == published) return false
        if (original) updateArtist(mediaId, alias)
        return true
    }

    fun derivedArtistAlias(artistId: String): Alias? = derivedArtists[artistId]

    // Keep inferred names separate from catalog hits so a later disagreement can undo the display.
    @Synchronized
    private fun updateArtist(sourceId: String, alias: Alias) {
        val account = accountValues[sourceId] ?: return
        val artistId = account.artistCatalogId ?: return
        val name = alias.artist.trim()
        if (OriginalRegionalEvidence.isSoloArtist(account.artist) && OriginalRegionalEvidence.isSoloArtist(name) &&
            !sameText(name, account.artist, ignoreCase = true)
        ) {
            val credit = Alias(name, name, alias.language)
            val credits = artistCredits.getOrPut(artistId, ::mutableMapOf)
            if (credits.put(sourceId, credit) == credit || derivedArtists[artistId] == credit) return
        } else if (artistCredits[artistId]?.remove(sourceId) == null) return

        val credits = artistCredits.getValue(artistId)
        val agreed = credits.values.firstOrNull()?.takeIf { first -> credits.values.all { it == first } }
        val previous = if (agreed == null) derivedArtists.remove(artistId) else derivedArtists.put(artistId, agreed)
        if (previous != agreed && entityType(artistId) == LocalizedEntityType.ARTIST) onArtistChanged(artistId)
    }

    @Synchronized
    fun clearAliases() {
        configured.clear()
        original.clear()
        artistCredits.clear()
        derivedArtists.clear()
    }
}
