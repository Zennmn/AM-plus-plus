package com.juren233.hyperlyricsenhanced.common.lyric

import java.util.Locale

object AppleOriginalMetadataPolicy {
    private val genreLanguages = mapOf(
        "ja-JP" to setOf(
            "j-pop", "anime", "kayokyoku", "enka", "japanese pop", "j-rock",
            "アニメ", "歌謡曲", "演歌", "日本流行", "日语流行", "日語流行", "动漫", "動漫",
        ),
        "ko-KR" to setOf("k-pop", "korean pop", "韩国流行", "韓國流行", "韩语流行", "韓語流行"),
        "zh-Hans-CN" to setOf(
            "mandopop", "cantopop", "cantopop/hk-pop", "c-pop", "tai-pop", "chinese pop",
            "国语流行", "國語流行", "华语流行", "華語流行", "中文流行", "粤语流行", "粵語流行",
        ),
    )
    private val isrcPattern = Regex("[A-Z]{2}[A-Z0-9]{3}[0-9]{7}")

    fun normalizeIsrc(value: String?): String? = value?.trim()?.uppercase(Locale.ROOT)
        ?.filterNot { it == '-' || it.isWhitespace() }
        ?.takeIf(isrcPattern::matches)

    private val otherRegionalGenres = setOf(
        "britpop", "french pop", "german pop", "latin", "latin pop", "brazilian", "mpb",
        "indian pop", "bollywood", "thai pop", "russian pop", "arabic pop",
    )

    private fun normalizedGenres(genres: Collection<String>): Set<String> =
        genres.flatMap { it.split(',') }.map { it.trim().lowercase(Locale.ROOT) }.toSet()

    private fun languagesFor(genres: Set<String>): Set<String> =
        genreLanguages.filterValues { titles -> titles.any(genres::contains) }.keys

    fun hasConflictingRegionalEvidence(genres: Collection<String>, isrc: String?): Boolean {
        val normalized = normalizedGenres(genres)
        if (normalized.any(otherRegionalGenres::contains)) return true
        val origin = when (normalizeIsrc(isrc)?.take(2)) {
            "JP" -> "ja-JP"
            "KR" -> "ko-KR"
            "CN", "HK", "MO", "TW" -> "zh-Hans-CN"
            else -> null
        }
        return (languagesFor(normalized) + listOfNotNull(origin)).size > 1
    }

    fun originalLanguage(genres: Collection<String>, isrc: String?): String? {
        val normalized = normalizedGenres(genres)
        val origin = when (normalizeIsrc(isrc)?.take(2)) {
            "JP" -> "ja-JP"
            "KR" -> "ko-KR"
            "CN", "HK", "MO", "TW" -> "zh-Hans-CN"
            else -> null
        }
        if (hasConflictingRegionalEvidence(genres, isrc)) return null
        return (languagesFor(normalized) + listOfNotNull(origin)).singleOrNull()
    }

    fun isOriginalRegionalFallbackEligible(genres: Collection<String>, isrc: String?): Boolean =
        normalizeIsrc(isrc) == null &&
            originalLanguage(genres, null) == null &&
            !hasConflictingRegionalEvidence(genres, null)

    fun originalAlbumLanguage(genres: Collection<String>, relatedSongLanguages: Set<String>): String? {
        val normalized = normalizedGenres(genres)
        if (normalized.any(otherRegionalGenres::contains)) return null
        return languagesFor(normalized).ifEmpty { relatedSongLanguages }.singleOrNull()
    }
}
