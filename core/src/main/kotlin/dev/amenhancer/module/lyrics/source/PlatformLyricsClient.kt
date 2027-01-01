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
                CustomLyricsSources.QQ_MUSIC -> searchQQ(query, current)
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
            val match = songs.singleOrNull { song ->
                val duration = details?.durationMs
                (duration == null || song.durationMs > 0 && abs(duration - song.durationMs) <= 3_000L) &&
                    matcher.matches(listOf(song.title), listOf(artistKey(song.artist)))
            } ?: continue
            val candidate = fetch(source, match.id, match.durationMs, requireWord, current) ?: continue
            return candidate.copy(textMatch = query)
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
        onResolved: (String, TtmlTimingMode) -> Unit,
    ) {
        if (!enabled() || !current() || songs.isEmpty()) return
        val valid = songs.distinctBy { it.id }.filter { validId(source, it.id) }
        if (valid.isEmpty()) return
        when (source) {
            CustomLyricsSources.QQ_MUSIC -> probeQqTimings(valid, current, onResolved)
            CustomLyricsSources.NETEASE -> {
                for (song in valid) {
                    if (!enabled() || !current()) return
                    val mode = runCatching {
                        neteaseTiming(song.id, song.durationMs.takeIf { it > 0L })
                    }.getOrNull() ?: continue
                    if (!enabled() || !current()) return
                    onResolved(song.id, mode)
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

    private fun searchQQ(query: String, current: () -> Boolean): List<PlatformSong>? {
        val raw = http.get("https://c.y.qq.com/splcloud/fcgi-bin/smartbox_new.fcg?format=json&key=${encode(query)}&inCharset=utf-8&outCharset=utf-8")
            ?: return null
        val result = JSONObject(raw).takeIf { it.optInt("code", -1) == 0 } ?: return null
        val items = result.optJSONObject("data")?.optJSONObject("song")?.optJSONArray("itemlist") ?: return emptyList()
        val hints = (0 until minOf(items.length(), 10)).mapNotNull { index ->
            val item = items.optJSONObject(index) ?: return@mapNotNull null
            val mid = item.string("mid")?.takeIf(QQ_MID::matches) ?: return@mapNotNull null
            PlatformSong(mid, item.string("name") ?: return@mapNotNull null, item.string("singer").orEmpty(), "", 0L)
        }
        if (hints.isEmpty() || !current() || !enabled()) return emptyList()
        // The suggestions do not include durations. Resolve the short list in one request.
        val request = JSONObject()
        hints.forEachIndexed { i, hint ->
            request.put("song$i", method("music.pf_song_detail_svr", "get_song_detail_yqq",
                JSONObject().put("song_mid", hint.id).put("song_type", 0)))
        }
        val response = musicu(request) ?: return hints
        return hints.mapIndexed { i, hint ->
            val info = response.data("song$i")?.optJSONObject("track_info")?.takeIf { it.string("mid") == hint.id }
                ?: return@mapIndexed hint
            hint.copy(
                title = info.string("name") ?: hint.title,
                artist = names(info.optJSONArray("singer")).ifBlank { hint.artist },
                album = info.optJSONObject("album")?.string("name").orEmpty(),
                durationMs = info.optLong("interval") * 1_000L,
            )
        }
    }

    private fun neteaseTiming(id: String, durationMs: Long?): TtmlTimingMode? {
        val raw = http.get("https://music.163.com/api/song/lyric/v1?id=$id&cp=false&lv=0&yv=0") ?: return null
        val data = JSONObject(raw).takeIf { it.optInt("code") == 200 && !it.optBoolean("uncollected") } ?: return null
        val words = data.optJSONObject("yrc")?.string("lyric")
        if (words != null) {
            TimedLyricsTtml.timingMode(words, qq = false, durationMs = durationMs)?.let { return it }
        }
        val lines = data.optJSONObject("lrc")?.string("lyric") ?: return null
        return TimedLyricsTtml.timingMode(lines, qq = false, durationMs = durationMs)
    }

    private fun probeQqTimings(
        songs: List<PlatformSong>,
        current: () -> Boolean,
        onResolved: (String, TtmlTimingMode) -> Unit,
    ) {
        for (chunk in songs.chunked(10)) {
            if (!enabled() || !current()) return
            val request = JSONObject()
            chunk.forEachIndexed { i, song ->
                val param = JSONObject().put("songMID", song.id).put("qrc", 1).put("crypt", 1).put("trans", 0).put("roma", 0)
                request.put("req$i", method("music.musichallSong.PlayLyricInfo", "GetPlayLyricInfo", param))
            }
            val response = runCatching { musicu(request) }.getOrNull() ?: continue
            if (!enabled() || !current()) return
            chunk.forEachIndexed { i, song ->
                val result = response.data("req$i") ?: return@forEachIndexed
                val plain = qqPlainLyric(result, "lyric") ?: return@forEachIndexed
                val mode = TimedLyricsTtml.timingMode(
                    plain,
                    qq = true,
                    startTs = result.optLong("startTs"),
                    durationMs = song.durationMs.takeIf { it > 0L },
                ) ?: return@forEachIndexed
                onResolved(song.id, mode)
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

    private fun musicu(request: JSONObject): JSONObject? {
        request.put("comm", JSONObject().put("format", "json").put("ct", 24).put("cv", 0))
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
        fun validId(source: String, id: String): Boolean = when (source) {
            CustomLyricsSources.QQ_MUSIC -> QQ_MID.matches(id)
            CustomLyricsSources.NETEASE -> id.toLongOrNull()?.let { it > 0 && it.toString() == id } == true
            else -> false
        }
    }
}
