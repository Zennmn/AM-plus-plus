package io.github.zennmn.lyrickt

/**
 * One sweep per timed text layer. Each timed word advances its cursor by its measured
 * width, so the feather can straddle adjacent words or cross a physical line break.
 * All positions are in singing order. A band maps them back to the Canvas.
 */
internal class LyricSweepTrack private constructor(private val steps: List<Step>) {
    private data class Step(val start: Double, val end: Double, val from: Float, val to: Float)
    private val opening = steps.first()
    private val closing = steps.last()

    fun sample(timeMs: Long): LyricSweepSample {
        val time = timeMs.toDouble()
        val next = steps.binarySearch { if (it.end <= time) -1 else 1 }.inv()
        val step = steps.getOrNull(next)
        val distance = if (step == null) closing.to else step.from + (step.to - step.from) * step.fraction(time)
        val openingProgress = opening.fraction(time)
        val closingProgress = closing.fraction(time)
        return LyricSweepSample(distance, -1.5f * (1f - openingProgress) + .5f * closingProgress)
    }

    /** Intersection with the center of the feather, also used to start CJK character lift. */
    fun firstTimeAt(distance: Float, feather: Float): Double? {
        for (step in steps) {
            val from = step.from - if (step === opening) 1.5f * feather else 0f
            val to = step.to + if (step === closing) .5f * feather else 0f
            val inStep = if (step === closing) distance <= to else distance < to
            if (inStep && to > from) {
                return step.start + (step.end - step.start) * ((distance - from) / (to - from)).coerceIn(0f, 1f)
            }
        }
        return null
    }

    private fun Step.fraction(time: Double): Float =
        ((time - start) / (end - start)).coerceIn(0.0, 1.0).toFloat()

    data class Segment(val begin: Long, val end: Long, val width: Float)

    data class Word(
        val begin: Long,
        val end: Long,
        val widths: List<Float>,
        // Explicit timed slices replace the equally timed widths for this projection.
        val segments: List<Segment> = emptyList(),
    )

    companion object {
        fun compile(words: List<Word>): LyricSweepTrack? {
            val steps = ArrayList<Step>()
            var sourceTime = words.firstOrNull()?.begin ?: return null
            var cursorTime = sourceTime.toDouble()
            var cursor = 0f
            var pendingWidth = 0f

            fun advance(start: Double, end: Double, width: Float) {
                val next = cursor + width + pendingWidth
                steps += Step(start, end, cursor, next)
                cursor = next
                pendingWidth = 0f
            }

            fun finishPendingWidth() {
                val last = steps.last()
                cursor += pendingWidth
                steps[steps.lastIndex] = last.copy(to = cursor)
                pendingWidth = 0f
            }

            for (word in words) {
                val duration = (word.end - word.begin).coerceAtLeast(0L).toDouble()
                if (duration == 0.0) {
                    pendingWidth += if (word.segments.isEmpty()) word.widths.sum()
                        else word.segments.sumOf { it.width.toDouble() }.toFloat()
                    continue
                }
                if (word.widths.isEmpty() && word.segments.isEmpty()) {
                    // A layer can omit a word. Keep the same clock as the other
                    // layer through gaps and overlaps without introducing a feather step.
                    cursorTime += (word.begin - sourceTime).coerceAtLeast(0L) + duration
                    sourceTime = word.end
                    continue
                }
                // Like WebMaskAnimator, gaps hold the previous position. Source spans
                // that overlap advance in text order instead of moving the mask back.
                cursorTime += (word.begin - sourceTime).coerceAtLeast(0L)
                if (word.segments.isEmpty()) {
                    val partDuration = duration / word.widths.size
                    word.widths.forEachIndexed { index, width ->
                        val nextTime = if (index == word.widths.lastIndex) cursorTime + duration
                            else cursorTime + (index + 1) * partDuration
                        advance(cursorTime + index * partDuration, nextTime, width)
                    }
                    cursorTime += duration
                } else {
                    val firstStep = steps.size
                    var segmentSourceTime = word.begin
                    for (segment in word.segments) {
                        val begin = segment.begin.coerceIn(word.begin, word.end)
                        val end = segment.end.coerceIn(begin, word.end)
                        cursorTime += (begin - segmentSourceTime).coerceAtLeast(0L)
                        if (begin == end) {
                            pendingWidth += segment.width
                        } else {
                            val nextTime = cursorTime + (end - begin)
                            advance(cursorTime, nextTime, segment.width)
                            cursorTime = nextTime
                        }
                        segmentSourceTime = end
                    }
                    if (steps.size > firstStep && pendingWidth > 0f) finishPendingWidth()
                    cursorTime += word.end - segmentSourceTime
                }
                sourceTime = word.end
            }
            if (steps.isEmpty()) {
                // Some providers put instantaneous punctuation in a word-timed line.
                if (pendingWidth <= 0f) return null
                steps += Step(cursorTime, cursorTime + 1.0, 0f, pendingWidth)
            } else if (pendingWidth > 0f) {
                finishPendingWidth()
            }
            return LyricSweepTrack(steps)
        }
    }
}

internal data class LyricSweepSample(
    val distance: Float,
    val featherOffset: Float,
)

/** Projects the voice cursor into the local coordinates of a body or pronunciation band. */
internal class LyricSweepBand(
    private val origin: Float,
    private val distanceBefore: Float,
    feather: Float,
    private val scale: Float,
) {
    private val feather = feather.coerceAtLeast(1f)
    val halfFeather = this.feather / scale * .5f

    fun center(sample: LyricSweepSample): Float {
        val offset = (sample.distance - distanceBefore + sample.featherOffset * feather) / scale
        return origin + offset
    }
}

/** The moving sweep mask and uniform resting ink used during a row crossfade. */
internal class LyricSweepPalette(emphasis: Float, backing: Boolean, solid: Boolean = false) {
    private val voiceOpacity = if (backing) .4f else 1f
    private val inkAmount = if (solid) 1f else emphasis
    private val dimAmount = RESTING_OPACITY * (1f - inkAmount)
    private val maskDarkAmount = if (solid) 1f else RESTING_OPACITY * inkAmount
    val dim = alpha(dimAmount)
    val maskDark = alpha(maskDarkAmount)
    val maskBright = alpha(inkAmount)

    // Keep the unswept side at resting opacity by combining the copies before rounding.
    val dark = alpha(dimAmount + maskDarkAmount)
    val bright = alpha(dimAmount + inkAmount)

    private fun alpha(active: Float): Int = (active * voiceOpacity * 255f + .5f).toInt()

    private companion object {
        const val RESTING_OPACITY = .2f
    }
}
