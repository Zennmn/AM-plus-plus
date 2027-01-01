package dev.amenhancer.module.lyrics

import dev.amenhancer.module.model.LlmLyricsApiFormat
import dev.amenhancer.module.model.LlmLyricsThinkingEffort
import dev.amenhancer.module.model.LlmLyricsThinkingFormat
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LlmLyricsCacheTest {
    @get:Rule
    val temporary = TemporaryFolder()
    private lateinit var directory: File
    private lateinit var cache: FileLlmLyricsCache
    private val original = """<tt xmlns="http://www.w3.org/ns/ttml" xml:lang="en"><body><div><p begin="00:00:01.000" end="00:00:02.000">Hello</p></div></body></tt>"""
    private val translated: String
        get() = checkNotNull(LlmLyricsDocument.prepare(original)?.withTranslations(mapOf("L1" to LlmLyricsLine("你好"))))

    @Before
    fun setUp() {
        directory = temporary.newFolder("llm")
        cache = FileLlmLyricsCache(directory)
    }

    @Test
    fun platformTranslationsDoNotReuseNativeOrLegacyResultsForIdenticalLyrics() {
        val config = config()
        val kind = cache.translationKind(platformLyrics = true)
        assertTrue(cache.write(1L, original, config, translated))
        assertNull(cache.read(1L, original, config, kind))
        assertTrue(cache.write(1L, original, config, translated, kind))
        val reopened = FileLlmLyricsCache(directory)
        assertEquals(translated, reopened.read(1L, original, config, kind))
        assertNull(reopened.read(1L, original, config))
    }

    @Test
    fun `explicit thinking-type efforts round trip through a fresh cache instance with version five`() {
        val efforts = listOf(
            LlmLyricsThinkingEffort.LOW to "low",
            LlmLyricsThinkingEffort.HIGH to "high",
            LlmLyricsThinkingEffort.MAX to "max",
        )
        for ((index, pair) in efforts.withIndex()) {
            val id = index + 1L
            val config = config(effort = pair.first)
            assertTrue(cache.write(id, original, config, translated))
            assertEquals(translated, FileLlmLyricsCache(directory).read(id, original, config))
            val raw = JSONObject(entryFile(id).readText())
            assertEquals(5, raw.getInt("version"))
            val slot = translationSlot(raw)
            assertEquals("thinking_type", slot.getString("thinkingFormat"))
            assertTrue(slot.getBoolean("thinkingEnabled"))
            assertEquals(pair.second, slot.getString("thinkingEffort"))
        }
    }

    @Test
    fun `Gemini slots coexist with legacy OpenAI version five slots and invalidate independently`() {
        val openAi = config(effort = LlmLyricsThinkingEffort.MAX).copy(apiKey = "openai-test-key")
        val gemini = openAi.copy(
            apiFormat = LlmLyricsApiFormat.GEMINI,
            model = "models/lyrics-model",
            thinkingEffort = LlmLyricsThinkingEffort.MEDIUM,
            apiKey = "gemini-test-key",
        )
        val geminiTranslation = checkNotNull(LlmLyricsDocument.prepare(original)
            ?.withTranslations(mapOf("L1" to LlmLyricsLine("您好"))))

        assertTrue(cache.write(1, original, openAi, translated))
        val legacy = JSONObject(entryFile(1).readText())
        assertEquals(5, legacy.getInt("version"))
        assertFalse(translationSlot(legacy).has("apiFormat"))
        val reopened = FileLlmLyricsCache(directory)
        assertNull(reopened.read(1, original, gemini))
        assertEquals(translated, reopened.read(1, original, openAi))
        assertTrue(reopened.write(1, original, gemini, geminiTranslation))
        assertTrue(reopened.writeNonCantoneseSkip(1, original, gemini))

        val persisted = FileLlmLyricsCache(directory)
        assertEquals(translated, persisted.read(1, original, openAi))
        assertEquals(geminiTranslation, persisted.read(1, original, gemini.copy(
            model = "lyrics-model", thinkingFormat = LlmLyricsThinkingFormat.NONE, thinkingEnabled = false,
        )))
        assertTrue(persisted.hasNonCantoneseSkip(1, original, gemini))
        assertFalse(persisted.hasNonCantoneseSkip(1, original, openAi))
        val raw = JSONObject(entryFile(1).readText())
        assertEquals("gemini", raw.getJSONObject("slots").getJSONObject("gemini-translation").getString("apiFormat"))
        assertFalse(raw.toString().contains("test-key"))

        val high = gemini.copy(thinkingEffort = LlmLyricsThinkingEffort.XHIGH)
        assertNull(persisted.read(1, original, high))
        assertEquals(translated, persisted.read(1, original, openAi))
        assertTrue(persisted.hasNonCantoneseSkip(1, original, gemini))
        assertTrue(persisted.write(1, original, high, geminiTranslation))
        assertEquals(geminiTranslation, persisted.read(1, original, high))
    }

    @Test
    fun `different thinking modes and explicit efforts never share a cached translation`() {
        val configs = listOf(
            config(thinking = false), config(), config(effort = LlmLyricsThinkingEffort.LOW),
            config(effort = LlmLyricsThinkingEffort.HIGH), config(effort = LlmLyricsThinkingEffort.MAX),
        )
        var id = 1L
        for (written in configs) {
            for (requested in configs) {
                if (written == requested) continue
                assertTrue(cache.write(id, original, written, translated))
                assertNull("Unexpected reuse from $written to $requested", cache.read(id, original, requested))
                id++
            }
        }
    }

    @Test
    fun `saved effort is ignored by cache identity while thinking is disabled`() {
        assertTrue(cache.write(1, original, config(thinking = false, effort = LlmLyricsThinkingEffort.MAX), translated))
        for (effort in LlmLyricsThinkingEffort.values()) {
            assertEquals(translated, cache.read(1, original, config(thinking = false, effort = effort)))
        }
        val slot = translationSlot(JSONObject(entryFile(1).readText()))
        assertEquals("thinking_type", slot.getString("thinkingFormat"))
        assertFalse(slot.getBoolean("thinkingEnabled"))
        assertEquals("default", slot.getString("thinkingEffort"))
    }

    @Test
    fun `thinking formats and effective settings never share a cached translation`() {
        val thinkingLow = config(effort = LlmLyricsThinkingEffort.LOW)
        val reasoningLow = thinkingLow.copy(thinkingFormat = LlmLyricsThinkingFormat.REASONING_EFFORT)
        val cases = listOf(
            config(thinking = false) to config(thinking = false, format = LlmLyricsThinkingFormat.NONE),
            thinkingLow to reasoningLow,
            reasoningLow to reasoningLow.copy(thinkingEffort = LlmLyricsThinkingEffort.HIGH),
        )
        for ((index, pair) in cases.withIndex()) {
            val id = index + 1L
            val (written, requested) = pair
            assertTrue(cache.write(id, original, written, translated))
            assertEquals(translated, cache.read(id, original, written))
            assertNull("Unexpected reuse from $written to $requested", cache.read(id, original, requested))
        }
    }

    @Test
    fun `inactive or unsupported thinking settings do not invalidate a translation`() {
        val none = config(thinking = false, format = LlmLyricsThinkingFormat.NONE)
        val reasoning = config(thinking = false, format = LlmLyricsThinkingFormat.REASONING_EFFORT)
        val reasoningLow = reasoning.copy(
            thinkingEffort = LlmLyricsThinkingEffort.LOW,
        )
        val cases = listOf(
            none.copy(thinkingEnabled = true, thinkingEffort = LlmLyricsThinkingEffort.MAX) to none,
            reasoningLow.copy(thinkingEnabled = true) to reasoningLow,
            reasoning.copy(thinkingEffort = LlmLyricsThinkingEffort.MAX) to reasoning,
        )
        for ((index, pair) in cases.withIndex()) {
            val id = index + 1L
            val (written, requested) = pair
            assertTrue(cache.write(id, original, written, translated))
            assertEquals(translated, cache.read(id, original, requested))
        }
    }

    @Test
    fun `legacy version one without effort is only reusable by effective default effort`() {
        for ((index, effort) in LlmLyricsThinkingEffort.values().withIndex()) {
            val id = index + 1L
            assertTrue(cache.write(id, original, config(), translated))
            rewriteLegacy(id, 1) { remove("thinkingEffort") }
            val actual = FileLlmLyricsCache(directory).read(id, original, config(effort = effort))
            when (effort) {
                LlmLyricsThinkingEffort.LOW, LlmLyricsThinkingEffort.HIGH, LlmLyricsThinkingEffort.MAX -> assertNull(actual)
                LlmLyricsThinkingEffort.DEFAULT, LlmLyricsThinkingEffort.MINIMAL,
                LlmLyricsThinkingEffort.MEDIUM, LlmLyricsThinkingEffort.XHIGH -> assertEquals(translated, actual)
            }
        }
    }

    @Test
    fun `legacy entries missing the thinking flag remain disabled`() {
        assertTrue(cache.write(1, original, config(thinking = false), translated))
        rewriteLegacy(1, 1) { remove("thinkingEffort"); remove("thinkingEnabled") }
        assertEquals(translated, cache.read(1, original, config(thinking = false)))
        assertNull(cache.read(1, original, config()))
    }

    @Test
    fun `version two with missing or unknown effort is rejected rather than treated as default`() {
        val invalid = listOf<Any?>(null, "unknown", "", 42, JSONObject.NULL)
        for ((index, effort) in invalid.withIndex()) {
            val id = index + 1L
            assertTrue(cache.write(id, original, config(), translated))
            rewriteLegacy(id, 2) {
                if (effort == null) remove("thinkingEffort") else put("thinkingEffort", effort)
            }
            assertNull(FileLlmLyricsCache(directory).read(id, original, config()))
        }
    }

    @Test
    fun `legacy version two is interpreted as thinking type`() {
        val typed = config(thinking = false)
        assertTrue(cache.write(1, original, typed, translated))
        rewriteLegacy(1, 2) { remove("thinkingFormat") }
        assertEquals(translated, cache.read(1, original, typed))
        assertNull(cache.read(1, original, typed.copy(thinkingFormat = LlmLyricsThinkingFormat.NONE)))
    }

    @Test
    fun `version three rejects missing or unknown format and effort`() {
        val fields = listOf("thinkingFormat", "thinkingEffort")
        for ((index, field) in fields.withIndex()) {
            for ((offset, value) in listOf(null, "unknown").withIndex()) {
                val id = index * 2L + offset + 1L
                assertTrue(cache.write(id, original, config(), translated))
                rewriteLegacy(id, 3) {
                    if (value == null) remove(field) else put(field, value)
                }
                assertNull(cache.read(id, original, config()))
            }
        }
    }

    @Test
    fun `a future cache version is not accepted with known thinking fields`() {
        assertTrue(cache.write(1, original, config(effort = LlmLyricsThinkingEffort.HIGH), translated))
        rewrite(1) { put("version", 6) }
        assertNull(cache.read(1, original, config(effort = LlmLyricsThinkingEffort.HIGH)))
    }

    @Test
    fun `changing effort replaces the existing song slot`() {
        val low = config(effort = LlmLyricsThinkingEffort.LOW)
        val high = config(effort = LlmLyricsThinkingEffort.HIGH)
        assertTrue(cache.write(1, original, low, translated))
        val revised = checkNotNull(LlmLyricsDocument.prepare(original)?.withTranslations(mapOf("L1" to LlmLyricsLine("您好"))))
        assertTrue(cache.write(1, original, high, revised))
        assertEquals(revised, FileLlmLyricsCache(directory).read(1, original, high))
        assertEquals(1, directory.listFiles()!!.count { it.name.startsWith("llm_") && it.extension == "json" })
        assertNull(cache.read(1, original, low))
    }

    @Test
    fun `skip decisions share the song file and preserve legacy result slots`() {
        val config = config()
        val pronunciation = original.replace(
            "<body>",
            """<head><metadata><iTunesMetadata><transliterations><transliteration xml:lang="ja-Latn">""" +
                """<text for="L1">haru</text></transliteration></transliterations></iTunesMetadata></metadata></head><body>""",
        )
        assertTrue(cache.write(1, original, config, translated))
        assertTrue(cache.write(1, original, config, pronunciation, kind = "transliteration"))
        rewrite(1) { put("version", 4) }
        assertTrue(cache.writeNonCantoneseSkip(1, original, config))

        val reopened = FileLlmLyricsCache(directory)
        assertTrue(reopened.hasNonCantoneseSkip(1, original, config))
        assertEquals(translated, reopened.read(1, original, config))
        assertEquals(pronunciation, reopened.read(1, original, config, kind = "transliteration"))
        assertEquals(1, directory.listFiles()!!.count { it.name.startsWith("llm_") })
        val skip = JSONObject(entryFile(1).readText()).getJSONObject("slots").getJSONObject("non-cantonese-skip")
        assertEquals(true, skip.get("skip"))
        assertFalse(skip.has("ttml"))

        assertFalse(reopened.hasNonCantoneseSkip(1, original, config.copy(model = "other-model")))
        assertEquals(pronunciation, reopened.read(1, original, config, kind = "transliteration"))
        assertEquals(translated, reopened.read(1, original, config))
        assertTrue(reopened.writeNonCantoneseSkip(1, original, config))
        assertFalse(reopened.hasNonCantoneseSkip(1, original.replace("Hello", "Goodbye"), config))
    }

    @Test
    fun `old pronunciation and skip prompt versions are invalidated independently of translation`() {
        val config = config()
        val pronunciation = original.replace(
            "<body>",
            """<head><metadata><iTunesMetadata><transliterations><transliteration xml:lang="ja-Latn">""" +
                """<text for="L1">haru</text></transliteration></transliterations></iTunesMetadata></metadata></head><body>""",
        )
        assertTrue(cache.write(1, original, config, translated))
        assertTrue(cache.write(1, original, config, pronunciation, kind = "transliteration"))
        assertTrue(cache.writeNonCantoneseSkip(1, original, config))
        rewrite(1) {
            val slots = getJSONObject("slots")
            assertEquals(5, slots.getJSONObject("transliteration").getInt("promptVersion"))
            assertEquals(3, slots.getJSONObject("non-cantonese-skip").getInt("promptVersion"))
            slots.getJSONObject("transliteration").put("promptVersion", 4)
            slots.getJSONObject("non-cantonese-skip").put("promptVersion", 2)
        }
        val reopened = FileLlmLyricsCache(directory)
        assertNull(reopened.read(1, original, config, kind = "transliteration"))
        assertFalse(reopened.hasNonCantoneseSkip(1, original, config))
        assertEquals(translated, reopened.read(1, original, config))
    }

    @Test
    fun `skip decisions obey the same LRU clear and generation limit`() {
        val capped = FileLlmLyricsCache(directory, maxEntries = 2)
        val config = config()
        assertTrue(capped.writeNonCantoneseSkip(1, original, config))
        assertTrue(capped.write(2, original, config, translated))
        assertTrue(capped.hasNonCantoneseSkip(1, original, config))
        assertTrue(capped.writeNonCantoneseSkip(3, original, config))
        assertNull(capped.read(2, original, config))
        assertTrue(capped.hasNonCantoneseSkip(1, original, config))
        assertTrue(capped.hasNonCantoneseSkip(3, original, config))
        val previousGeneration = capped.generation()
        assertTrue(capped.clear())
        assertEquals(0L, capped.usageBytes())
        assertFalse(capped.hasNonCantoneseSkip(1, original, config))
        assertFalse(capped.writeNonCantoneseSkip(3, original, config, expectedGeneration = previousGeneration))
    }

    private fun config(
        thinking: Boolean = true,
        effort: LlmLyricsThinkingEffort = LlmLyricsThinkingEffort.DEFAULT,
        format: LlmLyricsThinkingFormat = LlmLyricsThinkingFormat.THINKING_TYPE,
    ) = LlmLyricsConfig(
        baseUrl = "http://127.0.0.1:12345", model = "lyrics-model",
        thinkingEnabled = thinking, thinkingEffort = effort, thinkingFormat = format,
    )

    private fun entryFile(id: Long) = File(directory, "llm_$id.json")

    private fun translationSlot(raw: JSONObject): JSONObject =
        raw.getJSONObject("slots").getJSONObject("translation")

    private fun rewrite(id: Long, change: JSONObject.() -> Unit) {
        val file = entryFile(id)
        file.writeText(JSONObject(file.readText()).apply(change).toString())
    }

    private fun rewriteLegacy(
        id: Long,
        version: Int,
        change: JSONObject.() -> Unit = {},
    ) {
        val file = entryFile(id)
        val raw = JSONObject(file.readText())
        val slot = translationSlot(raw)
        val slotKeys = slot.keys()
        while (slotKeys.hasNext()) {
            val key = slotKeys.next()
            raw.put(key, slot.get(key))
        }
        raw.remove("slots")
        raw.put("version", version)
        raw.apply(change)
        file.writeText(raw.toString())
    }
}
