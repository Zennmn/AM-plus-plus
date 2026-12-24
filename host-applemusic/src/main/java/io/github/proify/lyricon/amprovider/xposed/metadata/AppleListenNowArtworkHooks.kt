/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.proify.lyricon.amprovider.xposed

import android.os.SystemClock
import com.juren233.hyperlyricsenhanced.BuildConfig
import io.github.proify.lyricon.amprovider.xposed.internal.WeakIdentityMap
import java.util.Collections
import java.util.LinkedHashMap

internal fun normalizedInAppArtworkValueUrls(value: Any?): List<String> {
    val values: Sequence<Any?> = when (value) {
        null -> emptySequence()
        is CharSequence -> sequenceOf(value)
        is Array<*> -> value.asSequence()
        is Iterable<*> -> value.asSequence()
        else -> emptySequence()
    }
    return values.mapNotNull { item ->
        item?.toString()?.trim()?.takeIf(String::isNotEmpty)
    }.distinct().toList()
}

internal fun preferredInAppListenNowArtworkKey(
    builderKey: InAppListenNowArtworkContinuityKey?,
    delegateKey: InAppListenNowArtworkContinuityKey?,
): InAppListenNowArtworkContinuityKey? = builderKey ?: delegateKey

internal fun shouldSkipInAppListenNowArtworkLookup(
    keyMatches: Boolean,
    currentUrls: Collection<String>,
    seededUrls: Collection<String>,
): Boolean {
    if (!keyMatches) return false
    val normalizedCurrent = currentUrls.map(String::trim).filter(String::isNotEmpty).distinct()
    val normalizedSeeded = seededUrls.map(String::trim).filter(String::isNotEmpty).distinct()
    return normalizedCurrent.isNotEmpty() && normalizedCurrent == normalizedSeeded
}

internal class AppleListenNowArtworkHooks(private val runtime: AppleMusicProviderRuntime) {
    private companion object {
        const val MAX_LISTEN_NOW_ARTWORK_CONTINUITY_ENTRIES = 1_024
        const val LISTEN_NOW_ARTWORK_CONTINUITY_TTL_MS = 10 * 60 * 1_000L
    }

