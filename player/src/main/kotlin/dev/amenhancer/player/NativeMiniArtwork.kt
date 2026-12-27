package dev.amenhancer.player

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Shader
import android.graphics.drawable.ShapeDrawable
import android.view.View
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.kyant.shapes.RoundedRectangle
import dev.amenhancer.player.sheet.ArtworkFrame
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Bound by the session even when the full player has no visible composition. */
class NativeMiniArtwork(private val scope: CoroutineScope) : AutoCloseable {
    /** Null leaves geometry to the Compose Mini when there is no native slot. */
    var displayedAspect by mutableStateOf<Float?>(null)
        private set
    private var slot: View? = null
    private var owner: View? = null
    private var image: Bitmap? = null
    private var generation = 0
    private var radius = 0f
    private var analysis: Job? = null
    private var remove: (() -> Unit)? = null

    fun update(view: View?, bitmap: Bitmap?, radiusPx: Float, trimBlackBars: Boolean = false) {
        val parent = view?.parent as? View
        if (view == null || parent == null) return close()
        // Test the setting before the identity shortcut so disabling it restores the same square immediately.
        if (bitmap == null || bitmap.isRecycled || (!trimBlackBars && bitmap.width == bitmap.height) ||
            (bitmap.config == Bitmap.Config.HARDWARE && !view.isHardwareAccelerated)) {
            if (image != null) close()
            displayedAspect = 1f
            return
        }
        if (slot === view && owner === parent && image === bitmap && generation == bitmap.generationId &&
            radius == radiusPx && (remove == null || view.alpha == 0f)) return
        close()
        slot = view
        owner = parent
        image = bitmap
        generation = bitmap.generationId
        radius = radiusPx
        displayedAspect = 1f
        analysis = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val region = artworkContent(bitmap, trimBlackBars)
            val aspect = bitmap.cardAspect(region)
            if (aspect == 1f || view.parent !== parent || bitmap.generationId != generation) return@launch

            // Use the parent overlay so the slot's own background, foreground, shadow and
            // outline all disappear together, without changing layout or touch handling.
            val alpha = view.alpha
            val picture = MiniPicture(view, bitmap, region, aspect, radiusPx)
            picture.paint.alpha = (alpha * 255).roundToInt()
            picture.updateBounds()
            val listener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> picture.updateBounds() }
            view.addOnLayoutChangeListener(listener)
            parent.overlay.add(picture)
            view.alpha = 0f
            displayedAspect = aspect
            remove = {
                parent.overlay.remove(picture)
                view.removeOnLayoutChangeListener(listener)
                if (view.alpha == 0f) view.alpha = alpha
            }
        }
    }

    override fun close() {
        analysis?.cancel()
        analysis = null
        remove?.invoke()
        remove = null
        slot = null
        owner = null
        image = null
        displayedAspect = null
    }
}

private class MiniPicture(
    private val slot: View, private val bitmap: Bitmap, private val region: Rect,
    private val aspect: Float, private val radius: Float,
) : ShapeDrawable() {
    private val sampler = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
    private val path = Path()
    private var origin = Offset.Zero

    fun updateBounds() {
        val size = Size(slot.width.toFloat(), slot.height.toFloat())
        if (size.isEmpty()) return
        val card = ArtworkFrame(Rect(Offset.Zero, size), radius).fitMiniArtwork(aspect)
        origin = card.bounds.topLeft
        val target = Size(card.bounds.width.roundToInt().toFloat(), card.bounds.height.roundToInt().toFloat())
        val source = Size(bitmap.width.toFloat(), bitmap.height.toFloat())
        val dest = artworkDestination(source, region, target)
        sampler.setLocalMatrix(Matrix().apply {
            val scale = dest.width / source.width
            setScale(scale, scale)
            postTranslate(dest.left, dest.top)
        })
        paint.shader = sampler
        paint.isFilterBitmap = true
        path.reset()
        path.addOutline(RoundedRectangle(card.radius.dp).createOutline(target, LayoutDirection.Ltr, Density(1f)))
        setBounds(slot.left, slot.top, slot.right, slot.bottom)
    }

    override fun draw(canvas: Canvas) {
        // captureMini hides the whole slot when recording the text and controls.
        if (slot.visibility != View.VISIBLE || bitmap.isRecycled || slot.width == 0 || slot.height == 0) return
        if (bitmap.config == Bitmap.Config.HARDWARE && !canvas.isHardwareAccelerated) return
        val save = canvas.save()
        canvas.translate(slot.left.toFloat(), slot.top.toFloat())
        canvas.concat(slot.matrix)
        canvas.translate(origin.x, origin.y)
        canvas.drawPath(path.asAndroidPath(), paint)
        canvas.restoreToCount(save)
    }
}
