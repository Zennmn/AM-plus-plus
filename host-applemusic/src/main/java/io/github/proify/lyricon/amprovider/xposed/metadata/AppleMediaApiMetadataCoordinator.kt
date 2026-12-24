package io.github.proify.lyricon.amprovider.xposed

import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.LocalizedEntityType
import io.github.proify.lyricon.amprovider.xposed.AppleMusicRuntimeMember.*
import io.github.proify.lyricon.amprovider.xposed.internal.WeakIdentityMap

/** Associates original MediaEntity and Attributes identities with verified catalog IDs. */
internal class AppleMediaApiMetadataCoordinator(
    runtime: AppleMusicProviderRuntime,
    private val onAlbumTracks: (String, Collection<String>) -> Unit = { _, _ -> },
    private val record: (String, LocalizedEntityType, AccountMetadata) -> Unit,
) {
    private val catalogTarget by lazy {
        runtime.hookResolver.resolveClass(AppleMusicHookPoint.MEDIA_API_REPOSITORY_HOLDER_CLASS).target
    }
    val entityClass by lazy { runtime.classLoader.loadClass("com.apple.android.music.mediaapi.models.MediaEntity") }
    private val libraryAlbum by lazy { runtime.classLoader.loadClass("com.apple.android.music.mediaapi.models.LibraryAlbum") }
    private val entities = WeakIdentityMap<Any, String>()
    private val attributes = WeakIdentityMap<Any, String>()

    fun attributesId(value: Any): String? = attributes[value]

    fun associate(entity: Any, knownAttributes: Any? = null): String? {
        entities[entity]?.let { return it.ifEmpty { null } }
        return AppleMediaApiAttributeSnapshots.readOriginal {
            val value = knownAttributes ?: AppleReflection.call(entity, "getAttributes")
            val typeName = AppleReflection.call(entity, "getType") as? String ?: ""
            val isLibrary = typeName.startsWith("library-")
            val catalogType = typeName.removePrefix("library-")
            val type = LocalizedEntityType.entries.firstOrNull { it.path == catalogType }
            if (value == null || type == null) {
                entities[entity] = ""
                return@readOriginal null
            }
            val snapshot = AppleMediaApiAttributeSnapshots.read(value, catalogTarget::runtimeMemberNameOrNull)
            val id = catalogEntityId(snapshot.catalogId, type.path) ?: when {
                !isLibrary -> catalogResourceId(AppleReflection.call(entity, "getId"), catalogType, AppleReflection.call(entity, "getHref") as? String)
                type == LocalizedEntityType.ALBUM && libraryAlbum.isInstance(entity) ->
                    catalogNumericId(AppleReflection.call(entity, "catalogId"))
                        ?.takeUnless { it == AppleReflection.call(entity, "getPersistentId")?.toString() }
                else -> null
            }
            if (id != null) {
                val account = snapshot.accountMetadata(type.path)
                val albumId = if (type == LocalizedEntityType.SONG) linkedAlbumId(entity) else null
                record(id, type, if (albumId == null) account else account.copy(albumCatalogId = albumId))
                if (type == LocalizedEntityType.ALBUM) {
                    val trackIds = linkedTrackIds(entity)
                    if (trackIds.isNotEmpty()) onAlbumTracks(id, trackIds)
                }
                attributes[value] = id
            }
            entities[entity] = id.orEmpty()
            id
        }
    }

    private fun linkedAlbumId(song: Any): String? {
        val relationships = AppleReflection.callIfPresent(song, "getRelationships") as? Map<*, *> ?: return null
        val albums = relationships["albums"] ?: return null
        val album = (AppleReflection.call(albums, "getEntities") as? Array<*>)?.singleOrNull() ?: return null
        if (AppleReflection.call(album, "getType") != "albums") return null
        // A catalog relationship may be an ID/type resource identifier without Attributes or href.
        return catalogNumericId(AppleReflection.call(album, "getId"))
    }

    private fun linkedTrackIds(album: Any): List<String> {
        val relationships = AppleReflection.callIfPresent(album, "getRelationships") as? Map<*, *> ?: return emptyList()
        val tracks = relationships["tracks"] ?: return emptyList()
        val entities = AppleReflection.call(tracks, "getEntities") as? Array<*> ?: return emptyList()
        return entities.mapNotNull { track ->
            if (track == null || AppleReflection.call(track, "getType") != "songs") return@mapNotNull null
            catalogNumericId(AppleReflection.call(track, "getId"))
        }.distinct()
    }
}
