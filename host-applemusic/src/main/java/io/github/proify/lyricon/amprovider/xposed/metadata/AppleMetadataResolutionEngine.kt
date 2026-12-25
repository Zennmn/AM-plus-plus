/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.proify.lyricon.amprovider.xposed

import com.juren233.hyperlyricsenhanced.common.lyric.AppleOriginalMetadataPolicy
import dev.amenhancer.module.config.TitleCorrectionMode
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.Alias
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.CatalogRequestLocalization
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.LocalizedEntityType
import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs

/**
 * Pure metadata resolution policy for Apple Music.
 *
 * This component decides which requests and aliases should win. It deliberately owns no Android
 * views, Hook callbacks, resolver instances, caches, or mutable request state.
 */
internal object AppleMetadataResolutionEngine {
    internal val ORIGINAL_CACHE_LANGUAGES = listOf("ja-JP", "ko-KR", "zh-Hans-CN")
    private val releaseFormPattern = Regex("""(?:^|\s)[-–—]\s*(single|ep)\s*$""", RegexOption.IGNORE_CASE)
    private const val ISRC_FALLBACK_DURATION_TOLERANCE_MS = 15_000L

    fun entityTarget(
        mode: TitleCorrectionMode,
        catalogId: String,
        type: LocalizedEntityType,
        account: AccountMetadata?,
        originalRegionalLanguage: (AccountMetadata) -> String? = { null },
        accountLocale: () -> Pair<String?, String?>,
    ): CatalogRequestLocalization? {
        if (catalogEntityId(catalogId, type.path) == null) return null
        val language = mode.catalogLanguage ?: account?.let {
            val regional = when (type) {
                LocalizedEntityType.SONG -> AppleOriginalMetadataPolicy.originalLanguage(it.genres, it.isrc)
                LocalizedEntityType.ARTIST -> AppleOriginalMetadataPolicy.originalLanguage(it.genres, isrc = null)
                LocalizedEntityType.ALBUM -> AppleOriginalMetadataPolicy.originalAlbumLanguage(it.genres, it.relatedSongLanguages)
                LocalizedEntityType.PLAYLIST -> null
            }
            regional ?: if (
                type == LocalizedEntityType.SONG &&
                mode == TitleCorrectionMode.ORIGINAL_HYPER &&
                AppleOriginalMetadataPolicy.isOriginalRegionalFallbackEligible(it.genres, it.isrc)
            ) originalRegionalLanguage(it) else null
        } ?: return null
        val storefront = mode.catalogStorefront
            ?: AppleInternalCatalogResolver.storefrontForOriginalLanguage(language) ?: return null
        if (accountLocaleMatches(language, storefront, accountLocale())) return null
        return CatalogRequestLocalization(storefront, language)
    }

    internal fun accountLocaleMatches(
        language: String,
        storefront: String,
        accountLocale: Pair<String?, String?>,
    ): Boolean {
        val (accountStorefront, accountLanguage) = accountLocale
        val regionMatches = accountStorefront?.equals(storefront, ignoreCase = true) == true
        val locale = accountLanguage?.let { Locale.forLanguageTag(it.replace('_', '-')) }
            ?.takeIf { it.language.isNotEmpty() }
        val languageMatches = locale?.let {
            if (language == "zh-Hans-CN") {
                it.language == "zh" && when (it.script) {
                    "Hans" -> true
                    "Hant" -> false
                    else -> (it.country.ifEmpty { accountStorefront.orEmpty() }).lowercase() in setOf("cn", "sg")
                }
            } else {
                it.language == language.substringBefore('-')
            }
        } == true
        return regionMatches && languageMatches
    }

    internal fun originalCacheAliasUsable(
        alias: Alias,
        account: AccountMetadata?,
        accountLocale: Pair<String?, String?>,
    ): Boolean {
        if (account == null || !isCompleteSongAlias(alias) || isEquivalentSongAlias(alias, account)) return false
        if (AppleOriginalMetadataPolicy.originalLanguage(account.genres, account.isrc) != null ||
            AppleOriginalMetadataPolicy.hasConflictingRegionalEvidence(account.genres, account.isrc)
        ) return false
        val language = AppleInternalCatalogResolver.supportedOriginalLanguageOrNull(alias.language)
            ?: return false
        if (language !in ORIGINAL_CACHE_LANGUAGES) return false
        val storefront = AppleInternalCatalogResolver.storefrontForOriginalLanguage(language) ?: return false
        return !accountLocaleMatches(language, storefront, accountLocale)
    }

