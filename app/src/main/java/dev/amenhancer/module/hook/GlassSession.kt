package dev.amenhancer.module.hook

import android.view.MotionEvent
import android.widget.FrameLayout
import dev.amenhancer.module.model.ModuleSettings

internal interface GlassSession : AutoCloseable {
    val miniRoot: FrameLayout?
    val playerBehavior: Any?
    val activated: Boolean

    fun attachAvailableViews()
    fun onSlide(progress: Float)
    fun observeNativePeek(height: Int)
    fun peekHeight(): Int
    fun redirectedPadding(view: Any?): Int?
    fun redirectedLayerAlpha(view: Any?, alpha: Float): Float?
    fun observeTouch(event: MotionEvent)
    fun updateGlassMaterial(settings: ModuleSettings)
    fun foreground(active: Boolean)
    override fun close()
}
