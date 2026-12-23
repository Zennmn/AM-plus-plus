package dev.amenhancer.module.hook

import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.ViewTreeObserver
import androidx.annotation.RequiresApi
import dev.amenhancer.module.host.GlassCaptureWait
import dev.amenhancer.module.host.GlassFirstFrame

/** One listener from preparation through detach, including native player fallback. */
internal class FragmentChromeFrame(
    private val root: View,
    waitForGlass: Boolean,
    waitForPlayer: Boolean,
    private val player: () -> StandalonePlayerSession?,
    private val glass: () -> FragmentGlassSessionLifecycle?,
    private val failed: (Throwable) -> Unit,
) : ViewTreeObserver.OnPreDrawListener, AutoCloseable {
    private val tree = root.viewTreeObserver
    private val first = GlassFirstFrame().apply { if (!waitForGlass) ready() }
    var restore = if (waitForPlayer) GlassFirstFrame() else null
    var surface: FragmentPlayerSurfacePort? = null
    private var closed = false
    private val native = FragmentChromeState()
    private val captureWait = GlassCaptureWait()
    init { tree.addOnPreDrawListener(this) }

    fun glassReady() = first.ready()

    override fun onPreDraw(): Boolean {
        if (closed || !root.isAttachedToWindow) return true
        val host = surface
        val session = glass()
        val playback = player()
        var draw = true
        try {
            if (host != null) {
                // 1. Read the current tree before using any resting-frame shortcut.
                var anchors = host.syncAnchors()
                if (anchors != null) {
                    session?.syncAnchors(anchors)
                    // 2. Native endpoint callbacks can replace the Mini or request a new layout.
                    if (playback?.syncFrame(anchors) == true) {
                        anchors = host.syncAnchors()
                        if (anchors != null) session?.syncAnchors(anchors)
                    }
                }
                val state = if (anchors == null) native else session?.prepareChrome() ?: native
                // 3. One commit controls native properties, touch and BlurView.draw.
                host.commitChrome(state)
                // 4. A failed recording closes the Backdrop before its posted error callback.
                val captured = anchors != null && (session == null || Build.VERSION.SDK_INT >= 33 && capture(session))
                // 5. Flush local layers before publishing live matrices and opening the gates.
                val visible = if (captured) state else native
                val published = session?.publish(visible) ?: visible
                // Only a failed capture or a layer lost during capture can revoke the commit.
                if (published != state) host.commitChrome(published)
                draw = session?.waitForLayout != true
            }
            if (playback?.allowDraw() == false) draw = false
        } catch (error: Throwable) {
            runCatching { host?.commitChrome(native) }.onFailure(error::addSuppressed)
            root.post { if (!closed && glass() === session) failed(error) }
            draw = session == null
        }
        if (!root.isShown || root.windowVisibility != View.VISIBLE) return true
        val now = SystemClock.uptimeMillis()
        if (!first.allowDraw(now, true)) draw = false
        if (restore?.allowDraw(now, true) == false) draw = false
        if (!draw) root.postInvalidateOnAnimation()
        return draw
    }

    @RequiresApi(33)
    private fun capture(session: FragmentGlassSessionLifecycle): Boolean {
        val backdrop = session.prepareCapture()
        val initial = backdrop?.ready == false
        val success = backdrop == null || backdrop.onPreDraw() && backdrop.ready
        if (initial || !success) root.postInvalidateOnAnimation()
        if (captureWait.timedOut(SystemClock.uptimeMillis(), !success)) {
            error("Glass backdrop resume timed out")
        }
        return success
    }

    override fun close() {
        closed = true
        tree.takeIf { it.isAlive }?.removeOnPreDrawListener(this)
        // A detached observer is merged into the window tree on first attachment.
        root.viewTreeObserver.takeIf { it !== tree && it.isAlive }?.removeOnPreDrawListener(this)
    }
}
