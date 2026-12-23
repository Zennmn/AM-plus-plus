package dev.amenhancer.player.sheet

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import kotlin.math.abs

internal const val TrackSwipeVelocityPx = 500f

internal fun miniPlayerSwipeDirection(offset: Float, width: Int, velocity: Float): Int = when {
    width <= 0 -> 0
    abs(velocity) >= TrackSwipeVelocityPx -> if (velocity < 0f) 1 else -1
    abs(offset) >= width / 2f -> if (offset < 0f) 1 else -1
    else -> 0
}

/** Attach to the metadata viewport. A null callback disables that direction. */
@Composable
internal fun Modifier.miniPlayerTrackSwipe(
    previous: (() -> Unit)?,
    next: (() -> Unit)?,
    onOffset: (Float) -> Unit,
    onRelease: () -> Unit,
    onThreshold: () -> Unit,
): Modifier {
    val update by rememberUpdatedState(onOffset)
    val release by rememberUpdatedState(onRelease)
    val feedback by rememberUpdatedState(onThreshold)
    val back by rememberUpdatedState(previous)
    val forward by rememberUpdatedState(next)
    return pointerInput(Unit) {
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
            var notified = false
            fun moved() {
                update(offset)
                if (!notified && abs(offset) >= size.width / 2f && (if (offset < 0f) forward else back) != null) {
                    feedback()
                    notified = true
                }
            }
            try {
                moved()
                val released = horizontalDrag(start.id) { change ->
                    tracker.addPointerInputChange(change)
                    offset += change.positionChange().x
                    change.consume()
                    moved()
                }
                if (released) {
                    tracker.addPointerInputChange(currentEvent.changes.first())
                    val action = when (miniPlayerSwipeDirection(offset, size.width, tracker.calculateVelocity().x)) {
                        1 -> forward
                        -1 -> back
                        else -> null
                    }
                    if (action != null) {
                        if (!notified) feedback()
                        action()
                    }
                }
            } finally {
                release()
            }
        }
    }
}
