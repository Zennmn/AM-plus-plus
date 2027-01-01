package dev.amenhancer.module.lyrics.source

import dev.amenhancer.module.hook.TtmlTimingMode
import dev.amenhancer.module.lyrics.LyricsCreditLine
import dev.amenhancer.module.lyrics.LyricsCreditLines
import dev.amenhancer.module.lyrics.PlatformSongLyricsInfo
import dev.amenhancer.module.lyrics.TtmlInputPolicy
import java.lang.Character.UnicodeScript
import kotlin.math.abs

/** QRC puts clocks after each unit, YRC before it. Both use absolute milliseconds. */
internal object TimedLyricsTtml {
    private data class Word(val start: Long, val end: Long, val text: String)
    private data class Line(val start: Long, val end: Long, val text: String, val words: List<Word> = emptyList())

    private val row = Regex("""\[(\d{1,10}),(\d{1,10})]""")
    private val unit = Regex("""\((\d{1,10}),(\d{1,10})(?:,\d+)?\)""")
    private val lrc = Regex("""\[(\d{1,5}):(\d{2})(?:[.:](\d{1,3}))?]""")
    private val offset = Regex("""(?i)\[offset:([+-]?\d{1,9})]""")
    // A literal quote can occur in the lyrics. End at a tag boundary or the next attribute.
    private val content = Regex("""\bLyricContent\s*=\s*(["'])([^<]*?)\1(?=\s*(?:/?>|[\w:.-]+\s*=))""")
    private const val SHORT_CJK_MS = 100L
    private const val QQ_READING_TOLERANCE_MS = 10L
    private const val SMALL_KANA = "ぁぃぅぇぉゃゅょゎァィゥェォャュョヮヵヶ"
    private const val APPLE = "http://music.apple.com/lyric-ttml-internal"

    fun inspect(
        main: String?,
        translation: String? = null,
        qq: Boolean,
        startTs: Long? = null,
        durationMs: Long? = null,
    ): PlatformSongLyricsInfo? {
        val original = parse(main, qq, durationMs)
        if (original.isEmpty()) return null
        val cutoff = startTs?.takeIf { qq && it > 0 && original.last().start >= it } ?: 0L
        val mode = if (hasWordTiming(original, cutoff)) TtmlTimingMode.WORD else TtmlTimingMode.NON_WORD
        val hasTranslation = !translation.isNullOrBlank() &&
            align(original, parse(translation, qq, durationMs), cutoff, allowCentisecondFloor = qq).isNotEmpty()
        return PlatformSongLyricsInfo(mode, hasTranslation)
    }

    private fun hasWordTiming(lines: List<Line>, cutoff: Long): Boolean = lines.any { line ->
        if (line.start < cutoff) return@any false
        val first = line.words.firstOrNull { it.end > it.start && it.text.isNotBlank() } ?: return@any false
        line.words.any { it.start != first.start && it.end > it.start && it.text.isNotBlank() }
    }

