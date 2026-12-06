package dev.amenhancer.module.lyrics

import dev.amenhancer.module.lyrics.ChineseLyricsPronunciation.TransliterationPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChineseLyricsPronunciationTest {
    @Test
    fun `only ambiguous Chinese lyrics without readings ask for a Cantonese decision`() {
        for (tag in listOf("zh-Hans", "zh-Hans-MY", "zh-CN", "zh-SG", "cmn", "cmn-Hant-TW",
            "wuu-CN", "nan-TW", "hak-Hant", "lzh", "lzh-Hant")
        ) {
            assertEquals(tag, TransliterationPolicy.HIDDEN, policy(ttml(tag, "願你一路順風")))
        }
        for (tag in listOf(null, "ko", "zh", "zh-Hant", "zh-Hant-HK", "zh-HK", "zh-MO", "zh-TW", "zho", "chi")) {
            val source = ttml(tag, "願你一路順風")
            assertEquals(tag, TransliterationPolicy.CANTONESE_ONLY, policy(source))
            assertTrue(ChineseLyricsPronunciation.shouldHide(source))
        }
        for (tag in listOf("yue", "yue-Hant-HK", "zh-yue", "ja", "en")) {
            assertEquals(tag, TransliterationPolicy.STANDARD, policy(ttml(tag, "願你一路順風")))
        }
        assertEquals(TransliterationPolicy.STANDARD, policy(ttml("ko", "願你一路順風 한글")))
    }

    @Test
    fun `native readings take precedence and an empty track is not a reading`() {
        val original = "願你一路順風"
        assertEquals(TransliterationPolicy.HIDDEN, policy(ttml("zh-Hant", original, track("zh-Latn", "yuan4 ni3"))))
        assertEquals(TransliterationPolicy.STANDARD, policy(ttml("zh-Hant", original, track("yue-Latn", "jyun6 nei5"))))
        assertEquals(TransliterationPolicy.CANTONESE_ONLY, policy(ttml("zh-Hant", original, track("zh-Latn", "&#x200b; "))))
        val inline = """<span m:role="x-roman">yuan4 ni3</span>"""
        assertEquals(TransliterationPolicy.HIDDEN, policy(ttml("zh-Hant", original + inline)))
    }

    @Test
    fun `explicit non Cantonese Chinese languages are hidden`() {
        for (tag in listOf("zh", "zh-Hans", "zh-Hant", "zh-CN", "zh-TW", "cmn", "zho", "chi", "wuu")) {
            assertTrue(tag, ChineseLyricsPronunciation.shouldHide(ttml(tag, "願你一路順風")))
        }
    }

    @Test
    fun `missing language and AMLL placeholder use all lyric lines`() {
        for (tag in listOf(null, "ko")) {
            assertTrue(ChineseLyricsPronunciation.shouldHide(ttml(tag, "未来的每一个日子与你同行<br/>I love you")))
            assertTrue(ChineseLyricsPronunciation.shouldHide(ttml(tag, "&#x20000;月亮照亮整片天空")))
            assertFalse(ChineseLyricsPronunciation.shouldHide(ttml(tag, "漢字月光銀河星空</p><p>かな")))
            assertFalse(ChineseLyricsPronunciation.shouldHide(ttml(tag, "漢字月光銀河星空</p><p>한글")))
            assertFalse(ChineseLyricsPronunciation.shouldHide(ttml(tag, "I love you")))
        }
        assertFalse(ChineseLyricsPronunciation.shouldHide(ttml("ja", "漢字月光銀河星空")))
        assertFalse(ChineseLyricsPronunciation.shouldHide(ttml("ko-KR", "漢字月光銀河星空")))
        assertFalse(ChineseLyricsPronunciation.shouldHide(ttml("en", "中文中文中文")))
        assertFalse(ChineseLyricsPronunciation.shouldHide(ttml(null, "愛 you forever")))
    }

    @Test
    fun `root and pronunciation Cantonese tags take precedence`() {
        for (tag in listOf("yue", "yue-Hant-HK", "YUE_hk", "zh-yue")) {
            val source = ttml(tag, "風繼續吹", track("cmn-Latn", "feng1 ji4 xu4 chui1"))
            assertFalse(tag, ChineseLyricsPronunciation.shouldHide(source))
            assertEquals(source, ChineseLyricsPronunciation.strip(source))
        }
        for (tag in listOf("yue-Latn", "yue", "zh-yue", "zh-Latn-jyutping")) {
            assertFalse(tag, ChineseLyricsPronunciation.shouldHide(ttml("zh-Hant", "風繼續吹", track(tag, "fung"))))
        }
        assertFalse(ChineseLyricsPronunciation.shouldHide(ttml("ko", """風繼續吹<span m:role="x-roman" xml:lang="yue">fung</span>""")))
    }

    @Test
    fun `Jyutping detection excludes Pinyin and incidental English`() {
        for (reading in listOf(
            "ngo5 oi3 nei5",
            "<span>soeng2</span><span>hei2</span><span>nei5</span>",
            "<![CDATA[ngo oi nei]]>",
            "fung gai zuk ceoi",
            "jat1 bat6",
        )) {
            val source = ttml("ko", "我愛你想起你", track("ko-Latn", reading))
            assertFalse(reading, ChineseLyricsPronunciation.shouldHide(source))
        }
        for (reading in listOf(
            "wo3 ai4 ni3",
            "wǒ ài nǐ",
            "wo ai ni",
            "sing a song",
            "I sing6 songs",
            "an NGO",
            "nei5 hou2",
            "wo ai ni poet",
            "wo ai ni joe",
        )) {
            assertTrue(reading, ChineseLyricsPronunciation.shouldHide(ttml("zh", "我爱你", track("zh-Latn", reading))))
        }
        for (tag in listOf("zh-Latn-pinyin", "cmn-Latn")) {
            assertTrue(tag, ChineseLyricsPronunciation.shouldHide(ttml("zh", "我爱你", track(tag, "ngo5 oi3 nei5"))))
        }
    }

    @Test
    fun `stripping legacy pronunciation preserves translations timing and source text`() {
        val translatedHead = """<translations><translation xml:lang="ja"><text for="L1">ありがとう</text></translation></translations>"""
        val originalLines = """<span begin="1" end="2">我愛你</span><span m:role="x-bg">我的心</span>""" +
            """<span m:role="x-translation">I love you</span>"""
        val inlineRomanization = """<span m:role="x-roman" xml:lang="cmn-Latn"><span begin="1">wo3 ai4 ni3</span></span>"""
        val source = ttml(null, originalLines + inlineRomanization, translatedHead + track("zh-Latn", "wo3 ai4 ni3"))
        assertEquals(ttml(null, originalLines, translatedHead), ChineseLyricsPronunciation.strip(source))

        val translatedOnly = ttml(null, """I love you<span m:role="x-translation">我依然深深愛著你</span>""")
        assertFalse(ChineseLyricsPronunciation.shouldHide(translatedOnly))
        assertEquals(translatedOnly, ChineseLyricsPronunciation.strip(translatedOnly))
    }

    private fun ttml(language: String?, lyrics: String, metadata: String = ""): String {
        val lang = language?.let { " xml:lang=\"$it\"" }.orEmpty()
        return """<tt xmlns:m="http://www.w3.org/ns/ttml#metadata"$lang>""" +
            "<head><metadata><iTunesMetadata>$metadata</iTunesMetadata></metadata></head>" +
            """<body><div><p begin="1" end="2">$lyrics</p></div></body></tt>"""
    }

    private fun track(language: String, readings: String): String =
        """<transliterations><transliteration xml:lang="$language"><text for="L1">$readings</text>""" +
            "</transliteration></transliterations>"

    private fun policy(ttml: String) = ChineseLyricsPronunciation.transliterationPolicy(ttml)
}
