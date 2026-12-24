package dev.amenhancer.module.hook

import android.view.View
import dev.amenhancer.module.ModuleConstants
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.IdentityHashMap
import java.util.Locale

internal enum class SymbolMatch {
    VERSION_PROFILE,
    STABLE_NAME,
    STRUCTURAL_FALLBACK,
}

internal sealed interface TargetResolution<out T : Any> {
    val symbol: String
    val summary: String

    data class Found<T : Any>(
        override val symbol: String,
        val value: T,
        val match: SymbolMatch,
        val profileId: String?,
    ) : TargetResolution<T> {
        override val summary: String = buildString {
            append(symbol).append(" resolved via ").append(match.name.lowercase())
            profileId?.let { append(" [").append(it).append(']') }
        }
    }

    data class Missing(
        override val symbol: String,
        val profileId: String?,
    ) : TargetResolution<Nothing> {
        override val summary: String = "$symbol was not found" + profileId?.let { " [$it]" }.orEmpty()
    }

    data class Ambiguous(
        override val symbol: String,
        val candidates: List<String>,
        val profileId: String?,
    ) : TargetResolution<Nothing> {
        override val summary: String =
            "$symbol was ambiguous (" + candidates.size + " candidates)" +
                candidates.take(3).joinToString(prefix = ": ", separator = ", ") +
                profileId?.let { " [$it]" }.orEmpty()
    }
}

internal fun <T : Any> TargetResolution<T>.valueOrNull(): T? =
    (this as? TargetResolution.Found<T>)?.value

internal interface TargetClassSource {
    fun classNames(): List<String>
    fun loadClass(name: String): Class<*>?
}

internal class TargetClassIndex(private val source: TargetClassSource) {
    private val names: List<String> by lazy {
        source.classNames().distinct().sorted()
    }
    private val loaded = mutableMapOf<String, Class<*>?>()

    fun load(name: String): Class<*>? = synchronized(loaded) {
        if (loaded.containsKey(name)) return@synchronized loaded[name]
        source.loadClass(name).also { loaded[name] = it }
    }

    fun classes(
        namePredicate: (String) -> Boolean,
        contract: (Class<*>) -> Boolean,
    ): List<Class<*>> = names.asSequence()
        .filter(namePredicate)
        .mapNotNull(::load)
        .filter { candidate -> runCatching { contract(candidate) }.getOrDefault(false) }
        .distinctBy(Class<*>::getName)
        .toList()

    fun methods(
        namePredicate: (String) -> Boolean,
        contract: (Method) -> Boolean,
    ): List<Method> = classes(namePredicate) { true }
        .flatMap { type ->
            runCatching {
                type.declaredMethods.filter { method ->
                    runCatching { contract(method) }.getOrDefault(false)
                }
            }.getOrDefault(emptyList())
        }
        .distinctBy(::methodIdentity)

    fun fields(
        namePredicate: (String) -> Boolean,
        contract: (Field) -> Boolean,
    ): List<Field> = classes(namePredicate) { true }
        .flatMap { type ->
            runCatching {
                type.declaredFields.filter { field ->
                    runCatching { contract(field) }.getOrDefault(false)
                }
            }.getOrDefault(emptyList())
        }
        .distinctBy(::fieldIdentity)

    fun hierarchyMethods(
        namePredicate: (String) -> Boolean,
        contract: (Method) -> Boolean,
    ): List<Method> = classes(namePredicate) { true }
        .flatMap { type -> methodsFromHierarchy(type, contract) }
        .distinctBy(::methodIdentity)

    fun hierarchyFields(
        namePredicate: (String) -> Boolean,
        contract: (Field) -> Boolean,
    ): List<Field> = classes(namePredicate) { true }
        .flatMap { type -> fieldsFromHierarchy(type, contract) }
        .distinctBy(::fieldIdentity)

