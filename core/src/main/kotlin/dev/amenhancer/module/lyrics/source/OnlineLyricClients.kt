package dev.amenhancer.module.lyrics.source

import dev.amenhancer.module.CurrentSongDetails
import dev.amenhancer.module.hook.AutoLyricsCandidate
import dev.amenhancer.module.hook.TtmlTimingPolicy
import dev.amenhancer.module.lyrics.AmllTtmlFormatConverter
import dev.amenhancer.module.lyrics.TtmlInputPolicy
import dev.amenhancer.module.model.CustomLyricsSources
import dev.amenhancer.module.model.LyricsTextMatch
import java.net.URLEncoder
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

data class AmLyricsIndexEntry(
    val appleMusicIds: List<Long>,
    val titles: List<String>,
    val artists: List<String>,
    val displayName: String,
    val path: String,
    val enabled: Boolean,
    val sizeBytes: Long,
    val sha256: String,
)

data class AmLyricsIndex(
    val entries: List<AmLyricsIndexEntry>,
) {
    fun entryFor(query: LyricsTextMatch): AmLyricsIndexEntry? {
        val matcher = LyricsTextMatcher(query)
        return entries.singleOrNull { it.enabled && matcher.matches(it.titles, it.artists) }
    }

    fun entryFor(appleMusicId: Long): AmLyricsIndexEntry? = entries.firstOrNull { entry ->
        appleMusicId in entry.appleMusicIds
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
        const val AM_LYRICS_INDEX_URL = "$AM_LYRICS_BASE/index-v2.json"
        private const val AM_LYRICS_ROOT = "am-lyrics/"
        private const val INDEX_VERSION = 2
        private val SHA256_PATTERN = Regex("[0-9a-fA-F]{64}")

        fun parseIndex(indexJson: String): AmLyricsIndex? = runCatching {
            if (indexJson.toByteArray().size > LYRICS_INDEX_MAX_BYTES) return null
            val root = JSONObject(indexJson)
            require(root.get("version") == INDEX_VERSION)
            val entries = root.getJSONArray("entries")
            val allIds = mutableSetOf<Long>()
            val paths = mutableSetOf<String>()
            val parsed = List(entries.length()) { index ->
                val raw = entries.getJSONObject(index)
                val ids = raw.getJSONArray("appleMusicIds")
                val appleMusicIds = List(ids.length()) { i ->
                    val id = parsePositiveLong(ids.get(i)) ?: return null
                    require(allIds.add(id))
                    id
                }
                val titles = raw.aliases("titles")
                val artists = raw.aliases("artists")
                val path = raw.get("path") as String
                require(isSafePath(path) && paths.add(path.lowercase()))
                val sizeBytes = parsePositiveLong(raw.get("sizeBytes")) ?: return null
                require(sizeBytes <= TtmlInputPolicy.MAX_TTML_BYTES)
                val sha256 = raw.get("sha256") as String
                require(SHA256_PATTERN.matches(sha256))
                raw.optionalString("source")
                raw.optionalString("album")
                AmLyricsIndexEntry(
                    appleMusicIds = appleMusicIds,
                    titles = titles,
                    artists = artists,
                    displayName = raw.optionalString("displayName").ifEmpty {
                        "${titles.first()} - ${artists.first()}"
                    },
                    path = path,
                    enabled = if (raw.isNull("enabled")) true else raw.get("enabled") as Boolean,
                    sizeBytes = sizeBytes,
                    sha256 = sha256.lowercase(),
                )
            }
            AmLyricsIndex(parsed)
        }.getOrNull()

        private fun parsePositiveLong(value: Any?): Long? = when (value) {
            is Long -> value
            is Int -> value.toLong()
            else -> null
        }?.takeIf { it > 0L }

        private fun isSafePath(path: String): Boolean =
            path.startsWith(AM_LYRICS_ROOT) && path.endsWith(".ttml") &&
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
