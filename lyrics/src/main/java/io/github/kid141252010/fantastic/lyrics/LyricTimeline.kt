package io.github.kid141252010.fantastic.lyrics

import java.util.TreeSet

/**
 * Pure lyric timeline. Audio time is always the unadjusted host position; all visual entry times are
 * retained separately from the TTML word times used by the renderer.
 *
 * The controller is stateful so ordinary playback advances in O(active groups). A backward correction or
 * an explicit seek rebuilding the same state as playback across that boundary.
 */
internal class LyricTimeline private constructor(private val compiled: Compiled) {
    constructor(song: LyricSong) : this(compile(song))

    /** Starts a separate playback state using the same compiled song. */
    internal fun newCursor(): LyricTimeline = LyricTimeline(compiled)

    data class Line(
        val songIndex: Int,
        val line: LyricLine,
        val mainBegin: Long,
        val mainEnd: Long,
        val backgroundBegin: Long,
        val backgroundEnd: Long,
        val originalBegin: Long,
        val originalEnd: Long,
        val cueBegin: Long,
        val cueEnd: Long,
        val entryAt: Long,
        val activeEnd: Long,
        val sweepTailEnd: Long,
        val hasBackground: Boolean,
        val backgroundAbove: Boolean,
    )

    data class Interlude(
        val previousLineIndex: Int,
        val nextLineIndex: Int,
        val start: Long,
        val end: Long,
    )

    data class Snapshot(
        val currentTime: Long,
        val playingLineIndices: Set<Int>,
        val highlightedLineIndices: Set<Int>,
        val renderLineIndices: Set<Int>,
        val expandedBackgroundLineIndices: Set<Int>,
        val sweepTailLineIndices: Set<Int>,
        val enteredLineIndices: List<Int>,
        val leftPlayingLineIndices: List<Int>,
        val addedHighlightedLineIndices: List<Int>,
        val removedHighlightedLineIndices: List<Int>,
        val scrollToIndex: Int,
        val latestHighlightedIndex: Int?,
        val activeInterlude: Interlude?,
        val isFocusOnInterlude: Boolean,
        val isEndOfSong: Boolean,
        val isTimeJumped: Boolean,
        val hasChanged: Boolean,
    )

    private data class DraftLine(
        val line: Line,
        var entryAt: Long = line.originalBegin,
        var activeEnd: Long = line.originalEnd,
    ) {
        val songIndex: Int get() = line.songIndex
        val originalBegin: Long get() = line.originalBegin
        val originalEnd: Long get() = line.originalEnd
    }

    private class Compiled(
        val lines: List<Line>,
        val playbackLines: List<Line>,
        val interludes: List<Interlude>,
    ) {
        val maxEnd = lines.maxOfOrNull { it.originalEnd } ?: 0L
        val firstSongIndex = playbackLines.firstOrNull()?.songIndex ?: 0
        val lastSongIndex = playbackLines.lastOrNull()?.songIndex ?: 0
        val orderBySongIndex = IntArray(lines.size).apply {
            playbackLines.forEachIndexed { order, line -> this[line.songIndex] = order }
        }
        val activeEnds = IntervalEnds(playbackLines, Line::activeEnd)
        val tailLines = lines.filter { it.sweepTailEnd > it.activeEnd }.sortedBy(Line::activeEnd)
        val tailEnds = IntervalEnds(tailLines, Line::sweepTailEnd)
        val anchorsBefore = IntArray(playbackLines.size + 1).apply {
            var anchor = -1
            this[0] = anchor
            for ((position, line) in playbackLines.withIndex()) {
                if (line.activeEnd > line.entryAt) anchor = position
                this[position + 1] = anchor
            }
        }
    }

    /** Reports entries in a prefix whose end is past the query time. */
    private class IntervalEnds(lines: List<Line>, endOf: (Line) -> Long) {
        private val leafCount: Int
        private val maxEnds: LongArray