    fun methodsFromHierarchy(type: Class<*>, contract: (Method) -> Boolean): List<Method> =
        generateSequence(type) { it.superclass }
            .flatMap { current ->
                current.declaredMethods.asSequence().filter { method ->
                    runCatching { contract(method) }.getOrDefault(false)
                }
            }
            .distinctBy(::methodIdentity)
            .toList()

    fun fieldsFromHierarchy(type: Class<*>, contract: (Field) -> Boolean): List<Field> =
        generateSequence(type) { it.superclass }
            .flatMap { current ->
                current.declaredFields.asSequence().filter { field ->
                    runCatching { contract(field) }.getOrDefault(false)
                }
            }
            .distinctBy(::fieldIdentity)
            .toList()
}

internal class TargetSymbolKey<T : Any>(
    val id: String,
    internal val profileCandidates: TargetClassIndex.(AppleMusicProfile?) -> List<T> = { emptyList() },
    internal val profilePolicy: ProfilePolicy = ProfilePolicy.NO_PROFILE,
    internal val stableCandidates: TargetClassIndex.() -> List<T> = { emptyList() },
    internal val structuralCandidates: TargetClassIndex.() -> List<T>,
    internal val identity: (T) -> String,
)

internal enum class ProfilePolicy {
    NO_PROFILE,
    /** The verified identity is authoritative; a stale profile degrades this symbol. */
    EXACT_REQUIRED,
    /** Try the verified identity first, then the symbol's reviewed safe fallback contract. */
    EXACT_PREFERRED,
}

internal interface TargetSymbolResolver {
    fun <T : Any> resolve(symbol: TargetSymbolKey<T>): TargetResolution<T>
}

internal class IndexedTargetSymbolResolver(
    build: TargetBuild,
    source: TargetClassSource,
) : TargetSymbolResolver {
    private val profile = AppleMusicProfiles.match(build)
    private val index = TargetClassIndex(source)
    private val resolutions = IdentityHashMap<TargetSymbolKey<*>, TargetResolution<*>>()

    override fun <T : Any> resolve(symbol: TargetSymbolKey<T>): TargetResolution<T> =
        synchronized(resolutions) {
            @Suppress("UNCHECKED_CAST")
            resolutions[symbol]?.let { return@synchronized it as TargetResolution<T> }
            resolveUncached(symbol).also { resolutions[symbol] = it }
        }

    private fun <T : Any> resolveUncached(symbol: TargetSymbolKey<T>): TargetResolution<T> {
        profile?.methodContracts?.get(symbol.id)?.let { contract ->
            val candidates = index.load(contract.owner)?.declaredMethods.orEmpty().filter(contract::matches)
            @Suppress("UNCHECKED_CAST")
            return select(symbol, candidates as List<T>, SymbolMatch.VERSION_PROFILE)
                ?: TargetResolution.Missing(symbol.id, profile.id)
        }
        profile?.fieldContracts?.get(symbol.id)?.let { contract ->
            val candidates = index.load(contract.owner)?.declaredFields.orEmpty().filter(contract::matches)
            @Suppress("UNCHECKED_CAST")
            return select(symbol, candidates as List<T>, SymbolMatch.VERSION_PROFILE)
                ?: TargetResolution.Missing(symbol.id, profile.id)
        }
        if (profile != null && symbol.profilePolicy != ProfilePolicy.NO_PROFILE) {
            select(
                symbol,
                symbol.profileCandidates(index, profile),
                SymbolMatch.VERSION_PROFILE,
            )?.let { return it }
            if (symbol.profilePolicy == ProfilePolicy.EXACT_REQUIRED ||
                symbol.id in profile.methodContracts || symbol.id in profile.fieldContracts) {
                return TargetResolution.Missing(symbol.id, profile.id)
            }
        }
        select(symbol, symbol.stableCandidates(index), SymbolMatch.STABLE_NAME)?.let { return it }
        val fallback = distinctCandidates(symbol, symbol.structuralCandidates(index))
        return when (fallback.size) {
            0 -> TargetResolution.Missing(symbol.id, profile?.id)
            1 -> TargetResolution.Found(
                symbol = symbol.id,
                value = fallback.single(),
                match = SymbolMatch.STRUCTURAL_FALLBACK,
                profileId = profile?.id,
            )
            else -> TargetResolution.Ambiguous(symbol.id, fallback.map(symbol.identity), profile?.id)
        }
    }

    private fun <T : Any> select(
        symbol: TargetSymbolKey<T>,
        candidates: List<T>,
        match: SymbolMatch,
    ): TargetResolution<T>? {
        val distinct = distinctCandidates(symbol, candidates)
        return when (distinct.size) {
            0 -> null
            1 -> TargetResolution.Found(symbol.id, distinct.single(), match, profile?.id)
            else -> TargetResolution.Ambiguous(symbol.id, distinct.map(symbol.identity), profile?.id)
        }
    }

    private fun <T : Any> distinctCandidates(symbol: TargetSymbolKey<T>, candidates: List<T>): List<T> =
        candidates.distinctBy(symbol.identity)
}

