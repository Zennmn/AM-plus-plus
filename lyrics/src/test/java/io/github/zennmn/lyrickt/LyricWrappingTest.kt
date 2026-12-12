package io.github.zennmn.lyrickt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LyricWrappingTest {
    @Test
    fun aProtectedSuffixCannotLockTwoRowsOfTimedColumnsTogether() {
        val rules = LyricWordBreaks.of("AB C")
        val rows = rules.plan(intArrayOf(1, 3, 4), floatArrayOf(2f, 2f, 2f),
            floatArrayOf(0f, 1f, 0f), 5f, LyricFlow.MAIN, setOf("B C"),
            booleanArrayOf(false, true, true))
        assertEquals(listOf(2, 3), rows)
    }

    @Test
    fun shorterMatchingPhraseSurvivesWhenTheLongestDoesNotFit() {
        val rules = LyricWordBreaks.of("aa bb cc dd")
        val rows = rules.plan(intArrayOf(3, 6, 9, 11), FloatArray(4) { 2f },
            floatArrayOf(1f, 1f, 1f, 0f), 8f, LyricFlow.MAIN, setOf("aa bb cc dd", "aa bb cc"))
        assertEquals(listOf(3, 4), rows)
    }

    @Test
    fun missingModelIsAttemptedOnlyOnce() {
        var loads = 0
        val model by lyricModel("missing") {
            loads++
            throw IllegalArgumentException("missing resource")
        }
        repeat(3) { assertEquals(null, model) }
        assertEquals(1, loads)
    }

    @Test
    fun workerPreparesTimedMainReadingTranslationAndBacking() {
        val voice = LyricVoice(tokens = listOf(
            LyricToken(1, 10, "春", pronunciation = "chun"),
            LyricToken(10, 20, "天", pronunciation = "tian"),
        ), translation = "spring\nseason")
        val song = LyricSong(lines = listOf(LyricLine(1, 20, voice, LyricVoice(text = "和声"))))
        val prepared = java.util.concurrent.FutureTask { NativeLyricsView.prepareSong(song) }
        Thread(prepared).start()
        val breaks = checkNotNull(prepared.get().breaks)
        for (text in listOf("春天", "chun tian", "chuntian", "spring", "season", "和声")) {
            assertTrue(text, breaks.containsKey(text))
            assertSame(breaks[text], LyricWordBreaks.forLayout(text))
        }
    }

    @Test
    fun mixedRunsUseTheirOwnModels() {
        val zh = "我想和你一起去看美丽的风景"
        val ja = "今日はいい天気ですね"
        val mixed = PhraseModels.interiors("$zh English $ja")
        assertTrue(PhraseModels.interiors(zh).contentEquals(mixed.copyOfRange(0, zh.length + 1)))
        assertTrue(PhraseModels.interiors(ja).contentEquals(mixed.copyOfRange(mixed.size - ja.length - 1, mixed.size)))
    }

    @Test
    fun timedSeamsCanSplitAnOversizedWordButNotACombiningCluster() {
        val rules = LyricWordBreaks.of("e\u0301abc")
        val ends = intArrayOf(1, 2, 3, 4, 5)
        val plan = rules.plan(ends, FloatArray(5) { 1f }, FloatArray(5), 2f, LyricFlow.MAIN, emptySet())
        assertEquals(2, plan.first())
        assertEquals(3, plan.size)
        assertEquals(5, plan.last())
    }

    @Test
    fun modelsMarkPhraseInteriorsWithoutCrossingLanguageRuns() {
        for (sample in listOf("我想和你一起去看美丽的风景", "這是一個美麗的世界", "今日はいい天気ですね", "ภาษาไทยเป็นภาษาที่สวยงาม")) {
            val flags = PhraseModels.interiors("abc $sample 123")
            assertTrue(sample, flags.any { it })
            assertFalse(flags[4])
            assertFalse(flags[4 + sample.length])
        }
    }

    @Test
    fun emergencyBreaksKeepGraphemesAndSupplementaryCharactersWhole() {
        for (cluster in listOf("👩‍🚀", "e\u0301", "🇨🇳", "𠀀")) {
            val ends = LyricWordBreaks.of(cluster + cluster).plainEnds { _, _ -> true }
            assertEquals(cluster, listOf(cluster.length, cluster.length * 2), ends.toList())
        }
    }

    @Test
    fun lineRulesProtectPunctuationSpacesAndNumbers() {
        for (sample in listOf("你，", "（我", "3.14", "a\u00a0b", "can't")) {
            assertEquals(sample, listOf(sample.length),
                LyricWordBreaks.of(sample).plainEnds { _, _ -> false }.toList())
        }
    }

    @Test
    fun protectedPhraseReflowsWithoutChangingCachedOffsets() {
        val text = "aa bb cc dd"
        val rules = LyricWordBreaks.of(text)
        val ends = rules.plainEnds { _, _ -> false }
        fun plan(width: Float, phrases: Set<String>) = rules.plan(
            ends, FloatArray(4) { 2f }, floatArrayOf(1f, 1f, 1f, 0f), width, LyricFlow.MAIN, phrases,
        )
        assertEquals(listOf(2, 4), plan(8f, emptySet()))
        assertEquals(listOf(3, 4), plan(8f, setOf("aa bb cc")))
        assertEquals(listOf(2, 4), plan(5f, setOf("aa bb cc")))
        assertSame(rules, LyricWordBreaks.of(text))
        assertEquals(listOf(2, 4), plan(8f, emptySet()))
    }

    @Test
    fun punctuationCannotBuyAnExtraRow() {
        assertEquals(listOf(2, 4), balanceLyricRows(
            FloatArray(4) { 3f }, FloatArray(4), BooleanArray(4) { true }, 6f,
        ) { doubleArrayOf(-2.0, .4, -2.0, 0.0) })
    }

    @Test
    fun multiBandCellsShareARowWhenThatSavesBodyLines() {
        assertEquals(listOf(1, 3), balanceLyricRows(
            FloatArray(3) { 3f }, FloatArray(3), BooleanArray(3) { true }, 6f,
            bodyLines = intArrayOf(1, 2, 2),
        ) { doubleArrayOf(0.0, -1.0, 0.0) })
    }

    @Test
    fun translationFavorsThePauseMoreThanMainLyrics() {
        val rules = LyricWordBreaks.of("a, b c d")
        val ends = rules.plainEnds { _, _ -> false }
        fun plan(flow: LyricFlow) = rules.plan(
            ends, floatArrayOf(1f, 4f, 2f, 2f), FloatArray(4), 8f, flow, emptySet(),
        )
        assertEquals(listOf(2, 4), plan(LyricFlow.MAIN))
        assertEquals(listOf(1, 4), plan(LyricFlow.TRANSLATION))
    }
}
