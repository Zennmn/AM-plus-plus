package io.github.proify.lyricon.amprovider.xposed

import android.os.SystemClock
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.Alias
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.CatalogAccess
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.CatalogPage
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.CatalogRequestLocalization
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.CatalogResponseSnapshot
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.LocalizedEntityType
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.RequestPriority
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.AccountRegionLookupRequest
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.Companion.CATALOG_REQUEST_TOKEN_PARAM
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.Companion.catalogRequestSequence
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.Companion.pendingCatalogRequests
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.Companion.QUERY_TIMEOUT_MS
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.Companion.isCoroutineSuspended
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicBoolean

private const val ISRC_PAGE_SIZE = 25

internal fun AppleInternalCatalogResolver.queryByConfiguredRegion(
    mediaIds: List<String>,
    entityType: LocalizedEntityType,
    storefront: String,
    language: String,
    onResult: (CatalogResult<CatalogPage>) -> Unit,
) = queryResponse(
    target = CatalogRequestLocalization(storefront, language),
    entityType = entityType,
    params = mapOf("ids" to mediaIds.joinToString(",")),
    onResult = onResult,
    transform = { response -> CatalogResult.Hit(parseCatalogPage(response, language)) },
)

internal fun AppleInternalCatalogResolver.queryByIsrc(
    isrc: String,
    storefront: String,
    language: String,
    account: AccountMetadata,
    localizedAlbum: String?,
    onResult: (CatalogResult<Alias>) -> Unit,
) = queryResponse(
    target = CatalogRequestLocalization(storefront, language),
    entityType = LocalizedEntityType.SONG,
    params = mapOf("filter[isrc]" to isrc, "limit" to ISRC_PAGE_SIZE.toString()),
    onResult = onResult,
    transform = { response ->
        val page = parseCatalogPage(response, language)
        AppleMetadataResolutionEngine.matchIsrcFallback(
            account, page.entities, page.complete && page.entities.size < ISRC_PAGE_SIZE,
            localizedAlbum,
        )
    },
)

/** Reads one song in the account's own region without adding a rewrite token. */
internal fun AppleInternalCatalogResolver.queryAccountRegionSong(
    mediaId: String,
    onResult: (CatalogResult<CatalogPage>) -> Unit,
) {
    val songId = catalogEntityId(mediaId, LocalizedEntityType.SONG.path)
    if (songId == null) {
        onResult(CatalogResult.Failed)
        return
    }
    queryAccountRegionPage(listOf(songId), onResult)
}

/** Queues up to [AppleInternalCatalogResolver.ACCOUNT_REGION_BATCH_SIZE] IDs per account-region batch. */
internal fun AppleInternalCatalogResolver.queryAccountRegionSongs(
    mediaIds: Collection<String>,
    priority: RequestPriority = RequestPriority.VISIBLE,
    onResult: (List<String>, CatalogResult<CatalogPage>) -> Unit,
) {
    val requested = mediaIds.asSequence()
        .map(String::trim)
        .filter(String::isNotEmpty)
        .distinct()
        .toList()
    if (requested.isEmpty()) return
    val valid = mutableListOf<String>()
    requested.forEach { raw ->
        val songId = catalogEntityId(raw, LocalizedEntityType.SONG.path)
        if (songId == null) onResult(listOf(raw), CatalogResult.Failed) else valid += songId
    }
    if (valid.isEmpty()) return
    val key = synchronized(accountRegionPending) {
        accountRegionRequestSequence += 1L
        accountRegionRequestSequence
    }
    enqueueAccountRegionRequest(AccountRegionLookupRequest(key, valid, priority, onResult))
}

internal fun AppleInternalCatalogResolver.queryAccountRegionPage(
    songIds: List<String>,
    onResult: (CatalogResult<CatalogPage>) -> Unit,
) = queryResponse(
        target = null,
        entityType = LocalizedEntityType.SONG,
        params = mapOf("ids" to songIds.joinToString(",")),
        onResult = onResult,
        transform = { response -> CatalogResult.Hit(parseCatalogPage(response, "")) },
    )