internal data class AppleMusicProfile(
    val id: String,
    val exactClasses: Map<TargetSymbolId, String>,
    val exactMethods: Map<TargetSymbolId, String> = emptyMap(),
    val exactFields: Map<TargetSymbolId, String> = emptyMap(),
    val methodContracts: Map<String, ProfileMethodContract> = emptyMap(),
    val fieldContracts: Map<String, ProfileFieldContract> = emptyMap(),
)

/** Complete descriptors for verified new-build seams; legacy predicates remain unchanged. */
internal data class ProfileMethodContract(
    val owner: String,
    val name: String,
    val parameters: List<String>,
    val returns: String,
    val isStatic: Boolean,
) {
    fun matches(method: Method): Boolean = method.declaringClass.name == owner &&
        method.name == name && method.parameterTypes.map { it.name } == parameters &&
        method.returnType.name == returns && Modifier.isStatic(method.modifiers) == isStatic &&
        !Modifier.isAbstract(method.modifiers) && !method.isBridge && !method.isSynthetic
}

internal data class ProfileFieldContract(val owner: String, val name: String, val type: String) {
    fun matches(field: Field): Boolean = field.declaringClass.name == owner &&
        field.name == name && field.type.name == type && !Modifier.isStatic(field.modifiers)
}

internal enum class TargetSymbolId {
    LYRICS_FRAGMENT,
    LYRICS_VIEW_MODEL,
    SONG_INFO_PTR,
    SONG_INFO_NATIVE,
    TTML_PARSER_NATIVE,
    LYRICS_CURRENT_ITEM_FIELD,
    PLAYER_METADATA_HUB,
    METADATA_TO_ITEM_CONVERTER,
    MEDIA_ENTITY_TO_SONG_CONVERTER,
    SETTINGS_FRAGMENT,
    SETTINGS_DATA_CATEGORY_BUILD_METHOD,
    CELLULAR_AVAILABILITY_OWNER,
    CELLULAR_AVAILABILITY_METHOD,
}

internal object AppleMusicProfiles {
    fun match(build: TargetBuild): AppleMusicProfile? =
        dev.amenhancer.host.applemusic.AppleMusicHostProfiles.find(
            build.packageName, build.versionName, build.versionCode,
        )?.let { profile ->
            val indexed = profile.document.getJSONObject("indexed")
            fun names(section: String): Map<TargetSymbolId, String> {
                val values = indexed.getJSONObject(section)
                return values.keys().asSequence().associate { key ->
                    TargetSymbolId.valueOf(key) to values.getString(key)
                }
            }
            val methods = indexed.optJSONObject("methodContracts")
            val fields = indexed.optJSONObject("fieldContracts")
            AppleMusicProfile(profile.id, names("classes"), names("methods"), names("fields"),
                methods?.keys()?.asSequence()?.associateWith { key ->
                    val entry = methods.getJSONObject(key)
                    val parameters = entry.getJSONArray("parameters")
                    ProfileMethodContract(entry.getString("owner"), entry.getString("name"),
                        List(parameters.length()) { parameters.getString(it) },
                        entry.getString("returns"), entry.getBoolean("static"))
                }.orEmpty(),
                fields?.keys()?.asSequence()?.associateWith { key ->
                    val entry = fields.getJSONObject(key)
                    ProfileFieldContract(entry.getString("owner"), entry.getString("name"), entry.getString("type"))
                }.orEmpty())
        }
}

