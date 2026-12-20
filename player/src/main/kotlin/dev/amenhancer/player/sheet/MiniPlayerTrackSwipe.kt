package dev.amenhancer.player.sheet

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import kotlin.math.abs

internal fun miniPlayerSwipeDirection(offset: Float, width: Int, velocity: Float): Int = when {
    width <= 0 -> 0
    abs(velocity) >= 500f -> if (velocity < 0f) 1 else -1
    abs(offset) >= width / 2f -> if (offset < 0f) 1 else -1
    else -> 0
}

/** Attach to the metadata viewport. A null callback disables that direction. */
fun Modifier.miniPlayerTrackSwipe(
    previous: (() -> Unit)?,
    next: (() -> Unit)?,
    onOffset: (Float) -> Unit = {},
): Modifier = pointerInput(previous, next, onOffset) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val tracker = VelocityTracker()
        tracker.addPointerInputChange(down)
        val start = awaitHorizontalTouchSlopOrCancellation(down.id) { change, _ ->
            change.consume()
        } ?: return@awaitEachGesture
        // Slop selects the gesture axis. The half-width threshold uses the entire drag.
        var offset = start.position.x - down.position.x
        tracker.addPointerInputChange(start)
        try {
            onOffset(offset)
            val released = horizontalDrag(start.id) { change ->
                tracker.addPointerInputChange(change)
                offset += change.positionChange().x
                change.consume()
                onOffset(offset)
            }
            if (released) {
                tracker.addPointerInputChange(currentEvent.changes.first())
                when (miniPlayerSwipeDirection(offset, size.width, tracker.calculateVelocity().x)) {
                    1 -> next?.invoke()
                    -1 -> previous?.invoke()
                }
            }
        } finally {
            onOffset(0f)
        }
    }
}
