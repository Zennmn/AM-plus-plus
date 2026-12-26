package dev.amenhancer.module.automix

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sin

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