internal object AppleMusicSymbols {
    /** Verified original DEX gates; do not guess from boolean/void method shapes on another build. */
    val SettingsDataCategoryBuild = methodSymbol(
        id = "settings-data-category-build",
        profileOwner = TargetSymbolId.SETTINGS_FRAGMENT,
        exactMethodId = TargetSymbolId.SETTINGS_DATA_CATEGORY_BUILD_METHOD,
        fallbackOwner = { false },
        contract = { method ->
            isCellularHookMethod(method, static = false) &&
                method.parameterTypes.isEmpty() && method.returnType == Void.TYPE
        },
    )

    val CellularAvailability = methodSymbol(
        id = "cellular-availability",
        profileOwner = TargetSymbolId.CELLULAR_AVAILABILITY_OWNER,
        exactMethodId = TargetSymbolId.CELLULAR_AVAILABILITY_METHOD,
        fallbackOwner = { false },
        contract = { method ->
            isCellularHookMethod(method, static = false) &&
                method.parameterTypes.isEmpty() &&
                method.returnType == Boolean::class.javaPrimitiveType
        },
    )

    /** The verified BottomSheet callback that owns cover alignment on each glass-supported build. */
    val LyricsViewModel = classSymbol(
        id = "lyrics-view-model",
        profileId = TargetSymbolId.LYRICS_VIEW_MODEL,
        profilePolicy = ProfilePolicy.EXACT_PREFERRED,
        stableName = "com.apple.android.music.player.viewmodel.PlayerLyricsViewModel",
        fallbackName = { it.endsWith(".PlayerLyricsViewModel", ignoreCase = true) },
        contract = { true },
    )

    val SongInfoPtr = classSymbol(
        id = "song-info-ptr",
        profileId = TargetSymbolId.SONG_INFO_PTR,
        profilePolicy = ProfilePolicy.EXACT_PREFERRED,
        stableName = "com.apple.android.music.ttml.javanative.model.SongInfo\$SongInfoPtr",
        fallbackName = { it.endsWith(".ttml.javanative.model.SongInfo\$SongInfoPtr") },
        contract = ::hasSongInfoPtrContract,
    )

    val SongInfoNative = classSymbol(
        id = "song-info-native",
        profileId = TargetSymbolId.SONG_INFO_NATIVE,
        profilePolicy = ProfilePolicy.EXACT_PREFERRED,
        stableName = "com.apple.android.music.ttml.javanative.model.SongInfo\$SongInfoNative",
        fallbackName = { it.endsWith(".ttml.javanative.model.SongInfo\$SongInfoNative") },
        contract = ::hasSongInfoNativeContract,
    )

    /**
     * PlayerLyricsViewFragment.I2(SongInfoPtr) — the lyrics installation
     * entry point. The contract requires the exact name "I2" plus the
     * SongInfoPtr shape, so the same-shaped R2(SongInfoPtr) can never be
     * selected silently: a version whose I2 is missing resolves Missing even
     * when R2 is present.
     */
    val LyricsInstallMethod = methodSymbol(
        id = "lyrics-install-method",
        profileOwner = TargetSymbolId.LYRICS_FRAGMENT,
        fallbackOwner = { it.endsWith(".PlayerLyricsViewFragment") },
        contract = ::isLyricsInstallMethod,
    )

