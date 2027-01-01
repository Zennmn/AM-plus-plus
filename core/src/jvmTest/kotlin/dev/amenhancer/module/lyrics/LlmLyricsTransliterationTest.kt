package dev.amenhancer.module.lyrics

import dev.amenhancer.module.lyrics.ChineseLyricsPronunciation.TransliterationPolicy
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.xml.sax.InputSource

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
        val rows = JSONObject(prompt.substringAfter("### INPUT\n")).getJSONArray("items")
        val verse = rows.getJSONObject(0)
        assertEquals(setOf("id", "count", "units"), verse.keySet())
        assertEquals("G1", verse.getString("id"))
        assertEquals(4, verse.getInt("count"))
        val units = verse.getJSONArray("units")
        assertEquals(listOf("絶", "対", "、", "Don't go"), (0 until units.length()).map(units::getString))
        val backing = rows.getJSONObject(1)
        assertEquals(setOf("id", "count", "units"), backing.keySet())
        assertEquals("G2", backing.getString("id"))
        assertEquals(1, backing.getInt("count"))
        assertEquals("お", backing.getJSONArray("units").getString(0))
        val outro = rows.getJSONObject(2)
        assertEquals(setOf("id", "count", "units", "language_hint"), outro.keySet())
        assertEquals("G3", outro.getString("id"))
        assertEquals("ja", outro.getString("language_hint"))
        assertFalse(prompt.contains("english_units"))
        assertTrue(prompt.contains(""""units":["映","画","の","中、"]"""))
        assertTrue(prompt.contains(""""readings":["ei","ga ","no ","naka"]"""))
        assertTrue(prompt.contains(""""units":["っと","ない？"]"""))
        assertTrue(prompt.contains(""""readings":["tto ","nai"]"""))
        assertTrue(prompt.contains("絶|対->zet|tai"))
        assertTrue(prompt.contains("今日->kyou"))
        assertTrue(prompt.contains("Jyutping without tone"))
        val cantonesePrompt = document.prompt("處處吻", "楊千嬅", cantoneseOnly = true)
        assertTrue(cantonesePrompt.contains("Jyutping without tone numbers"))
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
    fun `reordered item IDs still produce a track in the original line and voice order`() {
        val answer = answer()
        val rows = answer.getJSONArray("items")
        answer.put("items", JSONArray().put(rows.getJSONObject(2)).put(rows.getJSONObject(1)).put(rows.getJSONObject(0)))
        val ttml = checkNotNull(document.withResponse(answer))
        assertTrue(ttml.contains("""<text for="verse">"""))
        assertTrue(ttml.contains("""<text for="outro">"""))
        assertEquals(document.withResponse(answer()), ttml)
        rows.getJSONObject(1).put("id", "G1")
        assertNull(document.withResponse(answer))
    }

    @Test
    fun `English spelling is restored and word boundaries stay outside timed spans`() {
        val answer = answer(verse = listOf(" zet  ", " tai", "、", "  don’t GO "), background = " o ")
        val ttml = checkNotNull(document.withResponse(answer))
        val track = ttml.substringAfter("""<transliteration xml:lang="ja-Latn">""")
            .substringBefore("</transliteration>")
            .replace(" xmlns=\"http://www.w3.org/ns/ttml\"", "")
            .replace(" xmlns:ttm=\"http://www.w3.org/ns/ttml#metadata\"", "")
        val expected = """<text for="verse"> <span begin="1.000" end="1.500">zet</span>   <span begin="1.500" end="2.000">tai</span>""" +
            "<span begin=\"2.000\" end=\"2.100\">\u200B</span>" +
            """<span begin="2.100" end="3.200">Don't go</span>&#32;<span ttm:role="x-bg" begin="3.000" end="4.000"> <span begin="3.200" end="4.000">o</span> </span></text>""" +
            """<text for="outro"><span begin="4.000" end="5.000">kyou</span></text>"""
        assertEquals(expected, track)
        assertEquals(ttml, LlmLyricsTrackComposer.compose(original, null, ttml))

        val spacedEnglish = original.replace(">Don't go</span>", ">Don't go </span>")
        val spacedDoc = checkNotNull(LlmTransliterationDocument.prepare(spacedEnglish))
        val trimmedAnswer = answer(verse = listOf("zet", "tai", "\u200B", "Don't go"))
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
    fun `residual scripts controls and all-empty voices still reject the reply`() {
        for (value in listOf("絕", "𠮷", "ゼー", "한", "ze\nt", "ze\tt")) {
            val answer = answer(verse = listOf(value, "tai", "", "Don't go"))
            assertNull(value, document.withResponse(answer))
        }
        val stripped = checkNotNull(document.withResponse(answer(verse = listOf("zet\u200B", "tai", "", "Don't go"))))
        assertTrue(stripped.contains("""end="1.500">zet</span>"""))
        assertNull(document.withResponse(answer(verse = listOf("zet", "tai", "", "行"))))
        for (value in listOf("", " ", "\u200B", "ー")) {
            assertNull(value, document.withResponse(answer(background = value)))
        }
        assertNull(document.withResponse(answer(verse = listOf("", "\u200B", "、", " "))))
        for (readings in listOf(JSONArray("[null]"), JSONArray("[7]"), JSONArray("[]"), JSONArray("[\"o\",\"ya\"]"))) {
            val answer = answer().apply { getJSONArray("items").getJSONObject(1).put("readings", readings) }
            assertNull(readings.toString(), document.withResponse(answer))
        }
    }

    @Test
    fun `split Latin units and backing vocals retain source spacing alongside Japanese placeholders`() {
        val source = """
            <tt xmlns:itunes="http://music.apple.com/lyric-ttml-internal" xmlns:ttm="http://www.w3.org/ns/ttml#metadata"
                itunes:timing="Word" xml:lang="ja">
              <body><div><p itunes:key="verse" begin="0" end="10">
                <span begin="0" end="1">と</span><span begin="1" end="2">っ</span><span begin="2" end="3">て</span><span begin="3" end="4">ー</span>
                <span begin="4" end="5">Cra</span><span begin="5" end="6">zy</span>&#32;
                <span ttm:role="x-bg"><span begin="6" end="7">(I</span>&#32;<span begin="7" end="8">Got</span> <span begin="8" end="9">it)</span></span>
                <span ttm:role="x-bg"><span begin="9" end="10">OK!</span></span>
              </p><p itunes:key="outro" begin="10" end="11"><span begin="10" end="11">MiXeD Case</span></p></div></body>
            </tt>
        """.trimIndent()
        val prepared = checkNotNull(LlmTransliterationDocument.prepare(source))
        val requested = JSONObject(prepared.prompt(null, null).substringAfter("### INPUT\n")).getJSONArray("items")
        assertEquals(1, requested.length())
        assertEquals("G1", requested.getJSONObject(0).getString("id"))
        assertTrue(requested.toString().contains("Cra"))
        val answer = JSONObject("""
            {"lang":"ja-Latn","items":[{"id":"G1","readings":["ｔｏ","t","teー","e ","cra ","zy"]}]}
        """.trimIndent())
        val output = checkNotNull(prepared.withResponse(answer))
        assertTrue(TtmlInputPolicy.isAcceptable(output))
        assertEquals(output, LlmLyricsTrackComposer.compose(source, null, output))
        val track = output.substringAfter("<transliteration ").substringBefore("</transliteration>")
            .replace(" xmlns=\"http://www.w3.org/ns/ttml\"", "")
        assertTrue(track.contains("""end="1">to</span>"""))
        assertTrue(track.contains("""end="2">t</span>"""))
        assertTrue(track.contains("""end="3">te</span>"""))
        assertTrue(track.contains("""end="4">e</span> """))
        assertTrue(track.contains("""end="5">Cra</span><span begin="5" end="6">zy</span>&#32;"""))
        assertTrue(track.contains("""end="7">(I</span>&#32;<span begin="7" end="8">Got</span> <span begin="8" end="9">it)</span>"""))
        assertTrue(track.contains("""end="10">OK!</span>"""))
        assertTrue(track.contains("""end="11">MiXeD Case</span>"""))
        assertEquals(2, Regex("ttm:role=\"x-bg\"").findAll(track).count())

        val blankSungUnit = JSONObject("""
            {"lang":"ja-Latn","items":[{"id":"G1","readings":["to","","te","e ","cra","zy"]}]}
        """.trimIndent())
        val diagnostics = mutableListOf<String>()
        assertNull(prepared.withResponse(blankSungUnit, onInvalid = { diagnostics += it }))
        assertEquals(listOf("blank_reading=G1[1]"), diagnostics)
    }

    @Test
    fun localVoicesKeepTheirIdsAndClocksWhenOnlyForeignBackingNeedsReadings() {
        val source = """
            <tt xmlns:itunes="http://music.apple.com/lyric-ttml-internal" itunes:timing="Word" xml:lang="zh-Hans">
            <body><div>
              <p itunes:key="v" begin="0" end="4"><span begin="0" end="1">你</span><span begin="1" end="2">好</span><span role="x-bg" xml:lang="ja"><span begin="2" end="3">春</span></span></p>
              <p itunes:key="a" begin="4" end="5"><span begin="4" end="5">café &amp; tea</span></p>
              <p itunes:key="b" begin="5" end="6"><span begin="5" end="6">123</span></p>
              <p itunes:key="c" begin="6" end="7"><span begin="6" end="7">…</span></p>
            </div></body></tt>
        """.trimIndent()
        val policy = ChineseLyricsPronunciation.transliterationPolicy(source)
        assertEquals(TransliterationPolicy.FILTERED, policy)
        val doc = checkNotNull(LlmTransliterationDocument.prepare(source, policy = policy))
        val request = JSONObject(doc.prompt(null, null).substringAfter("### INPUT\n")).getJSONArray("items")
        assertEquals(1, request.length())
        assertEquals("G2", request.getJSONObject(0).getString("id"))
        assertEquals("ja", request.getJSONObject(0).getString("language_hint"))
        assertTrue(doc.isWithinInputBounds(1, 1, 1))
        val result = checkNotNull(doc.withResponse(JSONObject("""{"lang":"ja","items":[{"id":"G2","readings":["haru"]}]}""")))
        val track = result.substringAfter("<transliteration ").substringBefore("</transliteration>")
        assertTrue(track.contains("end=\"1\">\u200B</span>"))
        assertTrue(track.contains("end=\"3\">haru</span>"))
        assertTrue(track.contains("end=\"5\">café &amp; tea</span>"))
        assertTrue(track.contains("end=\"6\">123</span>"))
        assertTrue(track.contains("end=\"7\">\u200B</span>"))
        assertFalse(ChineseLyricsPronunciation.shouldHide(result))
        assertEquals(result, LlmLyricsTrackComposer.compose(source, null, result))
    }

    @Test
    fun mixedCantoneseDecisionCannotDropJapaneseOrRestoreMandarin() {
        val source = """
            <tt xmlns:itunes="http://music.apple.com/lyric-ttml-internal" itunes:timing="Line" xml:lang="zh">
            <body><div>
              <p itunes:key="a" begin="0" end="1">我愛你</p>
              <p itunes:key="b" begin="1" end="2">Hello</p>
              <p itunes:key="c" begin="2" end="3">春の風</p>
            </div></body></tt>
        """.trimIndent()
        val policy = ChineseLyricsPronunciation.transliterationPolicy(source)
        assertEquals(TransliterationPolicy.FILTERED_CANTONESE, policy)
        val doc = checkNotNull(LlmTransliterationDocument.prepare(source, policy = policy))
        val prompt = doc.prompt(null, null)
        val items = JSONObject(prompt.substringAfter("### INPUT\n")).getJSONArray("items")
        assertEquals(2, items.length())
        assertTrue(items.getJSONObject(0).getBoolean("cantonese_only"))
        assertEquals("G3", items.getJSONObject(1).getString("id"))
        assertFalse(prompt.contains("AMLL"))
        val foreign = """{"id":"G3","readings":["haru no kaze"]}"""
        val japanese = checkNotNull(doc.withResponse(JSONObject("""{"lang":"ja","items":[$foreign]}""")))
        assertFalse(ChineseLyricsPronunciation.shouldHide(japanese))
        assertTrue(japanese.contains("haru no kaze"))
        assertTrue(japanese.contains("end=\"1\">\u200B</span>"))
        val both = checkNotNull(doc.withResponse(JSONObject(
            """{"lang":"yue","items":[{"id":"G1","readings":["ngo oi nei"]},$foreign]}""",
        )))
        assertTrue(both.contains("ngo oi nei"))
        assertFalse(ChineseLyricsPronunciation.shouldHide(both))
        assertNull(doc.withResponse(JSONObject("""{"lang":"yue","items":[$foreign]}""")))
        assertNull(doc.withResponse(JSONObject("""{"skip":true}""")))
    }

    @Test
    fun latinAndNeutralTextNeedsNoRequestEvenWithNonLatinRoot() {
        val text = """<tt itunes:timing="Line" xml:lang="ja"><body><p begin="0" end="1">été</p><p begin="1" end="2">123…</p></body></tt>"""
        val doc = checkNotNull(LlmTransliterationDocument.prepare(text))
        assertTrue(doc.isLatinOnly)
        assertFalse(doc.hasRequests)
        assertFalse(doc.isWithinInputBounds(10, 10, 10))
        val numbers = checkNotNull(LlmTransliterationDocument.prepare(text.replace("été", "…")))
        assertFalse(numbers.hasRequests)
        assertFalse(numbers.isLatinOnly)
    }

    @Test
    fun `word timing replaces whole line tracks and inline readings without rewriting the lyric spans`() {
        val inlineMain = """<span ttm:role="x-roman" begin="1" end="4">old inline main</span>"""
        val inlineBackground = """<span ttm:role="x-roman">old inline backing</span>"""
        val inlineTranslation = """<span ttm:role="x-translation">existing inline translation</span>"""
        val withInline = original
            .replace("絶</span>", "絶</span>  $inlineMain\n    ")
            .replace("お</span>", "お</span>  $inlineBackground $inlineTranslation")
        val flat = """<text for="verse">old main<span ttm:role="x-bg">old backing</span></text>"""
        val lineSpans = """<text for="verse"><span begin="1" end="4">old main</span><span ttm:role="x-bg"><span begin="3" end="4">old backing</span></span></text>""" +
            """<text for="outro"><span begin="4" end="5">old short line</span></text>"""
        val withPlaceholder = lineSpans.replace("old main</span>", """old main</span><span begin="4" end="4">&#8203;</span>""")
        val standalone = withHeadTrack(original, flat).replace("<transliterations>", "").replace("</transliterations>", "")
        val withOldPronunciation = listOf(
            withHeadTrack(original, flat), withHeadTrack(original, lineSpans), withInline,
            withHeadTrack(withInline, flat), withHeadTrack(original, withPlaceholder), standalone,
        )
        val parser = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder()
        for (source in withOldPronunciation) {
            assertFalse(LlmTransliterationDocument.hasPronunciation(source))
            val prepared = checkNotNull(LlmTransliterationDocument.prepare(source))
            assertNull(prepared.withResponse(JSONObject()))
            assertEquals(source, LlmLyricsTrackComposer.compose(source, null, null))

            val output = checkNotNull(prepared.withResponse(answer()))
            assertTrue(TtmlInputPolicy.isAcceptable(output))
            assertTrue(LlmTransliterationDocument.hasPronunciation(output))
            assertEquals(output, LlmLyricsTrackComposer.compose(source, null, output))
            assertFalse(output.contains("old "))
            val xml = parser.parse(InputSource(StringReader(output)))
            assertEquals(1, xml.getElementsByTagNameNS("http://music.apple.com/lyric-ttml-internal", "transliteration").length)
            assertEquals(
                source.substringAfter("<body>").replace(inlineMain, "").replace(inlineBackground, ""),
                output.substringAfter("<body>"),
            )
            assertTrue(output.contains("end=\"1.500\">zet</span>"))
            assertTrue(output.contains("end=\"4.000\">o</span>"))
            if (source.contains(existingTranslation)) assertTrue(output.contains(existingTranslation))
        }
    }

    @Test
    fun `word readings can be partial and a whole line span can be a real single unit`() {
        val split = """<span begin="1" end="1.5">zet</span><span begin="1.5" end="2">tai</span>"""
        val single = """<text for="outro"><span begin="00:04" end="5s">kyou</span></text>"""
        val oneWordLines = original.lines().filterNot { it.contains("itunes:key=\"verse\"") }.joinToString("\n")
        val withPunctuation = oneWordLines.replace("end=\"5.000\" xml:lang", "end=\"5.100\" xml:lang")
            .replace("今日</span>", """今日</span><span begin="5" end="5.1">、</span>""")
        val punctuationTrack = single.replace("</text>", """<span begin="5" end="5.1">&#8203;</span></text>""")
        val legacyReading = original.replace("今日</span>", "今日</span><span ttm:role=\"x-roman\"><span begin=\"4\" end=\"5\">kyou</span></span>")
        val twoBackingWords = original.replace("end=\"4.000\">お</span>", """end="3.500">お</span><span begin="3.500" end="4.000">や</span>""")
        val backingTrack = """<text for="verse">zettai<span ttm:role="x-bg"><span begin="3.2" end="3.5">o</span><span begin="3.5" end="4">ya</span></span></text>"""
        for (source in listOf(
            withHeadTrack(original, """<text for="verse">$split<span ttm:role="x-bg">old backing</span></text><text for="outro">kyou</text>"""),
            withHeadTrack(oneWordLines, single),
            withHeadTrack(withPunctuation, punctuationTrack),
            withHeadTrack(twoBackingWords, backingTrack),
            legacyReading,
        )) {
            assertTrue(LlmTransliterationDocument.hasPronunciation(source))
            assertNull(LlmTransliterationDocument.prepare(source))
        }
    }

    @Test
    fun `line timing keeps line readings but still treats blank readings as absent`() {
        val line = original.replace("timing=\"Word\"", "timing=\"Line\"")
        val reading = """<text for="verse">zettai</text>"""
        for (source in listOf(withHeadTrack(line, reading), line.replace("今日</span>", "今日</span><span ttm:role=\"x-roman\">kyou</span>"))) {
            assertTrue(LlmTransliterationDocument.hasPronunciation(source))
            assertNull(LlmTransliterationDocument.prepare(source))
        }
        for (source in listOf(line, original)) {
            val blank = withHeadTrack(source, """<text for="verse"> &#8203; <span begin="1" end="4"> </span></text>""")
            assertFalse(LlmTransliterationDocument.hasPronunciation(blank))
            assertNotNull(LlmTransliterationDocument.prepare(blank))
        }
        val lineDocument = checkNotNull(LlmTransliterationDocument.prepare(line))
        val response = answer(verse = listOf("zettai Don't go"))
        val generated = checkNotNull(lineDocument.withResponse(response))
        assertTrue(generated.contains("""begin="1.000" end="4.000">zettai Don't go</span>"""))
        assertTrue(generated.contains("""begin="3.000" end="4.000">o</span>"""))
        assertEquals(generated, LlmLyricsTrackComposer.compose(line, null, generated))
    }

    @Test
    fun `credit lines are excluded from LLM transliteration translation and latin-only detection`() {
        val withCredits = """
            <tt xmlns:itunes="http://music.apple.com/lyric-ttml-internal" itunes:timing="Word" xml:lang="ja">
              <body><div>
                <p itunes:key="L1" begin="0.000" end="1.000"><span begin="0.000" end="0.500">作词：</span><span begin="0.500" end="1.000">甲</span></p>
                <p itunes:key="L2" begin="1.000" end="2.000"><span begin="1.000" end="1.500">作曲：</span><span begin="1.500" end="2.000">乙</span></p>
                <p itunes:key="L3" begin="2.000" end="3.000"><span begin="2.000" end="3.000">今日</span></p>
                <p itunes:key="L4" begin="4.000" end="5.000"><span begin="4.000" end="4.500">混音：</span><span begin="4.500" end="5.000">soundhub studio</span></p>
                <p itunes:key="L5" begin="5.000" end="6.000"><span begin="5.000" end="5.500">母带：</span><span begin="5.500" end="6.000">ok master studio</span></p>
              </div></body>
            </tt>
        """.trimIndent()
        val transDoc = checkNotNull(LlmLyricsDocument.prepare(withCredits))
        assertEquals(setOf("L3"), transDoc.translationLines.keys)
        val translated = checkNotNull(transDoc.withTranslations(mapOf("L3" to LlmLyricsLine("今天"))))
        assertTrue(translated.contains("""for="L3">今天</text>"""))

        val romaDoc = checkNotNull(LlmTransliterationDocument.prepare(withCredits))
        val prompt = romaDoc.prompt("Song", "Artist")
        assertTrue(prompt.contains("今日"))
        assertFalse(prompt.contains("作词") || prompt.contains("混音") || prompt.contains("母带"))
        val romaAnswer = JSONObject("""{"lang":"ja-Latn","items":[{"id":"G3","readings":["kyou"]}]}""")
        val romaTtml = checkNotNull(romaDoc.withResponse(romaAnswer))
        assertTrue(LlmTransliterationDocument.hasPronunciation(romaTtml))
        assertTrue(romaTtml.contains("""for="L3">"""))
        assertFalse(romaTtml.contains("""for="L1">""") || romaTtml.contains("""for="L4">"""))
        val combined = checkNotNull(LlmLyricsTrackComposer.compose(withCredits, translated, romaTtml))
        assertTrue(combined.contains("""for="L3">今天</text>"""))
        assertTrue(combined.contains("""<span xmlns="http://www.w3.org/ns/ttml" begin="2.000" end="3.000">kyou</span>"""))

        val englishWithChineseCredits = """
            <tt xmlns:itunes="http://music.apple.com/lyric-ttml-internal" itunes:timing="Word" xml:lang="en">
              <body><div>
                <p itunes:key="L1" begin="0.000" end="2.000"><span begin="0.000" end="2.000">Hello world</span></p>
                <p itunes:key="L2" begin="3.000" end="4.000"><span begin="3.000" end="4.000">混音：张三</span></p>
                <p itunes:key="L3" begin="4.000" end="5.000"><span begin="4.000" end="5.000">母带：李四</span></p>
              </div></body>
            </tt>
        """.trimIndent()
        assertTrue(checkNotNull(LlmTransliterationDocument.prepare(englishWithChineseCredits)).isLatinOnly)
    }

    private val existingTranslation = """<translations><translation xml:lang="en"><text for="verse">existing translation</text></translation></translations>"""

    private fun withHeadTrack(source: String, texts: String): String = source.replace(
        "<body>",
        """<head><metadata><iTunesMetadata xmlns="http://music.apple.com/lyric-ttml-internal">$existingTranslation<transliterations><transliteration xml:lang="ja-Latn">$texts</transliteration></transliterations></iTunesMetadata></metadata></head><body>""",
    )

    private fun answer(
        language: String = "ja-Latn",
        verse: List<String> = listOf("zet", "tai", "\u200B", "Don't go"),
        background: String = "o",
    ): JSONObject = JSONObject()
        .put("lang", language)
        .put(
            "items",
            JSONArray()
                .put(JSONObject().put("id", "G1").put("readings", JSONArray(verse)))
                .put(JSONObject().put("id", "G2").put("readings", JSONArray().put(background)))
                .put(JSONObject().put("id", "G3").put("readings", JSONArray().put("kyou"))),
        )
}
