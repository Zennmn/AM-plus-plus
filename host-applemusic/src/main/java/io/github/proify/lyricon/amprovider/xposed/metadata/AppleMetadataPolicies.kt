/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.proify.lyricon.amprovider.xposed

import java.util.Locale

internal fun catalogNumericId(value: Any?): String? = value?.toString()?.trim()
    ?.takeIf { id -> id.isNotEmpty() && id.any { it != '0' } && id.all { it in '0'..'9' } }

private val catalogPlaylistId = Regex("pl[.][A-Za-z0-9_-]+")

internal fun catalogEntityId(value: Any?, type: String?): String? = catalogNumericId(value)
    ?: (value as? String)?.trim()?.takeIf { type == "playlists" && catalogPlaylistId.matches(it) }

internal fun catalogResourceId(id: Any?, type: String?, href: String?): String? {
    val catalogId = catalogEntityId(id, type) ?: return null
    val path = href?.substringBefore('?')?.trimEnd('/')?.split('/')?.takeLast(5) ?: return null
    if (path.size != 5 || path[0] != "v1" || path[1] != "catalog" || path[2].length != 2 ||
        path[3] != type || path[4] != catalogId
    ) return null
    return catalogId
}

internal fun selectTrustworthyMediaId(
    explicitMediaId: String?,
    inferredMediaIds: () -> Sequence<String>,
): String? = catalogNumericId(explicitMediaId) ?: inferredMediaIds()
    .mapNotNull(::catalogNumericId)
    .distinct()
    .take(2)
    .toList()
    .singleOrNull()

internal fun selectInAppArtworkContinuityUrls(
    currentUrls: Collection<String>,
    cachedUrls: Collection<String>?,
    cachedAtUptimeMillis: Long?,
    nowUptimeMillis: Long,
    ttlMillis: Long,
): List<String>? {
    if (currentUrls.any(String::isNotBlank)) return null
    val normalizedCachedUrls = cachedUrls
        ?.map(String::trim)
        ?.filter(String::isNotEmpty)
        ?.distinct()
        .orEmpty()
    if (normalizedCachedUrls.isEmpty()) return null
    val capturedAt = cachedAtUptimeMillis ?: return null
    val ageMillis = nowUptimeMillis - capturedAt
    if (ageMillis < 0L || ageMillis > ttlMillis.coerceAtLeast(0L)) return null
    return normalizedCachedUrls
}

internal fun appleNativeSupplementTracks(
    pronunciationSelected: Boolean,
    translationSelected: Boolean,
): List<AppleNativeSupplementTrack> = buildList {
    if (translationSelected) add(AppleNativeSupplementTrack.TRANSLATION)
    if (pronunciationSelected) add(AppleNativeSupplementTrack.PRONUNCIATION)
}

internal fun shouldCompleteAppleLyricsProgrammaticRecenter(
    suspendedForScroll: Boolean,
    scrollState: Int,
    pendingTargetPosition: Int?,
    focusPositions: Set<Int>,
): Boolean =
    suspendedForScroll &&
        scrollState == 0 &&
        pendingTargetPosition != null &&
        pendingTargetPosition in focusPositions

internal fun appleLyricsBlurFocusPositions(
    activePositions: Set<Int>,
    instrumentalPositions: Set<Int>,
    writersCreditsPositions: Set<Int> = emptySet(),
): Set<Int> {
    if (instrumentalPositions.isNotEmpty()) return instrumentalPositions
    if (activePositions.isEmpty()) return emptySet()
    val trailingWritersCredits = writersCreditsPositions.filterTo(linkedSetOf()) { position ->
        position - 1 in activePositions
    }
    return activePositions + trailingWritersCredits
}

internal fun shouldDeferAppleLyricsOutgoingBlur(
    isPendingOutgoing: Boolean,
    rowBottomY: Float?,
    currentZoneTopY: Float?,
): Boolean =
    isPendingOutgoing &&
        (rowBottomY == null || currentZoneTopY == null || rowBottomY > currentZoneTopY)