    val PlayerMetadataPublishMethod = TargetSymbolKey(
        id = "player-metadata-publish-method",
        profilePolicy = ProfilePolicy.EXACT_PREFERRED,
        profileCandidates = { profile ->
            runCatching {
                profile?.exactClasses?.get(TargetSymbolId.PLAYER_METADATA_HUB)
                    ?.let(::load)
                    ?.declaredMethods
                    ?.filter { method -> profile?.methodContracts?.get("player-metadata-publish-method")
                        ?.matches(method) ?: isPlayerMetadataPublishMethod(method) }
                    .orEmpty()
            }.getOrDefault(emptyList())
        },
        structuralCandidates = {
            val metadataType = metadataConverterCandidates().singleOrNull()
                ?.parameterTypes
                ?.singleOrNull()
            if (metadataType == null) {
                emptyList()
            } else {
                methods(::isShortPlayerClass) { method ->
                    isStructuralPlayerMetadataPublishMethod(method, metadataType)
                }
            }
        },
        identity = ::methodIdentity,
    )

    val MetadataToPlaybackItemMethod = methodSymbol(
        id = "metadata-to-playback-item-method",
        profileOwner = TargetSymbolId.METADATA_TO_ITEM_CONVERTER,
        profilePolicy = ProfilePolicy.EXACT_PREFERRED,
        fallbackOwner = ::isShortPlayerClass,
        contract = ::isMetadataToPlaybackItemMethod,
        structuralContract = ::isStructurallyMetadataToPlaybackItemMethod,
    )

    val TtmlSongInfoFromTtml = methodSymbol(
        id = "ttml-song-info-from-ttml",
        profileOwner = TargetSymbolId.TTML_PARSER_NATIVE,
        profilePolicy = ProfilePolicy.EXACT_PREFERRED,
        fallbackOwner = { it.endsWith(".ttml.javanative.TTMLParser\$TTMLParserNative") },
        contract = ::isTtmlSongInfoFromTtml,
    )

    /**
     * The fragment hierarchy's current lyrics item
     * (`com.apple.android.music.player.fragment.m#c` of type
     * `com.apple.android.music.model.BaseContentItem`). Apple's own I2 body
     * reads this field, calls `getId()` on the item and refuses any incoming
     * SongInfoPtr whose Adam ID differs — so the incoming pointer can be a
     * stale leftover from a previous song, and this field is the only
     * authoritative song identity for every I2 entry. The contract requires
     * the exact field name "c" plus the exact declared type. If a profile pin
     * is stale, structural discovery is restricted to the lyrics fragment's
     * hierarchy and accepts only a unique BaseContentItem field.
     */
    val LyricsCurrentItemField = TargetSymbolKey(
        id = "lyrics-current-item-field",
        profilePolicy = ProfilePolicy.EXACT_PREFERRED,
        profileCandidates = { profile ->
            runCatching {
                profile?.exactClasses?.get(TargetSymbolId.LYRICS_CURRENT_ITEM_FIELD)
                    ?.let(::load)
                    ?.declaredFields
                    ?.filter { field -> profile?.fieldContracts?.get("lyrics-current-item-field")
                        ?.matches(field) ?: isLyricsCurrentItemField(field) }
                    .orEmpty()
            }.getOrDefault(emptyList())
        },
        structuralCandidates = {
            val lyricsFragment = load(
                "com.apple.android.music.player.fragment.PlayerLyricsViewFragment",
            )
            if (lyricsFragment == null) {
                emptyList()
            } else {
                val hierarchyFields = fields(
                    { it.startsWith("com.apple.android.music.player.fragment.") },
                    ::isStructurallyLyricsCurrentItemField,
                ).filter { field ->
                    field.declaringClass.isAssignableFrom(lyricsFragment)
                }
                hierarchyFields
            }
        },
        identity = ::fieldIdentity,
    )

