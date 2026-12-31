package dev.amenhancer.module.hook

import dev.amenhancer.host.applemusic.AppleMusicHostProfiles
import dev.amenhancer.module.CurrentSongDetails
import dev.amenhancer.module.lyrics.source.PlatformSong
import dev.amenhancer.module.model.LyricsTextMatch
import io.github.zennmn.lyrickt.LyricLine
import io.github.zennmn.lyrickt.LyricSong
import io.github.zennmn.lyrickt.LyricVoice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricsComponentPresentationTest {
    private enum class Layout { LYRICS, TRANSLITERATION, PRONUNCIATION, UNKNOWN }

    private val details = CurrentSongDetails(42L, "Day", "Singer", corrected = LyricsTextMatch("晴天", "歌手甲"))
    private val names = introCreditNames(details, null)

    private fun song(vararg lines: String) = LyricSong(lines = lines.mapIndexed { index, text ->
        LyricLine(index * 1000L, (index + 1) * 1000L, LyricVoice(text))
    })

    @Test fun introCreditsKeepTheFirstVocalClockAndItsAnnotations() {
        for (intro in listOf(listOf("《晴天》 - 歌手甲"), listOf("Day", "Singer"), emptyList())) {
            val original = song(*(intro + listOf("作 词 : 甲", "作曲：乙", "编曲：丙", "晴天", "词：正文里的一句")).toTypedArray())
            val shown = original.withoutIntroCredits(names)
            assertEquals(listOf("晴天", "词：正文里的一句"), shown.lines.map { it.main.text })
            assertSame(original.lines[intro.size + 3], shown.lines.first())
            assertEquals(intro.size + 5, original.lines.size)
        }
    }

    @Test fun neverDropsTheTitleAloneOrTrimsThroughAVocal() {
        for (original in listOf(
            song("晴天", "第一句"), song("晴天 - 歌手甲", "第一句"),
            song("第一句", "作词：甲", "第二句"), song("作曲的时候", "第一句"),
            song("作词：甲", "作曲：乙"),
        )) assertSame(original, original.withoutIntroCredits(names))
    }

    @Test fun manualVersionUsesItsOwnTitleAlongsideBothAppleNames() {
        val match = PlatformSong("21", "晴天 (现场)", "乙", "音乐会", 180_000)
        val matchedNames = introCreditNames(details, match)
        val original = song("晴天 (现场) - 乙", "作词：甲", "第一句")
        assertSame(original, original.withoutIntroCredits(names))
        assertSame(original.lines.last(), original.withoutIntroCredits(matchedNames).lines.single())
        assertTrue(matchedNames.containsAll(names))
    }

    @Test fun cachedTitleBeforeMetadataNeedsTwoCreditsAndKeepsVocalAnnotations() {
        val unknown = introCreditNames(CurrentSongDetails(42L), null)
        val ambiguous = song("甲 - 乙", "词：署名", "第一句")
        assertSame(ambiguous, ambiguous.withoutIntroCredits(unknown))
        val raw = song("甲 - 乙", "词：署名", "曲：署名", "第一句")
        val vocal = LyricLine(17638, 18100, LyricVoice("第一句", translation = "First"))
        val intro = LyricLine(0, 500, LyricVoice("甲 - 乙", pronunciation = "intro"))
        val annotated = raw.copy(lines = listOf(intro) + raw.lines.slice(1..2) + vocal)
        val shown = annotated.withoutIntroCredits(unknown)
        assertSame(vocal, shown.lines.single())
        assertTrue(shown.annotations().translation)
        assertFalse(shown.annotations().pronunciation)
    }

    @Test
    fun `promotes only recognized layouts and available pronunciation`() {
        val available = LyricsComponentPresentation.Annotations(translation = true, pronunciation = true)
        assertTrue(available.pronunciationAsPrimary(Layout.TRANSLITERATION))
        assertTrue(available.pronunciationAsPrimary(Layout.PRONUNCIATION))
        assertFalse(available.pronunciationAsPrimary(Layout.LYRICS))
        assertFalse(available.pronunciationAsPrimary(Layout.UNKNOWN))
        assertFalse(available.pronunciationAsPrimary(null))

        val filtered = available.withPronunciationPolicy(hideChinese = true, chinese = true)
        assertEquals(available, available.withPronunciationPolicy(hideChinese = true, chinese = false))
        assertFalse(filtered.pronunciationAsPrimary(Layout.TRANSLITERATION))
        assertFalse(filtered.pronunciationAsPrimary(Layout.PRONUNCIATION))
        assertTrue(filtered.translation)
    }

    @Test
    fun `standalone annotations require only the two preference setters`() {
        for (profile in AppleMusicHostProfiles.all.filter { it.supportsPlayer }) {
            val presentation = profile.document.getJSONObject("lyricsComponentPresentation")
            val methods = presentation.getJSONObject("methods")
            assertEquals(setOf("setTranslationPreference", "setPronunciationPreference"),
                methods.keys().asSequence().toSet())
            for (name in methods.keys()) {
                val setter = methods.getJSONObject(name)
                assertTrue(setter.getBoolean("static"))
                assertEquals("void", setter.getString("returns"))
                assertEquals("boolean", setter.getJSONArray("parameters").getString(0))
            }
            assertFalse(presentation.has("pronunciationLayout"))
            assertFalse(presentation.has("fields"))
        }
    }
}