internal fun resolvePlaybackPositionSource(
    mediaPlayer: Any?,
    currentPositionMethodName: String = "getCurrentPosition",
): PlaybackPositionSource? {
    mediaPlayer ?: return null
    val method = runCatching {
        AppleReflection.findMethod(
            mediaPlayer.javaClass,
            currentPositionMethodName,
            parameterCount = 0
        )
    }.getOrNull() ?: return null
    return PlaybackPositionSource(mediaPlayer, method)
}


internal fun appleLyricsStringArrayParameterIndexes(
    parameterTypes: Array<Class<*>>,
): List<Int> = parameterTypes.indices.filter { parameterTypes[it] == Array<String>::class.java }

internal fun isAppleLyricsRequestPath(pathSegments: List<String>): Boolean =
    pathSegments.getOrNull(3) == "songs" &&
        pathSegments.lastOrNull()?.contains("lyrics") == true

internal fun expandAppleLyricsPronunciationLanguages(original: List<String>): List<String> =
    (
        original + listOf(
            "ja-Latn",
            "ko-Latn",
            "zh-Latn",
        )
    )
        .map(String::trim)
        .filter(String::isNotEmpty)
        .distinct()

internal fun expandAppleLyricsTranslationLanguages(original: List<String>): List<String> =
    original
        .flatMap { language ->
            when (normalizedAppleLyricsLanguageTag(language)) {
                "zh-hans", "zh-hans-cn", "zh-cn" ->
                    listOf(language, "zh-Hans", "zh-Hans-CN", "zh-CN")
                "zh-hans-sg", "zh-sg" ->
                    listOf(language, "zh-Hans", "zh-Hans-SG", "zh-SG", "zh-Hans-CN")
                "zh-hant", "zh-hant-tw", "zh-tw" ->
                    listOf(language, "zh-Hant", "zh-Hant-TW", "zh-TW", "zh-Hant-HK")
                "zh-hant-hk", "zh-hk", "zh-hant-mo", "zh-mo" ->
                    listOf(language, "zh-Hant", "zh-Hant-HK", "zh-HK", "zh-Hant-TW")
                else -> listOf(language)
            }
        }
        .map(String::trim)
        .filter(String::isNotEmpty)
        .distinctBy(::normalizedAppleLyricsLanguageTag)

internal fun selectAppleLyricsTranslationLanguage(
    systemLanguage: String,
    availableLanguages: List<String>,
): String? {
    val system = appleLyricsLanguageParts(systemLanguage) ?: return null
    val available = availableLanguages.mapNotNull { language ->
        appleLyricsLanguageParts(language)?.let { parts -> language to parts }
    }
    return available.firstOrNull { (_, parts) -> parts.normalized == system.normalized }?.first
        ?: available.firstOrNull { (_, parts) ->
            parts.language == system.language &&
                parts.script != null &&
                parts.script == system.script
        }?.first
        ?: available.firstOrNull { (_, parts) ->
            parts.language == system.language &&
                parts.region != null &&
                parts.region == system.region
        }?.first
        ?: available.firstOrNull { (_, parts) -> parts.language == system.language }?.first
}

private fun normalizedAppleLyricsLanguageTag(language: String): String =
    language.trim().replace('_', '-').lowercase()

private fun appleLyricsLanguageParts(language: String): AppleLyricsLanguageParts? {
    val normalized = normalizedAppleLyricsLanguageTag(language)
    val segments = normalized.split('-').filter(String::isNotEmpty)
    val primary = segments.firstOrNull() ?: return null
    val explicitScript = segments.drop(1).firstOrNull { it.length == 4 }
    val region = segments.drop(1).firstOrNull { segment ->
        segment.length == 2 || segment.length == 3 && segment.all(Char::isDigit)
    }
    val inferredScript = explicitScript ?: when {
        primary != "zh" -> null
        region in setOf("tw", "hk", "mo") -> "hant"
        region in setOf("cn", "sg") -> "hans"
        else -> null
    }
    return AppleLyricsLanguageParts(
        normalized = normalized,
        language = primary,
        script = inferredScript,
        region = region,
    )
}