    /** Exact static native-library conversion for a playback item and its native entity. */
    val NativeLibrarySongConverterMethod = TargetSymbolKey(
        id = "native-library-song-converter-method",
        profilePolicy = ProfilePolicy.EXACT_REQUIRED,
        profileCandidates = { profile ->
            val contract = profile?.methodContracts?.get("native-library-song-converter-method")
            contract?.let { descriptor ->
                load(descriptor.owner)?.declaredMethods?.filter {
                    descriptor.matches(it) && isBasePlaybackItemNativeEntityPopulateMethod(it)
                }
            }.orEmpty()
        },
        structuralCandidates = { emptyList() },
        identity = ::methodIdentity,
    )

    /** Exact native query result converter. Its Album ID comes from the store property. */
    val NativeLibraryAlbumConverterMethod = TargetSymbolKey(
        id = "native-library-album-converter-method",
        profilePolicy = ProfilePolicy.EXACT_REQUIRED,
        structuralCandidates = { emptyList() },
        identity = ::methodIdentity,
    )

    /** Conversion from a verified Media API song to the native presentation model. */
    val MediaEntityToSongConverterMethod = TargetSymbolKey(
        id = "media-entity-to-song-converter-method",
        profilePolicy = ProfilePolicy.EXACT_PREFERRED,
        profileCandidates = { profile ->
            runCatching {
                profile?.exactClasses?.get(TargetSymbolId.MEDIA_ENTITY_TO_SONG_CONVERTER)
                    ?.let(::load)
                    ?.declaredMethods
                    ?.filter { method ->
                        isMediaEntityToSongConverterMethod(method) &&
                            (profile.methodContracts["media-entity-to-song-converter-method"]?.matches(method) ?: true)
                    }
                    .orEmpty()
            }.getOrDefault(emptyList())
        },
        structuralCandidates = {
            methods(::isObfuscatedTopLevelClass, ::isMediaEntityToSongConverterMethod)
        },
        identity = ::methodIdentity,
    )

}

private fun isCellularHookMethod(method: Method, static: Boolean): Boolean =
    Modifier.isPublic(method.modifiers) && Modifier.isStatic(method.modifiers) == static &&
        !Modifier.isAbstract(method.modifiers) && !method.isSynthetic && !method.isBridge

private fun classSymbol(
    id: String,
    profileId: TargetSymbolId? = null,
    profilePolicy: ProfilePolicy = if (profileId == null) {
        ProfilePolicy.NO_PROFILE
    } else {
        ProfilePolicy.EXACT_REQUIRED
    },
    stableName: String? = null,
    fallbackName: (String) -> Boolean,
    contract: (Class<*>) -> Boolean,
): TargetSymbolKey<Class<*>> = TargetSymbolKey(
    id = id,
    profilePolicy = profilePolicy,
    profileCandidates = { profile ->
        runCatching {
            profileId?.let { profile?.exactClasses?.get(it) }
                ?.let(::load)
                ?.takeIf(contract)
                ?.let(::listOf)
                .orEmpty()
        }.getOrDefault(emptyList())
    },
    stableCandidates = {
        runCatching {
            stableName?.let(::load)?.takeIf(contract)?.let(::listOf).orEmpty()
        }.getOrDefault(emptyList())
    },
    structuralCandidates = { classes(fallbackName, contract) },
    identity = { it.name },
)

