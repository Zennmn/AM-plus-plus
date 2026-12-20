package dev.amenhancer.player.sheet

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.toIntSize

/** Freeze mini content once per transition. The full player and its background stay live. */
internal class PlayerSheetCaptures {
    private var recorded: IntSize? = null

    fun shouldCapture(size: IntSize) = recorded != size
    fun markCaptured(size: IntSize) { recorded = size }
}

@Composable
internal fun captureMini(transitioning: Boolean): Modifier {
    if (!transitioning) return Modifier
    val layer = rememberGraphicsLayer()
    val captures = remember(layer) { PlayerSheetCaptures() }
    return Modifier.drawWithContent {
        val dimensions = size.toIntSize()
        if (captures.shouldCapture(dimensions)) {
            layer.record { this@drawWithContent.drawContent() }
            captures.markCaptured(dimensions)
        }
        drawLayer(layer)
    }
}
