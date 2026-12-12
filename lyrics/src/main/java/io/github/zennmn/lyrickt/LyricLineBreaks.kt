package io.github.zennmn.lyrickt

import android.icu.text.BreakIterator
import android.util.Log
import android.util.LruCache
import com.google.budoux.Parser
import java.util.Locale

internal enum class LyricFlow(val balance: Double, val phrasePenalty: Double, val spaceBonus: Double) {
    MAIN(1.0, .42, .24),
    TRANSLATION(.48, .65, .26),
    READING(.65, .28, .50),
}

// Catch inside lazy so a missing model does not retry for every line.
internal fun lyricModel(name: String, load: () -> Parser): Lazy<Parser?> = lazy {
    try {
        load()
    } catch (error: RuntimeException) {
        Log.w("LyricKt", "Cannot load $name. Using ICU.", error)
        null
    } catch (error: LinkageError) {
        Log.w("LyricKt", "Cannot link $name. Using ICU.", error)
        null
    }
}

internal object PhraseModels {
    private val simplified by lyricModel("simplified") { Parser.loadDefaultSimplifiedChineseParser() }
    private val traditional by lyricModel("traditional") { Parser.loadDefaultTraditionalChineseParser() }
    private val japanese by lyricModel("japanese") { Parser.loadDefaultJapaneseParser() }
    private val thai by lyricModel("thai") { Parser.loadDefaultThaiParser() }

    private fun family(point: Int) = when (Character.UnicodeScript.of(point)) {
        Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA -> 1
        Character.UnicodeScript.THAI -> 2
        else -> 0
    }

    fun interiors(text: String): BooleanArray {
        val inside = BooleanArray(text.length + 1)
        var start = 0
        while (start < text.length) {
            val point = text.codePointAt(start)
            val kind = family(point)
            var end = start + Character.charCount(point)
            if (kind != 0) {
                while (end < text.length && family(text.codePointAt(end)) == kind) {
                    end += Character.charCount(text.codePointAt(end))
                }
                val run = text.substring(start, end)
                val breaks = when {
                    kind == 2 -> thai?.parseBoundaries(run)
                    run.any { it in '\u3040'..'\u30ff' || it in '\uff66'..'\uff9f' } ->
                        japanese?.parseBoundaries(run)
                    else -> {
                        val other = traditional?.parseBoundaries(run)
                        simplified?.parseBoundaries(run)?.filter { other == null || other.binarySearch(it) >= 0 }
                            ?.toIntArray() ?: other
                    }
                }
                if (breaks != null) {
                    inside.fill(true, start + 1, end)
                    for (offset in breaks) inside[start + offset] = false
                }
            }
            start = end
        }
        return inside
    }
}

/** Cached offsets are always in source UTF-16, independent of font, width and display spacing. */
internal class LyricWordBreaks private constructor(private val text: String, useModels: Boolean) {
    companion object {
        private val cache = object : LruCache<String, LyricWordBreaks>(64 * 1024) {
            override fun sizeOf(key: String, value: LyricWordBreaks) = key.length + 32
        }

        fun of(text: String): LyricWordBreaks =
            cache.get(text) ?: LyricWordBreaks(text, true).also { cache.put(text, it) }

        // Layout must never initialize or wait for a model, including cache misses.
        fun forLayout(text: String): LyricWordBreaks =
            cache.get(text) ?: LyricWordBreaks(text, false)

        fun prepare(song: LyricSong, checkActive: () -> Unit = {}): Map<String, LyricWordBreaks> {
            val result = mutableMapOf<String, LyricWordBreaks>()
            fun add(text: String) {
                if (text.isBlank()) return
                result.getOrPut(text) { of(text) }
                if ('\n' in text) text.lineSequence().forEach { if (it.isNotBlank()) add(it) }
            }
            fun voice(voice: LyricVoice) {
                add(voice.text)
                add(voice.translation)
                add(voice.pronunciation)
                if (voice.tokens.isEmpty()) return
                add(voice.tokens.asText())
                if (voice.tokens.any { it.pronunciation.isNotBlank() }) {
                    add(primaryReadingTokens(voice.tokens).asText())
                    add(timedReadingTokens(voice.tokens).asText())
                }
                // Single graphemes never have internal break candidates.
                for (token in voice.tokens) {
                    if (token.ruby.isNotEmpty()) add(token.ruby.joinToString("") { it.text })
                    if (token.text.length > 1) add(token.text.trim())
                    if (token.pronunciation.length > 1) add(token.pronunciation.trim())
                }
            }
            for (line in song.lines) {
                checkActive()
                voice(line.main)
                voice(line.background)
            }
            return result
        }
    }