private fun methodSymbol(
    id: String,
    profileOwner: TargetSymbolId,
    profilePolicy: ProfilePolicy = ProfilePolicy.EXACT_REQUIRED,
    exactMethodId: TargetSymbolId? = null,
    searchHierarchy: Boolean = false,
    fallbackOwner: (String) -> Boolean,
    contract: (Method) -> Boolean,
    structuralContract: (Method) -> Boolean = contract,
): TargetSymbolKey<Method> = TargetSymbolKey(
    id = id,
    profilePolicy = profilePolicy,
    profileCandidates = { profile ->
        runCatching {
            val expectedMethodName = exactMethodId?.let { profile?.exactMethods?.get(it) }
            val exactContract = profile?.methodContracts?.get(id)
            val matches: (Method) -> Boolean = { method -> exactContract?.matches(method) ?: contract(method) }
            profile?.exactClasses?.get(profileOwner)
                ?.let(::load)
                ?.let { owner ->
                    val methods = if (searchHierarchy) {
                        methodsFromHierarchy(owner, matches)
                    } else {
                        owner.declaredMethods.filter(matches)
                    }
                    methods.filter { method ->
                        expectedMethodName == null || method.name == expectedMethodName
                    }
                }
                .orEmpty()
        }.getOrDefault(emptyList())
    },
    structuralCandidates = {
        if (searchHierarchy) {
            hierarchyMethods(fallbackOwner, structuralContract)
        } else {
            methods(fallbackOwner, structuralContract)
        }
    },
    identity = ::methodIdentity,
)

private fun fieldSymbol(
    id: String,
    profileOwner: TargetSymbolId,
    profilePolicy: ProfilePolicy = ProfilePolicy.EXACT_REQUIRED,
    exactFieldId: TargetSymbolId? = null,
    searchHierarchy: Boolean = false,
    fallbackOwner: (String) -> Boolean,
    contract: (Field) -> Boolean,
    structuralContract: (Field) -> Boolean = contract,
): TargetSymbolKey<Field> = TargetSymbolKey(
    id = id,
    profilePolicy = profilePolicy,
    profileCandidates = { profile ->
        runCatching {
            val expectedFieldName = exactFieldId?.let { profile?.exactFields?.get(it) }
            profile?.exactClasses?.get(profileOwner)
                ?.let(::load)
                ?.let { owner ->
                    val fields = if (searchHierarchy) {
                        fieldsFromHierarchy(owner, contract)
                    } else {
                        owner.declaredFields.filter(contract)
                    }
                    fields.filter { field ->
                        expectedFieldName == null || field.name == expectedFieldName
                    }
                }
                .orEmpty()
        }.getOrDefault(emptyList())
    },
    structuralCandidates = {
        if (searchHierarchy) {
            hierarchyFields(fallbackOwner, structuralContract)
        } else {
            fields(fallbackOwner, structuralContract)
        }
    },
    identity = ::fieldIdentity,
)

private fun isLyricsInstallMethod(method: Method): Boolean =
    !Modifier.isStatic(method.modifiers) &&
        method.name == "I2" &&
        method.returnType == Void.TYPE &&
        method.parameterTypes.size == 1 &&
        method.parameterTypes[0].name.endsWith(
            ".ttml.javanative.model.SongInfo\$SongInfoPtr",
        )


private fun isPlayerMetadataPublishMethod(method: Method): Boolean =
    !Modifier.isStatic(method.modifiers) &&
        method.name == "g" &&
        method.returnType == Void.TYPE &&
        method.parameterTypes.singleOrNull()?.name == "v3.v"

private fun isMetadataToPlaybackItemMethod(method: Method): Boolean =
    Modifier.isStatic(method.modifiers) &&
        method.name == "b" &&
        method.parameterTypes.singleOrNull()?.name == "v3.v" &&
        method.returnType.name == "com.apple.android.music.model.PlaybackItem"

private fun isStructurallyMetadataToPlaybackItemMethod(method: Method): Boolean =
    Modifier.isStatic(method.modifiers) &&
        method.parameterTypes.singleOrNull()?.isPrimitive == false &&
        method.returnType.name == "com.apple.android.music.model.PlaybackItem" &&
        method.declaringClass.declaredMethods.any { sibling ->
            Modifier.isStatic(sibling.modifiers) &&
                sibling.parameterTypes.contentEquals(method.parameterTypes) &&
                sibling.returnType.name == "com.apple.android.music.model.BaseContentItem"
        }

private fun isTtmlSongInfoFromTtml(method: Method): Boolean =
    !Modifier.isStatic(method.modifiers) &&
        method.name == "songInfoFromTTML" &&
        method.parameterTypes.contentEquals(arrayOf(String::class.java)) &&
        method.returnType.name.endsWith(".ttml.javanative.model.SongInfo\$SongInfoPtr")