internal fun catalogTransportStatus(status: Int?): CatalogResult<Nothing>? = when (status) {
    204, 404 -> CatalogResult.Missing
    in 200..299 -> null
    else -> CatalogResult.Failed
}

/** Invoke and snapshot on main. Only the immutable snapshot crosses to the parser executor. */
private fun <T> AppleInternalCatalogResolver.queryResponse(
    target: CatalogRequestLocalization?,
    entityType: LocalizedEntityType,
    params: Map<String, String>,
    onResult: (CatalogResult<T>) -> Unit,
    transform: (CatalogResponseSnapshot) -> CatalogResult<T>,
) {
    mainHandler.post {
        val token = if (target != null) catalogRequestSequence.incrementAndGet().toString(36) else null
        val completed = AtomicBoolean()
        val start = SystemClock.elapsedRealtime()
        val responseTask = catalogResponseDispatcher.newTask<Any, CatalogResponseSnapshot, CatalogResult<T>>(
            snapshotOnMain = { response -> snapshotCatalogResponse(requireNotNull(response)) },
            transformOffMain = { snapshot -> transform(requireNotNull(snapshot)) },
            publishOnMain = onResult,
            failOnMain = { error ->
                ProviderLogger.error(
                    "Apple catalog response unavailable: ${entityType.path}/${target?.storefront ?: "account"}",
                    error,
                )
                onResult(CatalogResult.Failed)
            },
        )
        val timeout = Runnable {
            if (!completed.compareAndSet(false, true)) return@Runnable
            token?.let(pendingCatalogRequests::remove)
            responseTask.cancel()
            ProviderLogger.info(
                "Apple catalog query timed out: token=${token ?: "account"}, path=${entityType.path}, " +
                    "storefront=${target?.storefront ?: "account"}"
            )
            onResult(CatalogResult.Failed)
        }
        fun finish(response: Any?, error: Throwable? = null) {
            if (!completed.compareAndSet(false, true)) return
            mainHandler.removeCallbacks(timeout)
            token?.let(pendingCatalogRequests::remove)
            val status = target?.let { catalogTransportStatus(it.httpStatus) }
            if (status == null && error == null && response != null) {
                responseTask.submit(response)
                return
            }
            val result = status ?: CatalogResult.Failed
            if (result == CatalogResult.Failed) {
                val message = "Apple catalog query failed: token=${token ?: "account"}, status=${target?.httpStatus}, " +
                    "storefront=${target?.storefront ?: "account"}, elapsedMs=${SystemClock.elapsedRealtime() - start}"
                if (error != null) ProviderLogger.error(message, error) else ProviderLogger.info(message)
            }
            mainHandler.post { onResult(result) }
        }
        val queryParams = (params + mapOf("platform" to "android")).toMutableMap()
        if (target != null) {
            val requestToken = requireNotNull(token)
            queryParams["l"] = target.language
            queryParams[CATALOG_REQUEST_TOKEN_PARAM] = requestToken
            pendingCatalogRequests[requestToken] = target
        }
        mainHandler.postDelayed(timeout, QUERY_TIMEOUT_MS)
        runCatching {
            val access = catalogAccess ?: createCatalogAccess().also { catalogAccess = it }
            val continuation = createDirectCatalogContinuation(access, { finish(it) }, { finish(null, it) })
            val result = access.directQueryMethod.invoke(access.mediaApi, entityType.path, queryParams, continuation)
            if (!isCoroutineSuspended(result)) finish(result, coroutineResultFailure(result))
        }.onFailure { finish(null, it) }
    }
}

internal fun AppleInternalCatalogResolver.readAccountStorefront(): String? = runCatching {
    val holder = resolvedCatalogHolder
    val mediaApi = catalogAccess?.mediaApi ?: NativeCatalogAccessContract.mediaApi(
        holder.clazz, holder.target.runtimeMemberName(AppleMusicRuntimeMember.MEDIA_API_HOLDER_GET_MEDIA_API_METHOD),
    )
    val field = holder.target.runtimeMemberName(AppleMusicRuntimeMember.MEDIA_API_STOREFRONT_FIELD)
    NativeCatalogAccessContract.accountStorefront(mediaApi, field)?.lowercase()?.takeIf { it.length == 2 }
}.getOrNull()

