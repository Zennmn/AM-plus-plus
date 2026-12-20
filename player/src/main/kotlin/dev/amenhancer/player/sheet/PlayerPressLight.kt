package dev.amenhancer.player.sheet

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Keep the highlight in the original mini's local coordinates during expansion. */
internal class PlayerPressLight(private val scope: CoroutineScope) {
    private var position by mutableStateOf<Offset?>(null)
    private var fade by mutableStateOf<Animatable<Float, *>?>(null)
    private var job: Job? = null
    private var lastRadius = 0f
    private var gradient: Brush? = null

    fun capture(point: Offset) {
        job?.cancel()
        fade = null
        position = point
    }

    fun move(point: Offset) {
        if (position != null) position = point
    }

    fun release() {
        if (position == null) return
        val animation = Animatable(1f)
        fade = animation
        job = scope.launch {
            animation.animateTo(0f, spring(stiffness = PlayerSheetStiffness))
            position = null
        }
    }

    fun draw(scope: DrawScope, source: Rect, progress: () -> Float, offset: () -> Offset) = with(scope) {
        val point = position ?: return@with
        val amount = playerPressHighlightAlpha(progress()) * (fade?.value ?: 1f)
        if (amount > 0f) {
            val radius = source.height * 1.6f
            val brush = gradient?.takeIf { radius == lastRadius } ?: Brush.radialGradient(
                listOf(Color.White.copy(alpha = 0.22f), Color.Transparent), Offset.Zero, radius,
            ).also {
                gradient = it
                lastRadius = radius
            }
            val origin = offset() + point
            translate(origin.x, origin.y) {
                drawRect(brush, topLeft = -point, size = source.size, alpha = amount)
            }
        }
    }
}