private fun isBasePlaybackItemNativeEntityPopulateMethod(method: Method): Boolean =
    Modifier.isStatic(method.modifiers) &&
        method.parameterTypes.map(Class<*>::getName) == listOf(
        "com.apple.android.music.model.BasePlaybackItem",
        "com.apple.android.medialibrary.javanative.medialibrary.svmodel.SVEntityNative\$SVEntitySRef",
    ) &&
        method.returnType == Void.TYPE

private fun isMediaEntityToSongConverterMethod(method: Method): Boolean =
    Modifier.isStatic(method.modifiers) &&
        method.parameterTypes.map(Class<*>::getName) == listOf(
        "com.apple.android.music.mediaapi.models.Song",
        "android.os.Bundle",
    ) &&
        method.returnType.name == "com.apple.android.music.model.Song"

/** Obfuscated top-level classes such as `y8.B`, `Hd.b`, `J5.a` or `T8.a`. */
internal fun isObfuscatedTopLevelClass(name: String): Boolean =
    name.length == 4 &&
        name[0].isLetterOrDigit() &&
        name[1].isLetterOrDigit() &&
        name[2] == '.' &&
        name[3].isLetterOrDigit()

private fun isLyricsCurrentItemField(field: Field): Boolean =
    !Modifier.isStatic(field.modifiers) &&
        field.name == "c" &&
        field.type.name == "com.apple.android.music.model.BaseContentItem"

private fun isStructurallyLyricsCurrentItemField(field: Field): Boolean =
    !Modifier.isStatic(field.modifiers) &&
        field.type.name == "com.apple.android.music.model.BaseContentItem"

private fun TargetClassIndex.metadataConverterCandidates(): List<Method> =
    methods(::isShortPlayerClass, ::isStructurallyMetadataToPlaybackItemMethod)

private fun isStructuralPlayerMetadataPublishMethod(method: Method, metadataType: Class<*>): Boolean =
    !Modifier.isStatic(method.modifiers) &&
        method.name != "onMediaMetadataChanged" &&
        method.returnType == Void.TYPE &&
        method.parameterTypes.singleOrNull() == metadataType &&
        method.declaringClass.declaredMethods.any { sibling ->
            !Modifier.isStatic(sibling.modifiers) &&
                sibling.name == "onMediaMetadataChanged" &&
                sibling.returnType == Void.TYPE &&
                sibling.parameterTypes.singleOrNull() == metadataType
        }

private fun isShortPlayerClass(name: String): Boolean =
    name.startsWith("com.apple.android.music.player.") &&
        name.substringAfterLast('.').substringBefore('$').length <= 3

private fun hasSongInfoPtrContract(candidate: Class<*>): Boolean =
    candidate.declaredMethods.any { method ->
        method.name == "get" &&
            method.parameterCount == 0 &&
            method.returnType.name.endsWith(".ttml.javanative.model.SongInfo\$SongInfoNative")
    }

private fun hasSongInfoNativeContract(candidate: Class<*>): Boolean =
    candidate.declaredMethods.any { method ->
        method.name == "getSections" &&
            method.parameterCount == 0 &&
            method.returnType.name.endsWith(".ttml.javanative.model.LyricsSectionVector")
    } && candidate.declaredMethods.any { method ->
        method.name == "getAdamId" &&
            method.parameterCount == 0 &&
            method.returnType == Long::class.javaPrimitiveType
    }

private fun methodIdentity(method: Method): String = buildString {
    append(method.declaringClass.name).append('#').append(method.name).append('(')
    append(method.parameterTypes.joinToString(",") { it.name })
    append("):").append(method.returnType.name)
}

private fun fieldIdentity(field: Field): String = buildString {
    append(field.declaringClass.name).append('#').append(field.name).append(':')
        .append(field.type.name)
}
