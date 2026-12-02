package io.github.zennmn.lyrickt

import android.icu.text.BreakIterator

/** Word boundaries in the source text, before autospace and visual reordering. */
internal class LyricWordBreaks(private val text: String) {
    private enum class Script { OTHER, CJK, LATIN }

    private val cjkWeights = DoubleArray(text.length)
    val segmentEnds: IntArray

    init {
        val iterator = BreakIterator.getWordInstance().apply { setText(text) }
        val ends = ArrayList<Int>()
        var start = iterator.first()
        var end = iterator.next()
        var previousSingleCjk = false
        while (end != BreakIterator.DONE) {
            var singleCjk = false
            if (iterator.ruleStatus >= BreakIterator.WORD_NUMBER) {
                var offset = start
                while (offset < end) {
                    val point = text.codePointAt(offset)
                    val size = Character.charCount(point)
                    if (AmllWordMotion.isAmllCjk(point)) {
                        singleCjk = offset == start && offset + size == end
                        if (start > 0) {
                            // AMLL #638 applies 0.35² beside a single-character CJK word.
                            cjkWeights[start] = if (previousSingleCjk || singleCjk) .1225 else .0225
                        }
                        break
                    }
                    offset += size
                }
            }
            previousSingleCjk = singleCjk
            ends += end
            start = end
            end = iterator.next()
        }
        segmentEnds = ends.toIntArray()
    }

    /** AMLL scores blank width together with punctuation, spaces and CJK word boundaries. */
    fun weightsAfter(offsets: IntArray): DoubleArray {
        val mixed = text.codePoints().anyMatch { script(it) == Script.LATIN } &&
            text.codePoints().anyMatch { script(it) == Script.CJK }
        var cursor = 0
        var precedingScript = Script.OTHER
        return DoubleArray(offsets.size) { index ->
            val offset = offsets[index]
            if (offset == text.length) return@DoubleArray 0.0
            val preceding = text.codePointBefore(offset)
            val space = isSpace(preceding)
            val punctuation = preceding <= Char.MAX_VALUE.code &&
                preceding.toChar() in ",.;:!?，。；：！？、）】》」』’”)[]}>~…"
            var followingScript = Script.OTHER
            if (mixed) {
                while (cursor < offset) {
                    val point = text.codePointAt(cursor)
                    val kind = script(point)
                    if (kind != Script.OTHER) precedingScript = kind
                    cursor += Character.charCount(point)
                }
                var next = offset
                while (next < text.length) {
                    val point = text.codePointAt(next)
                    if (!isSpace(point)) {
                        followingScript = script(point)
                        break
                    }
                    next += Character.charCount(point)
                }
            }
            val changesScript = precedingScript != Script.OTHER && followingScript != Script.OTHER &&
                precedingScript != followingScript
            when {
                space && changesScript || punctuation && followingScript != Script.LATIN -> -.36
                space || punctuation -> -.16
                else -> cjkWeights[offset].takeIf { it > 0.0 } ?: .25
            }
        }
    }

    private fun isSpace(point: Int): Boolean = Character.isWhitespace(point) || Character.isSpaceChar(point)

    private fun script(point: Int): Script = when {
        AmllWordMotion.isAmllCjk(point) -> Script.CJK
        Character.UnicodeScript.of(point) == Character.UnicodeScript.LATIN -> Script.LATIN
        else -> Script.OTHER
    }
}

/** Returns exclusive row ends in logical order, including the final unit. */
internal fun balanceLyricRows(
    widths: FloatArray,
    trailingGaps: FloatArray,
    canBreakAfter: BooleanArray,
    available: Float,
    hardBreaksAfter: IntArray? = null,
    breakWeights: () -> DoubleArray,
): List<Int> {
    val count = widths.size
    if (count == 0) return emptyList()
    val fullWidth = widths.sum() + trailingGaps.sum() - trailingGaps.last()
    if (fullWidth <= available) {
        if (hardBreaksAfter == null) return listOf(count)
        return buildList {
            for (i in 0 until count - 1) if (hardBreaksAfter[i] > 0) add(i + 1)
            add(count)
        }
    }

    val weights = breakWeights()
    val widthSquared = available.toDouble() * available
    val costs = DoubleArray(count + 1) { Double.POSITIVE_INFINITY }
    val next = IntArray(count)
    costs[count] = 0.0
    for (start in count - 1 downTo 0) {
        if (start > 0 && !canBreakAfter[start - 1] && (hardBreaksAfter?.get(start - 1) ?: 0) == 0) continue
        var width = 0.0
        var reachedBreak = false
        for (i in start until count) {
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
            val candidate = slack * slack * overflowCost + breakCost + costs[end]
            if (candidate < costs[start]) {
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
