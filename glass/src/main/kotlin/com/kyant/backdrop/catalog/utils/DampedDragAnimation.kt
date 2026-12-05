/*
 * Derived from AndroidLiquidGlass / Backdrop 2.0.1
 * (https://github.com/Kyant0/AndroidLiquidGlass), commit
 * 65ab177e90e5c1d8c62e70cf7755841982da65f6, Apache License 2.0.
 * Changed by AM++: tap-only native reselection, independent pressed Y scale,
 * and cancellation of obsolete motion/press jobs with complete release cleanup.
 * Tab flex adapted from Glasmio, Copyright 2026 NEORUAA and contributors.
 * See backdrop/UPSTREAM.md and THIRD_PARTY_NOTICES.md.
 */

package com.kyant.backdrop.catalog.utils

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FloatSpringSpec
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.util.lerp
import dev.amenhancer.glass.GlassPressGeometry
import androidx.compose.animation.core.spring
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sign
import kotlin.math.tanh
import kotlin.time.Clock

class DampedDragAnimation(
    private val animationScope: CoroutineScope,
    val initialValue: Float,
    val valueRange: ClosedRange<Float>,
    val visibilityThreshold: Float,
    val initialScale: Float,
    val pressedScale: Float,
    val onDragStarted: DampedDragAnimation.(position: Offset) -> Unit,
    val onDragStopped: DampedDragAnimation.() -> Unit,
    val onDrag: DampedDragAnimation.(size: IntSize, dragAmount: Offset) -> Unit,
    // AM++: observe a completed tap on the floating indicator for native tab reselection.
    val onTap: (() -> Unit)? = null,
    val pressedScaleY: Float = pressedScale,
    private val tabSizeDp: (() -> Size)? = null,
) {

    private val valueAnimationSpec =
        spring(1f, 1000f, visibilityThreshold)
    private val tabTrackSpec = GlassPressGeometry.responseSpring(.85f, .20f, visibilityThreshold)
    private val tabSettleSpec = GlassPressGeometry.responseSpring(.85f, .40f, visibilityThreshold)
    private val velocityAnimationSpec =
        spring(0.5f, 300f, visibilityThreshold * 10f)
    private val pressProgressAnimationSpec =
        if (tabSizeDp != null) GlassPressGeometry.responseSpring(1f, .25f) else spring(1f, 1000f, .001f)
    private val scaleXAnimationSpec =
        spring(0.6f, 250f, 0.001f)
    private val scaleYAnimationSpec =
        spring(0.7f, 250f, 0.001f)

    private val valueAnimation =
        Animatable(initialValue, visibilityThreshold)
    private var latestTargetValue by mutableFloatStateOf(initialValue)
    private val velocityAnimation =
        Animatable(0f, 5f)
    private val pressProgressAnimation =
        Animatable(0f, 0.001f)
    private val scaleXAnimation =
        Animatable(initialScale, 0.001f)
    private val scaleYAnimation =
        Animatable(initialScale, 0.001f)

    private var motionJob: Job? = null
    private var velocityJob: Job? = null
    private var pressJob: Job? = null
    private var releaseJob: Job? = null
    private var velocityGeneration = 0

    private val velocityTracker = VelocityTracker()
    private var flexJob: Job? = null
    private var tracking = false
    private var pressing by mutableStateOf(false)
    private var flex by mutableStateOf(Offset(1f, 1f))
    var flexDriftDp by mutableFloatStateOf(0f)
        private set


    val value: Float get() = valueAnimation.value
    val progress: Float get() = (value - valueRange.start) / (valueRange.endInclusive - valueRange.start)
    val targetValue: Float get() = latestTargetValue
    val pressProgress: Float get() = pressProgressAnimation.value
    val isInMotion: Boolean
        get() = pressing || pressProgress > .001f || valueAnimation.isRunning ||
            flex.x != 1f || flex.y != 1f || flexDriftDp != 0f
    val scaleX: Float get() = if (tabSizeDp == null) scaleXAnimation.value else flex.x
    val scaleY: Float get() = if (tabSizeDp == null) scaleYAnimation.value else flex.y
    val velocity: Float get() = velocityAnimation.value

    val modifier: Modifier = Modifier.pointerInput(Unit) {
        var distance = 0f
        inspectDragGestures(
            onDragStart = { down ->
                distance = 0f
                onDragStarted(down.position)
                press()
            },
            onDragEnd = {
                onDragStopped()
                if (distance <= viewConfiguration.touchSlop) onTap?.invoke()
                release()
            },
            onDragCancel = {
                onDragStopped()
                release()
            }
        ) { change, dragAmount ->
            distance += dragAmount.getDistance()
            onDrag(size, dragAmount)
        }
    }

    fun press() {
        pressing = true
        releaseJob?.cancel()
        pressJob?.cancel()
        val generation = ++velocityGeneration
        velocityJob?.cancel()
        velocityTracker.resetTracking()
        velocityJob = animationScope.launch {
            if (generation == velocityGeneration) resetVelocity()
        }
        pressJob = animationScope.launch {
            launch { pressProgressAnimation.animateTo(1f, pressProgressAnimationSpec) }
            if (tabSizeDp == null) {
                launch { scaleXAnimation.animateTo(pressedScale, scaleXAnimationSpec) }
                launch { scaleYAnimation.animateTo(pressedScaleY, scaleYAnimationSpec) }
            }

        }
    }

    fun release() {
        releaseJob?.cancel()
        releaseJob = animationScope.launch {
            withFrameNanos { }
            tracking = false
            if (tabSizeDp != null) {
                snapshotFlow {
                    // The critical .25 s response reaches this progress at about .22 s.
                    pressProgress >= .973f &&
                        abs(valueAnimation.value - targetValue) * tabSizeDp().width <= 8f
                }.first { it }
            } else if (value != targetValue) {
                val threshold = (valueRange.endInclusive - valueRange.start) * 0.025f
                snapshotFlow { abs(valueAnimation.value - targetValue) }
                    .first { it < threshold }
            }
            // Invalidate queued drag-frame writes before returning to the idle shape.
            velocityGeneration++
            velocityJob?.cancelAndJoin()
            pressJob?.cancelAndJoin()
            coroutineScope {
                launch { resetVelocity() }
                launch {
                    pressProgressAnimation.animateTo(0f, pressProgressAnimationSpec)
                    pressProgressAnimation.snapTo(0f)
                }
                launch {
                    scaleXAnimation.animateTo(initialScale, scaleXAnimationSpec)
                    scaleXAnimation.snapTo(initialScale)
                }
                launch {
                    scaleYAnimation.animateTo(initialScale, scaleYAnimationSpec)
                    scaleYAnimation.snapTo(initialScale)
                }
            }
            pressing = false
        }
    }

    fun updateValue(value: Float) {
        val targetValue = value.coerceIn(valueRange)
        latestTargetValue = targetValue
        val generation = velocityGeneration
        tracking = true
        startTabFlex()
        motionJob = animationScope.launch {
            // Retarget the running spring through Animatable's own cancellation.
            // Eager cancellation on every move discards its frame time and velocity.
            if (generation == velocityGeneration) {
                if (tabSizeDp == null) {
                    valueAnimation.animateTo(targetValue, valueAnimationSpec) { updateVelocity(generation) }
                } else valueAnimation.animateTo(targetValue, tabTrackSpec)
            }
        }
    }

    fun animateToValue(value: Float) {
        val targetValue = value.coerceIn(valueRange)
        latestTargetValue = targetValue
        val settleVelocity = if (tabSizeDp == null) 0f else valueAnimation.velocity
        beginSettling()
        press()
        tracking = false
        startTabFlex()
        motionJob = animationScope.launch {
            coroutineScope {
                launch {
                    val spec = if (tabSizeDp == null) valueAnimationSpec else tabSettleSpec
                    valueAnimation.animateTo(targetValue, spec, initialVelocity = settleVelocity)
                }
                // Always reset, even when a pending velocity write has not started yet.
                launch { resetVelocity() }
            }
        }
        release()
    }

    private fun startTabFlex() {
        val tabSize = tabSizeDp ?: return
        if (flexJob?.isActive == true) return
        flexJob = animationScope.launch {
            var lastFrame = 0L
            var filteredPosition = value * tabSize().width
            var speed = 0f
            var acceleration = 0f
            var xVelocity = 0f
            var yVelocity = 0f
            var driftVelocity = 0f
            var settled = false
            val motion = coroutineContext[MotionDurationScale]
            var damping = Float.NaN
            var response = Float.NaN
            var spring = FloatSpringSpec(1f, GlassPressGeometry.stiffness(.50f))
            while (!settled) withFrameNanos { frame ->
                val durationScale = motion?.scaleFactor ?: 1f
                if (durationScale == 0f) {
                    flex = Offset(1f, 1f)
                    flexDriftDp = 0f
                    settled = true
                } else if (lastFrame != 0L) {
                    val dt = ((frame - lastFrame) / 1e9f / durationScale).coerceIn(.0001f, .1f)
                    val blend = 1f - .7f.pow(dt * 60f)
                    val size = tabSize()
                    val position = value * size.width
                    val next = lerp(filteredPosition, position, blend)
                    val nextSpeed = lerp(speed, (next - filteredPosition) / dt, blend)
                    acceleration = lerp(acceleration, (abs(nextSpeed) - abs(speed)) / dt, blend)
                    speed = nextSpeed
                    filteredPosition = next
                    val moving = valueAnimation.isRunning || abs(position - next) > .01f ||
                        abs(speed) > .1f || abs(acceleration) > 2f
                    val width = (size.width + 16f * pressProgress).coerceAtLeast(1f)
                    val height = (size.height + 16f * pressProgress).coerceAtLeast(1f)
                    val fraction = ((minOf(width, height) - 37f) / 33f).coerceIn(0f, 1f)
                    val points = lerp(10f, 100f, fraction)
                    val stretch = minOf(lerp(1.10f, 1.15f, fraction), 1f + points / width)
                    val squeeze = maxOf(lerp(.90f, .75f, fraction), 1f - points / height)
                    val force = if (moving) acceleration / lerp(2000f, 2500f, fraction) else 0f
                    val x = softClamp(lerp(1f, stretch, force),
                        maxOf(lerp(.90f, .75f, fraction), 1f - points / width), stretch)
                    val y = softClamp(lerp(1f, squeeze, force), squeeze,
                        minOf(lerp(1.10f, 1.15f, fraction), 1f + points / height))
                    val drift = (1f - x) * .5f * width * sign(speed)
                    val nextDamping = lerp(.56f, if (tracking) .90f else 1f, fraction)
                    val nextResponse = lerp(.444f, .50f, fraction)
                    if (damping != nextDamping || response != nextResponse) {
                        damping = nextDamping
                        response = nextResponse
                        spring = FloatSpringSpec(damping, GlassPressGeometry.stiffness(response))
                    }
                    val nanos = (dt * 1e9f).toLong()
                    val current = flex
                    val currentDrift = flexDriftDp
                    flex = Offset(spring.getValueFromNanos(nanos, current.x, x, xVelocity),
                        spring.getValueFromNanos(nanos, current.y, y, yVelocity))
                    flexDriftDp = spring.getValueFromNanos(nanos, currentDrift, drift, driftVelocity)
                    xVelocity = spring.getVelocityFromNanos(nanos, current.x, x, xVelocity)
                    yVelocity = spring.getVelocityFromNanos(nanos, current.y, y, yVelocity)
                    driftVelocity = spring.getVelocityFromNanos(nanos, currentDrift, drift, driftVelocity)
                    settled = !moving && abs(flex.x - 1f) < .001f && abs(flex.y - 1f) < .001f &&
                        abs(xVelocity) < .015f && abs(yVelocity) < .015f &&
                        abs(flexDriftDp) < .05f && abs(driftVelocity) < .5f
                    if (settled) {
                        flex = Offset(1f, 1f)
                        flexDriftDp = 0f
                    }
                }
                lastFrame = frame
            }
        }
    }

    private fun softClamp(value: Float, lower: Float, upper: Float): Float {
        val margin = (upper - lower) / 3f
        return when {
            value > upper -> upper + margin * tanh((value - upper) / margin * .55f)
            value < lower -> {
                val floor = lower - margin
                floor + margin * (tanh((value - floor) / margin * .55f - .55f) + 1f)
            }
            else -> value
        }
    }

    private fun beginSettling() {
        velocityGeneration++
        motionJob?.cancel()
        velocityJob?.cancel()
    }

    private suspend fun resetVelocity() {
        velocityAnimation.animateTo(0f, velocityAnimationSpec)
        velocityAnimation.snapTo(0f)
    }

    private fun updateVelocity(generation: Int) {
        if (generation != velocityGeneration) return
        velocityTracker.addPosition(
            Clock.System.now().toEpochMilliseconds(),
            Offset(value, 0f)
        )
        val targetVelocity = velocityTracker.calculateVelocity().x / (valueRange.endInclusive - valueRange.start)
        velocityJob = animationScope.launch {
            if (generation == velocityGeneration) {
                velocityAnimation.animateTo(targetVelocity, velocityAnimationSpec)
            }
        }
    }
}
