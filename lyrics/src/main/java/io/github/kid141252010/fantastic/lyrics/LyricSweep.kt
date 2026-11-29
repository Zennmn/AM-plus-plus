package io.github.kid141252010.fantastic.lyrics

/**
 * One AMLL sweep per voice. Each timed word advances the same cursor by its measured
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
            if (distance <= to && to > from) {
                return step.start + (step.end - step.start) * ((distance - from) / (to - from)).coerceIn(0f, 1f)
            }
        }
        return null
    }

    private fun Step.fraction(time: Double): Float =
        ((time - start) / (end - start)).coerceIn(0.0, 1.0).toFloat()

    data class Word(val begin: Long, val end: Long, val widths: List<Float>)

    companion object {
        fun compile(words: List<Word>): LyricSweepTrack? {
            val steps = ArrayList<Step>()
            var sourceTime = words.firstOrNull()?.begin ?: return null
            var cursorTime = sourceTime.toDouble()
            var cursor = 0f
            var pendingWidth = 0f
            for (word in words) {
                val duration = (word.end - word.begin).coerceAtLeast(0L).toDouble()
                if (word.widths.isEmpty()) continue
                if (duration == 0.0) {
                    pendingWidth += word.widths.sum()
                    continue
                }
                // Like WebMaskAnimator, gaps hold the previous position. Source spans
                // that overlap advance in text order instead of moving the mask back.
                cursorTime += (word.begin - sourceTime).coerceAtLeast(0L)
                val partDuration = duration / word.widths.size
                word.widths.forEachIndexed { index, width ->
                    val nextTime = if (index == word.widths.lastIndex) cursorTime + duration
                        else cursorTime + (index + 1) * partDuration
                    val next = cursor + width + pendingWidth
                    steps += Step(cursorTime + index * partDuration, nextTime, cursor, next)
                    cursor = next
                    pendingWidth = 0f
                }
                cursorTime += duration
                sourceTime = word.end
            }
            if (steps.isEmpty()) {
                // Some providers put instantaneous punctuation in a word-timed line.
                if (pendingWidth <= 0f) return null
                steps += Step(cursorTime, cursorTime + 1.0, 0f, pendingWidth)
            } else if (pendingWidth > 0f) {
                val last = steps.last()
                steps[steps.lastIndex] = last.copy(to = last.to + pendingWidth)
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
    distanceWidth: Float = Float.POSITIVE_INFINITY,
) {
    private val feather = feather.coerceAtLeast(1f)
    private val entryWidth = minOf(this.feather * .5f, distanceWidth)
    val halfFeather = this.feather / scale * .5f

    /** Before the actual cursor enters this band, only its resting ink is visible. */
    fun entryProgress(sample: LyricSweepSample): Float {
        return ((sample.distance - distanceBefore) / entryWidth).coerceIn(0f, 1f)
    }

    fun center(sample: LyricSweepSample): Float {
        val offset = (sample.distance - distanceBefore + sample.featherOffset * feather) / scale
        return origin + offset
    }
}

/** The independently composited AMLL bright mask and uniform resting copy. */
internal class LyricSweepPalette(emphasis: Float, backing: Boolean) {
    private val voiceOpacity = if (backing) .4f else 1f
    private val dimAmount = .2f * (1f - emphasis)
    val dim = alpha(dimAmount)
    val maskDark = alpha(.4f * emphasis)
    val maskBright = alpha(emphasis)

    // A non-swept block has overlapping, identical ink in both layers.
    val bright = alpha(dimAmount + emphasis)

    private fun alpha(active: Float): Int = (active * voiceOpacity * 255f + .5f).toInt()
}
