package dev.amenhancer.module.hook

import dev.amenhancer.host.applemusic.AppleMusicHostProfiles
import dev.amenhancer.module.CurrentSongDetails
import dev.amenhancer.module.lyrics.source.PlatformSong
import dev.amenhancer.module.model.LyricsTextMatch
import io.github.zennmn.lyrickt.LyricLine
import io.github.zennmn.lyrickt.LyricSong
import io.github.zennmn.lyrickt.LyricToken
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
            val shown = original.withoutCreditLines(names)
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
        )) assertSame(original, original.withoutCreditLines(names))
    }

    @Test fun manualVersionUsesItsOwnTitleAlongsideBothAppleNames() {
        val match = PlatformSong("21", "晴天 (现场)", "乙", "音乐会", 180_000)
        val matchedNames = introCreditNames(details, match)
        val original = song("晴天 (现场) - 乙", "作词：甲", "第一句")
        assertSame(original, original.withoutCreditLines(names))
        assertSame(original.lines.last(), original.withoutCreditLines(matchedNames).lines.single())
        assertTrue(matchedNames.containsAll(names))
    }

    @Test fun cachedTitleBeforeMetadataNeedsTwoCreditsAndKeepsVocalAnnotations() {
        val unknown = introCreditNames(CurrentSongDetails(42L), null)
        val ambiguous = song("甲 - 乙", "词：署名", "第一句")
        assertSame(ambiguous, ambiguous.withoutCreditLines(unknown))
        val raw = song("甲 - 乙", "词：署名", "曲：署名", "第一句")
        val vocal = LyricLine(17638, 18100, LyricVoice("第一句", translation = "First"))
        val intro = LyricLine(0, 500, LyricVoice("甲 - 乙", pronunciation = "intro"))
        val annotated = raw.copy(lines = listOf(intro) + raw.lines.slice(1..2) + vocal)
        val shown = annotated.withoutCreditLines(unknown)
        assertSame(vocal, shown.lines.single())
        assertTrue(shown.annotations().translation)
        assertFalse(shown.annotations().pronunciation)
        val labelled = song("歌名：晴天", "歌手：歌手甲", "作词：甲", "作曲：乙", "第一句")
        val cached = labelled.withoutCreditLines(unknown)
        assertSame(labelled.lines.last(), cached.lines.single())
        assertEquals(cached, labelled.withoutCreditLines(names))
    }

    @Test fun recognizesContinuousMultilingualCreditsAtBothEnds() {
        val blocks = listOf(
            listOf("作词 甲", "作曲 乙"),
            listOf("制作人：甲", "编写：乙", "企划：丙", "发行公司：丁"),
            listOf("词 甲", "曲 乙"),
            listOf("作词 Lyricist：甲", "曲 Music：乙", "编曲 Arrangement：丙"),
            listOf("词 Lyrics by：甲", "作曲 Composer：乙", "制作人 Producer：丙"),
            listOf("音乐总监：甲", "和声编写：乙", "配唱制作人：丙", "人声编辑：丁", "后期：戊"),
            listOf("音頻編輯：甲", "母帶後期處理工程師：乙", "Guitar 吉他：丙", "和聲設計：丁"),
            listOf("吉他：甲", "貝斯：乙", "錄音師：丙", "制作统筹：丁"),
            listOf("【作詞】甲", "[作曲]乙", "和声：丙", "混音 / 母帶：丁"),
            listOf("Lyrics by A", "Music by B", "Mixed by C"),
            listOf("Lyrics & Music by A", "Guitar: B", "Mastered by C"),
            listOf("Prod. by A", "Acoustic Guitar: B", "Backing Vocals: C", "Mixed by D"),
            listOf("作詞・作曲：甲", "編曲　乙", "ギター：丙"),
            listOf("作詞者：甲", "録音・ミックス：乙", "ボーカル：丙", "音楽プロデューサー：丁"),
            listOf("작사：甲", "보컬：乙", "믹싱：丙", "마스터링：丁"),
            listOf("작사 甲", "작곡 乙", "편곡：丙"),
        )
        for (block in blocks) {
            val original = song(*(block + listOf("正文", "晴天") + block).toTypedArray())
            val shown = original.withoutCreditLines(names)
            assertEquals(block.toString(), listOf("正文", "晴天"), shown.lines.map { it.main.text })
            assertSame(original.lines[block.size], shown.lines.first())
            assertSame(original.lines[block.size + 1], shown.lines.last())
        }
    }

    @Test fun distinguishesAnExplicitOpeningCreditFromAnAmbiguousEnding() {
        for (label in listOf("作詞・作曲：甲", "作詞・作曲　甲", "词/曲：甲", "作词/作曲/编曲：甲",
            "Lyrics by A", "制作统筹：乙", "录音师：甲")) {
            val original = song(label, "正文", label)
            assertEquals(listOf("正文", label), original.withoutCreditLines(names).lines.map { it.main.text })
        }
        for (text in listOf("和声：我听见了", "歌手：我", "吉他：独奏", "曲：还没停", "作曲 的时候",
            "Music by the sea", "Written by the wind", "作词：", "作曲：？", "作词：甲\n正文")) {
            val original = song(text, "正文", text)
            assertSame(text, original, original.withoutCreditLines(names))
        }
    }

    @Test fun neverSearchesPastTheVocalsOrConsumesTheirCues() {
        val original = song("作词：甲", "作曲：乙", "和声：我听见了", "第一句", "作词：甲",
            "作曲：乙", "第二句", "和声：我也听见了", "混音：甲", "母带：乙")
        assertEquals(original.lines.subList(2, 8), original.withoutCreditLines(names).lines)
        for (song in listOf(
            song("晴天", "晴天", "作词：甲", "正文"),
            song("正文", "吉他：甲", "吉他：乙"),
            song("正文", "吉他：独奏", "钢琴：伴奏"),
            song("正文", "Music by the sea", "Written by the wind"),
            song("正文", "作词：甲", "不是署名", "混音：乙"),
            song("作词：甲", "", "作曲：乙"),
            song("作词：甲", "   "),
        )) assertSame(song, song.withoutCreditLines(names))
    }

    @Test fun looseLabelsCannotExtendAConfirmedBlockIntoOrdinaryLyrics() {
        for (text in listOf("作曲 的时候", "Music by the sea.", "演唱：我听见了", "和声：我听见了", "歌词写完了",
            "吉他：独奏", "Drums: in my head", "词：正文里的一句", "吉他 在唱歌", "编写：丙")) {
            val raw = song("作词：甲", "作曲：乙", text, "正文", text, "混音：丙", "母带：丁")
            assertEquals(text, raw.lines.subList(2, 5), raw.withoutCreditLines(names).lines)
            val outside = song(text, "作词：甲", "正文", "作曲：乙", text)
            assertSame(text, outside, outside.withoutCreditLines(names))
        }
        val named = song("歌名：晴天", "歌手：歌手甲", "作词：甲", "作曲：乙", "演唱：歌手甲", "正文")
        assertSame(named.lines.last(), named.withoutCreditLines(names).lines.single())
    }

    @Test fun preservesBackgroundsAndIndividuallyTimedVocalsEvenNextToCredits() {
        val words = listOf(LyricToken(1000, 1400, "Music by "), LyricToken(1400, 2000, "the sea"))
        for (vocal in listOf(
            LyricLine(1000, 2000, LyricVoice("作词：甲"), LyricVoice("和声")),
            LyricLine(1000, 2000, LyricVoice("Music by the sea", words, "译文", "读音")),
        )) {
            val song = song("作词：甲", "作曲：乙", "临时", "混音：丙", "母带：丁")
            val original = song.copy(lines = song.lines.take(2) + vocal + song.lines.takeLast(2))
            assertSame(vocal, original.withoutCreditLines(names).lines.single())
        }
    }

    @Test fun stripsWordTimedBilingualStudioAndInstrumentOutroCredits() {
        val outro = listOf(
            "人声 Vocal Artist：甲",
            "制谱 Music Copyist：甲 / 乙",
            "和声 Backing Vocal：甲",
            "电吉他 Electric Guitar：甲 / 乙",
            "弦乐四重奏 String Quartet：甲乐团",
            "人声录音棚 Vocal Recording Studio：studio a",
            "乐器录音师 Instrumental Recording Engineer：甲@Studio B",
            "混音师 Mixing Engineer：丙",
            "母带制作 Mastering Engineer：丙",
            "出品 Produced by：厂牌A",
        )
        val vocal = LyricLine(10_000, 12_000, LyricVoice("First vocal line"))
        val timedCredits = outro.mapIndexed { index, text ->
            val start = 20_000L + index * 300L
            val split = text.indexOf('：') + 1
            val tokens = listOf(
                LyricToken(start, start + 120L, text.substring(0, split)),
                LyricToken(start + 120L, start + 260L, text.substring(split)),
            )
            LyricLine(start, start + 260L, LyricVoice(text, tokens))
        }
        val original = LyricSong(lines = listOf(vocal) + timedCredits)
        assertSame(vocal, original.withoutCreditLines(names).lines.single())
    }

    @Test fun handlesTimedIntroTitlesLowercaseStudiosAndExtendedCreditLabels() {
        fun timedLine(start: Long, text: String) = LyricLine(
            start, start + 1000L,
            LyricVoice(text, listOf(LyricToken(start, start + 400L, text.take(1)), LyricToken(start + 400L, start + 1000L, text.drop(1)))),
        )
        // Timed title header and parenthesized alias header before credits.
        val timedIntro = LyricSong(lines = listOf(
            timedLine(0, "晴天"),
            timedLine(1000, "作词：甲"),
            timedLine(2000, "作曲：乙"),
            timedLine(3000, "演唱：歌手甲"),
            timedLine(4000, "第一句歌词"),
        ))
        assertEquals(listOf("第一句歌词"), timedIntro.withoutCreditLines(names).lines.map { it.main.text })

        val aliasIntro = LyricSong(lines = listOf(
            timedLine(0, "曲名 - 歌手乙 (Alias)"),
            timedLine(1000, "词：甲"),
            timedLine(2000, "曲：甲"),
            timedLine(3000, "编曲：乙"),
            timedLine(4000, "正文第一句"),
        ))
        assertEquals(listOf("正文第一句"), aliasIntro.withoutCreditLines(names).lines.map { it.main.text })

        // A single timed sung title before an outro block must still keep the vocal and trim only the outro.
        val singleVocal = LyricSong(lines = listOf(
            timedLine(0, "晴天"),
            timedLine(5000, "混音：甲"),
            timedLine(6000, "母带：乙"),
        ))
        assertEquals(listOf("晴天"), singleVocal.withoutCreditLines(names).lines.map { it.main.text })

        // Extended labels: copyright/co-production/supervision, lowercase studios, players, Korean/Kana bilingual,
        // parenthetical bilingual labels, empty section headers, conjunctions, and platform notices.
        val blocks = listOf(
            listOf("词版权管理方：甲公司", "曲版权管理方：乙公司", "录音作品及MV版权：丙公司", "联合出品：丁/戊", "出品监制：甲 乙"),
            listOf("录音作品/MV 版权：甲公司;", "执行制作人：甲", "项目统筹：乙", "营销推广：丙"),
            listOf("吉他手：甲", "人声录制：乙", "录音：studio a", "混音：studio b", "母带：studio c"),
            listOf("企划：甲", "制作协力：乙"),
            listOf("작사 Lyrics：甲", "작곡 Music：乙", "ボーカル Vocal：丙", "ミックス Mix：丁"),
            listOf("中文填词：甲", "OP（原属词曲版权公司）：甲公司", "缩混：乙", "录音/混音/母带工作室：studio a", "营销协力：丙"),
            listOf("作词（Lyrics）：甲", "和音编写及演唱：乙", "人声&音频剪辑：丙", "小号/富鲁格号 Trumpet/Flugelhorn：丁"),
            listOf(
                "编曲 Arranger：甲",
                "演唱 Vocal：乙",
                "乐团 Orchestra：",
                "Strings：甲乐团",
                "乐器独奏 Instrument Solo：",
                "Harmonica：丙",
                "指挥 Conductor：丁",
                "录音棚 Studio：Studio A",
                "录音承办人 Recording Contractor：戊",
                "监制 Music Director：己",
                "谱务Score：庚",
                "音乐统筹 Music Coordinator：辛",
                "出品 Produced by：厂牌A",
            ),
            listOf("Produced by：A", "Special guitar performance by：B"),
            listOf("营销推广：甲", "本歌曲来自【平台A】"),
            listOf("网易云音乐特别企划“企划A”出品", "本歌曲来自〖平台A〗", "10亿现金激励，千亿流量扶持！", "合作：a@example.com"),
        )
        for (block in blocks) {
            val original = song(*(block + listOf("正文第一句") + block).toTypedArray())
            assertEquals(block.toString(), listOf("正文第一句"), original.withoutCreditLines(names).lines.map { it.main.text })
        }
        // Double-dash title line before credits, and copyright notice line at intro.
        val dashTitle = song("副标题 ——《曲名》", "作曲 Composer：甲", "编曲 Arranger：乙", "正文第一句")
        assertEquals(listOf("正文第一句"), dashTitle.withoutCreditLines(names).lines.map { it.main.text })
        val noticeIntro = song("采样曲：原曲", "本作品经过原词曲作者以及版权公司授权", "正文第一句")
        assertEquals(listOf("正文第一句"), noticeIntro.withoutCreditLines(names).lines.map { it.main.text })
        // 3-part compound space-separated role at intro is treated as delimited.
        val compound = song("作词/作曲/编曲 甲", "正文")
        assertEquals(listOf("正文"), compound.withoutCreditLines(names).lines.map { it.main.text })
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
