package io.github.proify.lyricon.amprovider.xposed

import io.github.proify.lyricon.amprovider.xposed.internal.ThreadLocalReentryGuard
import io.github.proify.lyricon.amprovider.xposed.internal.WeakIdentityMap

internal object AppleMediaApiAttributeSnapshots {
    private val snapshots = WeakIdentityMap<Any, Snapshot>()
    private val getterGuard = ThreadLocalReentryGuard()

    val readingOriginal: Boolean get() = getterGuard.isActive
    fun <T> readOriginal(block: () -> T): T = getterGuard.run(block)
    fun enterOriginal() = getterGuard.enter()
    fun exitOriginal() = getterGuard.exit()

    fun read(attributes: Any, member: (AppleMusicRuntimeMember) -> String?): Snapshot =
        snapshots[attributes] ?: getterGuard.run {
            fun value(key: AppleMusicRuntimeMember, default: String? = null): Any? =
                (member(key) ?: default)?.let { name -> AppleReflection.callIfPresent(attributes, name) }
            fun text(key: AppleMusicRuntimeMember, default: String? = null): String? =
                (value(key, default) as? String)?.trim()?.takeIf(String::isNotEmpty)

            val playParams = value(AppleMusicRuntimeMember.CATALOG_ATTRIBUTES_PLAY_PARAMS_METHOD)
            val catalogId = playParams?.let { params ->
                member(AppleMusicRuntimeMember.CATALOG_PLAY_PARAMS_CATALOG_ID_METHOD)?.let { name ->
                    AppleReflection.callIfPresent(params, name) as? String
                }
            }
            val genres = catalogValues(value(AppleMusicRuntimeMember.CATALOG_ATTRIBUTES_GENRE_NAMES_METHOD))
                ?.filterIsInstance<String>()?.map(String::trim)?.filter(String::isNotEmpty).orEmpty()
            Snapshot(
                catalogId = catalogId,
                name = text(AppleMusicRuntimeMember.CATALOG_ATTRIBUTES_NAME_METHOD),
                shortName = text(AppleMusicRuntimeMember.CATALOG_ATTRIBUTES_SHORT_NAME_METHOD, "getShortName"),
                artistName = text(AppleMusicRuntimeMember.CATALOG_ATTRIBUTES_ARTIST_NAME_METHOD),
                albumName = text(AppleMusicRuntimeMember.CATALOG_ATTRIBUTES_ALBUM_NAME_METHOD),
                genres = genres,
                genreName = if (genres.isEmpty()) text(AppleMusicRuntimeMember.CATALOG_ATTRIBUTES_GENRE_NAME_METHOD) else null,
                isrc = text(AppleMusicRuntimeMember.CATALOG_ATTRIBUTES_ISRC_METHOD),
                durationMillis = (value(AppleMusicRuntimeMember.CATALOG_ATTRIBUTES_DURATION_MILLIS_METHOD, "getDurationInMillis") as? Number)
                    ?.toLong()?.takeIf { it > 0L },
                explicit = when (text(AppleMusicRuntimeMember.CATALOG_ATTRIBUTES_CONTENT_RATING_METHOD, "getContentRating")?.lowercase()) {
                    "explicit" -> true
                    "clean" -> false
                    else -> null
                },
            ).also { snapshots[attributes] = it }
        }

    data class Snapshot(
        val catalogId: String?,
        val name: String?,
        val shortName: String?,
        val artistName: String?,
        val albumName: String?,
        val genres: List<String>,
        val genreName: String?,
        val isrc: String?,
        val durationMillis: Long?,
        val explicit: Boolean?,
    ) {
        fun accountMetadata(type: String?): AccountMetadata = AccountMetadata(
            title = name ?: shortName,
            artist = artistName,
            album = albumName,
            genres = genres.ifEmpty { if (type == "songs" || type == "albums") listOfNotNull(genreName) else emptyList() },
            isrc = isrc,
            durationMillis = durationMillis,
            trackType = type,
            explicit = explicit,
        )
    }
}

internal fun catalogValues(value: Any?): List<Any>? = when (value) {
    is Array<*> -> value.filterNotNull()
    is Iterable<*> -> value.filterNotNull()
    is Map<*, *> -> value.values.filterNotNull()
    else -> null
}
