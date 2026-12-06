package dev.amenhancer.module.lyrics

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LlmLyricsTransliterationTest {
    private val original = """
        <tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata"
            xmlns:itunes="http://music.apple.com/lyric-ttml-internal" itunes:timing="Word" xml:lang="ja">
          <body><div>
            <p itunes:key="verse" begin="1.000" end="4.000"><span begin="1.000" end="1.500">絶</span><span begin="1.500" end="2.000">対</span><span begin="2.000" end="2.100">、</span><span begin="2.100" end="3.200">Don't go</span>&#32;<span ttm:role="x-bg" begin="3.000" end="4.000"><span begin="3.200" end="4.000">お</span></span></p>
            <p itunes:key="outro" begin="4.000" end="5.000" xml:lang="ja"><span begin="4.000" end="5.000">今日</span></p>
          </div></body>
        </tt>
    """.trimIndent()
    private val document = checkNotNull(LlmTransliterationDocument.prepare(original))

    @Test
    fun `prompt only sends the source and nonempty hints`() {
        val prompt = document.prompt(null, null)
        val rows = JSONObject(prompt.substringAfter("### INPUT\n")).getJSONArray("lines")
        val verse = rows.getJSONObject(0)
        assertEquals(setOf("id", "context", "groups"), verse.keySet())
        val groups = verse.getJSONArray("groups")
        val units = groups.getJSONObject(0).getJSONArray("units")
        assertEquals(
            listOf(setOf("source"), setOf("source"), setOf("source"), setOf("source", "after")),
            (0 until units.length()).map { units.getJSONObject(it).keySet() },
        )
        assertEquals(" ", units.getJSONObject(3).getString("after"))
        assertEquals(setOf("source"), groups.getJSONObject(1).getJSONArray("units").getJSONObject(0).keySet())
        val outro = rows.getJSONObject(1)
        assertEquals(setOf("id", "context", "groups", "language_hint"), outro.keySet())
        assertEquals("ja", outro.getString("language_hint"))
        assertTrue(prompt.contains("絶|対 -> zet|tai"))
        assertTrue(prompt.contains("今日 -> kyou"))
        assertTrue(prompt.contains("Jyutping without tone"))
        val cantonesePrompt = document.prompt("處處吻", "楊千嬅", cantoneseOnly = true)
        assertTrue(cantonesePrompt.contains("Jyutping without\ntone numbers"))
        assertTrue(cantonesePrompt.contains("\"ngo \",\"oi \",\"nei\""))
    }

    @Test
    fun `short language labels normalize without changing standard Latin labels`() {
        val tags = mapOf(
            "ja" to "ja-Latn",
            "ko" to "ko-Latn",
            "zh" to "zh-Latn",
            "cmn" to "cmn-Latn",
            "ru" to "ru-Latn",
            "ja-JP" to "ja-Latn",
            "ko-KR" to "ko-Latn",
            "zh-CN" to "zh-Latn",
            "zh-Hant" to "zh-Latn",
            "zh-Hant-TW" to "zh-Latn",
            "yue" to "zh-Latn-jyutping",
            "zh-yue" to "zh-Latn-jyutping",
            "jyutping" to "zh-Latn-jyutping",
            "ja-Latn" to "ja-Latn",
            "KO-latn" to "ko-Latn",
            "zh-Latn-jyutping" to "zh-Latn-jyutping",
            "yue-Latn" to "yue-Latn",
        )
        for ((tag, expected) in tags) {
            val ttml = checkNotNull(document.withResponse(answer(language = tag))) { tag }
            assertTrue(tag, ttml.contains("<transliteration xml:lang=\"$expected\">"))
        }
        for (tag in listOf("", "日本語", "ja!", "ja-Latn-oversized", "unknown")) {
            assertNull(tag, document.withResponse(answer(language = tag)))
        }
    }

    @Test
    fun `a missing English list and fallback row keys still produce a track`() {
        val answer = answer()
        val rows = answer.getJSONArray("lines")
        rows.getJSONObject(0).apply {
            remove("id")
            put("key", "verse")
        }
        rows.getJSONObject(1).apply {
            remove("id")
            put("key", "L2")
        }
        val ttml = checkNotNull(document.withResponse(answer))
        assertTrue(ttml.contains("""<text for="verse">"""))
        assertTrue(ttml.contains("""<text for="outro">"""))

        rows.getJSONObject(0).put("id", "L1").put("key", "outro")
        assertEquals(ttml, document.withResponse(answer))
    }

    @Test
    fun `English spelling is restored and word boundaries stay outside timed spans`() {
        val answer = answer(verse = listOf(" zet  ", " tai", "、", "  don’t GO "), background = " o ")
        answer.getJSONArray("lines").getJSONObject(0).put("english_units", JSONArray("[[3],[]]"))
        val ttml = checkNotNull(document.withResponse(answer))
        val track = ttml.substringAfter("""<transliteration xml:lang="ja-Latn">""")
            .substringBefore("</transliteration>")
            .replace(" xmlns=\"http://www.w3.org/ns/ttml\"", "")
            .replace(" xmlns:ttm=\"http://www.w3.org/ns/ttml#metadata\"", "")
        val expected = """<text for="verse"> <span begin="1.000" end="1.500">zet</span>   <span begin="1.500" end="2.000">tai</span>""" +
            "<span begin=\"2.000\" end=\"2.100\">\u200B</span>" +
            """  <span begin="2.100" end="3.200">Don't go</span> &#32;<span ttm:role="x-bg" begin="3.000" end="4.000"> <span begin="3.200" end="4.000">o</span> </span></text>""" +
            """<text for="outro"><span begin="4.000" end="5.000">kyou</span></text>"""
        assertEquals(expected, track)
        assertEquals(ttml, LlmLyricsTrackComposer.compose(original, null, ttml))

        val spacedEnglish = original.replace(">Don't go</span>", ">Don't go </span>")
        val spacedDoc = checkNotNull(LlmTransliterationDocument.prepare(spacedEnglish))
        val trimmedAnswer = answer(verse = listOf("zet", "tai", "\u200B", "Don't go"))
        trimmedAnswer.getJSONArray("lines").getJSONObject(0).put("english_units", JSONArray("[[3],[]]"))
        val spacedTtml = checkNotNull(spacedDoc.withResponse(trimmedAnswer))
        assertTrue(spacedTtml.contains("""end="3.200">Don't go</span> &#32;"""))
    }

    @Test
    fun `standalone punctuation variants normalize to one zero width space`() {
        for (value in listOf("", " \t", "\u200B", " \u200B ", "U+200B", "、", " !? ")) {
            val ttml = checkNotNull(document.withResponse(answer(verse = listOf("zet", "tai", value, "Don't go"))))
            assertTrue(value, ttml.contains("end=\"2.100\">\u200B</span>"))
        }
    }

    @Test
    fun `invalid text readings and English flags still reject the reply`() {
        for (value in listOf("", " ", "絕", "𠮷", "\u200B", "ze\u200Bt", "ze\nt", "ze\tt")) {
            val answer = answer(verse = listOf(value, "tai", "", "Don't go"))
            assertNull(value, document.withResponse(answer))
        }
        for (value in listOf("\u200B", "行")) {
            val answer = answer(verse = listOf("zet", "tai", "", value))
            answer.getJSONArray("lines").getJSONObject(0).put("english_units", JSONArray("[[3],[]]"))
            assertNull(value, document.withResponse(answer))
        }
        for (flags in listOf(JSONArray("[]"), JSONArray("[[4],[]]"), JSONArray("[[0],[]]"))) {
            val answer = answer()
            answer.getJSONArray("lines").getJSONObject(0).put("english_units", flags)
            assertNull(flags.toString(), document.withResponse(answer))
        }
    }

    private fun answer(
        language: String = "ja-Latn",
        verse: List<String> = listOf("zet", "tai", "\u200B", "Don't go"),
        background: String = "o",
    ): JSONObject = JSONObject()
        .put("lang", language)
        .put(
            "lines",
            JSONArray()
                .put(
                    JSONObject().put("id", "L1")
                        .put("groups", JSONArray().put(JSONArray(verse)).put(JSONArray().put(background))),
                )
                .put(JSONObject().put("id", "L2").put("groups", JSONArray().put(JSONArray().put("kyou")))),
        )
}
