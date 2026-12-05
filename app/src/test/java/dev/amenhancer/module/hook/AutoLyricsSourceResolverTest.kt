package dev.amenhancer.module.hook

import dev.amenhancer.module.lyrics.source.AutoLyricsSourceResolver
import dev.amenhancer.module.lyrics.source.AutoLyricsSource
import dev.amenhancer.module.model.CustomLyricsSources
import dev.amenhancer.module.model.ModuleSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AutoLyricsSourceResolverTest {
    @Test
    fun `resolver follows the default order for remote sources`() {
        val calls = mutableListOf<String>()
        val resolver = AutoLyricsSourceResolver(
            listOf(
                AutoLyricsSource(CustomLyricsSources.AMLL) {
                    calls += CustomLyricsSources.AMLL
                    WORD_TTML
                },
                AutoLyricsSource(CustomLyricsSources.LUNABEAT) {
                    calls += CustomLyricsSources.LUNABEAT
                    LINE_TTML
                },
                AutoLyricsSource(CustomLyricsSources.AM_LYRICS) {
                    calls += CustomLyricsSources.AM_LYRICS
                    LINE_TTML
                },
            ),
        )

        assertEquals(
            AutoLyricsCandidate(CustomLyricsSources.AMLL, WORD_TTML),
            resolver.fetch(42L, ModuleSettings().automaticLyricsSourceOrder),
        )
        assertEquals(
            listOf(CustomLyricsSources.AM_LYRICS, CustomLyricsSources.AMLL),
            calls,
        )
    }

    @Test
    fun `resolver fails open for invalid ids`() {
        var called = false
        val resolver = AutoLyricsSourceResolver(
            listOf(AutoLyricsSource("source") {
                called = true
                WORD_TTML
            }),
        )

        assertNull(resolver.fetch(0L))
        assertEquals(false, called)
    }

    private companion object {
        const val WORD_TTML =
            "<tt xmlns:itunes=\"urn\" itunes:timing=\"Word\"><body>" +
                "<p><span begin=\"0s\" end=\"1s\">hello</span></p>" +
                "</body></tt>"
        const val LINE_TTML =
            "<tt xmlns:itunes=\"urn\" itunes:timing=\"Line\"><body>" +
                "<p>hello</p></body></tt>"
    }
}
