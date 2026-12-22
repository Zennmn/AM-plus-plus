package dev.amenhancer.module.hook

import android.app.Activity
import android.graphics.Insets
import android.graphics.Rect
import android.view.DisplayCutout
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.view.WindowInsetsAnimation
import android.widget.FrameLayout
import androidx.core.view.WindowInsetsCompat
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class PlayerStatusBarInsetsTest {
    private val statusBars = WindowInsets.Type.statusBars()
    private val status = Insets.of(0, 32, 0, 0)

    @Test fun onlyTheDecorContentBranchReceivesTheShownStatusInset() {
        val window = window()
        val decor = window.decorView as ViewGroup
        val root = contentBranch(window)
        val sibling = FrameLayout(decor.context)
        decor.addView(sibling, 0)
        val insets = PlayerStatusBarInsets()
        checkNotNull(insets.freeze(window, wasVisible = true) {})
        val original = raw(visible = false)

        assertSame(original, insets.dispatch(decor, original, fromLayout = true))
        assertSame(original, insets.dispatch(sibling, original, fromLayout = true))
        val frozen = insets.dispatch(root, original, fromLayout = true)
        assertEquals(status, frozen.getInsets(statusBars))
        assertEquals(Insets.NONE, original.getInsets(statusBars))
        assertFalse(frozen.isVisible(statusBars))
        assertEquals(status.top, legacyTop(frozen))
        assertEquals(status.top, WindowInsetsCompat.toWindowInsetsCompat(frozen)
            .getInsets(WindowInsetsCompat.Type.statusBars()).top)
        for (type in intArrayOf(WindowInsets.Type.navigationBars(), WindowInsets.Type.ime(),
                WindowInsets.Type.displayCutout(), WindowInsets.Type.systemGestures())) {
            assertEquals(original.getInsets(type), frozen.getInsets(type))
            assertEquals(original.isVisible(type), frozen.isVisible(type))
        }
        assertEquals(original.displayCutout, frozen.displayCutout)
        assertEquals(original.getInsetsIgnoringVisibility(statusBars), frozen.getInsetsIgnoringVisibility(statusBars))
    }

    @Test fun restoreRetainsTheInsetUntilTheFinalShownDispatchAfterAnimation() {
        val window = window()
        val root = contentBranch(window)
        val insets = PlayerStatusBarInsets()
        var showRequests = 0
        val freeze = checkNotNull(insets.freeze(window, wasVisible = true) { showRequests++ })
        val hideAnimation = WindowInsetsAnimation(statusBars, null, 100)
        val showAnimation = WindowInsetsAnimation(statusBars, null, 100)
        insets.onPrepare(root, hideAnimation)
        freeze.close()
        assertEquals(1, showRequests)

        val hidden = raw(visible = false)
        val shown = raw(visible = true)
        assertEquals(status, insets.dispatch(root, hidden, fromLayout = true).getInsets(statusBars))
        insets.onPrepare(root, showAnimation)
        assertSame(shown, insets.dispatch(root, shown, fromLayout = true))
        insets.onEnd(root, hideAnimation)
        val midway = raw(visible = true, top = 10)
        assertEquals(status, insets.dispatch(root, midway, fromLayout = false).getInsets(statusBars))
        insets.onEnd(root, showAnimation)
        assertEquals(status, insets.dispatch(root, hidden, fromLayout = true).getInsets(statusBars))
        assertEquals(status, insets.dispatch(root, midway, fromLayout = true).getInsets(statusBars))
        assertSame(shown, insets.dispatch(root, shown, fromLayout = true))
        assertSame(hidden, insets.dispatch(root, hidden, fromLayout = true))
        assertSame(hidden, insets.dispatch(root, hidden, fromLayout = false))
    }

    @Test fun reopeningBeforeShowRetainsTheEarlierWindowStateAndDetachingReleasesIt() {
        val window = window()
        val root = contentBranch(window)
        val insets = PlayerStatusBarInsets()
        val restore = mutableListOf<String>()
        val hidden = raw(visible = false)
        assertNull(insets.freeze(window, wasVisible = false) { error("already hidden") })
        assertSame(hidden, insets.dispatch(root, hidden, fromLayout = true))

        val first = checkNotNull(insets.freeze(window, wasVisible = true) { restore += "original" })
        first.close()
        val second = checkNotNull(insets.freeze(window, wasVisible = false) { error("superseded state") })
        first.close()
        assertEquals(listOf("original"), restore)
        val shown = raw(visible = true)
        assertSame(shown, insets.dispatch(root, shown, fromLayout = true))
        assertEquals(status, insets.dispatch(root, hidden, fromLayout = false).getInsets(statusBars))

        (window.decorView as ViewGroup).removeView(root)
        assertEquals(listOf("original", "original"), restore)
        assertSame(hidden, insets.dispatch(root, hidden, fromLayout = true))
        second.close()
        assertEquals(2, restore.size)
    }

    private fun window(): Window = Robolectric.buildActivity(Activity::class.java).setup().get().window

    private fun contentBranch(window: Window): ViewGroup {
        val decor = window.decorView as ViewGroup
        val content = decor.findViewById<ViewGroup>(android.R.id.content)
        return generateSequence(content) { it.parent as? ViewGroup }.first { it.parent === decor }
    }

    @Suppress("DEPRECATION")
    private fun raw(visible: Boolean, top: Int = if (visible) status.top else 0): WindowInsets =
        WindowInsets.Builder()
            .setInsets(statusBars, Insets.of(0, top, 0, 0))
            .setInsetsIgnoringVisibility(statusBars, status)
            .setVisible(statusBars, visible)
            .setInsets(WindowInsets.Type.navigationBars(), Insets.of(0, 0, 0, 27))
            .setVisible(WindowInsets.Type.navigationBars(), true)
            .setInsets(WindowInsets.Type.ime(), Insets.of(0, 0, 0, 190))
            .setVisible(WindowInsets.Type.ime(), true)
            .setInsets(WindowInsets.Type.systemGestures(), Insets.of(4, 0, 7, 25))
            .setDisplayCutout(DisplayCutout(Rect(14, 8, 0, 0), listOf(Rect(0, 0, 14, 8))))
            .build()

    @Suppress("DEPRECATION")
    private fun legacyTop(insets: WindowInsets): Int = insets.systemWindowInsetTop
}
