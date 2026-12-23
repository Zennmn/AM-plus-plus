package dev.amenhancer.player

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.IntSize
import dev.amenhancer.player.contract.PlayerArtworkState
import dev.amenhancer.player.contract.PlayerQueueItem
import dev.amenhancer.player.contract.PlayerQueueSnapshot
import dev.amenhancer.player.sheet.TrackSwipeVelocityPx
import dev.amenhancer.player.sheet.miniPlayerSwipeDirection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs

/** Measure against the initiating viewport. Other viewports use the same page fraction. */
internal class PlayerTrackSwipeState(private val scope: CoroutineScope) {
    var fraction by mutableFloatStateOf(0f)
        private set
    var captured by mutableStateOf<List<PlayerQueueItem?>?>(null)
        private set
    var dragging by mutableStateOf(false)
        private set
    private var pendingTarget: Long? = null
    private var settling: Job? = null

    fun begin(queue: PlayerQueueSnapshot, artwork: PlayerArtworkState? = null): Boolean {
        val current = queue.current ?: return false
        if (dragging || pendingTarget != null) return false
        settling?.cancel()
        fraction = 0f
        captured = listOf(queue.previous, current.copy(artwork = artwork ?: current.artwork), queue.next)
        dragging = true
        return true
    }

    fun drag(distance: Float, width: Int): Boolean {
        val pages = captured ?: return false
        fraction = (distance / width).coerceIn(-1f, 1f)
        return abs(fraction) >= .5f && pages[if (fraction < 0f) 2 else 0] != null
    }

    fun offset(page: Int, width: Float) = (fraction + (page - 1)) * width

    fun reconcile(queue: PlayerQueueSnapshot) {
        val pages = captured ?: return
        val origin = pages[1]?.queueId
        val target = pendingTarget
        if (target != null) {
            if (queue.currentQueueId != origin && queue.currentQueueId != target) reset()
        } else if (origin != queue.currentQueueId ||
            pages[0]?.queueId != queue.previous?.queueId || pages[2]?.queueId != queue.next?.queueId) {
            // Keep ownership until the pointer goes up, even if its preview has become stale.
            settling?.cancel()
            fraction = 0f
            captured = null
        }
    }

    fun settle(
        direction: Int, queue: () -> PlayerQueueSnapshot,
        skip: (currentId: Long, targetId: Long, forward: Boolean) -> Unit,
        onConfirmed: () -> Unit,
    ) {
        if (!dragging) return
        dragging = false
        val pages = captured ?: return
        val current = checkNotNull(pages[1]?.queueId)
        val forward = direction > 0
        val live = queue()
        val target = pages[direction + 1]?.queueId?.takeIf {
            direction != 0 && live.currentQueueId == current && it == (if (forward) live.next else live.previous)?.queueId
        }
        pendingTarget = target
        if (target != null) skip(current, target, forward)
        settling = scope.launch {
            val confirmation = target?.let {
                async {
                    val confirmed = withTimeoutOrNull(750) {
                        snapshotFlow { queue().currentQueueId == target }.first { it }
                    }
                    if (confirmed == true) onConfirmed()
                }
            }
            animate(fraction, if (target == null) 0f else -direction.toFloat(), animationSpec = tween(180)) { value, _ ->
                fraction = value
            }
            confirmation?.await()
            resetPosition()
        }
    }

    fun reset() {
        settling?.cancel()
        dragging = false
        resetPosition()
    }

    private fun resetPosition() {
        pendingTarget = null
        fraction = 0f
        captured = null
    }
}

internal fun trackSwipeAxis(delta: Offset, slop: Float): SliderAxis =
    if (maxOf(abs(delta.x), abs(delta.y)) <= slop) SliderAxis.Waiting else sliderAxis(delta, slop)

@Composable
internal fun Modifier.trackSwipeGesture(
    ui: PlayerUi, enabled: Boolean, requireUnconsumedDown: Boolean = false,
    pageWidth: (IntSize, Offset) -> Int = { size, _ -> size.width },
): Modifier {
    val currentUi by rememberUpdatedState(ui)
    val canSwipe by rememberUpdatedState(enabled)
    val widthAt by rememberUpdatedState(pageWidth)
    val haptics by rememberUpdatedState(LocalHapticFeedback.current)
    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val motion = ui.trackSwipe
    return onGloballyPositioned { coordinates = it }.pointerInput(motion) {
        fun rootPosition(position: Offset) = coordinates?.takeIf { it.isAttached }?.localToRoot(position) ?: position
        fun settle(direction: Int, quick: Boolean = false) = motion.settle(direction, { currentUi.state.queue }, currentUi.actions::swipeTrack) {
            if (quick) haptics.performHapticFeedback(HapticFeedbackType.GestureEnd)
        }
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = requireUnconsumedDown)
            if (!canSwipe) return@awaitEachGesture
            val width = widthAt(size, down.position)
            if (width <= 0) return@awaitEachGesture
            val origin = rootPosition(down.position)
            val tracker = VelocityTracker().apply { addPosition(down.uptimeMillis, origin) }
            var horizontal = false
            var finished = false
            var thresholdReached = false
            try {
                while (true) {
                    val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                    val position = rootPosition(change.position)
                    tracker.addPosition(change.uptimeMillis, position)
                    if (!change.pressed) {
                        if (horizontal) {
                            change.consume()
                            val velocity = tracker.calculateVelocity().x
                            settle(miniPlayerSwipeDirection(motion.fraction * width, width, velocity),
                                abs(velocity) >= TrackSwipeVelocityPx)
                            finished = true
                        }
                        break
                    }
                    if (change.isConsumed) break
                    val distance = position - origin
                    if (!horizontal) {
                        when (trackSwipeAxis(distance, viewConfiguration.touchSlop)) {
                            SliderAxis.Waiting -> continue
                            SliderAxis.Vertical -> break
                            SliderAxis.Horizontal -> Unit
                        }
                        val player = currentUi
                        val current = player.state.artwork
                        val bitmap = player.artwork.displayedBitmap.takeIf { player.artwork.track?.first == current.queueId }
                            ?: current.bitmap
                        if (!canSwipe || !motion.begin(player.state.queue, bitmap?.let { current.copy(bitmap = it) })) break
                        horizontal = true
                    }
                    change.consume()
                    val reached = motion.drag(distance.x, width)
                    if (reached && !thresholdReached) haptics.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                    thresholdReached = reached
                }
            } finally {
                if (horizontal && !finished) settle(0)
            }
        }
    }
}