    fun isCompleteSongAlias(alias: Alias): Boolean =
        alias.title.isNotBlank() && alias.artist.isNotBlank() && alias.album.isNotBlank()

    fun isCompleteEntityAlias(type: LocalizedEntityType, alias: Alias): Boolean = when (type) {
        LocalizedEntityType.SONG -> isCompleteSongAlias(alias)
        LocalizedEntityType.ALBUM -> alias.title.isNotBlank() && alias.artist.isNotBlank()
        else -> alias.title.isNotBlank()
    }

    fun isEquivalentSongAlias(alias: Alias, account: AccountMetadata?): Boolean =
        account != null && sameText(alias.title, account.title) &&
            sameText(alias.artist, account.artist) && sameText(alias.album, account.album)

    fun fallbackIsrc(account: AccountMetadata?): String? {
        if (account?.trackType != "songs" || (account.durationMillis ?: 0L) <= 0L ||
            account.artist.isNullOrBlank() || account.album.isNullOrBlank()
        ) return null
        return AppleOriginalMetadataPolicy.normalizeIsrc(account.isrc)
    }

    fun matchIsrcFallback(
        account: AccountMetadata,
        candidates: List<AppleInternalCatalogResolver.CatalogSong>,
        complete: Boolean,
        localizedAlbum: String? = null,
    ): CatalogResult<Alias> {
        val isrc = fallbackIsrc(account) ?: return CatalogResult.Missing
        if (!complete) return CatalogResult.Ambiguous
        val duration = requireNotNull(account.durationMillis)
        val matches = candidates.mapNotNull { candidate ->
            val other = candidate.metadata
            val otherDuration = other.durationMillis ?: return@mapNotNull null
            candidate.alias.takeIf {
                AppleOriginalMetadataPolicy.normalizeIsrc(other.isrc) == isrc &&
                    other.trackType == "songs" &&
                    (account.explicit == null || other.explicit == account.explicit) &&
                    otherDuration > 0L && abs(otherDuration - duration) <= ISRC_FALLBACK_DURATION_TOLERANCE_MS &&
                    catalogNumericId(candidate.id) != null && isCompleteSongAlias(it)
            }
        }
        if (matches.isEmpty()) return CatalogResult.Missing
        if (matches.size == 1) return CatalogResult.Hit(matches.single())

        // The cached title is tied to the account's album ID, even when the candidate artist is localized.
        val releases = matches.filter {
            sameText(it.album, localizedAlbum, ignoreCase = true) ||
                (sameText(it.artist, account.artist, ignoreCase = true) &&
                    sameText(it.album, account.album, ignoreCase = true))
        }.ifEmpty { matches }
        val accountForm = releaseForm(account.album)
        val narrowed = releases.filter { candidate ->
            val candidateForm = releaseForm(candidate.album)
            when (accountForm) {
                ReleaseForm.REGULAR -> candidateForm == ReleaseForm.REGULAR
                ReleaseForm.SINGLE -> candidateForm == ReleaseForm.SINGLE
                ReleaseForm.EP -> candidateForm == ReleaseForm.EP
                null -> false
            }
        }.ifEmpty { releases }
        val first = narrowed.first()
        if (narrowed.all {
            sameText(it.title, first.title) && sameText(it.artist, first.artist) && sameText(it.album, first.album)
        }) return CatalogResult.Hit(first)
        if (!narrowed.all { sameText(it.title, first.title) && sameText(it.artist, first.artist) }) {
            return CatalogResult.Ambiguous
        }
        val album = account.album?.takeIf(String::isNotBlank) ?: return CatalogResult.Ambiguous
        return CatalogResult.Hit(first.copy(album = album))
    }

    private enum class ReleaseForm { REGULAR, SINGLE, EP }

    private fun releaseForm(album: String?): ReleaseForm? {
        if (album.isNullOrBlank()) return null
        return when (releaseFormPattern.find(album.trim())?.groupValues?.get(1)?.lowercase(Locale.ROOT)) {
            "single" -> ReleaseForm.SINGLE
            "ep" -> ReleaseForm.EP
            else -> ReleaseForm.REGULAR
        }
    }

    fun sameText(left: String?, right: String?, ignoreCase: Boolean = false): Boolean {
        if (left.isNullOrBlank() || right.isNullOrBlank()) return false
        return Normalizer.normalize(left.trim(), Normalizer.Form.NFC).equals(
            Normalizer.normalize(right.trim(), Normalizer.Form.NFC),
            ignoreCase = ignoreCase,
        )
    }
}
