package dev.amenhancer.module.hook

import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.view.WindowInsetsAnimation
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.annotation.RequiresApi
import java.util.IdentityHashMap

/** Freezes the inset dispatched by the window's content branch. */
@RequiresApi(30)
internal class PlayerStatusBarInsets {
    private val statusBars = WindowInsets.Type.statusBars()
    private val roots = IdentityHashMap<ViewGroup, Freeze>()
    private val callbacks by lazy { runCatching { CallbackFields() }.getOrNull() }

    fun freeze(window: Window, wasVisible: Boolean, restoreWindow: () -> Unit): AutoCloseable? {
        val decor = window.peekDecorView() as? ViewGroup ?: return null
        var content = decor.findViewById<ViewGroup>(android.R.id.content) ?: return null
        var contentFrame: ViewGroup? = null
        while (content.parent !== decor) {
            contentFrame = content
            content = content.parent as? ViewGroup ?: return null
        }
        if (!content.isAttachedToWindow) return null
        roots[content]?.let { return it.acquire() }
        if (!wasVisible) return null

        val fields = callbacks
        // AppCompat installs its listeners inside the framework's no-title content frame.
        // When Android restricts listener inspection, use only that stock outer wrapper.
        if (fields == null && (content.javaClass != LinearLayout::class.java ||
                contentFrame?.javaClass != FrameLayout::class.java)) return null
        return Freeze(content, fields, restoreWindow).also {
            roots[content] = it
            it.attach()
        }.acquire()
    }

    private fun freezeStatusBar(insets: WindowInsets): WindowInsets {
        val shownInsets = insets.getInsetsIgnoringVisibility(statusBars)
        return if (insets.getInsets(statusBars) == shownInsets) insets
        else WindowInsets.Builder(insets).setInsets(statusBars, shownInsets).build()
    }

    private inner class Freeze(
        private val content: ViewGroup, private val fields: CallbackFields?, private val restoreWindow: () -> Unit,
    ) : View.OnAttachStateChangeListener {
        private val hostListener = fields?.listener(content)
        private val hostAnimation = fields?.animation(content)
        private var restoring = false
        private var generation = 0
        private var statusAnimation: WindowInsetsAnimation? = null

        private val listener = View.OnApplyWindowInsetsListener { view, insets ->
            val frozen = freezeStatusBar(insets)
            val result = hostListener?.onApplyWindowInsets(view, frozen) ?: view.onApplyWindowInsets(frozen)
            if (restoring && statusAnimation == null && frozen === insets && insets.isVisible(statusBars)) {
                remove()
            }
            result
        }

        private val animationCallback = object : WindowInsetsAnimation.Callback(
            hostAnimation?.dispatchMode ?: DISPATCH_MODE_CONTINUE_ON_SUBTREE,
        ) {
            override fun onPrepare(animation: WindowInsetsAnimation) {
                if (animation.typeMask and statusBars != 0) statusAnimation = animation
                hostAnimation?.onPrepare(animation)
            }

            override fun onStart(animation: WindowInsetsAnimation, bounds: WindowInsetsAnimation.Bounds) =
                hostAnimation?.onStart(animation, bounds) ?: bounds

            override fun onProgress(insets: WindowInsets, runningAnimations: List<WindowInsetsAnimation>): WindowInsets {
                val frozen = freezeStatusBar(insets)
                return hostAnimation?.onProgress(frozen, runningAnimations) ?: frozen
            }

            override fun onEnd(animation: WindowInsetsAnimation) {
                hostAnimation?.onEnd(animation)
                if (statusAnimation === animation) {
                    statusAnimation = null
                    // The final layout inset may have been dispatched at animation start.
                    if (restoring) content.requestApplyInsets()
                }
            }
        }

        fun attach() {
            content.setOnApplyWindowInsetsListener(listener)
            content.setWindowInsetsAnimationCallback(animationCallback)
            content.addOnAttachStateChangeListener(this)
        }

        fun acquire(): AutoCloseable {
            restoring = false
            val owner = ++generation
            return AutoCloseable { if (roots[content] === this && owner == generation) restore() }
        }

        private fun restore() {
            if (restoring) return
            restoring = true
            try { restoreWindow() } finally { content.requestApplyInsets() }
        }

        private fun remove() {
            if (!roots.remove(content, this)) return
            content.removeOnAttachStateChangeListener(this)
            if (fields == null || fields.listener(content) === listener) {
                content.setOnApplyWindowInsetsListener(hostListener)
            }
            if (fields == null || fields.animation(content) === animationCallback) {
                content.setWindowInsetsAnimationCallback(hostAnimation)
            }
        }

        override fun onViewAttachedToWindow(view: View) = Unit
        override fun onViewDetachedFromWindow(view: View) {
            try { restore() } finally { remove() }
        }
    }

    /** The SDK offers setters only. Read existing callbacks where framework reflection is available. */
    private class CallbackFields {
        private val info = View::class.java.getDeclaredField("mListenerInfo").apply { isAccessible = true }
        private val listener = info.type.getDeclaredField("mOnApplyWindowInsetsListener").apply { isAccessible = true }
        private val animation = info.type.getDeclaredField("mWindowInsetsAnimationCallback").apply { isAccessible = true }

        fun listener(view: View) = info.get(view)?.let { listener.get(it) as View.OnApplyWindowInsetsListener? }
        fun animation(view: View) = info.get(view)?.let { animation.get(it) as WindowInsetsAnimation.Callback? }
    }
}
