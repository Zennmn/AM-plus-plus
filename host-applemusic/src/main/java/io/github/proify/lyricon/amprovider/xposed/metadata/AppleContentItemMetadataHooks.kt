package io.github.proify.lyricon.amprovider.xposed

import android.os.Bundle
import dev.amenhancer.module.hook.AppleMusicSymbols
import dev.amenhancer.module.hook.FragmentMemberRequirements
import dev.amenhancer.module.hook.FragmentProfileMembers
import dev.amenhancer.module.hook.TargetSymbolResolver
import dev.amenhancer.module.hook.valueOrNull
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.Alias
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.LocalizedEntityType
import io.github.proify.lyricon.amprovider.xposed.internal.ThreadLocalStack
import io.github.proify.lyricon.amprovider.xposed.internal.WeakIdentityMap
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import org.json.JSONObject

/** Stable text getters only return an alias. The original host objects remain untouched. */
internal class AppleContentItemMetadataHooks(
    private val runtime: AppleMusicProviderRuntime,
    private val symbols: TargetSymbolResolver,
    private val mediaApi: AppleMediaApiMetadataCoordinator,
    private val record: (String, LocalizedEntityType, AccountMetadata) -> Unit,
    private val effectiveAlias: (String) -> Alias?,
    private val onRead: (String, Alias?) -> Unit,
    private val accountMetadata: (String) -> AccountMetadata? = { null },
) {
    private val modelIds = WeakIdentityMap<Any, String>()
    private val navigationRows = WeakIdentityMap<Any, NavigationRow>()
    private val navigation = ThreadLocalStack<NavigationSong>()
    private val nativeAlbumGenres = mutableMapOf<String, List<String>>()
    private val pendingNativeSongs = mutableMapOf<String, LinkedHashMap<String, NativeSongMetadata>>()
    private val playbackItem by lazy { runtime.classLoader.loadClass("com.apple.android.music.model.BasePlaybackItem") }
    private val nativeSong by lazy { runtime.classLoader.loadClass("com.apple.android.music.model.Song") }
    private val nativeAlbum by lazy { runtime.classLoader.loadClass("com.apple.android.music.model.Album") }
    private val apiAlbum by lazy { runtime.classLoader.loadClass("com.apple.android.music.mediaapi.models.Album") }
    private val albumItem by lazy { runtime.classLoader.loadClass("com.apple.android.music.model.AlbumCollectionItem") }

    private fun entityId(item: Any): String? = mediaApi.associate(item)

    fun installMediaApiReads() {
        val entity = mediaApi.entityClass
        val attributes = method(entity, "getAttributes")
        val apiSong = runtime.classLoader.loadClass("com.apple.android.music.mediaapi.models.Song")
        runtime.hookRegistrar.installHook(attributes, after = { chain, result ->
            if (!AppleMediaApiAttributeSnapshots.readingOriginal) {
                val item = checkNotNull(chain.thisObject)
                mediaApi.associate(item, result)?.let { onRead(it, effectiveAlias(it)) }
            }
        })
        hookText(entity, "getTitle", ::entityId, Alias::title)
        hookText(entity, "getShortName", ::entityId, Alias::title)
        hookText(apiSong, "getShortName", ::entityId, Alias::title)
        hookText(apiSong, "getSubtitle", ::entityId, Alias::artist)
        hookText(apiAlbum, "getSubtitle", ::entityId, Alias::artist)
        val attributesType = attributes.returnType
        hookText(attributesType, "getName", mediaApi::attributesId, Alias::title)
        hookText(attributesType, "getShortName", mediaApi::attributesId, Alias::title)
        hookText(attributesType, "getArtistName", mediaApi::attributesId, Alias::artist)
        hookText(attributesType, "getAlbumName", mediaApi::attributesId, Alias::album)
    }

    fun installModelReads() {
        val base = runtime.classLoader.loadClass("com.apple.android.music.model.BaseContentItem")
        val song = runtime.classLoader.loadClass("com.apple.android.music.model.Song")
        val collection = runtime.classLoader.loadClass("com.apple.android.music.model.CollectionItemView")
        val delegate = runtime.classLoader.loadClass("com.apple.android.music.model.extensions.DelegatingCollectionItemView")
        check(collection.isAssignableFrom(base) && collection.isAssignableFrom(delegate))
        runtime.hookRegistrar.installResultOverrideHook(method(base, "getTitle")) { chain, original ->
            modelTitle(checkNotNull(chain.thisObject), original as String?)
        }
        hookText(playbackItem, "getArtistName", modelIds::get, Alias::artist)
        hookText(playbackItem, "getCollectionName", modelIds::get, Alias::album)
        hookText(song, "getSubTitle", modelIds::get, Alias::artist)
        // Delegating views can forward to a different verified item over their lifetime.
        // Their getters reach the underlying stable getters, so the wrapper has no separate ID cache.
    }

    fun installAlbumReads() {
        val base = albumItem.superclass!!
        hookText(base, "getArtistName", modelIds::get, Alias::artist)
        hookText(albumItem, "getSubTitle", modelIds::get, Alias::artist)
    }

    fun installTitleNavigation(profile: JSONObject, currentKey: () -> PlaybackMetadataKey?) {
        val members = FragmentProfileMembers(runtime.classLoader, profile, "standalonePlayer.titleNavigation",
            FragmentMemberRequirements(methods = setOf("open")))
        val open = members.method("open")
        check(open.parameterTypes.first().isAssignableFrom(nativeSong))
        val artistItem = runtime.classLoader.loadClass("com.apple.android.music.model.ArtistCollectionItem")
        listOf(artistItem to true, albumItem to false).forEach { (type, artist) ->
            runtime.hookRegistrar.installHook(type.getDeclaredConstructor(), after = { chain, _ ->
                chain.thisObject?.takeIf { it.javaClass == type }?.let { recordNavigationRow(it, artist) }
            })
        }
        runtime.hookRegistrar.installScopedHook(open, enter = { chain -> beginTitleNavigation(chain.args[0], currentKey) },
            after = { _, _ -> }, exit = ::endTitleNavigation)
    }

    internal fun beginTitleNavigation(item: Any?, currentKey: () -> PlaybackMetadataKey?): Boolean {
        if (item == null || !nativeSong.isInstance(item)) return false
        val current = currentKey() ?: return false
        val declared = catalogNumericId(AppleReflection.call(item, "getSubscriptionStoreId"))
        if (AppleReflection.call(item, "getQueueId") != current.queueId || declared != null && declared != current.mediaId) return false
        navigation.push(NavigationSong(item, current.mediaId))
        return true
    }

    internal fun recordNavigationRow(row: Any, artist: Boolean) {
        navigation.current?.let { navigationRows[row] = NavigationRow(it.id, artist) }
    }

    internal fun endTitleNavigation() { navigation.pop() }

    internal fun modelTitle(item: Any, original: String?): String? {
        if (AppleMediaApiAttributeSnapshots.readingOriginal) return original
        val row = navigationRows[item]
        return if (row == null) displayText(modelIds[item], original, Alias::title)
        else displayText(row.id, original, if (row.artist) Alias::artist else Alias::album)
    }

    fun installMediaEntityConversion() {
        val result = symbols.resolve(AppleMusicSymbols.MediaEntityToSongConverterMethod)
        val convert = checkNotNull(result.valueOrNull()) { result.summary }
        runtime.hookRegistrar.installScopedHook(convert, enter = { AppleMediaApiAttributeSnapshots.enterOriginal(); true },
            after = { chain, converted ->
                val source = chain.args[0]
                if (source != null && converted != null) mediaApi.associate(source)?.let { modelIds[converted] = it }
            }, exit = AppleMediaApiAttributeSnapshots::exitOriginal)
    }

    fun installNativeLibraryConversion() {
        val result = symbols.resolve(AppleMusicSymbols.NativeLibrarySongConverterMethod)
        val convert = checkNotNull(result.valueOrNull()) { result.summary }
        runtime.hookRegistrar.installScopedHook(convert, enter = { AppleMediaApiAttributeSnapshots.enterOriginal(); true },
            after = { chain, _ -> chain.args[0]?.let { associateNativeSong(it) } },
            exit = AppleMediaApiAttributeSnapshots::exitOriginal)
    }

    fun installAlbumConversions() {
        val result = symbols.resolve(AppleMusicSymbols.NativeLibraryAlbumConverterMethod)
        val convert = checkNotNull(result.valueOrNull()) { result.summary }
        check(Modifier.isStatic(convert.modifiers) && convert.returnType == nativeAlbum &&
            convert.parameterTypes.singleOrNull()?.name ==
            "com.apple.android.medialibrary.javanative.medialibrary.svmodel.SVEntityNative\$SVEntitySRef")
        runtime.hookRegistrar.installHook(convert, after = { _, album -> album?.let(::associateNativeAlbum) })

        val toNative = method(apiAlbum, "toCollectionItemView", Bundle::class.java, Boolean::class.javaPrimitiveType!!)
        runtime.hookRegistrar.installScopedHook(toNative, enter = { AppleMediaApiAttributeSnapshots.enterOriginal(); true },
            after = { chain, converted ->
                if (converted != null && nativeAlbum.isInstance(converted)) {
                    mediaApi.associate(checkNotNull(chain.thisObject))?.let { modelIds[converted] = it }
                }
            }, exit = AppleMediaApiAttributeSnapshots::exitOriginal)

        val libraryAlbum = runtime.classLoader.loadClass("com.apple.android.music.mediaapi.models.LibraryAlbum")
        // Recently Added can wrap an existing native album. Keep the copied Attributes original.
        runtime.hookRegistrar.installScopedHook(libraryAlbum.getDeclaredConstructor(albumItem),
            enter = { AppleMediaApiAttributeSnapshots.enterOriginal(); true }, after = { _, _ -> },
            exit = AppleMediaApiAttributeSnapshots::exitOriginal)
    }

    internal fun associateNativeAlbum(item: Any) {
        AppleMediaApiAttributeSnapshots.readOriginal {
            // The converter writes the native store property into id and the local key into persistentId.
            val id = catalogNumericId(AppleReflection.call(item, "getId"))
                ?.takeUnless { it == AppleReflection.call(item, "getPersistentId").toString() } ?: return@readOriginal
            val genres = listOfNotNull(AppleReflection.call(item, "getGenreName") as? String)
            record(id, LocalizedEntityType.ALBUM, AccountMetadata(
                title = AppleReflection.call(item, "getTitle") as? String,
                artist = AppleReflection.call(item, "getArtistName") as? String,
                genres = genres,
                trackType = LocalizedEntityType.ALBUM.path,
            ))
            if (genres.isNotEmpty()) {
                val pending = synchronized(nativeAlbumGenres) {
                    nativeAlbumGenres[id] = genres
                    pendingNativeSongs.remove(id)?.values?.toList().orEmpty()
                }
                pending.forEach { song -> record(song.id, LocalizedEntityType.SONG, song.metadata.copy(genres = genres)) }
            }
            modelIds[item] = id
        }
    }

    internal fun associateNativeSong(item: Any) {
        modelIds.remove(item)
        if (!nativeSong.isInstance(item)) return
        val id = catalogNumericId(AppleReflection.call(item, "getSubscriptionStoreId")) ?: return
        AppleMediaApiAttributeSnapshots.readOriginal {
            val albumId = catalogNumericId(AppleReflection.call(item, "getCollectionId"))
            val knownGenres = albumId?.let { catalogAlbumId ->
                synchronized(nativeAlbumGenres) { nativeAlbumGenres[catalogAlbumId] }
                    ?: accountMetadata(catalogAlbumId)?.genres
            }.orEmpty()
            val metadata = AccountMetadata(
                title = AppleReflection.call(item, "getTitle") as? String,
                artist = AppleReflection.call(item, "getArtistName") as? String,
                album = AppleReflection.call(item, "getCollectionName") as? String,
                genres = knownGenres,
                // BasePlaybackItem stores song duration in seconds. Neither it nor Song exposes a genre getter.
                durationMillis = (AppleReflection.call(item, "getPlaybackDuration") as Long)
                    .takeIf { it > 0L }?.times(1_000L),
                trackType = LocalizedEntityType.SONG.path,
                albumCatalogId = albumId,
            )
            record(id, LocalizedEntityType.SONG, metadata)
            if (albumId != null && knownGenres.isEmpty()) {
                synchronized(nativeAlbumGenres) {
                    pendingNativeSongs.getOrPut(albumId, ::LinkedHashMap)[id] = NativeSongMetadata(id, metadata)
                }
            }
        }
        modelIds[item] = id
    }

    private fun hookText(type: Class<*>, name: String, identify: (Any) -> String?, text: (Alias) -> String) {
        runtime.hookRegistrar.installResultOverrideHook(method(type, name)) { chain, original ->
            if (AppleMediaApiAttributeSnapshots.readingOriginal) return@installResultOverrideHook original
            val item = checkNotNull(chain.thisObject)
            // Navigation copies these two getters into its row models. Keep the copy raw.
            if (item === navigation.current?.item) return@installResultOverrideHook original
            displayText(identify(item), original as String?, text)
        }
    }

    internal fun displayText(id: String?, original: String?, text: (Alias) -> String): String? {
        if (id == null) return original
        val alias = effectiveAlias(id)
        onRead(id, alias)
        return alias?.let(text)?.takeIf(String::isNotBlank) ?: original
    }

    private fun method(type: Class<*>, name: String, vararg parameters: Class<*>): Method = type.getDeclaredMethod(name, *parameters).apply {
        check(!Modifier.isStatic(modifiers) && !Modifier.isAbstract(modifiers))
        isAccessible = true
    }

    private data class NavigationSong(val item: Any, val id: String)
    private data class NavigationRow(val id: String, val artist: Boolean)
    private data class NativeSongMetadata(val id: String, val metadata: AccountMetadata)
}
