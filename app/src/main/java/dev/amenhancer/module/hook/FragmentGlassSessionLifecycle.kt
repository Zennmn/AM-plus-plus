package dev.amenhancer.module.hook

import android.app.Activity
import android.view.MotionEvent
import androidx.annotation.RequiresApi
import com.kyant.backdrop.backdrops.ViewBackdrop
import dev.amenhancer.module.model.ModuleSettings

internal interface FragmentGlassSessionLifecycle : AutoCloseable {
    val activity: Activity
    fun syncAnchors(snapshot: FragmentPlayerSurfaceSnapshot)
    fun prepareChrome(): FragmentChromeState
    @RequiresApi(33)
    fun prepareCapture(): ViewBackdrop?
    /** Return the still drawable replacements after local layout and capture. */
    fun publish(state: FragmentChromeState): FragmentChromeState
    val waitForLayout: Boolean get() = false
    /** Null leaves native mini controls and player-open gestures with the host. */
    fun observeMiniTouch(event: MotionEvent): Boolean? = null
    /** Root observation runs once before child dispatch; phone scroll collapse never consumes it. */
    fun observeContentTouch(event: MotionEvent): Boolean? = null
    fun updateGlassMaterial(settings: ModuleSettings)
    fun foreground(active: Boolean)
}
