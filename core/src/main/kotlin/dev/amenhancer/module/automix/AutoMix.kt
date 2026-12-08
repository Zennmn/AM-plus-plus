package dev.amenhancer.module.automix

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/** Whole-track catalog analysis. Time in this package is in seconds. */
data class AutoMixAnalysis(
    val beats: List<Double>,
    val bars: List<Double>,
    val mainBpm: Double? = null,
    val beginningBpm: Double? = null,
    val endingBpm: Double? = null,
    val loudness: List<Double> = emptyList(),
    val fadeInEnd: Double? = null,
    val fadeOutStart: Double? = null,
    val loudnessStep: Double = .5,
) {
    companion object {
        fun fromCloud(
            duration: Double,
            beatsMs: Array<out Number?>?,
            barsMs: Array<out Number?>?,
            bpmMain: Number?,
            bpmBeginning: Number?,
            bpmEnding: Number?,
            loudnessCurve: Array<out Number?>?,
            fadeInEndMs: Number?,
            fadeOutStartMs: Number?,
        ): AutoMixAnalysis {
            fun times(values: Array<out Number?>?): List<Double> {
                val points = values.orEmpty().mapNotNull { point ->
                    point?.toDouble()?.div(1000)?.takeIf { it.isFinite() && it in 0.0..duration }
                }
                return points.takeIf { list -> list.zipWithNext().none { (a, b) -> b < a } }
                    ?.distinct().orEmpty()
            }
            fun bpm(value: Number?) = value?.toDouble()?.takeIf { it.isFinite() && it in 30.0..350.0 }
            fun fade(value: Number?) = value?.toDouble()?.div(1000)?.takeIf { it in 0.0..duration }
            val beats = times(beatsMs)
            val bars = times(barsMs).filter { bar -> nearestDistance(beats, bar) <= 0.10 }
            val curve = loudnessCurve.orEmpty().map { it?.toDouble() ?: Double.NaN }
            val step = duration / (curve.size - 1)
            val loudness = curve.takeIf {
                it.size >= 8 && step in 0.45..0.55 &&
                    it.all { db -> db.isFinite() && db in -200.0..20.0 }
            }.orEmpty()
            return AutoMixAnalysis(beats, bars, bpm(bpmMain), bpm(bpmBeginning), bpm(bpmEnding),
                loudness, fade(fadeInEndMs), fade(fadeOutStartMs), if (loudness.isEmpty()) .5 else step)
        }
    }
}

data class AutoMixPlan(
    val outgoingStart: Double,
    val incomingStart: Double,
    val duration: Double,
    val outgoingEndRate: Double = 1.0,
    val incomingStartRate: Double = 1.0,
)

data class AutoMixEq(val low: Float = 0f, val mid: Float = 0f, val high: Float = 0f)

object AutoMixEnvelope {
    fun gains(progress: Double): Pair<Float, Float> {
        val angle = smooth(progress) * PI / 2
        return cos(angle).toFloat() to sin(angle).toFloat()
    }

    fun equalizer(progress: Double): Pair<AutoMixEq, AutoMixEq> {
        val bass = smooth((progress - .24) / .52).toFloat()
        val exit = smooth((progress - .5) / .5).toFloat()
        val entry = (1 - smooth(progress / .48)).toFloat()
        return AutoMixEq(-12 * bass, -3.5f * exit, -1.5f * exit) to
            AutoMixEq(-12 * (1 - bass), -2.5f * entry, -entry)
    }

    fun rate(progress: Double, start: Double, end: Double) = start + (end - start) * smooth(progress)

    fun content(duration: Double, start: Double, end: Double, progress: Double = 1.0): Double {
        val p = progress.coerceIn(0.0, 1.0)
        return duration * (start * p + (end - start) * p * p * p * (1 - p / 2))
    }

    fun progress(elapsed: Double, duration: Double, start: Double, end: Double): Double {
        if (elapsed <= 0) return 0.0
        if (elapsed >= content(duration, start, end)) return 1.0
        var lower = 0.0
        var upper = 1.0
        repeat(18) {
            val middle = (lower + upper) / 2
            if (content(duration, start, end, middle) < elapsed) lower = middle else upper = middle
        }
        return (lower + upper) / 2
    }

    private fun smooth(progress: Double): Double {
        val p = progress.coerceIn(0.0, 1.0)
        return p * p * (3 - 2 * p)
    }
}

/** A visual-only clock. The handoff timestamp belongs to the playback thread. */
class AutoMixProgressMorph {
    enum class Phase {
        Idle, Active, HandedOff, Complete, Abort;

        val visible get() = this == Active || this == HandedOff
    }

    data class Stamp(val serial: Long, val phase: Phase, val sampledMs: Long) {
        fun follows(previous: Stamp): Boolean =
            serial > previous.serial || (serial == previous.serial && previous.phase.visible &&
                phase.ordinal >= previous.phase.ordinal && sampledMs >= previous.sampledMs)
    }

    data class Frame(val fraction: Float, val fusion: Float, val incoming: Float)

    private var serial = -1L
    private var displayed = 0f
    private var lastMs = 0L
    private var handoffFrom = 0f
    private var handedOff = false

