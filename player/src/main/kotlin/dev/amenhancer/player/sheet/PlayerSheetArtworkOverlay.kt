package dev.amenhancer.player.sheet

import android.graphics.Bitmap
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics

import com.kyant.shapes.RoundedRectangle
import dev.amenhancer.player.ArtworkImage

data class ArtworkFrame(val bounds: Rect, val radius: Float, val shadow: Float = 0f, val opacity: Float = 1f)

internal class ArtworkAnchor {
    private var slot: LayoutCoordinates? = null
    private var local by mutableStateOf(Rect.Zero)
    private var transform by mutableStateOf<((Rect) -> ArtworkFrame)?>(null)
    val frame get() = if (local.isUsable()) transform?.invoke(local) else null

    fun slotModifier() = Modifier.onPlaced { slot = it }

    @Composable
    fun Image(modifier: Modifier, artwork: SheetArtwork, placement: (Rect) -> ArtworkFrame) {
        SideEffect { transform = placement }
        DisposableEffect(this) {
            onDispose {
                local = Rect.Zero
                transform = null
            }
        }
        Box(modifier.onGloballyPositioned { image ->
            // Measure before the endpoint transform, relative to the settled slot. Shell scale cancels.
            local = slot?.takeIf { it.isAttached }?.localBoundingBoxOf(image, clipBounds = false) ?: Rect.Zero
        }) {
            ArtworkLayer(artwork.bitmap, Modifier.fillMaxSize()) { size ->
                if (artwork.sharing) null else placement(Rect(Offset.Zero, size))
            }
        }
    }
}

internal class SheetArtwork(val sheet: PlayerSheetState) {
    val mini = ArtworkAnchor()
    val full = ArtworkAnchor()
    var bitmap by mutableStateOf<Bitmap?>(null)
    var track by mutableStateOf<Pair<Long?, String?>?>(null)
    val fullActive by derivedStateOf { playerFullContentActive(sheet.morphProgress) }
    val startFrame get() = sheet.geometry.nativeArtwork ?: mini.frame?.let {
        it.copy(bounds = it.bounds.translate(sheet.geometry.miniContentBounds.topLeft))
    }
    val sharing by derivedStateOf {
        sheet.transitioning && startFrame?.bounds?.isUsable() == true &&
            (sheet.geometry.nativeArtwork != null || full.frame?.bounds?.isUsable() == true)
    }
}

@Composable
internal fun PlayerSheetArtworkOverlay(artwork: SheetArtwork) {
    val sheet = artwork.sheet
    val chrome = sheet.geometry
    val host = chrome.hostBounds
    val side = with(LocalDensity.current) { minOf(host.width, host.height).toDp() }
    Box(Modifier.fillMaxSize().clearAndSetSemantics { }, contentAlignment = AbsoluteAlignment.TopLeft) {
        ArtworkLayer(artwork.bitmap, Modifier.size(side)) {
            val start = artwork.startFrame
            if (!artwork.sharing || start == null) return@ArtworkLayer null
            val frame = sheet.frame
            // Keep the native cover opaque and attached to the shell until the full slot is placed.
            val end = artwork.full.frame ?: return@ArtworkLayer start.copy(bounds = start.bounds.translate(
                frame.bounds.topLeft - chrome.miniMaterialBounds.topLeft))
            val p = frame.morphProgress.coerceIn(0f, 1f)
            val rect = playerArtworkRect(start.bounds,
                end.bounds.translate(host.topLeft), chrome.miniMaterialBounds, host, frame)
            ArtworkFrame(rect, mix(start.radius, end.radius, p), mix(start.shadow, end.shadow, p),
                mix(1f, end.opacity, p))
        }
    }
}

/** Keep the analytic shadow outside the continuous image clip on both sides of the handoff. */
@Composable
private fun ArtworkLayer(bitmap: Bitmap?, modifier: Modifier, frame: (Size) -> ArtworkFrame?) {
    Box(modifier.graphicsLayer {
        val pose = frame(size)
        if (pose == null || !pose.bounds.isUsable()) {
            alpha = 0f
            shadowElevation = 0f
            return@graphicsLayer
        }
        transformOrigin = TransformOrigin(0f, 0f)
        translationX = pose.bounds.left
        translationY = pose.bounds.top
        scaleX = pose.bounds.width / size.width
        scaleY = pose.bounds.height / size.height
        alpha = pose.opacity
        shape = RoundedCornerShape((pose.radius / scaleX).toDp())
        shadowElevation = pose.shadow / scaleX
    }) {
        ArtworkImage(bitmap, Modifier.fillMaxSize().graphicsLayer {
            val pose = frame(size) ?: return@graphicsLayer
            if (pose.bounds.isUsable()) {
                shape = RoundedRectangle((pose.radius * size.width / pose.bounds.width).toDp())
                clip = true
            }
        })
    }
}
