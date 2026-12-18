package dev.amenhancer.module.lyrics.source

import dev.amenhancer.module.CurrentSongDetails
import dev.amenhancer.module.hook.AutoLyricsCandidate
import dev.amenhancer.module.hook.TtmlTimingPolicy
import dev.amenhancer.module.i18n.ModuleText
import dev.amenhancer.module.lyrics.AmllTtmlFormatConverter
import dev.amenhancer.module.lyrics.TtmlInputPolicy
import dev.amenhancer.module.model.CustomLyricsSources
import dev.amenhancer.module.model.LyricsTextMatch
import java.net.URLEncoder
import org.json.JSONArray
import org.json.JSONObject

/**
 * AMLL TTML DB client. Direct, fixed URL per Adam ID; failures return null.
 */
class AmllTtmlClient(
    private val transport: LyricHttpTransport,
    private val indexTransport: LyricHttpTransport = transport,
    private val cache: LunabeatCatalogCache? = null,
    private val onFailure: ((LyricFetchFailure) -> Unit)? = null,
) {
    fun fetch(adamId: Long): String? {
        if (adamId <= 0L) return null
        return download("am-lyrics/$adamId.ttml")
    }

    /** Share the on-demand index for one playback lookup or bulk update. */
    fun textFetcher(): (LyricsTextMatch) -> String? {
        val index by lazy {
            loadLyricsIndex("$AMLL_TTML_DB_BASE/metadata/raw-lyrics-index.jsonl",
                indexTransport, cache, onFailure, ::parseAmllIndex)
        }
        return { query -> index?.let { fetchByText(query, it) } }
    }

    private fun fetchByText(query: LyricsTextMatch, index: Collection<AmllSong>): String? {
        val matcher = LyricsTextMatcher(query)
        val file = index.asSequence().filter { matcher.matches(it.titles, it.artists) }
            .map { it.file }.distinct().singleOrNull() ?: return null
        return download("raw-lyrics/$file")
    }

    private fun download(path: String): String? {
        val ttml = transport.get("$AMLL_TTML_DB_BASE/$path") ?: return null
        if (!TtmlInputPolicy.isAcceptable(ttml)) {
            onFailure?.invoke(LyricFetchFailure.INVALID)
            return null
        }
        return ttml
    }

    companion object {
        const val AMLL_TTML_DB_BASE =
            "https://raw.githubusercontent.com/amll-dev/amll-ttml-db/refs/heads/main"
    }
}

data class AutoLyricsSource(
    val name: String,
    val fetchByText: ((LyricsTextMatch) -> String?)? = null,
    val fetch: (Long) -> String?,
)

/** Each lookup shares its lazy catalogs across both passes, never across songs. */
class AutoLyricsSourceResolver private constructor(
    private val providers: () -> List<AutoLyricsSource>,
) {
    constructor(sources: List<AutoLyricsSource>) : this({ sources })

    fun fetch(
        appleMusicId: Long,
        sourceOrder: List<String> = providers().map { it.name },
        details: CurrentSongDetails? = null,
        cached: Map<String, AutoLyricsCandidate> = emptyMap(),
        current: () -> Boolean = { true },
    ): AutoLyricsCandidate? = resolve(appleMusicId, sourceOrder, details, cached, current, true, null)

    fun fetchSelected(
        appleMusicId: Long,
        source: String,
        details: CurrentSongDetails? = null,
        onInvalid: (() -> Unit)? = null,
    ): AutoLyricsCandidate? = resolve(appleMusicId, listOf(source), details, emptyMap(), { true }, false, onInvalid)

    private fun resolve(
        id: Long,
        order: List<String>,
        details: CurrentSongDetails?,
        cached: Map<String, AutoLyricsCandidate>,
        current: () -> Boolean,
        requireWord: Boolean,
        onInvalid: (() -> Unit)?,
    ): AutoLyricsCandidate? {
        if (id <= 0L) return null
        val available = providers().associateBy { it.name }
        val sources = order.filterNot { it == CustomLyricsSources.AM_NATIVE }.mapNotNull(available::get)
        fun pass(query: LyricsTextMatch?): AutoLyricsCandidate? {
            for (source in sources) {
                if (!current()) return null
                val saved = cached[source.name]
                if (query != null && saved?.textMatch == query) return saved
                val ttml = try {
                    if (query == null) source.fetch(id) else source.fetchByText?.invoke(query)
                } catch (error: Exception) {
                    onInvalid?.invoke()
                    null
                } ?: continue
                if (!TtmlInputPolicy.isAcceptable(ttml) || requireWord && !TtmlTimingPolicy.isWord(ttml)) {
                    onInvalid?.invoke()
                    continue
                }
                return AutoLyricsCandidate(source.name, ttml, textMatch = query)
            }
            return null
        }
        pass(null)?.let { return it }
        val query = details?.takeIf { it.appleMusicId == id }?.textMatch()
        return if (query != null) pass(query) else sources.firstNotNullOfOrNull { cached[it.name] }
    }

    companion object {
        fun fixed(
            amll: AmllTtmlClient,
            amLyrics: AmLyricsClient,
            lunabeat: LunabeatClient,
            onFailure: ((LyricFetchFailure) -> Unit)? = null,
        ): AutoLyricsSourceResolver = AutoLyricsSourceResolver {
            val fetchAmllByText = amll.textFetcher()
            val index by lazy { amLyrics.fetchIndex() }
            val catalog by lazy { lunabeat.loadCatalog() }
            fun convert(raw: String?): String? = raw?.let {
                try {
                    AmllTtmlFormatConverter.toAppleFormat(it).ttml
                } catch (error: Exception) {
                    onFailure?.invoke(LyricFetchFailure.INVALID)
                    null
                }
            }
            listOf(
                AutoLyricsSource(CustomLyricsSources.AMLL, { convert(fetchAmllByText(it)) }) {
                    convert(amll.fetch(it))
                },
                AutoLyricsSource(CustomLyricsSources.LUNABEAT, { catalog?.entryFor(it)?.let(lunabeat::fetch) }) {
                    lunabeat.fetch(it, catalog)
                },
                AutoLyricsSource(CustomLyricsSources.AM_LYRICS, { index?.entryFor(it)?.let(amLyrics::fetchTtml) }) {
                    amLyrics.fetch(it, index)
                },
            )
        }
    }
}