    fun frame(stamp: Stamp, lead: Float, follow: Float, handoffMs: Long?, nowMs: Long): Frame {
        val raw = if (handoffMs == null) lead else follow
        if (!stamp.phase.visible) {
            reset()
            return Frame(raw, 0f, 0f)
        }
        if (serial != stamp.serial) {
            reset()
            serial = stamp.serial
            displayed = lead
            lastMs = nowMs
        }
        if (handoffMs != null) {
            if (!handedOff) {
                handedOff = true
                handoffFrom = displayed
            }
            val t = ((nowMs - handoffMs) / 850f).coerceIn(0f, 1f)
            val eased = if (t < .5f) 4f * t * t * t else 1f - 4f * (1f - t) * (1f - t) * (1f - t)
            displayed = handoffFrom + (follow - handoffFrom) * eased
            return Frame(displayed, if (t == 1f) 0f else sin(PI * t).toFloat(), eased)
        }
        val elapsed = (nowMs - lastMs).coerceAtLeast(0L)
        displayed += (lead - displayed) * (1f - .65.pow(elapsed / (1000.0 / 60)).toFloat())
        if (abs(lead - displayed) < .002f) displayed = lead
        lastMs = nowMs
        return Frame(displayed, 0f, 0f)
    }

    fun reset() { serial = -1L; handedOff = false }
}

/** Timing and coverage of the outgoing artwork drawn over the live incoming artwork. */
object AutoMixCoverDissolve {
    const val holdMs = 400L
    const val dissolveMs = 1_300L
    const val feather = .50f

    fun progress(handoffMs: Long, readyMs: Long?, nowMs: Long): Float {
        val elapsed = nowMs - handoffMs
        // If the native image has not loaded within one transition, give the slot back to the host.
        if (readyMs == null) return if (elapsed < holdMs + dissolveMs) 0f else 1f
        val start = maxOf(handoffMs + holdMs, readyMs)
        return ((nowMs - start) / dissolveMs.toFloat()).coerceIn(0f, 1f)
    }

    fun threshold(progress: Float) = -.25f + 1.60f * progress
    fun fade(progress: Float) = 1f - smooth(.40f, 1f, progress)
    fun highlight(progress: Float) = .06f * 4f * progress * (1f - progress)
    fun crossfadeOpacity(progress: Float) = 1f - smooth(0f, 1f, progress)

    fun opacity(progress: Float, luminance: Float): Float {
        val edge = threshold(progress)
        return fade(progress) * smooth(edge - feather / 2f, edge + feather / 2f, luminance)
    }

    private fun smooth(from: Float, to: Float, value: Float): Float {
        val t = ((value - from) / (to - from)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }
}

object AutoMixPlanner {
    fun plan(aDuration: Double, bDuration: Double, a: AutoMixAnalysis?, b: AutoMixAnalysis?): AutoMixPlan? {
        if (!aDuration.isFinite() || !bDuration.isFinite() || minOf(aDuration, bDuration) < 2) return null
        if (a != null && b != null) smartPlan(aDuration, bDuration, a, b)?.let { return it }
        val duration = minOf(8.0, aDuration - .25, bDuration - .25)
        return AutoMixPlan(aDuration - duration, 0.0, duration)
    }

    fun incomingLimit(duration: Double, overlapContent: Double) =
        minOf(duration * .25, 48.0, duration - overlapContent - .25)

    fun lateOverlap(aDuration: Double, bDuration: Double, outgoing: Double, incoming: Double,
                    plannedDuration: Double): AutoMixPlan? {
        val duration = minOf(8.0, plannedDuration, aDuration - outgoing - .25, bDuration - incoming - .25)
        if (!duration.isFinite() || duration < 3 || outgoing < 0 || incoming !in 0.0..incomingLimit(bDuration, duration)) return null
        return AutoMixPlan(outgoing, incoming, duration)
    }

    fun smartPlan(aDuration: Double, bDuration: Double, a: AutoMixAnalysis, b: AutoMixAnalysis,
                  allowTempo: Boolean = true): AutoMixPlan? {
        if (!aDuration.isFinite() || !bDuration.isFinite() || minOf(aDuration, bDuration) < 2) return null
        val aBpm = localTempo(a, aDuration, ending = true) ?: return null
        val bBpm = localTempo(b, bDuration, ending = false) ?: return null
        val folded = listOf(bBpm / 2, bBpm, bBpm * 2).minBy { abs(it - aBpm) }
        val ratio = aBpm / folded
        val match = allowTempo && ratio in .95..1.05 && 1 / ratio in .95..1.05
        val aRate = if (match) 1 / ratio else 1.0
        val bRate = if (match) ratio else 1.0
        val aEnd = aDuration - 16 * 60 / aBpm
        // A sink can require unity speed only after it opens (for example, high-resolution Float).
        val aBudgetRate = maxOf(1.0, (1 + aRate) / 2)
        val bBudgetRate = maxOf(1.0, (1 + bRate) / 2)
        val duration = minOf(32 * (60 / aBpm + 60 / folded) / 2,
            (aEnd - .5) / aBudgetRate, (bDuration - .5) / bBudgetRate, 32.0)
        if (duration < 3) return null
        val aTarget = aEnd - duration * aBudgetRate
        val bLimit = incomingLimit(bDuration, duration * bBudgetRate)
        val aCandidates = a.beats.filter { it in maxOf(aDuration * .52, aTarget - maxOf(2 * duration, 24.0))..aTarget }
        val bCandidates = b.beats.filter { it in 0.0..bLimit }
        if (aCandidates.isEmpty() || bCandidates.isEmpty()) return null
        val aSignal = Signal(a)
        val bSignal = Signal(b)
        var best: AutoMixPlan? = null
        var bestScore = Double.POSITIVE_INFINITY
        for (out in aCandidates) for (into in bCandidates) {
            val score = score(out, into, aTarget, duration, aRate, bRate, aSignal, bSignal)
            if (score < bestScore) {
                bestScore = score
                best = AutoMixPlan(out, into, duration, aRate, bRate)
            }
        }
        return best
    }

