package dev.amenhancer.module.lyrics.source

import dev.amenhancer.module.CurrentSongDetails
import dev.amenhancer.module.hook.AutoLyricsCandidate
import dev.amenhancer.module.hook.TtmlTimingMode
import dev.amenhancer.module.hook.TtmlTimingPolicy
import dev.amenhancer.module.lyrics.AmllTtmlFormatConverter
import dev.amenhancer.module.lyrics.TtmlInputPolicy
import dev.amenhancer.module.model.CustomLyricsSources
import java.net.URLEncoder
import kotlin.math.abs
import org.json.JSONArray
import org.json.JSONObject

data class PlatformSong(
    val id: String,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
)

data class PlatformSongLyricsInfo(
    val timingMode: TtmlTimingMode,
    val hasTranslation: Boolean,
)

/** Search-only sources. An Apple Music ID is never sent as a song ID to either service. */
class PlatformLyricsClient(
    private val http: LyricHttpTransport,
    private val enabled: () -> Boolean,
    private val qqArtistKey: (String) -> String = { it },
    private val binding: (Long, String) -> String? = { _, _ -> null },
) {
    fun search(source: String, keywords: String, current: () -> Boolean = { true }): List<PlatformSong>? {
        val query = keywords.trim().take(256)
        if (query.isBlank() || !enabled() || !current()) return emptyList()
        return runCatching {
            when (source) {
                CustomLyricsSources.NETEASE -> searchNetease(query)
                CustomLyricsSources.QQ_MUSIC -> searchQQ(query)
                else -> null
            }?.distinctBy { it.id }
        }.getOrNull()
    }

    internal fun resolve(
        id: Long,
        source: String,
        details: CurrentSongDetails?,
        cached: AutoLyricsCandidate?,
        requireWord: Boolean,
        current: () -> Boolean,
    ): AutoLyricsCandidate? {
        if (!enabled() || !current()) return null
        val bound = binding(id, source)
        val saved = cached?.takeIf { it.source == source && it.platformId != null &&
            (!requireWord || TtmlTimingPolicy.isWord(it.ttml)) }
        if (bound != null) {
            if (saved?.platformId == bound) return saved
            return fetch(source, bound, details?.durationMs, requireWord, current)
        }
        val queries = details?.lyricsQueries().orEmpty()
        if (queries.isEmpty()) return saved?.takeIf { it.textMatch != null }
        fun artistKey(name: String) = if (source == CustomLyricsSources.QQ_MUSIC) qqArtistKey(name) else name
        for (query in queries) {
            if (!current() || !enabled()) return null
            if (saved?.textMatch == query) return saved
            val songs = search(source, "${query.title} ${query.artist}", current) ?: continue
            if (songs.isEmpty()) continue
            val matcher = LyricsTextMatcher(query.copy(artist = artistKey(query.artist)))
            val duration = details?.durationMs
            val matches = songs.filter { song ->
                (duration == null || song.durationMs > 0 && abs(duration - song.durationMs) <= 3_000L) &&
                    matcher.matches(listOf(song.title), listOf(artistKey(song.artist)))
            }
            if (matches.isEmpty()) continue
            if (matches.size > 1 && (matches.any { it.durationMs <= 0L } ||
                    matches.maxOf { it.durationMs } - matches.minOf { it.durationMs } > SAME_MASTER_TOLERANCE_MS)
            ) continue
            val ordered = if (matches.size == 1) matches else matches
                .sortedBy { abs((duration ?: it.durationMs) - it.durationMs) }
                .take(MAX_SAME_MASTER_CANDIDATES)
            var fallback: AutoLyricsCandidate? = null
            for (match in ordered) {
                if (!current() || !enabled()) return null
                val candidate = fetch(source, match.id, match.durationMs, requireWord, current) ?: continue
                if (ordered.size == 1 || TtmlTimingPolicy.metadataOf(candidate.ttml).hasTranslation) {
                    return candidate.copy(textMatch = query)
                }
                if (fallback == null) fallback = candidate
            }
            if (fallback != null) return fallback.copy(textMatch = query)
        }
        return null
    }

    fun fetch(
        source: String,
        platformId: String,
        durationMs: Long? = null,
        requireWord: Boolean = false,
        current: () -> Boolean = { true },
    ): AutoLyricsCandidate? {
        fun active() = enabled() && current()
        if (!active() || !validId(source, platformId)) return null
        val ttml = runCatching {
            when (source) {
                CustomLyricsSources.NETEASE -> neteaseLyrics(platformId, durationMs)
                CustomLyricsSources.QQ_MUSIC -> qqLyrics(platformId, durationMs, requireWord, ::active)
                else -> null
            }
        }.getOrNull() ?: return null
        if (!active() || !TtmlInputPolicy.isAcceptable(ttml) || requireWord && !TtmlTimingPolicy.isWord(ttml)) return null
        return AutoLyricsCandidate(source, ttml, platformId = platformId)
    }

    fun probeTimings(
        source: String,
        songs: List<PlatformSong>,
        current: () -> Boolean = { true },
        onResolved: (String, PlatformSongLyricsInfo) -> Unit,
    ) {
        if (!enabled() || !current() || songs.isEmpty()) return
        val valid = songs.distinctBy { it.id }.filter { validId(source, it.id) }
        if (valid.isEmpty()) return
        when (source) {
            CustomLyricsSources.QQ_MUSIC -> probeQqTimings(valid, current, onResolved)
            CustomLyricsSources.NETEASE -> {
                for (song in valid) {
                    if (!enabled() || !current()) return
                    val info = runCatching {
                        neteaseLyricsInfo(song.id, song.durationMs.takeIf { it > 0L })
                    }.getOrNull() ?: continue
                    if (!enabled() || !current()) return
                    onResolved(song.id, info)
                }
            }
        }
    }

    private fun searchNetease(query: String): List<PlatformSong>? {
        val raw = http.get("https://music.163.com/api/cloudsearch/pc?s=${encode(query)}&type=1&offset=0&limit=12")
            ?: return null
        val root = JSONObject(raw).takeIf { it.optInt("code") == 200 } ?: return null
        val songs = root.optJSONObject("result")?.optJSONArray("songs") ?: return emptyList()
        return (0 until songs.length()).mapNotNull { index ->
            val item = songs.optJSONObject(index) ?: return@mapNotNull null
            val id = item.optLong("id").takeIf { it > 0 } ?: return@mapNotNull null
            val title = item.string("name") ?: return@mapNotNull null
            PlatformSong(id.toString(), title, names(item.optJSONArray("ar")),
                item.optJSONObject("al")?.string("name").orEmpty(), item.optLong("dt"))
        }
    }

    private fun neteaseLyrics(id: String, durationMs: Long?): String? {
        val raw = http.get("https://music.163.com/api/song/lyric/v1?id=$id&cp=false&lv=0&tv=0&rv=0&kv=0&yv=0&ytv=0&yrv=0")
            ?: return null
        val data = JSONObject(raw).takeIf { it.optInt("code") == 200 && !it.optBoolean("uncollected") } ?: return null
        fun track(key: String) = data.optJSONObject(key)?.string("lyric")
        val words = track("yrc")
        if (words != null) {
            TimedLyricsTtml.convert(words, track("ytlrc") ?: track("tlyric"), track("yromalrc") ?: track("romalrc"),
                qq = false, durationMs = durationMs)?.let { return it }
        }
        return TimedLyricsTtml.convert(track("lrc") ?: return null, track("tlyric"), track("romalrc"),
            qq = false, durationMs = durationMs)
    }

    private fun searchQQ(query: String): List<PlatformSong>? {
        val param = JSONObject()
            .put("grp", 1)
            .put("num_per_page", 12)
            .put("page_num", 1)
            .put("query", query)
            .put("search_type", 0)
        val comm = JSONObject()
            .put("format", "json")
            .put("ct", 23)
            .put("cv", 0)
            .put("uin", "0")
            .put("platform", "h5")
        val response = musicu(
            JSONObject().put("req", method("music.search.SearchCgiService", "DoSearchForQQMusicDesktop", param)),
            comm = comm,
        ) ?: return null
        val data = response.data("req") ?: return null
        val songs = data.optJSONObject("body")?.optJSONObject("song")?.optJSONArray("list") ?: return emptyList()
        return (0 until songs.length()).mapNotNull { index ->
            val item = songs.optJSONObject(index) ?: return@mapNotNull null
            val mid = item.string("mid")?.takeIf(QQ_MID::matches) ?: return@mapNotNull null
            val title = item.string("title") ?: item.string("name") ?: return@mapNotNull null
            PlatformSong(
                mid,
                title,
                names(item.optJSONArray("singer")),
                item.optJSONObject("album")?.string("name").orEmpty(),
                item.optLong("interval") * 1_000L,
            )
        }
    }

    private fun neteaseLyricsInfo(id: String, durationMs: Long?): PlatformSongLyricsInfo? {
        val raw = http.get("https://music.163.com/api/song/lyric/v1?id=$id&cp=false&lv=0&tv=0&yv=0&ytv=0") ?: return null
        val data = JSONObject(raw).takeIf { it.optInt("code") == 200 && !it.optBoolean("uncollected") } ?: return null
        fun track(key: String) = data.optJSONObject(key)?.string("lyric")
        val words = track("yrc")
        if (words != null) {
            TimedLyricsTtml.inspect(words, track("ytlrc") ?: track("tlyric"), qq = false, durationMs = durationMs)
                ?.let { return it }
        }
        val lines = track("lrc") ?: return null
        return TimedLyricsTtml.inspect(lines, track("tlyric"), qq = false, durationMs = durationMs)
    }

    private fun probeQqTimings(
        songs: List<PlatformSong>,
        current: () -> Boolean,
        onResolved: (String, PlatformSongLyricsInfo) -> Unit,
    ) {
        for (chunk in songs.chunked(10)) {
            if (!enabled() || !current()) return
            val request = JSONObject()
            chunk.forEachIndexed { i, song ->
                val param = JSONObject().put("songMID", song.id).put("qrc", 1).put("crypt", 1).put("trans", 1).put("roma", 0)
                request.put("req$i", method("music.musichallSong.PlayLyricInfo", "GetPlayLyricInfo", param))
            }
            val response = runCatching { musicu(request) }.getOrNull() ?: continue
            if (!enabled() || !current()) return
            chunk.forEachIndexed { i, song ->
                val result = response.data("req$i") ?: return@forEachIndexed
                val plain = qqPlainLyric(result, "lyric") ?: return@forEachIndexed
                val info = TimedLyricsTtml.inspect(
                    main = plain,
                    translation = qqPlainLyric(result, "trans"),
                    qq = true,
                    startTs = result.optLong("startTs"),
                    durationMs = song.durationMs.takeIf { it > 0L },
                ) ?: return@forEachIndexed
                onResolved(song.id, info)
            }
        }
    }

    private fun qqPlainLyric(result: JSONObject?, key: String): String? {
        val raw = result?.string(key) ?: return null
        val plain = if (raw.contains('[') || raw.contains("LyricContent")) raw else QrcCodec.decrypt(raw) ?: return null
        return plain.takeIf { it.contains('[') || it.contains("LyricContent") }
    }

    private fun qqLyrics(mid: String, durationMs: Long?, requireWord: Boolean, active: () -> Boolean): String? {
        val param = JSONObject().put("songMID", mid).put("qrc", 1).put("crypt", 1).put("trans", 1).put("roma", 1)
        val result = musicu(JSONObject().put("req", method("music.musichallSong.PlayLyricInfo", "GetPlayLyricInfo", param)))
            ?.data("req")
        val start = result?.optLong("startTs")
        val timed = qqPlainLyric(result, "lyric")?.let { main ->
            TimedLyricsTtml.convert(main, qqPlainLyric(result, "trans"), qqPlainLyric(result, "roma"), true, start, durationMs)
        }
        if (timed != null && TtmlTimingPolicy.isWord(timed)) return timed
        if (!active()) return null
        // A recording without an Apple ID in AMLL may still be indexed by QQ MID.
        http.get("${AmllTtmlClient.AMLL_TTML_DB_BASE}/qq-lyrics/$mid.ttml")?.takeIf(TtmlInputPolicy::isAcceptable)?.let {
            val converted = runCatching { AmllTtmlFormatConverter.toAppleFormat(it, start).ttml }.getOrNull()
            if (converted != null && TtmlTimingPolicy.isWord(converted)) return converted
        }
        if (requireWord || !active()) return null
        if (timed != null) return timed
        val raw = http.get("https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg?songmid=$mid&format=json&nobase64=1&inCharset=utf-8&outCharset=utf-8",
            "https://y.qq.com/") ?: return null
        val line = JSONObject(raw).takeIf { it.optInt("code", -1) == 0 } ?: return null
        return TimedLyricsTtml.convert(line.string("lyric") ?: return null, line.string("trans"), line.string("roma"),
            true, start, durationMs)
    }

    private fun method(module: String, method: String, params: JSONObject) =
        JSONObject().put("module", module).put("method", method).put("param", params)

    private fun musicu(
        request: JSONObject,
        comm: JSONObject = JSONObject().put("format", "json").put("ct", 24).put("cv", 0),
    ): JSONObject? {
        request.put("comm", comm)
        val raw = http.get("https://u.y.qq.com/cgi-bin/musicu.fcg?format=json&data=${encode(request.toString())}") ?: return null
        return JSONObject(raw).takeIf { it.optInt("code", -1) == 0 }
    }

    private fun JSONObject.data(key: String) = optJSONObject(key)?.takeIf { it.optInt("code", -1) == 0 }?.optJSONObject("data")
    private fun JSONObject.string(key: String) = (opt(key) as? String)?.takeUnless(String::isBlank)
    private fun encode(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")
    private fun names(items: JSONArray?): String = (0 until (items?.length() ?: 0))
        .mapNotNull { items?.optJSONObject(it)?.string("name") }.joinToString(" / ")

    companion object {
        private val QQ_MID = Regex("[a-zA-Z0-9]{14}")
        private const val SAME_MASTER_TOLERANCE_MS = 1_500L
        private const val MAX_SAME_MASTER_CANDIDATES = 3
        fun validId(source: String, id: String): Boolean = when (source) {
            CustomLyricsSources.QQ_MUSIC -> QQ_MID.matches(id)
            CustomLyricsSources.NETEASE -> id.toLongOrNull()?.let { it > 0 && it.toString() == id } == true
            else -> false
        }
    }
}
