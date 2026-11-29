package io.github.kid141252010.fantastic.lyrics

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TtmlLyricsParserTest {
    @Test
    fun parsesOriginalTimingVoicesAndIdentity() = runBlocking {
        val song = TtmlLyricsParser.parse(FIXTURE, "en-Latn")

        assertEquals("Word", song.timing)
        assertEquals(12_000L, song.duration)
        assertEquals("en", song.language)
        assertEquals(listOf("Writer"), song.credits)
        assertEquals(LyricAgent("person", "Singer"), song.agents["singer1"])
        assertEquals(1, song.lines.size)

        val line = song.lines.single()
        assertEquals(1_000L, line.begin)
        assertEquals(3_200L, line.end)
        assertEquals(1_000L, line.paragraphBegin)
        assertEquals(3_200L, line.paragraphEnd)
        assertEquals("verse:0", line.key)
        assertEquals("singer1", line.agent)
        assertEquals("singer1", line.main.agent)
        assertEquals("Hello", line.main.text)
        assertEquals(listOf("Hel", "lo"), line.main.tokens.map { it.text })
        assertEquals(listOf(1_000L, 1_600L), line.main.tokens.map { it.begin })
        assertEquals("你好", line.main.translation)
        assertEquals("He-lo", line.main.pronunciation)
        assertEquals("ooh", line.background.text)
        assertEquals("singer2", line.background.agent)
        assertEquals(2_100L, line.background.begin)
        assertEquals(3_201L, line.background.end)
        assertEquals(2_200L, line.background.tokens.single().begin)
        assertEquals(3_200L, line.background.tokens.single().end)
    }

    @Test
    fun oldModelShapeGainsDefaultsAndIdentityFieldsRemainAvailable() {
        val old = LyricSong(timing = "Line", duration = 1000, lines = emptyList())
        assertEquals("", old.language)
        assertEquals(emptyMap<String, LyricAgent>(), old.agents)

        val line = LyricLine(
            begin = 0,
            end = 1000,
            main = LyricVoice("line"),
            key = "verse:0",
            agent = "singer1",
        )
        assertEquals("verse:0", line.key)
        assertEquals("singer1", line.agent)
        assertNull(line.duetRightAligned)
    }

    private companion object {
        val FIXTURE = """
            <?xml version="1.0" encoding="UTF-8"?>
            <tt xmlns="http://www.w3.org/ns/ttml"
                xmlns:ttm="http://www.w3.org/ns/ttml#metadata"
                xmlns:am="http://music.apple.com/lyric-ttml-internal"
                xml:lang="en" am:timing="Word">
              <head>
                <ttm:agent xml:id="singer1" type="person"><ttm:name>Singer</ttm:name></ttm:agent>
                <metadata><iTunesMetadata>
                  <translations><translation xml:lang="zh-Hans"><text for="verse:0">你好</text></translation></translations>
                  <transliterations><transliteration xml:lang="en-Latn"><text for="verse:0">He-lo</text></transliteration></transliterations>
                  <songwriters><songwriter>Writer</songwriter></songwriters>
                </iTunesMetadata></metadata>
              </head>
              <body dur="12"><div begin="1" end="3.2" am:songPart="Verse">
                <p begin="1" end="3.2" am:key="verse:0" ttm:agent="singer1"><span begin="1" end="1.6">Hel</span><span begin="1.6" end="2.2">lo</span><span ttm:role="x-bg" ttm:agent="singer2" begin="2.1" end="3.201"><span begin="2.2" end="3.2">ooh</span></span></p>
              </div></body>
            </tt>
        """.trimIndent()
    }
}
