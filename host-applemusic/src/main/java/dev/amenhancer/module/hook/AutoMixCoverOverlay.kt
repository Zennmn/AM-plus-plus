package dev.amenhancer.module.hook

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView

/** The live card continues rendering the incoming image underneath this outgoing-only layer. */
internal class AutoMixCoverOverlay(
    private val card: ViewGroup,
    private val image: ImageView,
    private val video: TextureView,
) : Drawable(), View.OnAttachStateChangeListener {
    private val outline = Outline()
    private val outlineRect = Rect()
    private val layer = AutoMixCoverLayer()
    private var installed = false
    private var radius = 0f

    init { card.addOnAttachStateChangeListener(this) }

    /** Called within the owning pane's pre-draw. Snapshot work happens only on image changes. */
    fun update(handoffMs: Long?, nowMs: Long): Boolean {
        if (!card.isAttachedToWindow || !card.isShown || card.alpha <= .05f ||
            (video.isShown && video.alpha > .01f)) return false
        val current = (image.drawable as? BitmapDrawable)?.bitmap?.takeIf {
            image.isShown && image.alpha >= .99f && !it.isRecycled && it.width >= 32 && it.height >= 32
        }
        if (!layer.update(current, handoffMs, nowMs)) return false
        if (!layer.showing) return true

        val provider = card.outlineProvider ?: return false
        outline.setEmpty()
        provider.getOutline(card, outline)
        if (!outline.getRect(outlineRect) || outlineRect.isEmpty) return false
        radius = outline.radius
        if (!installed || bounds != outlineRect) {
            setBounds(outlineRect)
        }
        if (!installed) {
            card.overlay.add(this)
            installed = true
        }
        invalidateSelf()
        return true
    }

    fun close() {
        card.removeOnAttachStateChangeListener(this)
        releaseLayer()
    }

    private fun releaseLayer() {
        if (installed) card.overlay.remove(this)
        installed = false
        layer.close()
    }

    override fun onViewAttachedToWindow(v: View) = Unit
    override fun onViewDetachedFromWindow(v: View) = releaseLayer()

    override fun draw(canvas: Canvas) {
        layer.draw(canvas, bounds.left.toFloat(), bounds.top.toFloat(), bounds.right.toFloat(), bounds.bottom.toFloat(), radius)
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit
    @Deprecated("Drawable opacity is advisory")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
