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
    private val navigationBars = WindowInsets.Type.navigationBars()
    private val roots = IdentityHashMap<ViewGroup, Freeze>()
    private val callbacks by lazy { runCatching { CallbackFields() }.getOrNull() }

    fun freeze(window: Window, visibleTypes: Int, restoreWindow: (Int) -> Unit): AutoCloseable? {
        val decor = window.peekDecorView() as? ViewGroup ?: return null
        var content = decor.findViewById<ViewGroup>(android.R.id.content) ?: return null
        var contentFrame: ViewGroup? = null
        while (content.parent !== decor) {
            contentFrame = content
            content = content.parent as? ViewGroup ?: return null
        }
        if (!content.isAttachedToWindow) return null
        roots[content]?.let { return it.acquire(visibleTypes) }
        if (visibleTypes == 0) return null

        val fields = callbacks
        // AppCompat installs its listeners inside the framework's no-title content frame.
        // When Android restricts listener inspection, use only that stock outer wrapper.
        if (fields == null && (content.javaClass != LinearLayout::class.java ||
                contentFrame?.javaClass != FrameLayout::class.java)) return null
        return Freeze(content, fields, restoreWindow).also {
            roots[content] = it
            it.attach()
        }.acquire(visibleTypes)
    }

    private inner class Freeze(
        private val content: ViewGroup, private val fields: CallbackFields?, private val restoreWindow: (Int) -> Unit,
    ) : View.OnAttachStateChangeListener {
        private val hostListener = fields?.listener(content)
        private val hostAnimation = fields?.animation(content)
        private var restoring = false
        private var generation = 0
        private var types = 0
        private val barAnimations = mutableSetOf<WindowInsetsAnimation>()

        private fun freezeBars(insets: WindowInsets): WindowInsets {
            // Apply each type separately. A combined mask would copy the top inset into navigation.
            var builder: WindowInsets.Builder? = null
            fun hold(type: Int) {
                if (types and type == 0) return
                val shown = insets.getInsetsIgnoringVisibility(type)
                if (shown != insets.getInsets(type)) {
                    builder = (builder ?: WindowInsets.Builder(insets)).setInsets(type, shown)
                }
            }
            hold(statusBars)
            hold(navigationBars)
            return builder?.build() ?: insets
        }

        private val listener = View.OnApplyWindowInsetsListener { view, insets ->
            val frozen = freezeBars(insets)
            val result = hostListener?.onApplyWindowInsets(view, frozen) ?: view.onApplyWindowInsets(frozen)
            if (restoring && barAnimations.isEmpty() && frozen === insets && insets.isVisible(types)) {
                remove()
            }
            result
        }

        private val animationCallback = object : WindowInsetsAnimation.Callback(
            hostAnimation?.dispatchMode ?: DISPATCH_MODE_CONTINUE_ON_SUBTREE,
        ) {
            override fun onPrepare(animation: WindowInsetsAnimation) {
                if (animation.typeMask and types != 0) barAnimations.add(animation)
                hostAnimation?.onPrepare(animation)
            }

            override fun onStart(animation: WindowInsetsAnimation, bounds: WindowInsetsAnimation.Bounds) =
                hostAnimation?.onStart(animation, bounds) ?: bounds

            override fun onProgress(insets: WindowInsets, runningAnimations: List<WindowInsetsAnimation>): WindowInsets {
                val frozen = freezeBars(insets)
                return hostAnimation?.onProgress(frozen, runningAnimations) ?: frozen
            }

            override fun onEnd(animation: WindowInsetsAnimation) {
                hostAnimation?.onEnd(animation)
                // Navigation and status bars can finish on different frames.
                if (barAnimations.remove(animation) && barAnimations.isEmpty() && restoring) content.requestApplyInsets()
            }
        }

        fun attach() {
            content.setOnApplyWindowInsetsListener(listener)
            content.setWindowInsetsAnimationCallback(animationCallback)
            content.addOnAttachStateChangeListener(this)
        }

        fun acquire(visibleTypes: Int): AutoCloseable {
            // A reopen can precede the previous show animation's first visible inset.
            types = types or visibleTypes
            restoring = false
            val owner = ++generation
            return AutoCloseable { if (roots[content] === this && owner == generation) restore() }
        }

        private fun restore() {
            if (restoring) return
            restoring = true
            try { restoreWindow(types) } finally { content.requestApplyInsets() }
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
