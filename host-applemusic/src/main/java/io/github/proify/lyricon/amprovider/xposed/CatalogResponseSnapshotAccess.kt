package io.github.proify.lyricon.amprovider.xposed

import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.Alias
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.CatalogEntitySnapshot
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.CatalogPage
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.CatalogResponseSnapshot
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.CatalogSong

internal fun AppleInternalCatalogResolver.snapshotCatalogResponse(
    response: Any,
): CatalogResponseSnapshot = AppleMediaApiAttributeSnapshots.readOriginal {
    val target = resolvedCatalogHolder.target
    val errorsName = target.runtimeMemberNameOrNull(AppleMusicRuntimeMember.CATALOG_RESPONSE_ERRORS_METHOD) ?: "getErrors"
    val errors = catalogValues(AppleReflection.callIfPresent(response, errorsName))
    check(errors.isNullOrEmpty()) { "Catalog response contains errors" }
    val data = AppleReflection.call(response, catalogMember(AppleMusicRuntimeMember.CATALOG_RESPONSE_DATA_METHOD))
    val rows = when (data) {
        is Array<*> -> data.asList()
        is Iterable<*> -> data.toList()
        is Map<*, *> -> data.values.toList()
        else -> error("Unexpected catalog response data")
    }
    val nextName = target.runtimeMemberNameOrNull(AppleMusicRuntimeMember.CATALOG_RESPONSE_NEXT_METHOD) ?: "getNext"
    val nextGetter = AppleReflection.findMethodOrNull(response.javaClass, nextName, parameterCount = 0)
    val next = nextGetter?.invoke(response)?.toString()?.takeIf(String::isNotBlank)
    val typeName = target.runtimeMemberNameOrNull(AppleMusicRuntimeMember.CATALOG_ENTITY_TYPE_METHOD) ?: "getType"
    val entities = rows.filterNotNull().map { entity ->
        val type = (AppleReflection.callIfPresent(entity, typeName) as? String)?.takeIf(String::isNotBlank)
        val id = catalogEntityId(AppleReflection.call(entity, catalogMember(AppleMusicRuntimeMember.CATALOG_ENTITY_ID_METHOD)), type)
        val attributes = AppleReflection.call(entity, catalogMember(AppleMusicRuntimeMember.CATALOG_ENTITY_ATTRIBUTES_METHOD))
        val metadata = attributes?.let {
            AppleMediaApiAttributeSnapshots.read(it, target::runtimeMemberNameOrNull).accountMetadata(type)
        } ?: AccountMetadata(null, null, trackType = type)
        CatalogEntitySnapshot(id, metadata)
    }
    CatalogResponseSnapshot(
        entities = entities,
        complete = nextGetter != null && next == null && entities.size == rows.size && entities.all { it.id != null },
    )
}

internal fun parseCatalogPage(response: CatalogResponseSnapshot, language: String): CatalogPage = CatalogPage(
    entities = response.entities.map { entity ->
        val metadata = entity.metadata
        val title = metadata.title.orEmpty()
        val alias = when (metadata.trackType) {
            "artists" -> Alias(title, title, language)
            "albums" -> Alias(title, metadata.artist.orEmpty(), language, title)
            else -> Alias(title, metadata.artist.orEmpty(), language, metadata.album.orEmpty())
        }
        CatalogSong(entity.id, alias, metadata)
    },
    complete = response.complete,
)