    private fun boundaries(iterator: BreakIterator): BooleanArray {
        val flags = BooleanArray(text.length + 1)
        iterator.setText(text)
        var i = iterator.first()
        while (i != BreakIterator.DONE) {
            flags[i] = true
            i = iterator.next()
        }
        return flags
    }

    private val characters = boundaries(BreakIterator.getCharacterInstance(Locale.ROOT))
    private val lines = boundaries(BreakIterator.getLineInstance(Locale.ROOT))
    private val words = boundaries(BreakIterator.getWordInstance(Locale.ROOT))
    private val insidePhrase = if (!useModels) BooleanArray(text.length + 1) else try {
        PhraseModels.interiors(text)
    } catch (_: RuntimeException) {
        BooleanArray(text.length + 1)
    } catch (_: LinkageError) {
        BooleanArray(text.length + 1)
    }

    private fun natural(offset: Int) = characters[offset] && lines[offset]

    fun plainEnds(tooWide: (Int, Int) -> Boolean): IntArray {
        val ends = ArrayList<Int>()
        var start = 0
        for (end in 1..text.length) {
            if (!natural(end)) continue
            if (end > start + 1 && tooWide(start, end)) {
                for (i in start + 1 until end) if (characters[i]) ends += i
            }
            ends += end
            start = end
        }
        return ends.toIntArray()
    }

    private fun score(offset: Int, flow: LyricFlow): Double {
        if (offset == text.length) return 0.0
        if (!natural(offset)) return 2.0
        var i = offset
        while (i > 0 && text[i - 1].isWhitespace()) i--
        val mark = text.getOrNull(i - 1) ?: return 0.0
        val punctuation = if (flow == LyricFlow.TRANSLATION) 1.4 else 1.0
        return when {
            mark in ".!?。！？…" -> -.60 * punctuation
            mark in ",;:，、；：" -> -.36 * punctuation
            i < offset -> -flow.spaceBonus
            !words[offset] -> flow.phrasePenalty + .35
            insidePhrase[offset] -> flow.phrasePenalty
            else -> 0.0
        }
    }

