package dev.amenhancer.module.lyrics.source

import org.json.JSONArray
import org.json.JSONObject

const val LYRICS_INDEX_MAX_BYTES = 4 * 1024 * 1024
internal const val MAX_MANIFEST_BYTES = 64 * 1024

internal fun <T : Any> loadLyricsIndex(
    url: String, transport: LyricHttpTransport, cache: LunabeatCatalogCache?,
    onFailure: ((LyricFetchFailure) -> Unit)?, parse: (String) -> T?,
): T? {
    val manifest = JSONObject().put("url", url).toString()
    val snapshot = cache?.read()?.takeIf { it.manifestJson == manifest }
    val cached by lazy { snapshot?.indexJson?.let(parse) }
    var response = transport.getResponse(url, snapshot?.etag) ?: return cached
    if (response.statusCode == 304) {
        cached?.let { return it }
        response = transport.getResponse(url) ?: return null
    }
    val raw = response.body?.takeIf { response.statusCode == 200 && it.size <= LYRICS_INDEX_MAX_BYTES }
        ?.toString(Charsets.UTF_8)
    val result = raw?.let(parse)
    if (result == null) {
        onFailure?.invoke(LyricFetchFailure.INVALID)
        return cached
    }
    cache?.write(manifest, raw, response.etag)
    return result
}

internal fun JSONObject.optionalString(key: String) = if (!isNull(key)) (get(key) as String).trim() else ""

private fun JSONArray.strings() = List(length()) { (get(it) as String).trim() }.filter(String::isNotEmpty)

internal fun JSONObject.aliases(key: String, primary: String): List<String> =
    (listOf(primary) + if (!isNull(key)) getJSONArray(key).strings() else emptyList())
        .filter(String::isNotEmpty).distinct()

internal data class AmllSong(val file: String, val titles: List<String>, val artists: List<String>)

private val rawFile = Regex("""[A-Za-z0-9_,-]+\.ttml""")

internal fun parseAmllIndex(raw: String): Collection<AmllSong>? = runCatching {
    if (raw.toByteArray().size > LYRICS_INDEX_MAX_BYTES) return null
    val latest = mutableMapOf<String, AmllSong>()
    val recordings = mutableSetOf<AmllSong>()
    raw.reader().buffered().forEachLine { line ->
        if (line.isBlank()) return@forEachLine
        val row = JSONObject(line)
        val file = row.get("rawLyricFile") as String
        require(rawFile.matches(file))
        val metadata = row.getJSONArray("metadata")
        val fields = mutableMapOf<String, MutableList<String>>()
        for (i in 0 until metadata.length()) {
            val pair = metadata.getJSONArray(i)
            fields.getOrPut(pair.get(0) as String) { mutableListOf() }.addAll(pair.getJSONArray(1).strings())
        }
        val song = AmllSong(file, fields["musicName"].orEmpty(), fields["artists"].orEmpty())
        val ids = fields.filterKeys { it.endsWith("MusicId") || it == "spotifyId" || it == "isrc" }
            .flatMap { (key, values) -> values.map { "$key:$it" } }
        // Drop an earlier submission sharing a recording identifier.
        val keys = ids.ifEmpty { listOf("file:$file") }
        keys.forEach { key -> latest.put(key, song)?.let(recordings::remove) }
        recordings.add(song)
    }
    recordings.takeIf { it.isNotEmpty() }
}.getOrNull()