/** AM-Lyrics TTML repository indexed by Apple Music Adam ID. */
data class AmLyricsIndexEntry(
    val appleMusicId: Long,
    val alternateIds: List<Long>,
    val displayName: String,
    val path: String,
    val enabled: Boolean,
    val sizeBytes: Long,
    val sha256: String,
    val title: String = "",
    val artist: String = "",
    val titles: List<String> = listOf(title),
    val artists: List<String> = listOf(artist),
) {
    val allAppleMusicIds: List<Long>
        get() = listOf(appleMusicId) + alternateIds
}

data class AmLyricsIndex(
    val entries: List<AmLyricsIndexEntry>,
) {
    fun entryFor(query: LyricsTextMatch): AmLyricsIndexEntry? {
        val matcher = LyricsTextMatcher(query)
        return entries.asSequence().filter { it.enabled && matcher.matches(it.titles, it.artists) }
            .distinctBy { it.path }.singleOrNull()
    }

    fun entryFor(appleMusicId: Long): AmLyricsIndexEntry? = entries.firstOrNull { entry ->
        appleMusicId in entry.allAppleMusicIds
    }
}

class AmLyricsClient(
    private val transport: LyricHttpTransport,
    private val indexTransport: LyricHttpTransport = transport,
    private val cache: LunabeatCatalogCache? = null,
    private val onFailure: ((LyricFetchFailure) -> Unit)? = null,
) {
    fun fetch(adamId: Long): String? {
        if (adamId <= 0L) return null
        return fetch(adamId, fetchIndex())
    }

    internal fun fetch(adamId: Long, index: AmLyricsIndex?): String? {
        if (index == null) return null
        val entry = index.entryFor(adamId)
        if (entry == null) {
            onFailure?.invoke(LyricFetchFailure.NOT_FOUND)
            return null
        }
        return fetchTtml(entry)
    }

    fun fetchIndex(): AmLyricsIndex? =
        loadLyricsIndex(AM_LYRICS_INDEX_URL, indexTransport, cache, onFailure, ::parseIndex)

    fun fetchTtml(entry: AmLyricsIndexEntry): String? {
        if (!entry.enabled) return null
        val path = encodePath(entry.path)
        if (path == null) {
            onFailure?.invoke(LyricFetchFailure.INVALID)
            return null
        }
        val bytes = transport.getBytes("$AM_LYRICS_BASE/$path") ?: return null
        if (bytes.size.toLong() != entry.sizeBytes ||
            !sha256(bytes).equals(entry.sha256, ignoreCase = true)
        ) {
            onFailure?.invoke(LyricFetchFailure.INVALID)
            return null
        }
        val ttml = bytes.toString(Charsets.UTF_8)
        if (!TtmlInputPolicy.isAcceptable(ttml)) {
            onFailure?.invoke(LyricFetchFailure.INVALID)
            return null
        }
        return ttml
    }

    companion object {
        const val AM_LYRICS_BASE = "https://raw.githubusercontent.com/Zennmn/am-lyrics/main"
        const val AM_LYRICS_INDEX_URL = "$AM_LYRICS_BASE/index.json"
        private const val AM_LYRICS_ROOT = "am-lyrics/"
        private const val INDEX_VERSION = 1
        private val SHA256_PATTERN = Regex("[0-9a-fA-F]{64}")

        fun parseIndex(indexJson: String): AmLyricsIndex? = runCatching {
            if (indexJson.toByteArray().size > LYRICS_INDEX_MAX_BYTES) return null
            val root = JSONObject(indexJson)
            if (root.optInt("version", 0) != INDEX_VERSION) return@runCatching null
            if (root.optString("layout") != "artist-title-id") return@runCatching null
            val entries = root.optJSONArray("entries") ?: return@runCatching null
            val parsed = entries.parseEntries() ?: return@runCatching null
            val allIds = mutableSetOf<Long>()
            parsed.forEach { entry ->
                entry.allAppleMusicIds.forEach { id ->
                    if (!allIds.add(id)) return@runCatching null
                }
            }
            AmLyricsIndex(parsed)
        }.getOrNull()

        private fun JSONArray.parseEntries(): List<AmLyricsIndexEntry>? = buildList {
            for (index in 0 until length()) {
                val raw = optJSONObject(index) ?: return null
                val appleMusicId = parsePositiveLong(raw.opt("appleMusicId"))
                    ?: return null
                val alternateIds = parseAlternateIds(raw.optJSONArray("alternateIds"))
                    ?: return null
                val path = raw.optString("path").takeIf(String::isNotBlank)
                    ?.takeIf { isSafePath(it) } ?: return null
                val sizeBytes = raw.optLong("sizeBytes", 0L)
                    .takeIf { it in 1L..TtmlInputPolicy.MAX_TTML_BYTES.toLong() }
                    ?: return null
                val sha256 = raw.optString("sha256")
                    .takeIf(SHA256_PATTERN::matches) ?: return null
                val title = raw.optionalString("title")
                val artist = raw.optionalString("artist")
                val displayName = raw.optString("displayName").trim().ifBlank {
                    listOfNotNull(
                        title.takeIf(String::isNotBlank),
                        artist.takeIf(String::isNotBlank),
                    ).joinToString(" - ").ifBlank { ModuleText.GITHUB_LYRICS_NAME.text() }
                }
                add(
                    AmLyricsIndexEntry(
                        appleMusicId = appleMusicId,
                        alternateIds = alternateIds,
                        displayName = displayName,
                        path = path,
                        enabled = raw.optBoolean("enabled", true),
                        sizeBytes = sizeBytes,
                        sha256 = sha256.lowercase(),
                        title = title,
                        artist = artist,
                        titles = raw.aliases("titles", title),
                        artists = raw.aliases("artists", artist),
                    ),
                )
            }
        }

        private fun parseAlternateIds(array: JSONArray?): List<Long>? {
            if (array == null) return emptyList()
            val result = linkedSetOf<Long>()
            for (index in 0 until array.length()) {
                val id = parsePositiveLong(array.opt(index)) ?: return null
                result += id
            }
            return result.toList()
        }

        private fun parsePositiveLong(value: Any?): Long? = when (value) {
            is Long -> value
            is Int -> value.toLong()
            is Short -> value.toLong()
            is Byte -> value.toLong()
            is String -> value.trim().toLongOrNull()
            else -> null
        }?.takeIf { it > 0L }

        private fun isSafePath(path: String): Boolean =
            path.startsWith(AM_LYRICS_ROOT) &&
                !path.contains('\\') &&
                path.split('/').none { it.isEmpty() || it == "." || it == ".." }

        private fun sha256(bytes: ByteArray): String =
            java.security.MessageDigest.getInstance("SHA-256")
                .digest(bytes)
                .joinToString(separator = "") { byte -> "%02x".format(byte) }
    }

    private fun encodePath(path: String): String? {
        if (!isSafePath(path)) return null
        val segments = path.split('/')
        return segments.joinToString("/") { segment ->
            URLEncoder.encode(segment, Charsets.UTF_8.name()).replace("+", "%20")
        }
    }
}
