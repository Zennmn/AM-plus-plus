package dev.amenhancer.module.hook

import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.view.WindowInsetsAnimation
import androidx.annotation.RequiresApi
import java.util.IdentityHashMap

/** Main-thread leases at the window's content branch, below the framework decor. */
@RequiresApi(30)
internal class PlayerStatusBarInsets {
    private val statusBars = WindowInsets.Type.statusBars()
    private val roots = IdentityHashMap<ViewGroup, Freeze>()

    fun install(scope: HookRegistrationScope) {
        scope.onClose { roots.values.toList().forEach(Freeze::onDetach) }
        intercept(scope, "dispatchApplyWindowInsets", WindowInsets::class.java) { root, args ->
            args[0] = dispatch(root, args[0] as WindowInsets, fromLayout = true)
        }
        intercept(scope, "dispatchWindowInsetsAnimationProgress", WindowInsets::class.java, List::class.java) { root, args ->
            args[0] = dispatch(root, args[0] as WindowInsets, fromLayout = false)
        }
        intercept(scope, "dispatchWindowInsetsAnimationPrepare", WindowInsetsAnimation::class.java) { root, args ->
            onPrepare(root, args[0] as WindowInsetsAnimation)
        }
        intercept(scope, "dispatchWindowInsetsAnimationEnd", WindowInsetsAnimation::class.java) { root, args ->
            onEnd(root, args[0] as WindowInsetsAnimation)
        }
    }

    private fun intercept(
        scope: HookRegistrationScope, name: String, vararg parameters: Class<*>,
        dispatch: (ViewGroup, Array<Any?>) -> Unit,
    ) {
        val method = ViewGroup::class.java.getMethod(name, *parameters)
        ModernXposedRuntime.intercept(
            method, scope = scope, accepts = { it is ViewGroup && roots.containsKey(it) },
        ) { view, args, proceed ->
            dispatch(view as ViewGroup, args)
            proceed(args)
        }
    }

    fun freeze(window: Window, wasVisible: Boolean, restoreWindow: () -> Unit): AutoCloseable? {
        val decor = window.peekDecorView() as? ViewGroup ?: return null
        var content = decor.findViewById<ViewGroup>(android.R.id.content) ?: return null
        while (content.parent !== decor) content = content.parent as? ViewGroup ?: return null
        return freeze(content, wasVisible, restoreWindow)
    }

    private fun freeze(content: ViewGroup, wasVisible: Boolean, restoreWindow: () -> Unit): AutoCloseable? {
        if (!content.isAttachedToWindow) return null
        val current = roots[content]
        if (!wasVisible && current == null) return null
        val freeze = Freeze(content, current?.restoreWindow ?: restoreWindow, current?.animation)
        current?.remove()
        roots[content] = freeze
        content.addOnAttachStateChangeListener(freeze)
        return freeze
    }

    fun dispatch(root: ViewGroup, insets: WindowInsets, fromLayout: Boolean): WindowInsets {
        val freeze = roots[root] ?: return insets
        val shownInsets = insets.getInsetsIgnoringVisibility(statusBars)
        if (insets.getInsets(statusBars) == shownInsets) {
            if (fromLayout && freeze.restoring && freeze.animation == null && insets.isVisible(statusBars)) {
                freeze.remove()
            }
            return insets
        }
        return WindowInsets.Builder(insets).setInsets(statusBars, shownInsets).build()
    }

    fun onPrepare(root: ViewGroup, animation: WindowInsetsAnimation) {
        if (animation.typeMask and statusBars != 0) roots[root]?.animation = animation
    }

    fun onEnd(root: ViewGroup, animation: WindowInsetsAnimation) {
        val freeze = roots[root] ?: return
        if (freeze.animation !== animation) return
        freeze.animation = null
        // Apply can report its final insets before the first animation frame.
        if (freeze.restoring) root.requestApplyInsets()
    }

    private inner class Freeze(
        private val content: ViewGroup, val restoreWindow: () -> Unit, var animation: WindowInsetsAnimation?,
    ) : AutoCloseable, View.OnAttachStateChangeListener {
        var restoring = false
            private set

        override fun close() {
            if (roots[content] !== this || restoring) return
            restoring = true
            try { restoreWindow() } finally { content.requestApplyInsets() }
        }

        fun remove() {
            roots.remove(content, this)
            content.removeOnAttachStateChangeListener(this)
        }

        fun onDetach() {
            try { close() } finally { remove() }
        }

        override fun onViewAttachedToWindow(view: View) = Unit
        override fun onViewDetachedFromWindow(view: View) = onDetach()
    }
}
