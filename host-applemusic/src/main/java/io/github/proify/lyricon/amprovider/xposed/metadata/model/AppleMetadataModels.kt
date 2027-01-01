/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.proify.lyricon.amprovider.xposed

import java.lang.reflect.Method

internal data class AccountMetadata(
    val title: String?,
    val artist: String?,
    val album: String? = null,
    val genres: List<String> = emptyList(),
    val isrc: String? = null,
    val durationMillis: Long? = null,
    val trackType: String? = null,
    val explicit: Boolean? = null,
    val albumCatalogId: String? = null,
    val relatedSongLanguages: Set<String> = emptySet(),
    val artistCatalogId: String? = null,
)

internal data class PlaybackPositionSource(
    val player: Any,
    val getCurrentPosition: Method,
) {
    fun readPosition(): Long? = getCurrentPosition.invoke(player) as? Long
}