    private val inAppListenNowArtworkContinuityCache =
        Collections.synchronizedMap(
            object : LinkedHashMap<
                InAppListenNowArtworkContinuityKey,
                InAppArtworkContinuityEntry,
                >(MAX_LISTEN_NOW_ARTWORK_CONTINUITY_ENTRIES, 0.75f, true) {
                override fun removeEldestEntry(
                    eldest: MutableMap.MutableEntry<
                        InAppListenNowArtworkContinuityKey,
                        InAppArtworkContinuityEntry,
                        >?,
                ): Boolean = size > MAX_LISTEN_NOW_ARTWORK_CONTINUITY_ENTRIES
            }
        )
    private val inAppListenNowArtworkKeysByLiveData =
        WeakIdentityMap<Any, InAppListenNowArtworkContinuityKey>()
    private val inAppListenNowSeededArtwork =
        WeakIdentityMap<Any, InAppListenNowSeededArtwork>()
    private val collectionItemRuntimeTarget by lazy {
        runtime.hookResolver.resolveClass(
            AppleMusicHookPoint.LISTEN_NOW_COLLECTION_ITEM_VIEW
        ).target
    }
    fun installArtworkContinuityHooks() {
        runCatching {
            val resolvedBuilder = runtime.hookResolver.resolveMethod(
                AppleMusicHookPoint.LISTEN_NOW_MODEL_BUILDER
            )
            val resolvedArtworkSubmit = runtime.hookResolver.resolveMethod(
                AppleMusicHookPoint.LISTEN_NOW_ARTWORK_RESOLVER
            )
            val modelClass = runtime.hookResolver.resolveClass(
                AppleMusicHookPoint.LISTEN_NOW_MODEL
            ).clazz
            val mediaEntityClass = runtime.hookResolver.resolveClass(
                AppleMusicHookPoint.LISTEN_NOW_MEDIA_ENTITY
            ).clazz
            val liveDataClass = runtime.classLoader.loadClass("androidx.lifecycle.MutableLiveData")
            val delegateClass = runtime.hookResolver.resolveClass(
                AppleMusicHookPoint.LISTEN_NOW_DELEGATING_ITEM
            ).clazz
            val builderMethod = resolvedBuilder.method
            val resolverSubmitMethod = resolvedArtworkSubmit.method
            val modelLiveDataField = generateSequence(modelClass) { it.superclass }
                .flatMap { it.declaredFields.asSequence() }
                .single { field -> liveDataClass.isAssignableFrom(field.type) }
                .apply { isAccessible = true }
            val delegateLiveDataField = generateSequence(delegateClass) { it.superclass }
                .flatMap { it.declaredFields.asSequence() }
                .single { field -> liveDataClass.isAssignableFrom(field.type) }
                .apply { isAccessible = true }
            val liveDataGetValue = AppleReflection.findMethod(liveDataClass, "getValue", 0)
            val liveDataSetValue = AppleReflection.findMethod(liveDataClass, "setValue", 1)

            runtime.hookRegistrar.installHook(
                builderMethod,
                after = { chain, result ->
                    val model = result?.takeIf(modelClass::isInstance) ?: return@installHook
                    val entity = chain.args.getOrNull(3)
                        ?.takeIf(mediaEntityClass::isInstance)
                        ?: return@installHook
                    val identity = inAppListenNowArtworkIdentity(entity)
                    val liveData = runCatching { modelLiveDataField.get(model) }.getOrNull()
                        ?: return@installHook
                    val currentUrls = normalizedInAppArtworkValueUrls(
                        runCatching { liveDataGetValue.invoke(liveData) }.getOrNull()
                    )
                    if (BuildConfig.DEBUG) {
                        logMetadataIdentity(
                            event = "listen_now_artwork_builder_identity",
                            details = "moduleVersion=${BuildConfig.VERSION_CODE}, " +
                                "liveData=${objectIdentity(liveData)}, " +
                                "currentUrlHash=${currentUrls.hashCode()}, " +
                                debugInAppListenNowArtworkIdentity(identity),
                        )
                    }
                    val key = identity.key ?: return@installHook
                    inAppListenNowArtworkKeysByLiveData[liveData] = key
                    if (currentUrls.isNotEmpty()) {
                        putInAppListenNowArtworkContinuity(key, currentUrls)
                        if (BuildConfig.DEBUG) {
                            logMetadataIdentity(
                                event = "listen_now_artwork_builder_cache_store",
                                details = "contentId=${key.id}, persistentId=${key.persistentId}, " +
                                    "contentType=${key.contentType}, artworkHash=" +
                                    "${key.artworkIdentity.hashCode()}, urls=${currentUrls.size}, " +
                                    "urlHash=${currentUrls.hashCode()}",
                            )
                        }
                        return@installHook
                    }
                    // This hook runs once per homepage card. Release behavior only needs the
                    // exact LRU entry; scanning up to 1,024 keys to prepare disabled diagnostics
                    // was an O(cache-size) main-thread cost on every empty-artwork bind.
                    val cachedArtwork = synchronized(inAppListenNowArtworkContinuityCache) {
                        inAppListenNowArtworkContinuityCache[key]
                    }
                    if (BuildConfig.DEBUG) {
                        val cacheDiagnostics = synchronized(inAppListenNowArtworkContinuityCache) {
                            val sameBaseArtworkHashes = inAppListenNowArtworkContinuityCache.keys
                                .asSequence()
                                .filter { candidate ->
                                    candidate.id == key.id &&
                                        candidate.persistentId == key.persistentId &&
                                        candidate.contentType == key.contentType
                                }
                                .map { candidate -> candidate.artworkIdentity.hashCode() }
                                .distinct()
                                .toList()
                            inAppListenNowArtworkContinuityCache.size to sameBaseArtworkHashes
                        }
                        logMetadataIdentity(
                            event = "listen_now_artwork_cache_lookup",
                            details = "contentId=${key.id}, persistentId=${key.persistentId}, " +
                                "contentType=${key.contentType}, artworkHash=" +
                                "${key.artworkIdentity.hashCode()}, exactHit=" +
                                "${cachedArtwork != null}, cacheSize=${cacheDiagnostics.first}, " +
                                "sameBaseArtworkHashes=${cacheDiagnostics.second}",
                        )
                    }
                    val restoredUrls = selectInAppArtworkContinuityUrls(
                        currentUrls = currentUrls,
                        cachedUrls = cachedArtwork?.urls,
                        cachedAtUptimeMillis = cachedArtwork?.capturedAtUptimeMillis,
                        nowUptimeMillis = SystemClock.uptimeMillis(),
                        ttlMillis = LISTEN_NOW_ARTWORK_CONTINUITY_TTL_MS,
                    ) ?: run {
                        if (cachedArtwork != null) {
                            synchronized(inAppListenNowArtworkContinuityCache) {
                                inAppListenNowArtworkContinuityCache.remove(key)
                            }
                        }
                        return@installHook
                    }
                    liveDataSetValue.invoke(liveData, restoredUrls.toTypedArray())
                    inAppListenNowSeededArtwork[liveData] = InAppListenNowSeededArtwork(
                        key = key,
                        urls = restoredUrls,
                    )
                    if (BuildConfig.DEBUG) {
                        logMetadataIdentity(
                            event = "listen_now_artwork_continuity_seeded",
                            details = "contentId=${key.id}, persistentId=${key.persistentId}, " +
                                "contentType=${key.contentType}, artworkHash=" +
                                "${key.artworkIdentity.hashCode()}, urls=${restoredUrls.size}, " +
                                "urlHash=${restoredUrls.hashCode()}",
                        )
                    }
                },
            )

            runtime.hookRegistrar.installConditionalVoidSkipHook(resolverSubmitMethod) { chain ->
                val delegate = chain.args.firstOrNull()
                    ?.takeIf(delegateClass::isInstance)
                    ?: return@installConditionalVoidSkipHook false
                val liveData = runCatching { delegateLiveDataField.get(delegate) }.getOrNull()
                    ?: return@installConditionalVoidSkipHook false
                val seeded = inAppListenNowSeededArtwork[liveData]
                    ?: return@installConditionalVoidSkipHook false
                val effectiveKey = preferredInAppListenNowArtworkKey(
                    builderKey = inAppListenNowArtworkKeysByLiveData[liveData],
                    delegateKey = inAppListenNowArtworkContinuityKey(delegate),
                )
                val currentUrls = normalizedInAppArtworkValueUrls(
                    runCatching { liveDataGetValue.invoke(liveData) }.getOrNull()
                )
                val skip = shouldSkipInAppListenNowArtworkLookup(
                    keyMatches = effectiveKey == seeded.key,
                    currentUrls = currentUrls,
                    seededUrls = seeded.urls,
                )
                if (skip && BuildConfig.DEBUG) {
                    logMetadataIdentity(
                        event = "listen_now_artwork_lookup_skipped",
                        details = "contentId=${seeded.key.id}, " +
                            "persistentId=${seeded.key.persistentId}, " +
                            "contentType=${seeded.key.contentType}, " +
                            "urlHash=${seeded.urls.hashCode()}",
                    )
                }
                skip
            }
            ProviderLogger.info(
                "Apple Music 主页 Listen Now 封面连续性 Hook 已安装: " +
                    "builder=${builderMethod.name}/${builderMethod.parameterCount}, " +
                    "resolver=${resolverSubmitMethod.name}/${resolverSubmitMethod.parameterCount}, " +
                    "fallback=${resolvedBuilder.compatibilityFallback ||
                        resolvedArtworkSubmit.compatibilityFallback}"
            )
        }.onFailure {
            runtime.hookRegistrar.reportInstallationFailure(it)
            ProviderLogger.error("Apple Music 主页 Listen Now 封面连续性 Hook 安装失败", it)
        }
    }

    private fun inAppListenNowArtworkContinuityKey(
        item: Any,
    ): InAppListenNowArtworkContinuityKey? = inAppListenNowArtworkIdentity(item).key

    fun inAppListenNowArtworkIdentity(
        item: Any,
    ): InAppListenNowArtworkIdentity {
        val target = collectionItemRuntimeTarget
        val id = runCatching {
            AppleReflection.callIfPresent(
                item,
                target.runtimeMemberName(AppleMusicRuntimeMember.COLLECTION_ITEM_GET_ID_METHOD),
            )?.toString()
        }
            .getOrNull()
            ?.trim()
            .orEmpty()
        val persistentId = runCatching {
            (AppleReflection.callIfPresent(
                item,
                target.runtimeMemberName(
                    AppleMusicRuntimeMember.COLLECTION_ITEM_GET_PERSISTENT_ID_METHOD
                ),
            ) as? Number)?.toLong()
        }.getOrNull() ?: 0L
        val contentType = runCatching {
            (AppleReflection.callIfPresent(
                item,
                target.runtimeMemberName(
                    AppleMusicRuntimeMember.COLLECTION_ITEM_GET_CONTENT_TYPE_METHOD
                ),
            ) as? Number)?.toInt()
        }.getOrNull() ?: -1
        val artworkTokenEntries = runCatching {
            @Suppress("UNCHECKED_CAST")
            (AppleReflection.callIfPresent(
                item,
                target.runtimeMemberName(
                    AppleMusicRuntimeMember.ARTWORK_GET_ALL_ARTWORK_TOKENS_METHOD
                ),
            ) as? Map<Any?, Any?>)
                .orEmpty()
                .entries
                .mapNotNull { (variant, token) ->
                    val normalizedToken = token?.toString()?.trim().orEmpty()
                    if (normalizedToken.isEmpty()) null else "$variant=$normalizedToken"
                }
                .sorted()
        }.getOrDefault(emptyList())
        val artworkTokens = artworkTokenEntries.joinToString("|")
        val fetchableArtworkToken = runCatching {
            AppleReflection.callIfPresent(
                item,
                target.runtimeMemberName(
                    AppleMusicRuntimeMember.ARTWORK_GET_FETCHABLE_ARTWORK_TOKEN_METHOD
                ),
            )?.toString()
        }.getOrNull()?.trim().orEmpty()
        val artworkToken = runCatching {
            AppleReflection.callIfPresent(
                item,
                target.runtimeMemberName(
                    AppleMusicRuntimeMember.ARTWORK_GET_ARTWORK_TOKEN_METHOD
                ),
            )?.toString()
        }.getOrNull()?.trim().orEmpty()
        val singularArtworkToken = fetchableArtworkToken.ifEmpty { artworkToken }
        val artworkIdentity = artworkTokens.ifEmpty { singularArtworkToken }
        val key = if (id.isEmpty() || persistentId == 0L || artworkIdentity.isEmpty()) {
            null
        } else {
            InAppListenNowArtworkContinuityKey(
                id = id,
                persistentId = persistentId,
                contentType = contentType,
                artworkIdentity = artworkIdentity,
            )
        }
        return InAppListenNowArtworkIdentity(
            id = id,
            persistentId = persistentId,
            contentType = contentType,
            allArtworkTokenCount = artworkTokenEntries.size,
            allArtworkIdentity = artworkTokens,
            fetchableArtworkToken = fetchableArtworkToken,
            artworkToken = artworkToken,
            selectedArtworkIdentity = artworkIdentity,
            key = key,
        )
    }

    fun debugInAppListenNowArtworkIdentity(
        identity: InAppListenNowArtworkIdentity,
    ): String =
        "contentId=${identity.id.ifEmpty { "none" }}, " +
            "persistentId=${identity.persistentId}, contentType=${identity.contentType}, " +
            "allTokenCount=${identity.allArtworkTokenCount}, " +
            "allTokenHash=${identity.allArtworkIdentity.takeIf(String::isNotEmpty)?.hashCode()}, " +
            "fetchableTokenHash=" +
            "${identity.fetchableArtworkToken.takeIf(String::isNotEmpty)?.hashCode()}, " +
            "artworkTokenHash=${identity.artworkToken.takeIf(String::isNotEmpty)?.hashCode()}, " +
            "selectedArtworkHash=" +
            "${identity.selectedArtworkIdentity.takeIf(String::isNotEmpty)?.hashCode()}, " +
            "keyValid=${identity.key != null}"

    private fun putInAppListenNowArtworkContinuity(
        key: InAppListenNowArtworkContinuityKey,
        urls: Collection<String>,
    ) {
        val normalizedUrls = urls.map(String::trim).filter(String::isNotEmpty).distinct()
        if (normalizedUrls.isEmpty()) return
        synchronized(inAppListenNowArtworkContinuityCache) {
            inAppListenNowArtworkContinuityCache[key] = InAppArtworkContinuityEntry(
                urls = normalizedUrls,
                capturedAtUptimeMillis = SystemClock.uptimeMillis(),
            )
        }
    }

    fun onArtworkDelegateResolved(
        delegate: Any,
        liveData: Any?,
        urls: List<String>,
    ) {
        val identity = inAppListenNowArtworkIdentity(delegate)
        val builderKey = liveData?.let(inAppListenNowArtworkKeysByLiveData::get)
        if (BuildConfig.DEBUG && builderKey != null) {
            logMetadataIdentity(
                event = "listen_now_artwork_delegate_cache_candidate",
                details = "moduleVersion=${BuildConfig.VERSION_CODE}, " +
                    "liveData=${objectIdentity(liveData)}, " +
                    "builderArtworkHash=${builderKey?.artworkIdentity?.hashCode()}, " +
                    "builderKeyMatchesDelegate=${builderKey == identity.key}, " +
                    "urls=${urls.size}, urlHash=${urls.hashCode()}, " +
                    debugInAppListenNowArtworkIdentity(identity),
            )
        }
        val cacheKey = preferredInAppListenNowArtworkKey(
            builderKey = builderKey,
            delegateKey = identity.key,
        )
        cacheKey?.let { key ->
            putInAppListenNowArtworkContinuity(key, urls)
            if (BuildConfig.DEBUG && builderKey != null) {
                logMetadataIdentity(
                    event = "listen_now_artwork_delegate_cache_stored",
                    details = "contentId=${key.id}, persistentId=${key.persistentId}, " +
                        "contentType=${key.contentType}, artworkHash=" +
                        "${key.artworkIdentity.hashCode()}, urls=${urls.size}, " +
                        "urlHash=${urls.hashCode()}, keyOrigin=" +
                        "${if (builderKey != null) "builder_live_data" else "delegate"}",
                )
            }
        }
    }

    private fun logMetadataIdentity(event: String, details: String) = ProviderLogger.diagnostic("$event: $details")

    private fun objectIdentity(value: Any?): String =
        value?.let { "${it.javaClass.name}@${System.identityHashCode(it)}" } ?: "null"

}