        init {
            var capacity = 1
            while (capacity < lines.size) capacity *= 2
            leafCount = capacity
            maxEnds = LongArray(leafCount * 2) { Long.MIN_VALUE }
            for ((position, line) in lines.withIndex()) maxEnds[leafCount + position] = endOf(line)
            for (node in leafCount - 1 downTo 1) {
                maxEnds[node] = maxOf(maxEnds[node * 2], maxEnds[node * 2 + 1])
            }
        }

        // Visits matches from the latest entry to the earliest.
        fun forEachBefore(limit: Int, after: Long, accept: (Int) -> Unit) {
            visit(1, 0, leafCount, limit, after, accept)
        }

        private fun visit(node: Int, start: Int, end: Int, limit: Int, after: Long, accept: (Int) -> Unit) {
            if (start >= limit || maxEnds[node] <= after) return
            if (end - start == 1) {
                accept(start)
                return
            }
            val middle = (start + end) ushr 1
            visit(node * 2 + 1, middle, end, limit, after, accept)
            visit(node * 2, start, middle, limit, after, accept)
        }
    }

    val lines: List<Line> get() = compiled.lines
    val interludes: List<Interlude> get() = compiled.interludes
    private val playbackLines: List<Line> get() = compiled.playbackLines
    private val maxEnd: Long get() = compiled.maxEnd
    private val firstSongIndex: Int get() = compiled.firstSongIndex
    private val lastSongIndex: Int get() = compiled.lastSongIndex

    private val playing = TreeSet<Int>()
    private val highlighted = TreeSet<Int>()
    private val previousPlaying = TreeSet<Int>()
    private val previousHighlighted = TreeSet<Int>()
    private val previousTails = TreeSet<Int>()
    private val activeTails = TreeSet<Int>()
    private var playbackCursor = 0
    private var interludeCursor = 0
    private var currentTime = Long.MIN_VALUE
    private var currentInterlude: Interlude? = null
    private var scrollLineIndex = firstSongIndex
    private var lastPresentation: Snapshot? = null
    private var nextBoundary = Long.MIN_VALUE

