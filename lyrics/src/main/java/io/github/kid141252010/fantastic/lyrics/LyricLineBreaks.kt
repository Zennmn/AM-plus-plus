package io.github.kid141252010.fantastic.lyrics

/** Chooses the fewest rows, then the most balanced widths among the valid line breaks. */
internal fun balanceLyricRows(
    widths: FloatArray,
    trailingGaps: FloatArray,
    canBreakAfter: BooleanArray,
    available: Float,
): List<Int> {
    val count = widths.size
    val rows = IntArray(count + 1) { Int.MAX_VALUE }
    val cost = DoubleArray(count + 1)
    val next = IntArray(count)
    rows[count] = 0
    for (start in count - 1 downTo 0) {
        if (start > 0 && !canBreakAfter[start - 1]) continue
        var width = 0f
        var reachedBreak = false
        for (i in start until count) {
            width += widths[i]
            if (i > start) width += trailingGaps[i - 1]
            if (width > available && reachedBreak) break
            if (i != count - 1 && !canBreakAfter[i]) continue
            reachedBreak = true
            val end = i + 1
            if (rows[end] == Int.MAX_VALUE) continue
            val rowCount = 1 + rows[end]
            val slack = (available - width).toDouble()
            val candidate = cost[end] + slack * slack
            if (rowCount < rows[start] || rowCount == rows[start] && candidate < cost[start]) {
                rows[start] = rowCount
                cost[start] = candidate
                next[start] = end
            }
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
