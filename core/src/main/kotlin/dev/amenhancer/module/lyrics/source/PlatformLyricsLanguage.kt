package dev.amenhancer.module.lyrics.source

import dev.amenhancer.module.lyrics.LyricsCreditLine
import dev.amenhancer.module.lyrics.LyricsCreditLines
import dev.amenhancer.module.lyrics.TtmlScanner
import java.lang.Character.UnicodeScript

/** Shared by QQ Music, NetEase and AMLL. Only vocal text participates in the vote. */
internal object PlatformLyricsLanguage {
    private val adLibs = setOf("baby", "yeah", "oh", "ooh", "ah", "uh", "hey", "woah", "whoa")

    private fun continuesLatinWord(cp: Int): Boolean =
        cp == '\''.code || cp == '’'.code || Character.getType(cp) == Character.NON_SPACING_MARK.toInt() ||
            UnicodeScript.of(cp) == UnicodeScript.LATIN

    fun fromTtml(ttml: String): String? {
        val body = TtmlScanner.element(ttml, "body", 0) ?: return null
        val vocals = TtmlScanner.lines(ttml, body, requireTiming = false) ?: return null
        val lines = mutableListOf<String>()
        for (vocal in vocals) {
            if (!vocal.background) lines += vocal.text
            else if (lines.last().isBlank()) lines[lines.lastIndex] = vocal.text
        }
        return primary(lines)
    }

    fun primary(lines: List<String>): String {
        val range = LyricsCreditLines.vocalRange(lines.map { LyricsCreditLine(it) })
        val votes = range.mapNotNull { line(lines[it]) }
        if (votes.isEmpty()) return if (range.any { lines[it].any(Char::isLetter) }) "en" else "und"
        val counts = votes.groupingBy { it }.eachCount()
        if (counts.getOrDefault("zh", 0) * 100 >= votes.size * 60) return "zh"
        return counts.filterKeys { it != "zh" }.maxBy { it.value }.key
    }

    /** Count Han characters and Latin words, keeping contractions in one word. */
    fun line(text: String, skipAdLibs: Boolean = true): String? {
        var han = 0
        var kana = 0
        var hangul = 0
        var latin = 0
        var other = 0
        var hasLatinLyric = !skipAdLibs
        var index = 0
        while (index < text.length) {
            val start = index
            val cp = text.codePointAt(index)
            index += Character.charCount(cp)
            if (!Character.isLetter(cp)) continue
            when (UnicodeScript.of(cp)) {
                UnicodeScript.HAN -> han++
                UnicodeScript.HIRAGANA, UnicodeScript.KATAKANA -> kana++
                UnicodeScript.HANGUL -> hangul++
                UnicodeScript.LATIN -> {
                    while (index < text.length) {
                        val next = text.codePointAt(index)
                        if (!continuesLatinWord(next)) break
                        index += Character.charCount(next)
                    }
                    latin++
                    if (!hasLatinLyric) {
                        hasLatinLyric = text.substring(start, index).trimEnd('\'', '’').lowercase() !in adLibs
                    }
                }
                else -> other++
            }
        }
        if (!hasLatinLyric) latin = 0
        val cjk = han + kana + hangul
        return when {
            cjk > 0 && cjk >= latin + other -> when {
                // Kanji and Hanja can share a line with kana or Hangul. A stray
                // syllable in a long Chinese sentence should not flip that line.
                kana > 0 && kana >= hangul && kana * 3 >= han -> "ja"
                hangul > 0 && hangul * 3 >= han -> "ko"
                else -> "zh"
            }
            latin > 0 && latin >= other -> "en"
            other > 0 -> "und"
            else -> null
        }
    }
}
