package dev.amenhancer.module.hook.tabletmedia

import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.view.Gravity
import android.widget.ImageView
import dev.amenhancer.module.host.OwnedHostProperty

/** Styles the existing menu anchor while leaving its listener and image tint with the host. */
internal class TabletTranslationButton(
    val view: ImageView, iconId: Int, val size: Int, circleSize: Int, iconSize: Int,
) : AutoCloseable {
    private val image = OwnedHostProperty({ view.drawable }, view::setImageDrawable)
    private val background = OwnedHostProperty({ view.background }, ::setBackground)
    private val dimensions = OwnedHostProperty({
        val params = view.layoutParams
        Triple(params, params.width, params.height)
    }, { (params, width, height) ->
        params.width = width
        params.height = height
        view.layoutParams = params
    })
    private val zOrder = OwnedHostProperty({ view.translationZ }, { view.translationZ = it })
    private val circle = GradientDrawable().apply { shape = GradientDrawable.OVAL }
    private val icon = view.resources.getDrawable(iconId, view.context.theme).mutate()
    private val style = LayerDrawable(arrayOf(circle, icon)).apply {
        setLayerSize(0, circleSize, circleSize)
        setLayerSize(1, iconSize, iconSize)
        setLayerGravity(0, Gravity.CENTER)
        setLayerGravity(1, Gravity.CENTER)
    }
    private var active: Boolean? = null

    fun show(translationActive: Boolean) {
        if (active != translationActive) {
            active = translationActive
            circle.setColor(if (translationActive) Color.WHITE else 0x66000000)
            icon.setTint(if (translationActive) 0xff202020.toInt() else Color.WHITE)
        }
        if (view.drawable != null) image.set(null)
        if (view.background !== style) background.set(style)
        if (view.translationZ < .01f) zOrder.set(.01f)
        val params = view.layoutParams
        if (params.width != size || params.height != size) dimensions.set(Triple(params, size, size))
    }

    private fun setBackground(drawable: Drawable?) {
        // View can copy a background's padding into the host's existing insets.
        val relative = view.isPaddingRelative
        val padding = if (relative) Rect(view.paddingStart, view.paddingTop, view.paddingEnd, view.paddingBottom)
            else Rect(view.paddingLeft, view.paddingTop, view.paddingRight, view.paddingBottom)
        view.background = drawable
        if (relative) view.setPaddingRelative(padding.left, padding.top, padding.right, padding.bottom)
        else view.setPadding(padding.left, padding.top, padding.right, padding.bottom)
    }

    override fun close() {
        zOrder.close()
        dimensions.close()
        background.close()
        image.close()
    }
}