    fun convert(
        main: String,
        translation: String? = null,
        pronunciation: String? = null,
        qq: Boolean,
        startTs: Long? = null,
        durationMs: Long? = null,
    ): String? {
        val original = parse(main, qq, durationMs)
        if (original.isEmpty()) return null
        val cutoff = startTs?.takeIf { qq && it > 0 && original.last().start >= it } ?: 0L
        // Measure source timing before compacting short words, even if a line becomes a single span.
        val wordTimed = hasWordTiming(original, cutoff)
        val lines = original.map { line ->
            val words = mergeShortCjk(mergeSmallKana(attachPunctuation(line.words)))
            if (words === line.words) line else line.copy(words = words)
        }
        // Match before trimming so a credit cannot slide to the first vocal.
        val translations = align(lines, parse(translation, qq, durationMs), cutoff, allowCentisecondFloor = qq)
        val readings = align(lines, parse(pronunciation, qq, durationMs), cutoff, qqReadings = qq && wordTimed)
        val vocals = lines.dropWhile { it.start < cutoff }
        val end = vocals.maxOf { it.end }
        val language = language(vocals)
        val xml = buildString {
            append("""<tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata" """)
            append("""xmlns:itunes="$APPLE" xml:lang="$language" itunes:timing="${if (wordTimed) "Word" else "Line"}">""")
            append("""<head><metadata><ttm:agent type="person" xml:id="v1"/>""")
            if (translations.isNotEmpty() || readings.isNotEmpty()) {
                append("""<iTunesMetadata xmlns="$APPLE">""")
                track("translation", """type="subtitle" xml:lang="zh-Hans"""", vocals, translations)
                val script = "$language-Latn"
                track("transliteration", """xml:lang="$script"""", vocals, readings)
                append("</iTunesMetadata>")
            }
            append("""</metadata></head><body dur="${clock(maxOf(end, durationMs ?: 0))}">""")
            append("""<div begin="${clock(vocals.first().start)}" end="${clock(end)}">""")
            vocals.forEachIndexed { i, line ->
                append("""<p itunes:key="L${i + 1}" ttm:agent="v1" begin="${clock(line.start)}" end="${clock(line.end)}">""")
                render(line)
                append("</p>")
            }
            append("</div></body></tt>")
        }
        return xml.takeIf(TtmlInputPolicy::isAcceptable)
    }

    private fun parse(raw: String?, qq: Boolean, duration: Long?): List<Line> {
        if (raw.isNullOrBlank()) return emptyList()
        val text = if (qq) unescape(content.find(raw)?.groupValues?.get(2) ?: raw) else raw
        val markers = row.findAll(text).take(TtmlInputPolicy.MAX_LINES + 1).toList()
        if (markers.isEmpty()) return parseLrc(text, duration)
        if (markers.size > TtmlInputPolicy.MAX_LINES) return emptyList()
        return markers.mapIndexedNotNull { index, match ->
            val start = match.groupValues[1].toLong()
            val end = start + match.groupValues[2].toLong()
            val body = text.substring(match.range.last + 1, markers.getOrNull(index + 1)?.range?.first ?: text.length)
                .substringBefore('\n').trimEnd('\r')
            val parts = unit.findAll(body).toList()
            val words = parts.mapIndexedNotNull { i, time ->
                val segment = if (qq) {
                    body.substring(parts.getOrNull(i - 1)?.range?.last?.plus(1) ?: 0, time.range.first)
                } else {
                    body.substring(time.range.last + 1, parts.getOrNull(i + 1)?.range?.first ?: body.length)
                }
                // Keep text outside the outermost clock, e.g. a closing quote after the last QRC unit.
                val part = when {
                    qq && i == parts.lastIndex -> segment + body.substring(time.range.last + 1)
                    !qq && i == 0 -> body.substring(0, time.range.first) + segment
                    else -> segment
                }
                val begin = time.groupValues[1].toLong()
                val finish = begin + time.groupValues[2].toLong()
                if (part.isEmpty()) null else Word(begin, finish, part)
            }
            val value = if (parts.isEmpty()) body else words.joinToString("") { it.text }
            val finish = maxOf(end, words.maxOfOrNull { it.end } ?: end)
            if (ignored(value) || finish <= start) null else Line(start, finish, value, words)
        }.sortedBy { it.start }
    }

    private fun parseLrc(text: String, duration: Long?): List<Line> {
        val shift = offset.find(text)?.groupValues?.get(1)?.toLong() ?: 0L
        val rows = mutableListOf<Pair<Long, String>>()
        for (raw in text.lineSequence()) {
            val line = raw.trimStart('\uFEFF', ' ', '\t')
            if (!line.startsWith('[')) continue
            val stamps = lrc.findAll(line).toList()
            val last = stamps.lastOrNull() ?: continue
            val value = line.substring(last.range.last + 1).trim()
            if (ignored(value)) continue
            for (stamp in stamps) {
                val (_, min, sec, fraction) = stamp.groupValues
                val ms = min.toLong() * 60_000 + sec.toLong() * 1000 + fraction.padEnd(3, '0').toLong()
                rows += maxOf(0L, ms + shift) to value
                if (rows.size > TtmlInputPolicy.MAX_LINES) return emptyList()
            }
        }
        rows.sortBy { it.first }
        return rows.mapIndexed { i, (start, value) ->
            val end = rows.getOrNull(i + 1)?.first ?: duration?.takeIf { it > start } ?: (start + 5_000)
            Line(start, maxOf(end, start + 1), value)
        }
    }

    private fun ignored(value: String): Boolean = when (value.trim()) {
        "", "//", "纯音乐，请欣赏", "纯音乐，请欣赏！" -> true
        else -> false
    }

    /** Attach each annotation once. Exact timestamps win over nearby LRC rows. */
    private fun align(
        lines: List<Line>,
        annotations: List<Line>,
        cutoff: Long,
        qqReadings: Boolean = false,
        allowCentisecondFloor: Boolean = false,
    ): Map<Long, Line> {
        if (annotations.isEmpty()) return emptyMap()
        val floorCutoff = if (allowCentisecondFloor && cutoff > 0) cutoff - cutoff % 10 else cutoff
        val result = mutableMapOf<Long, Line>()
        for (item in annotations) {
            val early = item.start < cutoff
            val centisecondMatch = early && allowCentisecondFloor && item.start == floorCutoff
            if (early && !centisecondMatch && (!qqReadings || cutoff - item.start > QQ_READING_TOLERANCE_MS)) continue
            val index = lines.binarySearchBy(item.start) { it.start }
            val rowIndex = if (index >= 0) index else {
                val pos = -index - 1
                (maxOf(0, pos - 1)..minOf(pos, lines.lastIndex)).minBy { abs(lines[it].start - item.start) }
            }
            val target = lines[rowIndex]
            val delta = abs(target.start - item.start)
            val previous = result[target.start]
            if (target.start < cutoff || delta > 500) continue
            if (previous != null && abs(previous.start - target.start) <= delta) continue
            val words = attachPunctuation(item.words)
            fun tied(i: Int) = i in lines.indices && abs(lines[i].start - item.start) == delta
            val fitted = if (qqReadings && !tied(rowIndex - 1) && !tied(rowIndex + 1)) {
                fitReadingBounds(target.words, words)
            } else null
            // Only a fully matched, timed first reading (or a centisecond-truncated QQ LRC translation)
            // may straddle the vocal cutoff.
            if (early && !centisecondMatch) {
                if (fitted == null || delta > QQ_READING_TOLERANCE_MS || fitted.any { it.start < cutoff }) continue
                if (abs(target.end - item.end) > QQ_READING_TOLERANCE_MS) continue
            }
            result[target.start] = item.copy(words = fitted ?: words)
        }
        return result
    }

    private fun StringBuilder.track(kind: String, attributes: String, lines: List<Line>, entries: Map<Long, Line>) {
        if (lines.none { it.start in entries }) return
        append("<${kind}s><$kind $attributes>")
        lines.forEachIndexed { i, line ->
            // Apple Music also walks these entries by position. Keep a slot for every vocal line.
            val item = entries[line.start]?.takeUnless { i > 0 && lines[i - 1].start == line.start }
            append("""<text for="L${i + 1}" begin="${clock(line.start)}" end="${clock(line.end)}">""")
            if (item == null) append(' ') else render(item)
            append("</text>")
        }
        append("</$kind></${kind}s>")
    }

    private fun Char.isSeparator(): Boolean = isWhitespace() || when (category) {
        CharCategory.START_PUNCTUATION, CharCategory.END_PUNCTUATION,
        CharCategory.INITIAL_QUOTE_PUNCTUATION, CharCategory.FINAL_QUOTE_PUNCTUATION,
        CharCategory.DASH_PUNCTUATION, CharCategory.CONNECTOR_PUNCTUATION, CharCategory.OTHER_PUNCTUATION -> true
        else -> false
    }

    // Split runs such as ，「 between the two words. Punctuation does not extend the singing clock.
    private fun attachPunctuation(words: List<Word>): List<Word> {
        if (words.none { it.text.first().isSeparator() || it.text.last().isSeparator() }) return words
        val result = ArrayList<Word>(words.size)
        val marks = StringBuilder()
        for (word in words) {
            val from = word.text.indexOfFirst { !it.isSeparator() }
            if (from < 0) {
                marks.append(word.text)
                continue
            }
            val until = word.text.indexOfLast { !it.isSeparator() } + 1
            marks.append(word.text, 0, from)
            val previous = result.lastOrNull()
            val split = if (previous == null) 0 else marks.indices.firstOrNull { i ->
                val mark = marks[i]
                val before = marks.getOrNull(i - 1) ?: previous.text.last()
                mark.category == CharCategory.START_PUNCTUATION ||
                    mark.category == CharCategory.INITIAL_QUOTE_PUNCTUATION ||
                    mark in "¿¡" || mark in "\"'" && (before.isWhitespace() || before in ":：，,")
            } ?: marks.length
            if (previous != null && split > 0) {
                result[result.lastIndex] = previous.copy(text = previous.text + marks.substring(0, split))
            }
            val text = marks.substring(split) + word.text.substring(from, until)
            result += if (text == word.text) word else word.copy(text = text)
            marks.setLength(0)
            marks.append(word.text, until, word.text.length)
        }
        if (marks.isNotEmpty() && result.isNotEmpty()) {
            val last = result.last()
            result[result.lastIndex] = last.copy(text = last.text + marks)
        }
        return result
    }

    private fun Word.isCjk(): Boolean {
        val letters = text.trim { it.isSeparator() }
        return letters.isNotEmpty() && letters.codePoints().allMatch { cp ->
            when (UnicodeScript.of(cp)) {
                UnicodeScript.HAN, UnicodeScript.HIRAGANA, UnicodeScript.KATAKANA,
                UnicodeScript.HANGUL, UnicodeScript.BOPOMOFO -> true
                else -> cp == 0x30FC || Character.getType(cp) == Character.NON_SPACING_MARK.toInt()
            }
        }
    }

    private fun Word.isSmallKana(): Boolean {
        val letters = text.trim { it.isSeparator() }
        return letters.isNotEmpty() && letters.all { it in SMALL_KANA }
    }

    private fun mergeSmallKana(words: List<Word>): List<Word> {
        if (words.size < 2 || words.none { it.isSmallKana() }) return words
        val result = ArrayList<Word>(words.size)
        for (word in words) {
            val previous = result.lastOrNull()
            val gap = if (previous != null) word.start - previous.end else -1L
            if (previous != null && word.isSmallKana() && gap in 0 until SHORT_CJK_MS &&
                !previous.text.last().isSeparator() && !word.text.first().isSeparator() &&
                previous.text.last() in '\u3040'..'\u30ff'
            ) {
                result[result.lastIndex] = Word(previous.start, maxOf(previous.end, word.end), previous.text + word.text)
            } else {
                result += word
            }
        }
        return result
    }

    private fun joinGap(left: Word, right: Word): Long? {
        val gap = right.start - left.end
        if (gap !in 0 until SHORT_CJK_MS || left.text.last().isSeparator() || right.text.first().isSeparator()) return null
        return gap.takeIf { left.isCjk() && right.isCjk() }
    }

    private fun mergeShortCjk(words: List<Word>): List<Word> {
        if (words.size < 2 || words.none { it.end - it.start <= SHORT_CJK_MS }) return words
        val result = ArrayList<Word>(words.size)
        var index = 0
        var justJoined = false
        while (index < words.size) {
            val word = words[index++]
            val short = word.end - word.start <= SHORT_CJK_MS
            val previous = result.lastOrNull()
            val next = words.getOrNull(index)
            val left = if (short && previous != null) joinGap(previous, word) else null
            val right = if (short && next != null) joinGap(word, next) else null
            // Prefer the previous word on ties, but do not collapse a whole fast phrase into one span.
            val preferLeft = left != null && (right == null || left < right || left == right && !justJoined)
            if (previous != null && preferLeft) {
                result[result.lastIndex] = Word(previous.start, word.end, previous.text + word.text)
            } else if (next != null && right != null) {
                result += Word(word.start, next.end, word.text + next.text)
                index++
            } else {
                result += word
            }
            justJoined = left != null || right != null
        }
        return result
    }

    /**
     * Clip small QRC reading overruns to the emitted vocal spans. More than half of each
     * syllable must belong to one word. Zero-duration syllables receive a 1 ms span inside
     * their host word so they stay timed instead of degrading the whole line to line-level.
     */
    private fun fitReadingBounds(vocals: List<Word>, readings: List<Word>): List<Word>? {
        if (readings.isEmpty() || vocals.isEmpty() || readings.none { it.end > it.start }) return null
        val timed = vocals.filter { it.end > it.start }
        if (timed.isEmpty() || (1 until timed.size).any {
                timed[it].start <= timed[it - 1].start ||
                    timed[it - 1].end - timed[it].start > QQ_READING_TOLERANCE_MS
            }
        ) return null
        var index = 0
        return readings.map { reading ->
            val midpoint = (reading.start + reading.end) / 2
            while (index < timed.lastIndex && timed[index].end <= midpoint) index++
            val exact = (index..timed.lastIndex).firstOrNull { timed[it].start == reading.start }
            if (exact != null) index = exact
            val word = timed[index]
            if (reading.start == reading.end) {
                if (word.start - reading.start > QQ_READING_TOLERANCE_MS ||
                    reading.start - word.end > QQ_READING_TOLERANCE_MS
                ) return null
                val start = reading.start.coerceIn(word.start, word.end - 1)
                return@map reading.copy(start = start, end = start + 1)
            }
            val start = maxOf(reading.start, word.start)
            val end = minOf(reading.end, word.end)
            if (start - reading.start > QQ_READING_TOLERANCE_MS || reading.end - end > QQ_READING_TOLERANCE_MS ||
                (end - start) * 2 <= reading.end - reading.start
            ) return null
            if (start == reading.start && end == reading.end) reading else reading.copy(start = start, end = end)
        }
    }

    private fun StringBuilder.render(line: Line) {
        if (line.words.isEmpty()) append(escape(line.text))
        for (word in line.words) {
            if (word.start == word.end) {
                append(escape(word.text))
                continue
            }
            append("""<span begin="${clock(word.start)}" end="${clock(word.end)}">""")
            append(escape(word.text)).append("</span>")
        }
    }

    private fun language(lines: List<Line>): String {
        val range = LyricsCreditLines.vocalRange(lines.map { LyricsCreditLine(it.text) })
            .takeUnless(IntRange::isEmpty) ?: lines.indices
        var han = 0
        var latin = 0
        var other = 0
        for (index in range) for (ch in lines[index].text) when {
            ch in '\u3040'..'\u30ff' -> return "ja"
            ch in '\uac00'..'\ud7af' -> return "ko"
            ch in '\u3400'..'\u9fff' -> han++
            ch in 'A'..'Z' || ch in 'a'..'z' -> latin++
            ch.isLetter() -> other++
        }
        return when {
            han > 0 && han >= latin + other -> "zh"
            latin > 0 && latin >= other -> "en"
            else -> "und"
        }
    }

    private fun clock(ms: Long) = "${ms / 1000}.${(ms % 1000).toString().padStart(3, '0')}"

    private fun escape(value: String) = value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private fun unescape(value: String) = value.replace("&#10;", "\n").replace("&#13;", "\r")
        .replace("&quot;", "\"").replace("&apos;", "'").replace("&#39;", "'")
        .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")
}