internal fun AppleInternalCatalogResolver.createDirectCatalogContinuation(
        access: CatalogAccess,
        onSuccess: (Any?) -> Unit,
        onFailure: (Throwable) -> Unit,
    ): Any = Proxy.newProxyInstance(
        access.continuationType.classLoader ?: classLoader,
        arrayOf(access.continuationType),
    ) { proxy, method, args ->
        when (method.name) {
            "getContext" -> access.emptyCoroutineContext
            "resumeWith" -> {
                val result = args?.firstOrNull()
                val failure = coroutineResultFailure(result)
                if (failure != null) onFailure(failure) else onSuccess(result)
                null
            }
            "equals" -> proxy === args?.firstOrNull()
            "hashCode" -> System.identityHashCode(proxy)
            "toString" -> "AppleCatalogContinuation"
            else -> null
        }
    }


internal fun AppleInternalCatalogResolver.coroutineResultFailure(result: Any?): Throwable? {
        if (result is Throwable) return result
        val value = result ?: return null
        // Kotlin's Result.Failure is the only wrapper whose field we need to inspect.  Do not
        // reflect arbitrary Apple response objects from a continuation/network thread.
        if (value.javaClass.name != "kotlin.Result\$Failure") return null
        val fields = value.javaClass.declaredFields.filterNot { field ->
            Modifier.isStatic(field.modifiers)
        }
        if (fields.size != 1) return null
        val field = fields.single()
        if (!Throwable::class.java.isAssignableFrom(field.type)) return null
        field.isAccessible = true
        return field.get(value) as? Throwable
    }


internal fun AppleInternalCatalogResolver.createCatalogAccess(): CatalogAccess {
        val resolvedHolder = resolvedCatalogHolder
        val holderClass = resolvedHolder.clazz
        val mediaApi = NativeCatalogAccessContract.mediaApi(
            holderClass,
            resolvedHolder.target.runtimeMemberName(
                AppleMusicRuntimeMember.MEDIA_API_HOLDER_GET_MEDIA_API_METHOD
            ),
        )
        val directQueryMethod = findDirectCatalogQueryMethod(
            clazz = mediaApi.javaClass,
            methodName = resolvedHolder.target.runtimeMemberName(
                AppleMusicRuntimeMember.MEDIA_API_DIRECT_QUERY_METHOD
            ),
        )
        val continuationType = directQueryMethod.parameterTypes[2]
        val coroutineContextType = continuationType.methods.firstOrNull { method ->
            method.name == "getContext" && method.parameterCount == 0
        }?.returnType ?: error("Apple Continuation context type unavailable")
        val emptyCoroutineContext = createEmptyCoroutineContext(coroutineContextType)
        return CatalogAccess(
            mediaApi = mediaApi,
            directQueryMethod = directQueryMethod,
            continuationType = continuationType,
            emptyCoroutineContext = emptyCoroutineContext,
        )
    }


internal fun AppleInternalCatalogResolver.findDirectCatalogQueryMethod(clazz: Class<*>, methodName: String): Method {
        return AppleCatalogQueryMethod.resolve(clazz, methodName)
    }


internal fun AppleInternalCatalogResolver.createEmptyCoroutineContext(contextType: Class<*>): Any =
        Proxy.newProxyInstance(
            contextType.classLoader ?: classLoader,
            arrayOf(contextType),
        ) { proxy, method, args ->
            when (method.name) {
                "fold" -> args?.firstOrNull()
                "get" -> null
                "minusKey" -> proxy
                "plus" -> args?.firstOrNull()
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> 0
                "toString" -> "EmptyCoroutineContext"
                else -> null
            }
        }

internal fun AppleInternalCatalogResolver.catalogMember(member: AppleMusicRuntimeMember): String =
    resolvedCatalogHolder.target.runtimeMemberName(member)
