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
                val links = if (type == LocalizedEntityType.SONG || type == LocalizedEntityType.ALBUM) {
                    AppleReflection.callIfPresent(entity, "getRelationships") as? Map<*, *>
                } else null
                record(id, type, if (links == null) account else account.copy(
                    albumCatalogId = if (type == LocalizedEntityType.SONG) singleCatalogId(links, "albums") else null,
                    artistCatalogId = singleCatalogId(links, "artists"),
                ))
                if (type == LocalizedEntityType.ALBUM && links != null) {
                    val trackIds = linkedTrackIds(links)
                    if (trackIds.isNotEmpty()) onAlbumTracks(id, trackIds)
                }
                attributes[value] = id
            }
            entities[entity] = id.orEmpty()
            id
        }
    }

    private fun singleCatalogId(relationships: Map<*, *>, type: String): String? {
        val link = relationships[type] ?: return null
        val entity = (AppleReflection.call(link, "getEntities") as? Array<*>)?.singleOrNull() ?: return null
        if (AppleReflection.call(entity, "getType") != type) return null
        // A catalog relationship may be an ID/type resource identifier without Attributes or href.
        return catalogNumericId(AppleReflection.call(entity, "getId"))
    }

    private fun linkedTrackIds(relationships: Map<*, *>): List<String> {
        val tracks = relationships["tracks"] ?: return emptyList()
        val entities = AppleReflection.call(tracks, "getEntities") as? Array<*> ?: return emptyList()
        return entities.mapNotNull { track ->
            if (track == null || AppleReflection.call(track, "getType") != "songs") return@mapNotNull null
            catalogNumericId(AppleReflection.call(track, "getId"))
        }.distinct()
    }
}