    fun plan(
        ends: IntArray, widths: FloatArray, gaps: FloatArray, available: Float,
        flow: LyricFlow, phrases: Set<String>, seams: BooleanArray = BooleanArray(ends.size) { true },
        hard: IntArray? = null, bodyLines: IntArray? = null,
    ): List<Int> {
        if (ends.isEmpty()) return emptyList()
        val allowed = BooleanArray(ends.size) { seams[it] && natural(ends[it]) }
        val locked = BooleanArray(ends.size)
        val prefix = DoubleArray(ends.size + 1)
        for (i in ends.indices) prefix[i + 1] = prefix[i] + widths[i] + gaps[i]
        fun fits(first: Int, last: Int) = prefix[last + 1] - prefix[first] - gaps[last] <= available
        // A match can start or end inside a timed word. Include every inseparable
        // column (and any earlier lock touching it) before accepting the match.
        fun indivisible(i: Int) = (hard?.get(i) ?: 0) == 0 &&
            (locked[i] || !seams[i] || !characters[ends[i]])
        val candidates = phrases.filter { it.isNotEmpty() }.sortedByDescending { it.length }
        var cursor = 0
        while (candidates.isNotEmpty() && cursor < text.length) {
            var next = cursor + 1
            for (phrase in candidates) {
                if (!text.startsWith(phrase, cursor)) continue
                val limit = cursor + phrase.length
                var first = ends.binarySearch(cursor).let { if (it >= 0) it + 1 else -it - 1 }
                var last = ends.binarySearch(limit).let { if (it >= 0) it else -it - 1 }
                if (last <= first) continue
                while (first > 0 && indivisible(first - 1)) first--
                while (last < ends.lastIndex && indivisible(last)) last++
                if (!fits(first, last)) continue
                locked.fill(true, first, last)
                allowed.fill(false, first, last)
                next = limit
                break
            }
            cursor = next
        }
        // Only overlong unbreakable runs can use emergency grapheme seams.
        var first = 0
        for (i in ends.indices) {
            if (!allowed[i] && (hard?.get(i) ?: 0) == 0 && i != ends.lastIndex) continue
            if (!fits(first, i)) {
                for (j in first until i) {
                    if (!locked[j] && seams[j] && characters[ends[j]]) allowed[j] = true
                }
            }
            first = i + 1
        }
        allowed[ends.lastIndex] = true
        return balanceLyricRows(widths, gaps, allowed, available, hard, bodyLines, flow.balance) {
            DoubleArray(ends.size) { score(ends[it], flow) }
        }
    }
}

/** Returns exclusive row ends in logical order, including the final unit. */
internal fun balanceLyricRows(
    widths: FloatArray,
    trailingGaps: FloatArray,
    canBreakAfter: BooleanArray,
    available: Float,
    hardBreaksAfter: IntArray? = null,
    bodyLines: IntArray? = null,
    balance: Double = 1.0,
    breakWeights: () -> DoubleArray,
): List<Int> {
    val count = widths.size
    if (count == 0) return emptyList()
    val fullWidth = widths.sum() + trailingGaps.sum() - trailingGaps.last()
    if (fullWidth <= available && hardBreaksAfter == null) {
        return listOf(count)
    }

    val weights = breakWeights()
    val widthSquared = available.toDouble() * available
    val costs = DoubleArray(count + 1) { Double.POSITIVE_INFINITY }
    val rows = IntArray(count + 1) { Int.MAX_VALUE }
    rows[count] = 0
    val next = IntArray(count)
    costs[count] = 0.0
    for (start in count - 1 downTo 0) {
        if (start > 0 && !canBreakAfter[start - 1] && (hardBreaksAfter?.get(start - 1) ?: 0) == 0) continue
        var height = 1
        var width = 0.0
        var reachedBreak = false
        for (i in start until count) {
            if (bodyLines != null) height = maxOf(height, bodyLines[i])
            width += widths[i]
            if (i > start) width += trailingGaps[i - 1]
            val hardBreak = (hardBreaksAfter?.get(i) ?: 0) > 0
            if (i < count - 1 && !canBreakAfter[i] && !hardBreak) continue
            // An indivisible unit wider than the viewport gets its own line.
            if (width > available && reachedBreak) break
            reachedBreak = true
            val end = i + 1
            val slack = available - width
            val overflowCost = if (slack < 0.0) 1_000.0 else 1.0
            val breakCost = if (end < count && !hardBreak) weights[i] * widthSquared else 0.0
            // Count physical body lines first. A wide timed cell can occupy several bands.
            val lines = height + rows[end]
            val orphan = if ((end == count || hardBreak) && start > 0 && width < available * .22 &&
                (hardBreaksAfter?.get(start - 1) ?: 0) == 0) widthSquared * .45 else 0.0
            val candidate = slack * slack * overflowCost * balance + breakCost + orphan + costs[end]
            if (lines < rows[start] || lines == rows[start] && candidate < costs[start]) {
                rows[start] = lines
                costs[start] = candidate
                next[start] = end
            }
            if (hardBreak) break
        }
    }
    return buildList {
        var start = 0
        while (start < count) {
            start = next[start]
            add(start)
        }
    }
}
