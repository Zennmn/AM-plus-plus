package dev.amenhancer.module.lyrics.source

import dev.amenhancer.module.lyrics.LlmLyricsDocument
import dev.amenhancer.module.lyrics.LlmLyricsLine
import dev.amenhancer.module.model.CustomLyricsSources
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.w3c.dom.Document
import org.w3c.dom.Element

class TimedLyricsTtmlTest {
    private fun parse(
        raw: String,
        qq: Boolean = true,
        trans: String? = null,
        reading: String? = null,
        start: Long? = null,
    ): Document {
        val xml = requireNotNull(TimedLyricsTtml.convert(raw, trans, reading, qq, start))
        return DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xml.byteInputStream())
    }

    private fun Document.spans(parent: String = "p", index: Int = 0): List<String> {
        val children = (getElementsByTagName(parent).item(index) as Element).getElementsByTagName("span")
        return (0 until children.length).map {
            val span = children.item(it) as Element
            "${span.getAttribute("begin")}-${span.getAttribute("end")} ${span.textContent}"
        }
    }

    @Test fun punctuationFollowsItsWordAndDoesNotMoveTheVocalClock() {
        val doc = parse("[1000,1100]「(1000,10)甲(1010,400)，(1410,15)“(1425,0)乙(1425,400)？(1825,40)”(1865,0)」")
        assertEquals(listOf("1.010-1.410 「甲，", "1.425-1.825 “乙？”」"), doc.spans())
        val yrc = parse("[0,800]（(0,300,0)한(300,10,0)、『(310,490,0)글』）", qq = false)
        assertEquals(listOf("0.000-0.300 （한、", "0.310-0.800 『글』）"), yrc.spans())
    }

    @Test fun transfersMisplacedPunctuationButKeepsWordInternalApostrophesAndSpaces() {
        val doc = parse("[0,1000]甲(0,300)，乙『(300,300)丙』(600,400)")
        assertEquals(listOf("0.000-0.300 甲，", "0.300-0.600 乙", "0.600-1.000 『丙』"), doc.spans())
        val english = parse("[0,1000](0,300,0)Say: (300,300,0)\"don't(600,400,0) stop!\"", qq = false)
        assertEquals(listOf("0.000-0.300 Say: ", "0.300-0.600 \"don't ", "0.600-1.000 stop!\""), english.spans())
    }

    @Test fun shortBoundaryIsInclusiveAndTiesPreferPrevious() {
        for (duration in listOf(99, 100, 101)) {
            val doc = parse("[0,900]甲(0,300)乙(300,$duration)丙(${300 + duration},400)")
            val end = 300 + duration
            val expected = if (duration <= 100) listOf("0.000-0.$end 甲乙", "0.$end-0.${end + 400} 丙")
                else listOf("0.000-0.300 甲", "0.300-0.401 乙", "0.401-0.801 丙")
            assertEquals("duration=$duration", expected, doc.spans())
        }
    }

    @Test fun joinsTheCloserSideAndKeepsIndependentReadingsAndWordTiming() {
        val doc = parse("[1000,600]あ(1000,100)い(1100,500)", reading = "[1000,600]a(1000,100)i(1100,500)")
        assertEquals("Word", doc.documentElement.getAttribute("itunes:timing"))
        assertEquals(listOf("1.000-1.600 あい"), doc.spans())
        assertEquals(listOf("1.000-1.100 a", "1.100-1.600 i"), doc.spans("text"))
        val yrc = parse("[0,900](0,300,0)한(350,100,0)글(450,450,0)씨", qq = false)
        assertEquals(listOf("0.000-0.300 한", "0.350-0.900 글씨"), yrc.spans())
    }

    @Test fun qqReadingOverrunsAreClippedOnlyOnTheReadingTrack() {
        val main = "[1000,1000]朝(1000,600)庭(1600,400)"
        val reading = "[1000,1000]a(990,310)sa(1300,310)ni(1599,201)wa(1800,201)"
        val doc = parse(main, trans = reading, reading = reading)
        assertEquals(listOf("1.000-1.600 朝", "1.600-2.000 庭"), doc.spans())
        assertEquals(listOf("0.990-1.300 a", "1.300-1.610 sa", "1.599-1.800 ni", "1.800-2.001 wa"),
            doc.spans("text"))
        assertEquals(listOf("1.000-1.300 a", "1.300-1.600 sa", "1.600-1.800 ni", "1.800-2.000 wa"),
            doc.spans("text", 1))
    }

    @Test fun qqMatchesTheMergedVocalWithoutChangingItsInternalReadings() {
        val doc = parse("[1000,1000]朝(1000,500)の(1500,100)庭(1600,400)",
            reading = "[1001,1000]asa(1001,500)no(1501,100)niwa(1601,400)")
        assertEquals(listOf("1.000-1.600 朝の", "1.600-2.000 庭"), doc.spans())
        assertEquals(listOf("1.001-1.501 asa", "1.501-1.600 no", "1.601-2.000 niwa"), doc.spans("text"))
    }

    @Test fun qqFirstReadingCanStartSlightlyEarlyOnlyWhenItsWordClocksMatch() {
        val main = "[1000,1000]朝(1000,600)庭(1600,400)"
        val fitted = parse(main, trans = "[00:00.999]credit",
            reading = "[999,1000]asa(999,600)niwa(1599,400)", start = 1000)
        assertEquals(listOf("1.000-1.599 asa", "1.600-1.999 niwa"), fitted.spans("text"))
        assertFalse(fitted.documentElement.textContent.contains("credit"))
        for (reading in listOf("[999,1]credit(999,1)", "[00:00.999]credit",
            "[989,1000]credit(989,600)note(1589,400)", "[999,1000]credit(999,1000)")) {
            val doc = parse(main, reading = reading, start = 1000)
            assertEquals(0, doc.getElementsByTagName("transliteration").length)
        }
    }

    @Test fun uncertainQqClocksAndOtherSourcesRemainUntouched() {
        val main = "[1000,1000]朝(1000,600)庭(1600,400)"
        val drift = parse(main, reading = "[1001,1010]asa(1001,600)niwa(1601,410)")
        assertEquals(listOf("1.001-1.601 asa", "1.601-2.011 niwa"), drift.spans("text"))
        val tied = parse(main, reading = "[1000,1000]x(1595,10)")
        assertEquals(listOf("1.595-1.605 x"), tied.spans("text"))
        val overlap = parse("[1000,1000]朝(1000,620)庭(1600,400)", reading = "[1000,1000]a(999,601)")
        assertEquals(listOf("0.999-1.600 a"), overlap.spans("text"))
        val simultaneous = parse(main + main, reading = "[1000,1000]a(999,601)")
        assertEquals(listOf("0.999-1.600 a"), simultaneous.spans("text"))
        val yrc = parse("[1000,1000](1000,600,0)朝(1600,400,0)庭", qq = false,
            reading = "[1001,1000](1001,600,0)asa(1601,400,0)niwa")
        assertEquals(listOf("1.001-1.601 asa", "1.601-2.001 niwa"), yrc.spans("text"))
    }

    @Test fun noJoinsAcrossLinesPausesPunctuationSpacesOverlapsOrLatinText() {
        val doc = parse("[0,700]甲(0,100)乙(200,100)，(300,0)丙(300,100) (400,0)丁(400,100)戊(480,100)" +
            "[580,500]己(580,100)A(680,60)2(740,40)")
        assertEquals(listOf("0.000-0.100 甲", "0.200-0.300 乙，", "0.300-0.400 丙 ",
            "0.400-0.500 丁", "0.480-0.580 戊"), doc.spans())
        assertEquals(listOf("0.580-0.680 己", "0.680-0.740 A", "0.740-0.780 2"), doc.spans(index = 1))
    }

    @Test fun rapidRunsStayInGroups() {
        val doc = parse("[0,600]甲(0,100)乙(100,100)丙(200,100)丁(300,100)戊(400,100)己(500,100)")
        assertEquals(listOf("0.000-0.200 甲乙", "0.200-0.400 丙丁", "0.400-0.600 戊己"), doc.spans())
    }

    @Test fun shortLastCharacterJoinsPreviousAndKeepsFinalPunctuation() {
        val doc = parse("[0,500]𠮷(0,400)野(400,100)！")
        assertEquals(listOf("0.000-0.500 𠮷野！"), doc.spans())
        assertEquals(listOf("0.000-0.400 字音"), parse("[0,400]字(0,0)音(0,400)").spans())
    }

    @Test fun lyricContentEndsBeforeAnotherAttributeAndPreservesLiteralQuotes() {
        val doc = parse("""<Lyric_1 LyricContent="[00:01.00]A "B" &amp; C" LyricType="1"/>""")
        assertEquals("A \"B\" & C", doc.getElementsByTagName("p").item(0).textContent)
    }

    @Test fun preVocalAnnotationsCannotAttachToFirstLineAcrossCutoff() {
        val doc = parse("[17638,700]甲(17638,100)乙(17738,600)[18500,500]丙(18500,500)",
            trans = "[00:17.30]credit\n[00:17.638]//\n[00:18.50]next", start = 17638)
        assertFalse(doc.documentElement.textContent.contains("credit"))
        assertEquals(" ", doc.getElementsByTagName("text").item(0).textContent)
        assertEquals("next", doc.getElementsByTagName("text").item(1).textContent)
        assertEquals(listOf("17.638-18.338 甲乙"), doc.spans())
    }

    @Test fun qqCentisecondTruncatedFirstTranslationAttachesAcrossStartTsCutoff() {
        val doc = parse(
            "[23334,1200]I (23334,400)woke(23734,800)[25283,1000]A (25283,400)world(25683,600)",
            trans = "[00:00.93]以下歌词翻译由大模型提供\n[00:23.33]我随焰火醒来\n[00:25.28]静悄悄的世界",
            start = 23334,
        )
        assertEquals("我随焰火醒来", doc.getElementsByTagName("text").item(0).textContent)
        assertEquals("静悄悄的世界", doc.getElementsByTagName("text").item(1).textContent)
        assertFalse(doc.documentElement.textContent.contains("大模型"))
    }

    @Test fun foreignPlatformLyricsWithChineseCreditsKeepForeignLanguageAndAcceptLlmTranslation() {
        val raw = "[00:00.00]作词 : John Smith\n[00:01.00]作曲 : Jane Doe\n" +
            "[00:10.00]I woke up in the morning\n[00:15.00]Looking at the sky"
        val xml = requireNotNull(TimedLyricsTtml.convert(raw, qq = false))
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xml.byteInputStream())
        assertEquals("en", doc.documentElement.getAttribute("xml:lang"))
        val llm = requireNotNull(LlmLyricsDocument.prepare(xml))
        assertEquals(mapOf("L3" to LlmLyricsLine("I woke up in the morning"), "L4" to LlmLyricsLine("Looking at the sky")),
            llm.translationLines)
        val translated = requireNotNull(llm.withTranslations(mapOf(
            "L3" to LlmLyricsLine("我在清晨醒来"),
            "L4" to LlmLyricsLine("望着天空"),
        )))
        assertEquals("en", doc.documentElement.getAttribute("xml:lang"))
        assertEquals(true, translated.contains("我在清晨醒来") && translated.contains("望着天空"))

        val chineseWithEnglish = parse("[00:01.00]Baby 我喜欢你\n[00:05.00]今天天气真好", qq = false)
        assertEquals("zh", chineseWithEnglish.documentElement.getAttribute("xml:lang"))
    }

    @Test fun chineseThresholdUsesVocalLinesAndLatinWordsOnBothPlatforms() {
        val raw = "[00:01]我爱你 Beautiful\n[00:02]我还在这里\n[00:03]等你回来\n" +
            "[00:04]Can you hear me now\n[00:05]Just turn around\n[00:06]123…"
        for (qq in listOf(true, false)) {
            val xml = requireNotNull(TimedLyricsTtml.convert(raw, qq = qq))
            assertEquals("zh", parse(raw, qq).documentElement.getAttribute("xml:lang"))
            assertEquals("en", parse(raw.substringAfter('\n'), qq).documentElement.getAttribute("xml:lang"))
            assertNull(LlmLyricsDocument.prepare(xml)) // Same document from Apple Music.
            val doc = requireNotNull(LlmLyricsDocument.prepare(xml, platformLyrics = true))
            assertEquals("en", doc.sourceLanguage)
            assertEquals(mapOf("L4" to LlmLyricsLine("Can you hear me now"), "L5" to LlmLyricsLine("Just turn around")),
                doc.translationLines)
            val result = requireNotNull(doc.withTranslations(mapOf(
                "L4" to LlmLyricsLine("现在听得见我吗"), "L5" to LlmLyricsLine("回过头来"),
            )))
            assertEquals(xml.substringAfter("<body"), result.substringAfter("<body"))
            assertEquals(true, result.contains("""<text for="L1"> </text>"""))
            assertEquals(true, result.contains("""<text for="L4">现在听得见我吗</text>"""))
            assertNull(LlmLyricsDocument.prepare(result, platformLyrics = true))
        }
    }

    @Test fun adLibsAndCreditsDoNotTriggerTranslationButARealForeignLineDoes() {
        val raw = "[00:00]作词：John Smith\n[00:01]作曲：Jane Doe\n[00:02]这是一句中文\n" +
            "[00:03]你 Baby, yeah oh\n[00:04]Yeah, OH!\n[00:05]Baby"
        val xml = requireNotNull(TimedLyricsTtml.convert(raw, qq = false))
        assertNull(LlmLyricsDocument.prepare(xml, platformLyrics = true))
        for (foreign in listOf("君と歩く", "사랑해", "Stay with me")) {
            val mixed = requireNotNull(TimedLyricsTtml.convert("$raw\n[00:06]$foreign", qq = true))
            assertEquals(true, mixed.contains("""xml:lang="zh""""))
            assertEquals(mapOf("L7" to LlmLyricsLine(foreign)),
                LlmLyricsDocument.prepare(mixed, platformLyrics = true)?.translationLines)
        }
    }

    @Test fun wordTimedDuetPreservesChineseEvenWithJapaneseRoot() {
        val raw = "[1000,900]听(1000,400)风(1400,500)\n[2000,900]風(2000,400)の声(2400,500)"
        val xml = requireNotNull(TimedLyricsTtml.convert(raw, qq = true))
        assertEquals("ja", parse(raw).documentElement.getAttribute("xml:lang"))
        assertEquals(mapOf("L2" to LlmLyricsLine("風の声")),
            LlmLyricsDocument.prepare(xml, platformLyrics = true)?.translationLines)
        val withTrack = requireNotNull(TimedLyricsTtml.convert(raw, "[00:02]风声", qq = true))
        assertNull(LlmLyricsDocument.prepare(withTrack, platformLyrics = true))
    }

    @Test fun onlyPlatformCacheReadsCorrectOldGeneratedLanguageAndPronunciationTags() {
        val raw = "[00:01]谢谢你\n[00:02]在这里\n[00:03]ありがとう"
        val xml = requireNotNull(TimedLyricsTtml.convert(raw, pronunciation = "[00:01]xie xie ni", qq = true))
        val old = xml.replace("""xml:lang="zh""", """xml:lang="ja""")
        for (source in listOf(CustomLyricsSources.QQ_MUSIC, CustomLyricsSources.NETEASE)) {
            assertEquals(xml, PlatformLyricsClient.cachedTtml(source, old))
        }
        assertEquals(old, PlatformLyricsClient.cachedTtml(CustomLyricsSources.AMLL, old))
    }

    @Test fun qqReadingsKeepWordTimingAcrossZeroDurationSyllablesSmallKanaAndTinyOverlaps() {
        val zeroDur = parse(
            "[50590,638]傷(50590,405)付くよ(50995,233)",
            reading = "[50590,638]ki (50590,214)zu (50804,190)tsu (50994,200)ku (51194,0)yo (51194,33)",
        )
        assertEquals(
            listOf("50.590-50.804 ki ", "50.804-50.994 zu ", "50.995-51.194 tsu ", "51.194-51.195 ku ", "51.194-51.227 yo "),
            zeroDur.spans("text"),
        )

        val smallKana = parse(
            "[121108,466]テ(121108,112)ィ(121220,156)ス(121376,198)",
            reading = "[121108,466]ti (121108,155)su (121375,197)",
        )
        assertEquals(listOf("121.108-121.376 ティ", "121.376-121.574 ス"), smallKana.spans())
        assertEquals(listOf("121.108-121.263 ti ", "121.376-121.572 su "), smallKana.spans("text"))

        val sokuon = parse("[1000,600]っ(1000,300)て(1300,300)")
        assertEquals(listOf("1.000-1.300 っ", "1.300-1.600 て"), sokuon.spans())

        val tinyOverlap = parse(
            "[110951,521]知るう(110951,352)ち(111304,168)に(111471,1)",
            reading = "[110951,521]shi (110950,178)ru (111128,87)u (111216,87)chi (111304,167)ni (111471,1)",
        )
        assertEquals(
            listOf("110.951-111.128 shi ", "111.128-111.215 ru ", "111.216-111.303 u ", "111.304-111.471 chi ", "111.471-111.472 ni "),
            tinyOverlap.spans("text"),
        )
    }
}
