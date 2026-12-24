/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.proify.lyricon.amprovider.xposed

import java.lang.reflect.Field
import java.lang.reflect.Method

internal data class InAppArtworkContinuityAccessors(
    val getId: Method,
    val getPersistentId: Method,
    val getContentType: Method,
    val getArtworkToken: Method,
    val getAllArtworkTokens: Method,
    val getImageUrl: Method,
    val getImageUrls: Method,
    val setImageUrl: Method,
    val setImageUrls: Method,
    val imageUrlsLiveData: Field,
)

internal data class InAppArtworkContinuityKey(
    val id: String,
    val persistentId: Long,
    val contentType: Int,
    val artworkToken: String,
    val artworkTokens: String,
)

internal data class InAppListenNowArtworkContinuityKey(
    val id: String,
    val persistentId: Long,
    val contentType: Int,
    val artworkIdentity: String,
)

internal data class InAppListenNowArtworkIdentity(
    val id: String,
    val persistentId: Long,
    val contentType: Int,
    val allArtworkTokenCount: Int,
    val allArtworkIdentity: String,
    val fetchableArtworkToken: String,
    val artworkToken: String,
    val selectedArtworkIdentity: String,
    val key: InAppListenNowArtworkContinuityKey?,
)

internal data class InAppListenNowSeededArtwork(
    val key: InAppListenNowArtworkContinuityKey,
    val urls: List<String>,
)

internal data class InAppArtworkContinuityEntry(
    val urls: List<String>,
    val capturedAtUptimeMillis: Long,
)