    /** Advances to [timeMs]. Decreasing time is treated as a seek, exactly like an explicit discontinuity. */
    fun sync(timeMs: Long, forceSeek: Boolean = false): Snapshot {
        val time = timeMs.coerceAtLeast(0L)
        val initialized = currentTime != Long.MIN_VALUE
        val isTimeJumped = forceSeek || !initialized || (initialized && time < currentTime)
        val prior = lastPresentation
        if (prior != null && !isTimeJumped && time < nextBoundary) {
            currentTime = time
            // Word motion still uses the real time. Line-level sets can be shared until
            // a voice, tail, interlude, or song ending crosses its next boundary.
            return prior.copy(
                currentTime = time,
                enteredLineIndices = emptyList(),
                leftPlayingLineIndices = emptyList(),
                addedHighlightedLineIndices = emptyList(),
                removedHighlightedLineIndices = emptyList(),
                isTimeJumped = false,
                hasChanged = false,
            )
        }

        previousPlaying.clear()
        previousPlaying.addAll(playing)
        previousHighlighted.clear()
        previousHighlighted.addAll(highlighted)
        val previousInterlude = currentInterlude
        val previousScrollIndex = scrollLineIndex
        val previousEnd = initialized && currentTime >= maxEnd && lines.isNotEmpty()

        currentInterlude = resolveInterlude(time, isTimeJumped)
        if (isTimeJumped) rebuild(time) else advance(time)
        currentTime = time

        val isEnd = lines.isNotEmpty() && time >= maxEnd
        if (isEnd) {
            playing.clear()
            highlighted.clear()
            scrollLineIndex = lastSongIndex
        } else if (currentInterlude != null && playing.isEmpty()) {
            highlighted.clear()
        }

        val isFocusOnInterlude = currentInterlude != null && highlighted.isEmpty()
        val entered = difference(playing, previousPlaying)
        val left = difference(previousPlaying, playing)
        val tails = updateSweepTails(time, isEnd, isTimeJumped, left)
        scrollLineIndex = when {
            lines.isEmpty() -> 0
            isEnd -> lastSongIndex
            isFocusOnInterlude -> currentInterlude!!.previousLineIndex
                .takeIf { it >= 0 } ?: currentInterlude!!.nextLineIndex.coerceAtLeast(0)
            // A voice ending is not a focus event. Keep alignment until a newly entered
            // group, an interlude, the song end, or an explicit seek changes it.
            else -> scrollLineIndex
        }
        val render = TreeSet<Int>().apply {
            addAll(highlighted)
            addAll(tails)
        }
        val latestHighlighted = lastLine(highlighted)
        val expanded = TreeSet<Int>().apply {
            for (index in highlighted) if (lines[index].hasBackground) add(index)
            // AMLL keeps the intermediate groups open while the focus remains held by an overlap.
            if (latestHighlighted != null) {
                val from = compiled.orderBySongIndex[scrollLineIndex]
                val to = compiled.orderBySongIndex[latestHighlighted]
                for (order in from until to) {
                    val line = compiled.playbackLines[order]
                    if (line.hasBackground) add(line.songIndex)
                }
            }
        }
        val addedHighlighted = difference(highlighted, previousHighlighted)
        val removedHighlighted = difference(previousHighlighted, highlighted)

        val tailsChanged = tails != previousTails
        val stateChanged = entered.isNotEmpty() || left.isNotEmpty() || addedHighlighted.isNotEmpty() ||
            removedHighlighted.isNotEmpty() || tailsChanged || previousInterlude != currentInterlude ||
            previousScrollIndex != scrollLineIndex || previousEnd != isEnd || isTimeJumped
        previousTails.clear()
        previousTails.addAll(tails)

        val result = Snapshot(
            currentTime = time,
            playingLineIndices = playing.toSortedSet(),
            highlightedLineIndices = highlighted.toSortedSet(),
            renderLineIndices = render.toSortedSet(),
            expandedBackgroundLineIndices = expanded.toSortedSet(),
            sweepTailLineIndices = tails.toSortedSet(),
            enteredLineIndices = entered,
            leftPlayingLineIndices = left,
            addedHighlightedLineIndices = addedHighlighted,
            removedHighlightedLineIndices = removedHighlighted,
            scrollToIndex = scrollLineIndex,
            latestHighlightedIndex = latestHighlighted,
            activeInterlude = currentInterlude,
            isFocusOnInterlude = isFocusOnInterlude,
            isEndOfSong = isEnd,
            isTimeJumped = isTimeJumped,
            hasChanged = stateChanged,
        )
        lastPresentation = result
        nextBoundary = nextPresentationBoundary(time)
        return result
    }

    private fun nextPresentationBoundary(time: Long): Long {
        var next = if (time < maxEnd) maxEnd else Long.MAX_VALUE
        next = minOf(next, playbackLines.getOrNull(playbackCursor)?.entryAt ?: Long.MAX_VALUE)
        next = minOf(next, currentInterlude?.end ?: interludes.getOrNull(interludeCursor)?.start ?: Long.MAX_VALUE)
        for (index in playing) next = minOf(next, lines[index].activeEnd)
        for (index in activeTails) next = minOf(next, lines[index].sweepTailEnd)
        return next
    }

    fun reset() {
        playing.clear()
        highlighted.clear()
        previousPlaying.clear()
        previousHighlighted.clear()
        previousTails.clear()
        activeTails.clear()
        playbackCursor = 0
        interludeCursor = 0
        currentTime = Long.MIN_VALUE
        currentInterlude = null
        scrollLineIndex = firstSongIndex
        lastPresentation = null
        nextBoundary = Long.MIN_VALUE
    }

