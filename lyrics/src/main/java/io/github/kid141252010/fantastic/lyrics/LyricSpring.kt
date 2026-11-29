package io.github.kid141252010.fantastic.lyrics

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** A sampled spring trajectory in the local coordinate system of the latest RecyclerView layout. */
internal interface LyricSpringTrajectory {
    fun sample(nowMs: Long): LyricSpring.Sample

    /** Rebases a layout window move without discarding either phase of a queued retarget. */
    fun rebase(offset: Float, nowMs: Long): LyricSpringTrajectory

    /** Returns only the branch currently driving the row, dropping any obsolete queued target. */
    fun runningAt(nowMs: Long): LyricSpring
}

/** A spring segment in the local coordinate system of the latest RecyclerView layout. */
internal class LyricSpring(
    private val offset: Float,
    private val velocity: Float,
    private val startMs: Long,
    private val parameters: Parameters,
    private val originShift: Float = 0f,
) : LyricSpringTrajectory {
    data class Parameters(val mass: Double, val stiffness: Double, val damping: Double)
    data class Sample(val offset: Float, val velocity: Float, val pending: Boolean = false) {
        val settled get() = !pending && abs(offset) < .01f && abs(velocity) < .01f
    }

    override fun sample(nowMs: Long): Sample {
        if (nowMs <= startMs) return Sample(offset + originShift, velocity)
        val time = (nowMs - startMs) / 1000.0
        val stiffnessOverMass = parameters.stiffness / parameters.mass
        val criticalDamping = 2.0 * sqrt(parameters.stiffness * parameters.mass)
        if (parameters.damping >= criticalDamping) {
            // AMLL deliberately uses the critically damped solution for every damping
            // ratio at or above one, including parameters that are physically overdamped.
            val frequency = sqrt(stiffnessOverMass)
            val value = offset + (velocity + frequency * offset) * time
            val derivative = velocity + frequency * offset - frequency * value
            val envelope = exp(-frequency * time)
            return Sample((value * envelope).toFloat() + originShift, (derivative * envelope).toFloat())
        }
        val decay = parameters.damping / (2 * parameters.mass)
        val discriminant = stiffnessOverMass - decay * decay
        val a = offset.toDouble()
        val b = velocity + decay * a
        val value: Double
        val derivative: Double
        when {
            discriminant > 1e-8 -> {
                val frequency = sqrt(discriminant)
                val cosine = cos(frequency * time)
                val sine = sin(frequency * time)
                value = a * cosine + b / frequency * sine
                derivative = -a * frequency * sine + b * cosine
            }
            else -> {
                // The critical branch above handles the equality case. Keep this path
                // numerically stable if rounding places the ratio just below one.
                value = a + b * time
                derivative = b
            }
        }
        val envelope = exp(-decay * time)
        return Sample((value * envelope).toFloat() + originShift, ((derivative - decay * value) * envelope).toFloat())
    }

    override fun rebase(offset: Float, nowMs: Long): LyricSpringTrajectory {
        val current = sample(nowMs)
        return LyricSpring(current.offset + offset, current.velocity, maxOf(nowMs, startMs), parameters)
    }

    override fun runningAt(nowMs: Long): LyricSpring = this

    /** Shifts the old target's origin while preserving its trajectory in the new layout. */
    fun shifted(offset: Float): LyricSpring = if (offset == 0f) this else
        LyricSpring(this.offset, velocity, startMs, parameters, originShift + offset)

    companion object {
        private val slow = Parameters(.9, 90.0, 15.0)
        private val medium = Parameters(.9, 140.0, 22.0)
        val background = Parameters(1.0, 50.0, 20.0)
        val scale = Parameters(2.0, 100.0, 25.0)

        fun scroll(slowMotion: Boolean, intervalMs: Long?, endOfSong: Boolean = false): Parameters {
            if (slowMotion) return slow
            if (endOfSong) return medium
            if (intervalMs == null) return slow
            val ratio = (1 - (intervalMs.coerceIn(100, 800) - 100) / 700.0).pow(.2)
            val stiffness = 170 + 50 * ratio
            return Parameters(.9, stiffness, sqrt(stiffness) * 2.2)
        }
    }
}

/**
 * AMLL queues a new target behind the row's current spring. Until the stagger expires the
 * old trajectory keeps moving; the switch then preserves that exact position and velocity.
 */
internal class DeferredLyricSpring(
    private val before: LyricSpring,
    private var baseShift: Float,
    private val switchAtMs: Long,
    private val parameters: LyricSpring.Parameters,
) : LyricSpringTrajectory {
    private var after: LyricSpring? = null

    override fun sample(nowMs: Long): LyricSpring.Sample {
        if (nowMs < switchAtMs) {
            val current = before.sample(nowMs)
            return LyricSpring.Sample(current.offset + baseShift, current.velocity, pending = true)
        }
        return after().sample(nowMs)
    }

    override fun rebase(offset: Float, nowMs: Long): LyricSpringTrajectory {
        if (nowMs < switchAtMs) {
            baseShift += offset
            return this
        }
        val current = sample(nowMs)
        return LyricSpring(current.offset + offset, current.velocity, nowMs, parameters)
    }

    override fun runningAt(nowMs: Long): LyricSpring =
        if (nowMs < switchAtMs) before.shifted(baseShift) else after()

    private fun after(): LyricSpring {
        after?.let { return it }
        val current = before.sample(switchAtMs)
        return LyricSpring(current.offset + baseShift, current.velocity, switchAtMs, parameters)
            .also { after = it }
    }
}