    private fun localTempo(track: AutoMixAnalysis, duration: Double, ending: Boolean): Double? {
        if (track.beats.size < 8 || track.beats.first() > duration * .30 || track.beats.last() < duration * .70) return null
        val end = if (ending) track.beats.takeLast(32) else track.beats.take(32)
        val gaps = end.zipWithNext { a, b -> b - a }.sorted()
        val median = gaps[gaps.size / 2]
        if (median !in .17..2.0 || gaps.count { abs(it - median) <= median * .20 } * 4 < gaps.size * 3) return null
        val local = 60 / median
        val regional = if (ending) track.endingBpm else track.beginningBpm
        return listOfNotNull(regional, track.mainBpm).firstNotNullOfOrNull { estimate ->
            listOf(estimate / 2, estimate, estimate * 2).minBy { abs(it - local) }
                .takeIf { abs(it - local) < local * .15 }
        } ?: local
    }

    private fun score(out: Double, into: Double, target: Double, duration: Double, aRate: Double,
                      bRate: Double, a: Signal, b: Signal): Double {
        var score = .25 * ((target - out) / maxOf(duration * 2, 24.0)) + .07 * (into / 48) +
            .14 * a.barPenalty(out) + .17 * b.barPenalty(into)
        a.analysis.fadeOutStart?.let { score += .03 * (abs(it - out) / 24).coerceAtMost(1.0) }
        b.analysis.fadeInEnd?.let { score += .06 * ((it - into) / 10).coerceIn(0.0, 1.0) }
        if (!a.hasCurve || !b.hasCurve) return score
        score += .08 * a.boundary(out) + .08 * b.boundary(into) +
            .20 * (.35 - b.energy(into + 1)).coerceAtLeast(0.0)
        val outRef = a.energy(out)
        val inRef = b.energy(into + AutoMixEnvelope.content(duration, bRate, 1.0))
        for (sample in 1..7) {
            val p = sample / 8.0
            val outTime = out + AutoMixEnvelope.content(duration, 1.0, aRate, p)
            val inTime = into + AutoMixEnvelope.content(duration, bRate, 1.0, p)
            val (outGain, inGain) = AutoMixEnvelope.gains(p)
            val expected = outRef + (inRef - outRef) * p
            val continuity = abs(a.energy(outTime) * outGain + b.energy(inTime) * inGain - expected)
            val mismatch = (abs(a.db(outTime) - b.db(inTime)) / 24).coerceAtMost(1.0) * minOf(outGain, inGain)
            score += (.22 * continuity + .10 * mismatch) / 7
        }
        return score
    }

    private class Signal(val analysis: AutoMixAnalysis) {
        val hasCurve = analysis.loudness.isNotEmpty()
        private val amplitudes = analysis.loudness.map { 10.0.pow(it / 20) }
        private val p90 = amplitudes.sorted().getOrNull((amplitudes.lastIndex * .9).roundToInt())?.coerceAtLeast(1e-8) ?: 1.0

        fun energy(time: Double) = (value(amplitudes, time) / p90).coerceIn(0.0, 1.0)
        fun db(time: Double) = value(analysis.loudness, time)
        fun boundary(time: Double) = 1 - abs(energy(time + .5) - energy(time - .5))
        fun barPenalty(time: Double) = if (analysis.bars.isEmpty()) 0.0 else
            (nearestDistance(analysis.bars, time) / .12).coerceAtMost(1.0)

        private fun value(samples: List<Double>, time: Double): Double {
            val index = (time / analysis.loudnessStep).coerceIn(0.0, samples.lastIndex.toDouble())
            val left = index.toInt()
            return samples[left] + (samples[minOf(left + 1, samples.lastIndex)] - samples[left]) * (index - left)
        }
    }
}

private fun nearestDistance(points: List<Double>, position: Double): Double {
    val index = points.binarySearch(position)
    if (index >= 0) return 0.0
    val insertion = -index - 1
    return minOf(abs((points.getOrNull(insertion - 1) ?: Double.NEGATIVE_INFINITY) - position),
        abs((points.getOrNull(insertion) ?: Double.POSITIVE_INFINITY) - position))
}