    private fun advance(time: Long) {
        if (lines.isEmpty()) return
        if (time >= maxEnd) {
            playing.clear()
            highlighted.clear()
            playbackCursor = playbackLines.size
            return
        }

        playing.removeAll { index ->
            val line = lines[index]
            time < line.entryAt || time >= line.activeEnd
        }
        val expired = highlighted.filter { it !in playing }

        var entered = false
        while (playbackCursor < playbackLines.size) {
            val line = playbackLines[playbackCursor]
            if (line.entryAt > time) break
            if (time < line.activeEnd && playing.add(line.songIndex)) entered = true
            playbackCursor++
        }

        if (entered) {
            for (index in expired) highlighted.remove(index)
            highlighted.addAll(playing)
            scrollLineIndex = firstLine(highlighted) ?: firstSongIndex
        }
        if (currentInterlude != null && playing.isEmpty()) highlighted.clear()
    }

    private fun rebuild(time: Long) {
        playing.clear()
        highlighted.clear()
        if (lines.isEmpty()) {
            playbackCursor = 0
            scrollLineIndex = 0
            return
        }
        if (time >= maxEnd) {
            playbackCursor = playbackLines.size
            scrollLineIndex = lastSongIndex
            return
        }

        // All entries at or before the target are resolved by this reconstruction.
        val firstAfter = playbackLines.upperBound(time, Line::entryAt)
        playbackCursor = firstAfter
        val anchor = compiled.anchorsBefore[firstAfter]
        if (anchor < 0) {
            scrollLineIndex = playbackLines.getOrNull(firstAfter)?.songIndex ?: firstSongIndex
            return
        }

        val anchorStart = playbackLines[anchor].entryAt
        var firstHighlighted = anchor
        compiled.activeEnds.forEachBefore(anchor + 1, anchorStart) { position ->
            val line = playbackLines[position]
            if (line.entryAt <= time && line.activeEnd > time) playing.add(line.songIndex)
            highlighted.add(line.songIndex)
            firstHighlighted = position
        }

        if (currentInterlude != null && playing.isEmpty()) highlighted.clear()
        // Use the same earliest highlighted group as the last entry during playback.
        scrollLineIndex = playbackLines[firstHighlighted].songIndex
    }

