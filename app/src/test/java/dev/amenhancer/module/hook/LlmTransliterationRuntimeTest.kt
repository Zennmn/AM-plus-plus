package dev.amenhancer.module.hook

import com.sun.net.httpserver.HttpServer
import dev.amenhancer.module.lyrics.ChineseLyricsPronunciation
import dev.amenhancer.module.lyrics.FileLlmLyricsCache
import dev.amenhancer.module.lyrics.LlmLyricsClient
import dev.amenhancer.module.lyrics.LlmLyricsConfig
import dev.amenhancer.module.lyrics.LlmLyricsPhase
import dev.amenhancer.module.lyrics.LlmLyricsStatusSnapshot
import java.net.InetSocketAddress
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executor
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LlmTransliterationRuntimeTest {
    @get:Rule
    val temporary = TemporaryFolder()
    private lateinit var server: HttpServer
    private lateinit var cache: FileLlmLyricsCache
    private lateinit var config: LlmLyricsConfig
    private val requests = ConcurrentLinkedQueue<JSONObject>()
    private val jobs = ArrayDeque<Runnable>()
    private val client = LlmLyricsClient()
    private var hide = true
    private var status = LlmLyricsStatusSnapshot()
    @Volatile private var answer = """{"skip":true}"""

    @Before
    fun startServer() {
        cache = FileLlmLyricsCache(temporary.newFolder("llm"))
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { exchange ->
            try {
                requests.add(JSONObject(exchange.requestBody.bufferedReader().use { it.readText() }))
                val message = JSONObject().put("content", answer)
                val choices = JSONArray().put(JSONObject().put("message", message))
                val response = JSONObject().put("choices", choices).toString().toByteArray(Charsets.UTF_8)
                exchange.sendResponseHeaders(200, response.size.toLong())
                exchange.responseBody.use { it.write(response) }
            } finally {
                exchange.close()
            }
        }
        server.start()
        config = LlmLyricsConfig(baseUrl = "http://127.0.0.1:" + server.address.port, model = "lyrics-model")
    }

    @After
    fun stopServer() {
        server.stop(0)
    }

    @Test
    fun `official traditional lyrics with replacement use one request and cache either Cantonese label`() {
        session().use { session ->
            for ((index, tag) in listOf("zh-Latn-jyutping", "yue-Latn").withIndex()) {
                val id = 42L + index
                answer = trackAnswer(tag, "sai3 jyu5 ", "ceoi1 gwo3 coeng4 gaai1")
                val generated = checkNotNull(replay(session, id, OFFICIAL, "處處吻", "楊千嬅"))
                assertEquals(index + 1, requests.size)
                val prompt = requests.last().getJSONArray("messages").getJSONObject(1).getString("content")
                for (input in listOf("處處吻", "楊千嬅", "細雨", "rhymes", "zh-Latn-jyutping", """{"skip":true}""")) {
                    assertTrue(input, prompt.contains(input))
                }
                assertTrue(generated.contains("""<transliteration xml:lang="$tag">"""))
                assertTrue(generated.contains("""<translation xml:lang="zh-Hans" type="replacement">"""))
                assertFalse(ChineseLyricsPronunciation.shouldHide(generated))
                assertEquals(LlmLyricsPhase.READY, status.transliteration)
                assertEquals(generated, cache.read(id, OFFICIAL, config, kind = "transliteration"))
                assertTrue(cache.writeNonCantoneseSkip(id, OFFICIAL, config))
                assertEquals(generated, replay(session, id, OFFICIAL))
                assertEquals(LlmLyricsPhase.CACHED, status.transliteration)
                assertEquals(index + 1, requests.size)
            }
        }
    }

    @Test
    fun `skip persists across plays and turning hiding off enables Pinyin while preserving translation`() {
        val source = lineDocument("zh-Hant", "風輕輕吹")
        val translated = source.replace(
            "<body>",
            """<head><metadata><iTunesMetadata><translations><translation xml:lang="en"><text for="L1">A gentle wind</text>""" +
                "</translation></translations></iTunesMetadata></metadata></head><body>",
        )
        session(translated).use { session ->
            assertEquals(translated, replay(session, 42L, source))
            assertEquals(LlmLyricsPhase.CHINESE_HIDDEN, status.transliteration)
            assertEquals(LlmLyricsPhase.READY, status.translation)
            assertTrue(cache.hasNonCantoneseSkip(42L, source, config))
            assertNull(cache.read(42L, source, config, kind = "transliteration"))
            assertEquals(translated, replay(session, 42L, source))
            assertEquals(LlmLyricsPhase.CHINESE_HIDDEN, status.transliteration)
            assertEquals(1, requests.size)

            hide = false
            answer = trackAnswer("zh-Latn", "feng1 qing1 qing1 chui1")
            val generated = checkNotNull(settle(session, 42L, source))
            assertTrue(generated.contains("feng1 qing1 qing1 chui1"))
            assertTrue(generated.contains("A gentle wind"))
            assertEquals(LlmLyricsPhase.READY, status.transliteration)
            assertEquals(2, requests.size)
            assertTrue(cache.hasNonCantoneseSkip(42L, source, config))
        }
    }

    @Test
    fun `unexpected Pinyin in Cantonese mode caches the skip decision`() {
        val source = lineDocument("zh-Hant", "春風又來")
        answer = trackAnswer("zh-Latn-pinyin", "chun1 feng1 you4 lai2")
        session().use { session ->
            assertNull(replay(session, 42L, source))
            assertEquals(LlmLyricsPhase.CHINESE_HIDDEN, status.transliteration)
            assertTrue(cache.hasNonCantoneseSkip(42L, source, config))
            assertNull(cache.read(42L, source, config, kind = "transliteration"))
            assertNull(replay(session, 42L, source))
            assertEquals(1, requests.size)
        }
    }

    @Test
    fun `regular cached Pinyin hides locally and remains available after switching back`() {
        val source = lineDocument("zh-Hant", "春風又來")
        hide = false
        answer = trackAnswer("zh-Latn", "chun1 feng1 you4 lai2")
        session().use { session ->
            val generated = checkNotNull(replay(session, 42L, source))
            hide = true
            assertNull(replay(session, 42L, source))
            assertEquals(LlmLyricsPhase.CHINESE_HIDDEN, status.transliteration)
            assertFalse(cache.hasNonCantoneseSkip(42L, source, config))
            hide = false
            assertEquals(generated, settle(session, 42L, source))
            assertEquals(LlmLyricsPhase.CACHED, status.transliteration)
            assertEquals(1, requests.size)
        }
    }

    @Test
    fun `regular Japanese and Korean tracks use their existing cache with hiding on`() {
        session().use { session ->
            for ((index, tag) in listOf("ja", "ko").withIndex()) {
                val id = 42L + index
                val source = if (tag == "ja") lineDocument(tag, "春の風") else lineDocument(tag, "봄바람")
                hide = false
                answer = trackAnswer("$tag-Latn", if (tag == "ja") "haru no kaze" else "bombaram")
                val generated = checkNotNull(replay(session, id, source))
                hide = true
                assertEquals(generated, replay(session, id, source))
                assertEquals(LlmLyricsPhase.CACHED, status.transliteration)
                assertEquals(index + 1, requests.size)
            }
        }
    }

    private fun session(translated: String? = null) = LlmLyricsReplacementSession(
        runtime = LlmLyricsRuntime(
            configuration = { config },
            translate = { _, _ -> translated },
            executor = Executor { jobs.addLast(it) },
            transliterate = { request, cancelled ->
                prepareLlmTransliteration(request, cache, client, cancelled) { reason, code ->
                    error("Unexpected model failure $reason $code")
                }
            },
            translationEnabled = { translated != null },
            transliterationEnabled = { true },
            onTransliterationPrepared = { request, ttml ->
                cache.write(request.appleMusicId, request.originalTtml, request.config, ttml, kind = "transliteration")
            },
            onStatusChanged = { status = it },
            cacheGeneration = cache::generation,
            hideChinesePronunciation = { hide },
        ),
        parseTtml = { Pointer(it) },
        isAlive = { it is Pointer },
        verifyPtr = { it is Pointer },
        readAdamId = { (it as Pointer).id },
        bindAdamId = { pointer, id -> (pointer as Pointer).id = id; true },
        isAllowed = { true },
        onReplacementPublished = {},
    )

    private fun replay(
        session: LlmLyricsReplacementSession, id: Long, source: String, title: String? = null, artist: String? = null,
    ): String? {
        session.onSongChanged(null)
        session.onSongChanged(id)
        session.onSelected(id)
        return settle(session, id, source, title, artist)
    }

    private fun settle(
        session: LlmLyricsReplacementSession, id: Long, source: String, title: String? = null, artist: String? = null,
    ): String? {
        session.replacementFor(id, source, title, artist)
        while (jobs.isNotEmpty()) jobs.removeFirst().run()
        return (session.replacementFor(id, source, title, artist) as? Pointer)?.ttml
    }

    private fun lineDocument(language: String, line: String): String =
        """<tt xmlns:itunes="$ITUNES" xml:lang="$language" itunes:timing="Line">""" +
            """<body><div><p begin="1" end="2" itunes:key="L1">$line</p></div></body></tt>"""

    private fun trackAnswer(language: String, vararg readings: String): String = JSONObject()
        .put("lang", language)
        .put("lines", JSONArray().put(JSONObject()
            .put("id", "L1").put("groups", JSONArray().put(JSONArray(readings.toList())))
            .put("english_units", JSONArray().put(JSONArray()))))
        .toString()

    private class Pointer(val ttml: String, var id: Long = 0L)

    private companion object {
        const val ITUNES = "http://music.apple.com/lyric-ttml-internal"
        val OFFICIAL = """
            <tt xmlns="http://www.w3.org/ns/ttml" xmlns:itunes="$ITUNES" xml:lang="zh-Hant" itunes:timing="Word">
              <head><metadata><iTunesMetadata xmlns="$ITUNES">
                <translations><translation xml:lang="zh-Hans" type="replacement">
                  <text for="L1"><span begin="1" end="2">细雨</span><span begin="2" end="3">吹过长街</span></text>
                </translation></translations>
              </iTunesMetadata></metadata></head>
              <body><div><p begin="1" end="3" itunes:key="L1">
                <span begin="1" end="2">細雨</span><span begin="2" end="3">吹過長街</span>
              </p></div></body>
            </tt>
        """.trimIndent()
    }
}
