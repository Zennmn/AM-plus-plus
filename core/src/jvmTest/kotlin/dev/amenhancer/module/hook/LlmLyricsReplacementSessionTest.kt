package dev.amenhancer.module.hook

import dev.amenhancer.module.lyrics.LlmLyricsConfig
import dev.amenhancer.module.lyrics.LlmLyricsDocument
import dev.amenhancer.module.lyrics.LlmLyricsLine
import dev.amenhancer.module.lyrics.LlmLyricsPhase
import dev.amenhancer.module.lyrics.LlmLyricsStatusSnapshot
import dev.amenhancer.module.lyrics.LlmTransliterationDocument
import dev.amenhancer.module.model.LlmLyricsThinkingEffort
import dev.amenhancer.module.model.LlmLyricsThinkingFormat
import java.util.ArrayDeque
import java.util.concurrent.Executor
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LlmLyricsReplacementSessionTest {
    @Test
    fun changingTranslationPolicyForIdenticalTtmlRetiresThePreviousResult() {
        val queued = ManualExecutor()
        val policies = mutableListOf<Boolean>()
        val session = session(
            queued = queued,
            configuration = { config(LlmLyricsThinkingEffort.HIGH) },
            translate = { request, _ -> policies += request.platformLyrics; CURRENT_TTML },
            parse = { Pointer() },
        )
        session.onSongChanged(42L)
        session.onSelected(42L)
        session.replacementFor(42L, ORIGINAL_TTML, platformLyrics = true)
        queued.runAll()
        assertNull(session.replacementFor(42L, ORIGINAL_TTML))
        queued.runAll()
        assertEquals(listOf(true, false), policies)
        session.close()
    }

    @Test
    fun `reasoning effort change rejects in-flight output before parse persist or publish`() {
        val queued = ManualExecutor()
        var configuration: LlmLyricsConfig? = config(LlmLyricsThinkingEffort.HIGH)
        var translationCancelled = false
        val parsed = mutableListOf<String>()
        val persisted = mutableListOf<String>()
        val published = mutableListOf<Long>()
        val session = session(
            queued = queued,
            configuration = { configuration },
            translate = { _, isCancelled ->
                configuration = config(LlmLyricsThinkingEffort.MAX)
                translationCancelled = isCancelled()
                STALE_TTML
            },
            parse = { ttml -> parsed += ttml; Pointer() },
            onPrepared = { _, ttml -> persisted += ttml },
            onPublished = { published += it },
        )

        session.onSongChanged(42L)
        session.onNativeSelected(42L)
        assertNull(session.replacementFor(42L, ORIGINAL_TTML))
        queued.runAll()

        assertTrue(translationCancelled)
        assertTrue(parsed.isEmpty())
        assertTrue(persisted.isEmpty())
        assertTrue(published.isEmpty())
        session.close()
    }

    @Test
    fun `new reasoning config starts a task and only its completed result is published`() {
        val queued = ManualExecutor()
        var configuration: LlmLyricsConfig? = config(LlmLyricsThinkingEffort.HIGH)
        val translatedConfigs = mutableListOf<LlmLyricsConfig>()
        val parsed = mutableListOf<String>()
        val persisted = mutableListOf<String>()
        val published = mutableListOf<Long>()
        val currentPointer = Pointer()
        lateinit var session: LlmLyricsReplacementSession
        session = session(
            queued = queued,
            configuration = { configuration },
            translate = { request, _ ->
                translatedConfigs += request.config
                if (request.config.thinkingEffort == LlmLyricsThinkingEffort.HIGH) {
                    configuration = config(LlmLyricsThinkingEffort.MAX)
                    assertNull(session.replacementFor(42L, ORIGINAL_TTML))
                    queued.runAll()
                    STALE_TTML
                } else {
                    CURRENT_TTML
                }
            },
            parse = { ttml -> parsed += ttml; currentPointer },
            onPrepared = { _, ttml -> persisted += ttml },
            onPublished = { published += it },
        )

        session.onSongChanged(42L)
        session.onNativeSelected(42L)
        assertNull(session.replacementFor(42L, ORIGINAL_TTML))
        queued.runAll()

        assertSame(currentPointer, session.replacementFor(42L, ORIGINAL_TTML))
        assertEquals(
            listOf(
                config(LlmLyricsThinkingEffort.HIGH),
                config(LlmLyricsThinkingEffort.MAX),
            ),
            translatedConfigs,
        )
        assertEquals(listOf(CURRENT_TTML), parsed)
        assertEquals(listOf(CURRENT_TTML), persisted)
        assertEquals(listOf(42L), published)
        assertTrue(queued.isEmpty())
        session.close()
    }

    @Test
    fun `a song change cancels an in-flight translation before native use`() {
        val queued = ManualExecutor()
        val configuration = config(LlmLyricsThinkingEffort.HIGH)
        var translationCancelled = false
        var translations = 0
        val parsed = mutableListOf<String>()
        val persisted = mutableListOf<String>()
        val published = mutableListOf<Long>()
        lateinit var session: LlmLyricsReplacementSession
        session = session(
            queued = queued,
            configuration = { configuration },
            translate = { _, isCancelled ->
                translations += 1
                session.onSongChanged(43L)
                translationCancelled = isCancelled()
                STALE_TTML
            },
            parse = { ttml -> parsed += ttml; Pointer() },
            onPrepared = { _, ttml -> persisted += ttml },
            onPublished = { published += it },
        )

        session.onSongChanged(42L)
        session.onNativeSelected(42L)
        assertNull(session.replacementFor(42L, ORIGINAL_TTML))
        queued.runAll()

        assertEquals(1, translations)
        assertTrue(translationCancelled)
        assertTrue(parsed.isEmpty())
        assertTrue(persisted.isEmpty())
        assertTrue(published.isEmpty())
        session.close()
    }

    @Test
    fun `disabling configuration cancels an in-flight translation before native use`() {
        val queued = ManualExecutor()
        var configuration: LlmLyricsConfig? = config(LlmLyricsThinkingEffort.HIGH)
        var translationCancelled = false
        val parsed = mutableListOf<String>()
        val persisted = mutableListOf<String>()
        val published = mutableListOf<Long>()
        val session = session(
            queued = queued,
            configuration = { configuration },
            translate = { _, isCancelled ->
                configuration = null
                translationCancelled = isCancelled()
                STALE_TTML
            },
            parse = { ttml -> parsed += ttml; Pointer() },
            onPrepared = { _, ttml -> persisted += ttml },
            onPublished = { published += it },
        )

        session.onSongChanged(42L)
        session.onNativeSelected(42L)
        assertNull(session.replacementFor(42L, ORIGINAL_TTML))
        queued.runAll()

        assertTrue(translationCancelled)
        assertTrue(parsed.isEmpty())
        assertTrue(persisted.isEmpty())
        assertTrue(published.isEmpty())
        session.close()
    }

    @Test
    fun `turning off thinking drops old output but still allows a nonthinking translation`() {
        val queued = ManualExecutor()
        var configuration = config(LlmLyricsThinkingEffort.MAX)
        var translationCancelled = false
        val parsed = mutableListOf<String>()
        val persisted = mutableListOf<String>()
        val published = mutableListOf<Long>()
        val pointer = Pointer()
        val session = session(
            queued = queued,
            configuration = { configuration },
            translate = { request, isCancelled ->
                if (request.config.thinkingEnabled) {
                    configuration = configuration.copy(thinkingEnabled = false)
                    translationCancelled = isCancelled()
                    STALE_TTML
                } else CURRENT_TTML
            },
            parse = { ttml -> parsed += ttml; pointer },
            onPrepared = { _, ttml -> persisted += ttml },
            onPublished = { published += it },
        )
        session.onSongChanged(42L)
        session.onNativeSelected(42L)
        assertNull(session.replacementFor(42L, ORIGINAL_TTML))
        queued.runAll()
        assertTrue(translationCancelled)
        assertTrue(parsed.isEmpty())
        assertTrue(persisted.isEmpty())
        assertTrue(published.isEmpty())

        assertNull(session.replacementFor(42L, ORIGINAL_TTML))
        queued.runAll()
        assertEquals(LlmLyricsThinkingEffort.MAX, configuration.thinkingEffort)
        assertSame(pointer, session.replacementFor(42L, ORIGINAL_TTML))
        assertEquals(listOf(CURRENT_TTML), parsed)
        assertEquals(listOf(CURRENT_TTML), persisted)
        assertEquals(listOf(42L), published)
        session.close()
    }

    @Test
    fun `translation starts only after the active native document is selected`() {
        val queued = ManualExecutor()
        val configuration = config(LlmLyricsThinkingEffort.HIGH)
        val pointer = Pointer()
        var translations = 0
        val published = mutableListOf<Long>()
        val session = session(
            queued = queued,
            configuration = { configuration },
            translate = { _, _ -> translations += 1; CURRENT_TTML },
            parse = { pointer },
            onPublished = { published += it },
        )

        session.onSongChanged(42L)
        assertNull(session.replacementFor(42L, ORIGINAL_TTML))
        assertTrue(queued.isEmpty())
        assertEquals(0, translations)

        session.onNativeSelected(43L)
        assertNull(session.replacementFor(42L, ORIGINAL_TTML))
        assertTrue(queued.isEmpty())
        assertEquals(0, translations)

        session.onNativeSelected(42L)
        assertNull(session.replacementFor(42L, ORIGINAL_TTML))
        assertEquals(1, queued.size())
        queued.runAll()

        assertSame(pointer, session.replacementFor(42L, ORIGINAL_TTML))
        assertEquals(1, translations)
        assertEquals(listOf(42L), published)
        session.close()
    }

    @Test
    fun `translation and the word track replace old readings in either completion order`() {
        val original = """
            <tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata"
                xmlns:itunes="http://music.apple.com/lyric-ttml-internal" itunes:timing="Word" xml:lang="ja">
              <head><metadata><iTunesMetadata xmlns="http://music.apple.com/lyric-ttml-internal">
                <transliterations><transliteration><text for="L1">old head reading</text></transliteration></transliterations>
              </iTunesMetadata></metadata></head>
              <body><div><p begin="1" end="3" itunes:key="L1">
                <span begin="1" end="2">灯</span>
                <span ttm:role="x-roman">old inline reading</span>
                <span begin="2" end="3">雨</span>
              </p></div></body>
            </tt>
        """.trimIndent()
        val translation = checkNotNull(LlmLyricsDocument.prepare(original))
        val translated = checkNotNull(translation.withTranslations(translation.translationLines.mapValues { LlmLyricsLine("灯和雨") }))
        val transliteration = checkNotNull(LlmTransliterationDocument.prepare(original))
        val transliterated = checkNotNull(transliteration.withResponse(
            JSONObject("""{"lang":"ja-Latn","items":[{"id":"G1","readings":["akari","ame"]}]}"""),
        ))
        val combined = mutableListOf<String>()
        for (translationFirst in listOf(true, false)) {
            val queued = ManualExecutor()
            val parsed = mutableMapOf<Pointer, String>()
            val statuses = mutableListOf<LlmLyricsStatusSnapshot>()
            val session = session(
                queued = queued,
                configuration = { config(LlmLyricsThinkingEffort.HIGH) },
                translate = { _, _ -> translated },
                transliterate = { _, _ -> transliterated },
                parse = { ttml -> Pointer().also { parsed[it] = ttml } },
                onStatusChanged = { statuses += it },
            )
            session.onSongChanged(42L)
            session.onSelected(42L)
            assertNull(session.replacementFor(42L, original))
            if (translationFirst) {
                queued.runFirst()
                assertEquals(translated, parsed[session.replacementFor(42L, original)])
            } else {
                queued.runLast()
                assertEquals(transliterated, parsed[session.replacementFor(42L, original)])
            }
            queued.runAll()
            val ready = checkNotNull(parsed[session.replacementFor(42L, original)])
            assertTrue(ready.contains("灯和雨"))
            assertTrue(ready.contains("end=\"2\">akari</span>"))
            assertTrue(ready.contains("end=\"3\">ame</span>"))
            assertFalse(ready.contains("old "))
            assertEquals(LlmLyricsPhase.READY, statuses.last().translation)
            assertEquals(LlmLyricsPhase.READY, statuses.last().transliteration)
            combined += ready
            session.close()
        }
        assertEquals(combined[0], combined[1])
    }

    @Test
    fun `hidden Chinese pronunciation skips the task even with a native track and allows Cantonese`() {
        val queued = ManualExecutor()
        val statuses = mutableListOf<LlmLyricsStatusSnapshot>()
        val parsed = mutableMapOf<Pointer, String>()
        val transliterationInputs = mutableListOf<String>()
        val session = session(
            queued = queued,
            configuration = { config(LlmLyricsThinkingEffort.HIGH) },
            translate = { _, _ -> error("Translation is disabled") },
            parse = { ttml -> Pointer().also { parsed[it] = ttml } },
            translationEnabled = false,
            hideChinesePronunciation = { true },
            transliterate = { request, _ ->
                assertEquals(false, request.cantoneseOnly)
                transliterationInputs += request.originalTtml
                pronunciationTrack(request.originalTtml, "yue-Latn", "ngo5 oi3 nei5")
            },
            onStatusChanged = { statuses += it },
        )
        val traditional = chineseDocument("zh-Hant")
        val originals = listOf("zh-Hans", "zh-CN", "cmn").map(::chineseDocument) +
            pronunciationTrack(traditional, "zh-Latn", "wo3 ai4 ni3")
        for ((index, original) in originals.withIndex()) {
            val id = 42L + index
            session.onSongChanged(id)
            session.onSelected(id)
            assertNull(session.replacementFor(id, original))
            assertEquals(LlmLyricsPhase.CHINESE_HIDDEN, statuses.last().transliteration)
            assertTrue(queued.isEmpty())
        }
        assertTrue(transliterationInputs.isEmpty())
        assertTrue(parsed.isEmpty())

        val cantonese = chineseDocument("yue")
        session.onSongChanged(50L)
        session.onSelected(50L)
        assertNull(session.replacementFor(50L, cantonese))
        queued.runAll()
        val ready = session.replacementFor(50L, cantonese)
        assertEquals(listOf(cantonese), transliterationInputs)
        assertEquals(pronunciationTrack(cantonese, "yue-Latn", "ngo5 oi3 nei5"), parsed[ready])
        assertEquals(LlmLyricsPhase.READY, statuses.last().transliteration)
        session.close()
    }

    @Test
    fun `turning hiding on drops cached pronunciation and retains the current translation`() {
        val original = chineseDocument("ko")
        val translated = translatedDocument(original)
        val pronunciation = pronunciationTrack(original, "zh-Latn", "wo3 ai4 ni3")
        for (pronunciationFirst in listOf(false, true)) {
            var hide = false
            var translationCalls = 0
            var pronunciationCacheReads = 0
            val queued = ManualExecutor()
            val parsed = mutableMapOf<Pointer, String>()
            val statuses = mutableListOf<LlmLyricsStatusSnapshot>()
            val session = session(
                queued = queued,
                configuration = { config(LlmLyricsThinkingEffort.HIGH) },
                translate = { _, _ -> translationCalls++; translated },
                parse = { ttml -> Pointer().also { parsed[it] = ttml } },
                hideChinesePronunciation = { hide },
                transliterate = { request, _ ->
                    pronunciationCacheReads++
                    request.reportStatus(LlmLyricsPhase.CACHED)
                    pronunciation
                },
                onStatusChanged = { statuses += it },
            )
            session.onSongChanged(42L)
            session.onSelected(42L)
            assertNull(session.replacementFor(42L, original))
            if (pronunciationFirst) queued.runLast()
            queued.runAll()
            val combined = parsed.getValue(session.replacementFor(42L, original) as Pointer)
            assertTrue(LlmTransliterationDocument.hasPronunciation(combined))
            assertTrue(combined.contains("I love you"))
            assertEquals(LlmLyricsPhase.CACHED, statuses.last().transliteration)

            hide = true
            if (pronunciationFirst) {
                assertEquals(translated, parsed[session.pauseForSourceChange(42L, original)])
                assertEquals(LlmLyricsPhase.CHINESE_HIDDEN, statuses.last().transliteration)
                session.onSelected(42L)
            }
            val translationOnly = session.replacementFor(42L, original)
            assertEquals(translated, parsed[translationOnly])
            assertEquals(LlmLyricsPhase.CHINESE_HIDDEN, statuses.last().transliteration)
            assertEquals(LlmLyricsPhase.READY, statuses.last().translation)
            assertTrue(queued.isEmpty())
            assertEquals(1, pronunciationCacheReads)
            assertEquals(1, translationCalls)

            hide = false
            assertSame(translationOnly, session.replacementFor(42L, original))
            queued.runAll()
            assertEquals(combined, parsed[session.replacementFor(42L, original)])
            assertEquals(LlmLyricsPhase.CACHED, statuses.last().transliteration)
            assertEquals(2, pronunciationCacheReads)
            assertEquals(1, translationCalls)
            session.close()
        }
    }

    @Test
    fun `turning hiding on retains either Cantonese track and its translation`() {
        val original = chineseDocument("zh-Hant")
        for (language in listOf("zh-Latn-jyutping", "yue-Latn")) {
            val queued = ManualExecutor()
            val parsed = mutableMapOf<Pointer, String>()
            val statuses = mutableListOf<LlmLyricsStatusSnapshot>()
            var hide = false
            val session = session(
                queued = queued,
                configuration = { config(LlmLyricsThinkingEffort.HIGH) },
                translate = { _, _ -> translatedDocument(original) },
                parse = { ttml -> Pointer().also { parsed[it] = ttml } },
                hideChinesePronunciation = { hide },
                transliterate = { _, _ -> pronunciationTrack(original, language, "ngo5 oi3 nei5") },
                onStatusChanged = { statuses += it },
            )
            session.onSongChanged(42L)
            session.onSelected(42L)
            session.replacementFor(42L, original)
            queued.runLast()
            queued.runAll()
            val ready = session.replacementFor(42L, original) as Pointer
            assertTrue(parsed.getValue(ready).contains("xml:lang=\"$language\""))
            assertTrue(parsed.getValue(ready).contains("I love you"))

            hide = true
            assertSame(ready, session.replacementFor(42L, original))
            assertEquals(LlmLyricsPhase.READY, statuses.last().transliteration)
            assertEquals(LlmLyricsPhase.READY, statuses.last().translation)
            assertSame(ready, session.pauseForSourceChange(42L, original))
            session.onSelected(42L)
            assertSame(ready, session.replacementFor(42L, original))
            assertTrue(queued.isEmpty())
            session.close()
        }
    }

    @Test
    fun `turning hiding off cancels an in flight Cantonese decision and starts regular work`() {
        val original = chineseDocument("zh-Hant")
        val queued = ManualExecutor()
        val parsed = mutableListOf<String>()
        val modes = mutableListOf<Boolean>()
        val statuses = mutableListOf<LlmLyricsStatusSnapshot>()
        var hide = true
        lateinit var session: LlmLyricsReplacementSession
        session = session(
            queued = queued,
            configuration = { config(LlmLyricsThinkingEffort.HIGH) },
            translate = { _, _ -> error("Translation is disabled") },
            parse = { ttml -> parsed += ttml; Pointer() },
            translationEnabled = false,
            hideChinesePronunciation = { hide },
            transliterate = { request, isCancelled ->
                modes += request.cantoneseOnly
                if (request.cantoneseOnly) {
                    hide = false
                    assertTrue(isCancelled())
                    assertNull(session.replacementFor(42L, original))
                    request.reportStatus(LlmLyricsPhase.CHINESE_HIDDEN)
                    null
                } else pronunciationTrack(original, "zh-Latn", "wo3 ai4 ni3")
            },
            onStatusChanged = { statuses += it },
        )
        session.onSongChanged(42L)
        session.onSelected(42L)
        assertNull(session.replacementFor(42L, original))
        queued.runAll()
        assertEquals(listOf(true, false), modes)
        assertEquals(listOf(pronunciationTrack(original, "zh-Latn", "wo3 ai4 ni3")), parsed)
        assertEquals(LlmLyricsPhase.READY, statuses.last().transliteration)
        session.close()
    }

    @Test
    fun `a pronunciation request stays cancelled when the setting is turned back off`() {
        val original = chineseDocument("zh-CN")
        val queued = ManualExecutor()
        val parsed = mutableListOf<String>()
        val persisted = mutableListOf<String>()
        var hide = false
        var requests = 0
        lateinit var session: LlmLyricsReplacementSession
        session = session(
            queued = queued,
            configuration = { config(LlmLyricsThinkingEffort.HIGH) },
            translate = { _, _ -> error("Translation is disabled") },
            parse = { ttml -> parsed += ttml; Pointer() },
            translationEnabled = false,
            hideChinesePronunciation = { hide },
            transliterate = { _, isCancelled ->
                if (++requests == 1) {
                    hide = true
                    assertTrue(isCancelled())
                    assertNull(session.replacementFor(42L, original))
                    hide = false
                    assertNull(session.replacementFor(42L, original))
                    assertTrue(isCancelled())
                    pronunciationTrack(original, "zh-Latn", "stale")
                } else pronunciationTrack(original, "zh-Latn", "wo3 ai4 ni3")
            },
            onTransliterationPrepared = { _, ttml -> persisted += ttml },
        )
        session.onSongChanged(42L)
        session.onSelected(42L)
        assertNull(session.replacementFor(42L, original))
        queued.runAll()
        assertEquals(2, requests)
        val accepted = pronunciationTrack(original, "zh-Latn", "wo3 ai4 ni3")
        assertEquals(listOf(accepted), parsed)
        assertEquals(listOf(accepted), persisted)
        session.close()
    }

    private fun session(
        queued: ManualExecutor,
        configuration: () -> LlmLyricsConfig?,
        translate: (LlmLyricsRequest, () -> Boolean) -> String?,
        parse: (String) -> Any?,
        onPrepared: (LlmLyricsRequest, String) -> Unit = { _, _ -> },
        onPublished: (Long) -> Unit = {},
        translationEnabled: Boolean = true,
        hideChinesePronunciation: () -> Boolean = { false },
        transliterate: ((LlmLyricsRequest, () -> Boolean) -> String?)? = null,
        onTransliterationPrepared: (LlmLyricsRequest, String) -> Unit = { _, _ -> },
        onStatusChanged: (LlmLyricsStatusSnapshot) -> Unit = {},
    ): LlmLyricsReplacementSession = LlmLyricsReplacementSession(
        runtime = LlmLyricsRuntime(
            configuration = configuration,
            translate = translate,
            executor = queued,
            onPrepared = onPrepared,
            translationEnabled = { translationEnabled },
            transliterationEnabled = { transliterate != null },
            hideChinesePronunciation = hideChinesePronunciation,
            transliterate = transliterate,
            onTransliterationPrepared = onTransliterationPrepared,
            onStatusChanged = onStatusChanged,
        ),
        parseTtml = parse,
        isAlive = { it is Pointer && it.live },
        verifyPtr = { it is Pointer && it.live },
        readAdamId = { (it as Pointer).adamId },
        bindAdamId = { value, id -> (value as Pointer).adamId = id; true },
        isAllowed = { true },
        onReplacementPublished = onPublished,
    )

    private class Pointer(
        var adamId: Long = 0L,
        var live: Boolean = true,
    )

    private class ManualExecutor : Executor {
        private val tasks = ArrayDeque<() -> Unit>()

        override fun execute(command: Runnable) {
            tasks.addLast { command.run() }
        }

        fun runAll() {
            while (tasks.isNotEmpty()) runFirst()
        }

        fun runFirst() = tasks.removeFirst().invoke()

        fun runLast() = tasks.removeLast().invoke()

        fun size(): Int = tasks.size

        fun isEmpty(): Boolean = tasks.isEmpty()
    }

    private companion object {
        const val ORIGINAL_TTML = "<tt><body><p>hello</p></body></tt>"
        const val STALE_TTML = "<tt><body><p>old translation</p></body></tt>"
        const val CURRENT_TTML = "<tt><body><p>current translation</p></body></tt>"

        fun chineseDocument(language: String): String =
            """<tt xmlns:itunes="http://music.apple.com/lyric-ttml-internal" xml:lang="$language" itunes:timing="Line">""" +
                """<body><div><p begin="1" end="2" itunes:key="L1">我愛你</p></div></body></tt>"""

        fun translatedDocument(original: String): String = original.replace(
            "<body>",
            """<head><metadata><iTunesMetadata><translations><translation xml:lang="en"><text for="L1">I love you</text></translation></translations></iTunesMetadata></metadata></head><body>""",
        )

        fun pronunciationTrack(original: String, language: String, reading: String): String = original.replace(
            "<body>",
            """<head><metadata><iTunesMetadata xmlns="http://music.apple.com/lyric-ttml-internal">""" +
                """<transliterations xmlns="http://music.apple.com/lyric-ttml-internal">""" +
                """<transliteration xml:lang="$language"><text for="L1">""" +
                """<span begin="1" end="2">$reading</span></text></transliteration></transliterations>""" +
                "</iTunesMetadata></metadata></head><body>",
        )

        fun config(effort: LlmLyricsThinkingEffort): LlmLyricsConfig = LlmLyricsConfig(
            baseUrl = "https://example.invalid/v1",
            model = "test-model",
            thinkingEnabled = true,
            thinkingEffort = effort,
            thinkingFormat = LlmLyricsThinkingFormat.THINKING_TYPE,
        )
    }
}