    private inline fun List<Line>.upperBound(time: Long, startOf: (Line) -> Long): Int {
        var low = 0
        var high = size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (startOf(this[middle]) <= time) low = middle + 1 else high = middle
        }
        return low
    }

    private fun resolveInterlude(time: Long, seek: Boolean): Interlude? {
        if (interludes.isEmpty()) return null
        if (seek) {
            var low = 0
            var high = interludes.lastIndex
            var candidate = interludes.size
            while (low <= high) {
                val middle = (low + high) ushr 1
                if (interludes[middle].end > time) {
                    candidate = middle
                    high = middle - 1
                } else {
                    low = middle + 1
                }
            }
            interludeCursor = candidate
        } else {
            while (interludeCursor < interludes.size && time >= interludes[interludeCursor].end) {
                interludeCursor++
            }
        }
        val interlude = interludes.getOrNull(interludeCursor) ?: return null
        return interlude.takeIf { time >= it.start && time < it.end }
    }

    private fun updateSweepTails(
        time: Long,
        isEnd: Boolean,
        isTimeJumped: Boolean,
        leftPlaying: List<Int>,
    ): TreeSet<Int> {
        if (isTimeJumped || isEnd) activeTails.clear()
        if (isEnd) return activeTails

        activeTails.removeAll { index ->
            val line = lines.getOrNull(index) ?: return@removeAll true
            index in playing || time < line.activeEnd || time >= line.sweepTailEnd
        }
        if (isTimeJumped) {
            val tailLines = compiled.tailLines
            val firstAfter = tailLines.upperBound(time, Line::activeEnd)
            compiled.tailEnds.forEachBefore(firstAfter, time) { position ->
                val index = tailLines[position].songIndex
                if (index !in playing) activeTails += index
            }
        } else {
            for (index in leftPlaying) {
                val line = lines.getOrNull(index) ?: continue
                if (time >= line.activeEnd && time < line.sweepTailEnd) activeTails += index
            }
        }
        return activeTails
    }

    private fun firstLine(indices: Set<Int>): Int? =
        indices.minByOrNull { compiled.orderBySongIndex[it] }

    private fun lastLine(indices: Set<Int>): Int? =
        indices.maxByOrNull { compiled.orderBySongIndex[it] }

    private fun difference(left: Set<Int>, right: Set<Int>): List<Int> =
        left.filterTo(ArrayList()) { it !in right }

    private companion object {
        const val INTERLUDE_MINIMUM = 7_000L

        fun compile(song: LyricSong): Compiled {
            val built = song.lines.mapIndexed(::measureLine)
            val drafts = built.sortedWith(compareBy<DraftLine> { it.originalBegin }.thenBy { it.songIndex })
            cleanUnintentionalOverlaps(drafts)
            advanceVisualEntries(drafts)
            val lines = built.map { draft -> draft.line.copy(entryAt = draft.entryAt, activeEnd = draft.activeEnd) }
            return Compiled(lines, drafts.map { lines[it.songIndex] }, calculateInterludes(drafts))
        }

        private fun measureLine(index: Int, line: LyricLine): DraftLine {
            val mainBounds = timedBounds(line.main.tokens)
            val backgroundBounds = timedBounds(line.background.tokens)
            val mainExplicit = explicitBounds(line.main)
            val backgroundExplicit = explicitBounds(line.background)
            val hasBackground = line.background.text.isNotBlank() || line.background.tokens.any { it.text.isNotBlank() }

            val mainBegin = mainBounds?.first ?: mainExplicit?.first ?: line.begin
            val mainEnd = mainBounds?.second ?: mainExplicit?.second ?: line.end
            val backgroundBegin = if (hasBackground) {
                backgroundBounds?.first ?: backgroundExplicit?.first ?: line.begin
            } else {
                mainBegin
            }
            val backgroundEnd = if (hasBackground) {
                backgroundBounds?.second ?: backgroundExplicit?.second ?: line.end
            } else {
                mainEnd
            }
            val mainUnionBegin = listOfNotNull(line.begin, mainBounds?.first, mainExplicit?.first).min()
            val mainUnionEnd = listOfNotNull(line.end, mainBounds?.second, mainExplicit?.second).max()
            val backgroundUnionBegin = if (hasBackground) {
                listOfNotNull(line.begin, backgroundBounds?.first, backgroundExplicit?.first).min()
            } else {
                mainUnionBegin
            }
            val backgroundUnionEnd = if (hasBackground) {
                listOfNotNull(line.end, backgroundBounds?.second, backgroundExplicit?.second).max()
            } else {
                mainUnionEnd
            }
            val wordBegin = minOf(mainUnionBegin, backgroundUnionBegin).coerceAtLeast(0L)
            val wordEnd = maxOf(mainUnionEnd, backgroundUnionEnd, line.end).coerceAtLeast(wordBegin)
            val paragraphTimed = line.paragraphBegin != null && line.paragraphEnd != null &&
                line.paragraphEnd > line.paragraphBegin
            val cueBegin = if (paragraphTimed) line.paragraphBegin!!.coerceAtLeast(0L) else wordBegin
            val cueEnd = if (paragraphTimed) maxOf(line.paragraphEnd!!, wordEnd) else wordEnd
            return DraftLine(
                Line(
                    songIndex = index,
                    line = line,
                    mainBegin = mainBegin.coerceAtLeast(0L),
                    mainEnd = mainEnd.coerceAtLeast(mainBegin).coerceAtLeast(0L),
                    backgroundBegin = backgroundBegin.coerceAtLeast(0L),
                    backgroundEnd = backgroundEnd.coerceAtLeast(backgroundBegin).coerceAtLeast(0L),
                    originalBegin = cueBegin,
                    originalEnd = maxOf(cueEnd, cueBegin),
                    cueBegin = cueBegin,
                    cueEnd = maxOf(cueEnd, cueBegin),
                    entryAt = cueBegin,
                    activeEnd = maxOf(cueEnd, cueBegin),
                    sweepTailEnd = mainEnd.coerceAtLeast(0L),
                    hasBackground = hasBackground,
                    backgroundAbove = hasBackground && backgroundBegin < mainBegin,
                ),
            )
        }

        private fun timedBounds(tokens: List<LyricToken>): Pair<Long, Long>? {
            var begin = Long.MAX_VALUE
            var end = Long.MIN_VALUE
            for (token in tokens) {
                if (!token.isTimed || token.text.isBlank()) continue
                begin = minOf(begin, token.begin)
                end = maxOf(end, token.end)
            }
            return if (begin == Long.MAX_VALUE) null else begin to maxOf(begin, end)
        }

        private fun explicitBounds(voice: LyricVoice): Pair<Long, Long>? {
            val begin = voice.begin ?: return null
            val end = voice.end ?: return null
            return if (begin >= 0L && end >= begin) begin to end else null
        }

        private fun cleanUnintentionalOverlaps(drafts: List<DraftLine>) {
            for (position in 0 until drafts.lastIndex) {
                val line = drafts[position]
                for (laterPosition in position + 1 until drafts.size) {
                    val later = drafts[laterPosition]
                    val overlap = line.originalEnd - later.originalBegin
                    if (overlap <= 0L) break
                    val laterDuration = (later.originalEnd - later.originalBegin).coerceAtLeast(0L)
                    val intentional = overlap >= 500L ||
                        (overlap > 100L && overlap * 10L > laterDuration)
                    if (!intentional) {
                        line.activeEnd = later.originalBegin
                        break
                    }
                }
            }
        }

        private fun advanceVisualEntries(drafts: List<DraftLine>) {
            if (drafts.isEmpty()) return
            var previousStart = 0L
            var previousEnd = 0L
            var previousGroupStart = 0L
            var previousGroupEnd = 0L

            for (position in drafts.indices) {
                val line = drafts[position]
                val advance: Long
                val safeBoundary: Long
                if (position == 0) {
                    advance = 600L
                    safeBoundary = 0L
                } else if (line.originalBegin >= previousEnd) {
                    advance = 600L
                    safeBoundary = previousGroupEnd
                } else {
                    val overlap = previousEnd - line.originalBegin
                    advance = if (overlap < 400L) overlap * 7L / 10L else 400L
                    safeBoundary = previousStart
                }
                // A longer overlapping voice can extend the group past this line's start.
                line.entryAt = maxOf(safeBoundary, line.originalBegin - advance).coerceIn(0L, line.originalBegin)

                if (position > 0 && line.originalBegin < previousGroupEnd && line.originalEnd > previousGroupStart) {
                    previousGroupStart = minOf(previousGroupStart, line.originalBegin)
                    previousGroupEnd = maxOf(previousGroupEnd, line.originalEnd)
                } else {
                    previousGroupStart = line.originalBegin
                    previousGroupEnd = line.originalEnd
                }
                previousStart = line.entryAt
                previousEnd = line.originalEnd
            }
        }

        private fun calculateInterludes(drafts: List<DraftLine>): List<Interlude> {
            if (drafts.isEmpty()) return emptyList()
            val result = ArrayList<Interlude>()
            var coveredUntil = 0L
            var previousIndex = -1
            for (line in drafts) {
                val gap = line.originalBegin - coveredUntil
                if (gap >= INTERLUDE_MINIMUM) {
                    result += Interlude(previousIndex, line.songIndex, coveredUntil, line.originalBegin)
                }
                coveredUntil = maxOf(coveredUntil, line.originalEnd)
                previousIndex = line.songIndex
            }
            return result
        }
    }
}
