package dev.amenhancer.player.sheet

import android.graphics.Bitmap
import android.graphics.Picture
import android.graphics.Rect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.toIntSize

/** Freeze mini content once per transition. The full player and its background stay live. */
internal class PlayerSheetCaptures {
    private var recorded: IntSize? = null

    private var shared = false
    fun shouldCapture(size: IntSize, sharing: Boolean = false) = recorded != size || shared != sharing
    fun markCaptured(size: IntSize, sharing: Boolean = false) {
        recorded = size
        shared = sharing
    }
}

internal fun Modifier.nativeMini(snapshot: Bitmap) = drawBehind {
    // The session may have released this capture before the next composition is applied.
    if (!snapshot.isRecycled) drawImage(snapshot.asImageBitmap(), dstSize = size.toIntSize())
}

internal fun Modifier.nativeMini(recording: Picture) = drawBehind {
    drawContext.canvas.nativeCanvas.drawPicture(recording, Rect(0, 0, size.width.toInt(), size.height.toInt()))
}

@Composable
internal fun captureMini(transitioning: Boolean, artwork: SheetArtwork?): Modifier {
    if (!transitioning) return Modifier
    val layer = rememberGraphicsLayer()
    val captures = remember(layer) { PlayerSheetCaptures() }
    return Modifier.drawWithContent {
        val dimensions = size.toIntSize()
        val sharing = artwork?.sharing == true
        if (captures.shouldCapture(dimensions, sharing)) {
            layer.record { this@drawWithContent.drawContent() }
            captures.markCaptured(dimensions, sharing)
        }
        drawLayer(layer)
    }
}
