package dev.amenhancer.module.hook

import java.util.TreeSet

/** The native document supplies group identities and word times. This clock supplies presentation state. */
internal class AmllLyricGroupTimeline(groups: List<Group>) {
    data class Group(val lineId: Int, val begin: Long, val end: Long)
    data class Highlight(val lines: Set<Int>, val focus: Int)

    private val bounds = optimize(groups)
    private val lastEnd = bounds.maxOfOrNull(Group::end) ?: -1L
    private val interludes = buildList {
        var coveredUntil = 0L
        for (group in bounds) {
            if (group.begin - coveredUntil >= INTERLUDE) add(coveredUntil until group.begin)
            coveredUntil = maxOf(coveredUntil, group.end)
        }
    }
    private val playing = TreeSet<Int>()
    private var cursor = 0
    var lastTime = -1L
        private set
    private var interludeCursor = 0
    var highlight: Highlight? = null
        private set

    fun advance(time: Long) {
        if (lastTime < 0L || time < lastTime) {
            locate(time)
            return
        }
        lastTime = time
        if (time >= lastEnd || inInterlude(time)) {
            playing.clear()
            highlight = null
            while (cursor < bounds.size && bounds[cursor].begin <= time) cursor++
            return
        }

        playing.removeAll { bounds[it].end <= time }
        var entered = false
        while (cursor < bounds.size && bounds[cursor].begin <= time) {
            if (bounds[cursor].end > time && playing.add(cursor)) entered = true
            cursor++
        }
        if (entered) publish(playing)
    }

    fun restart() {
        lastTime = -1L
        highlight = null
    }

    fun seek(time: Long, retainLingering: Boolean) {
        locate(time)
        if (!retainLingering && playing.isEmpty()) highlight = null
    }

    fun nextOrLastLine(): Int? = (bounds.getOrNull(cursor) ?: bounds.lastOrNull())?.lineId

    fun untilNextChange(time: Long): Long? {
        if (time >= lastEnd) return null
        val interlude = interludes.getOrNull(interludeCursor)
        val gapStart = interlude?.first?.takeIf { it > time } ?: Long.MAX_VALUE
        val nextStart = bounds.getOrNull(cursor)?.begin ?: Long.MAX_VALUE
        return minOf(gapStart, nextStart, lastEnd) - time
    }

    private fun locate(time: Long) {
        lastTime = time
        playing.clear()
        highlight = null
        cursor = bounds.indexOfFirst { it.begin > time }.let { if (it < 0) bounds.size else it }
        interludeCursor = 0
        if (time >= lastEnd || inInterlude(time)) return
        val anchor = (cursor - 1 downTo 0).firstOrNull { bounds[it].end > bounds[it].begin } ?: return
        val threshold = bounds[anchor].begin
        val visible = ArrayList<Int>()
        for (index in 0..anchor) {
            val group = bounds[index]
            if (group.end <= threshold) continue
            visible.add(index)
            if (group.end > time) playing.add(index)
        }
        publish(visible)
    }

    private fun inInterlude(time: Long): Boolean {
        while (interludeCursor < interludes.size && time > interludes[interludeCursor].last) interludeCursor++
        return interludes.getOrNull(interludeCursor)?.contains(time) == true
    }

    private fun publish(visible: Collection<Int>) {
        val ids = visible.mapTo(LinkedHashSet()) { bounds[it].lineId }
        highlight = ids.firstOrNull()?.let { Highlight(ids, it) }
    }

    private companion object {
        const val INTERLUDE = 7_000L

        fun optimize(source: List<Group>): List<Group> {
            val groups = source.sortedBy(Group::begin).toMutableList()
            for (i in groups.indices) {
                val group = groups[i]
                for (j in i + 1 until groups.size) {
                    val next = groups[j]
                    val overlap = group.end - next.begin
                    if (overlap <= 0) break
                    val intentional = overlap >= 500L || overlap > 100L && overlap * 10L > next.end - next.begin
                    if (intentional) continue
                    groups[i] = group.copy(end = next.begin)
                    break
                }
            }

            var previous: Group? = null
            var unionBegin = 0L
            var unionEnd = 0L
            for (i in groups.indices) {
                val group = groups[i]
                val overlap = (previous?.end ?: 0L) - group.begin
                val advance = if (previous == null || overlap <= 0L) 600L
                    else if (overlap < 400L) overlap * 7L / 10L else 400L
                val earliest = if (previous == null || overlap <= 0L) unionEnd else previous.begin
                val begin = minOf(group.begin, maxOf(earliest, group.begin - advance))
                groups[i] = group.copy(begin = begin)
                if (previous != null && group.begin < unionEnd && group.end > unionBegin) {
                    unionBegin = minOf(unionBegin, group.begin)
                    unionEnd = maxOf(unionEnd, group.end)
                } else {
                    unionBegin = group.begin
                    unionEnd = group.end
                }
                previous = groups[i]
            }
            return groups
        }
    }
}
