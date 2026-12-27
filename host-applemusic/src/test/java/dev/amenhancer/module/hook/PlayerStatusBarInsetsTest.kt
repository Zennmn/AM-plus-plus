package dev.amenhancer.module.hook

import android.app.Activity
import android.graphics.Insets
import android.graphics.Rect
import android.view.DisplayCutout
import android.view.View
import android.view.ViewGroup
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

    @Test fun nativeLayoutAndAnimationDispatchFreezeOnlyTheContentSubtree() {
        val fixture = ContentWindow()
        val unrelated = View(fixture.decor.context)
        var siblingInsets: WindowInsets? = null
        unrelated.setOnApplyWindowInsetsListener { _, insets ->
            siblingInsets = insets
            insets
        }
        fixture.decor.addView(unrelated, 0)
        val freezer = PlayerStatusBarInsets()
        checkNotNull(freezer.freeze(fixture.window, statusBars) {})
        val original = raw(visible = false)

        unrelated.dispatchApplyWindowInsets(original)
        assertSame(original, siblingInsets)
        fixture.root.dispatchApplyWindowInsets(original)
        val animation = statusAnimation()
        fixture.root.dispatchWindowInsetsAnimationPrepare(animation)
        fixture.root.dispatchWindowInsetsAnimationProgress(original, listOf(animation))

        for (frozen in listOf(fixture.layout.last(), fixture.progress.last())) {
            assertEquals(status, frozen.getInsets(statusBars))
            assertTrue(frozen.isVisible(WindowInsets.Type.ime()))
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
        assertEquals(Insets.NONE, original.getInsets(statusBars))
    }

    @Test fun phoneLandscapeHoldsNavigationAndStatusInsetsSeparatelyThroughAQuickReopen() {
        val fixture = ContentWindow()
        val freezer = PlayerStatusBarInsets()
        val nav = WindowInsets.Type.navigationBars()
        val both = statusBars or nav
        val bottom = Insets.of(0, 0, 0, 27)
        val restored = mutableListOf<Int>()
        val first = checkNotNull(freezer.freeze(fixture.window, statusBars) { restored += it })
        first.close()
        val phone = checkNotNull(freezer.freeze(fixture.window, nav) { error("superseded") })
        val hidden = WindowInsets.Builder(raw(false))
            .setInsetsIgnoringVisibility(nav, bottom).setInsets(nav, Insets.NONE).setVisible(nav, false).build()
        fixture.root.dispatchApplyWindowInsets(hidden)
        val frozen = fixture.layout.last()
        assertEquals(status, frozen.getInsets(statusBars))
        assertEquals(bottom, frozen.getInsets(nav))
        assertFalse(frozen.isVisible(nav))
        assertEquals(hidden.getInsets(WindowInsets.Type.ime()), frozen.getInsets(WindowInsets.Type.ime()))
        phone.close()
        assertEquals(listOf(statusBars, both), restored)
        val showing = WindowInsets.Builder(raw(true)).setInsetsIgnoringVisibility(nav, bottom).build()
        val topAnimation = statusAnimation()
        val bottomAnimation = WindowInsetsAnimation(nav, null, 80)
        fixture.root.dispatchWindowInsetsAnimationPrepare(topAnimation)
        fixture.root.dispatchWindowInsetsAnimationPrepare(bottomAnimation)
        fixture.root.dispatchWindowInsetsAnimationEnd(bottomAnimation)
        fixture.root.dispatchApplyWindowInsets(showing)
        fixture.root.dispatchWindowInsetsAnimationProgress(hidden, listOf(topAnimation))
        assertEquals(status, fixture.progress.last().getInsets(statusBars))
        fixture.root.dispatchWindowInsetsAnimationEnd(topAnimation)
        fixture.root.dispatchApplyWindowInsets(showing)
        fixture.root.dispatchApplyWindowInsets(hidden)
        assertEquals(Insets.NONE, fixture.layout.last().getInsets(both))
    }

    @Test fun nativeCallbacksStayInstalledUntilTheFinalShownLayoutAfterAnimation() {
        val fixture = ContentWindow()
        val freezer = PlayerStatusBarInsets()
        val root = fixture.root
        var showRequests = 0
        val freeze = checkNotNull(freezer.freeze(fixture.window, statusBars) { showRequests++ })
        val hideAnimation = statusAnimation()
        val showAnimation = statusAnimation()
        root.dispatchWindowInsetsAnimationPrepare(hideAnimation)
        freeze.close()
        assertEquals(1, showRequests)

        val hidden = raw(visible = false)
        val shown = raw(visible = true)
        root.dispatchApplyWindowInsets(hidden)
        assertEquals(status, fixture.layout.last().getInsets(statusBars))
        root.dispatchWindowInsetsAnimationPrepare(showAnimation)
        root.dispatchApplyWindowInsets(shown)
        root.dispatchWindowInsetsAnimationEnd(hideAnimation)
        val midway = raw(visible = true, top = 10)
        root.dispatchWindowInsetsAnimationProgress(midway, listOf(showAnimation))
        assertEquals(status, fixture.progress.last().getInsets(statusBars))
        root.dispatchWindowInsetsAnimationEnd(showAnimation)
        root.dispatchApplyWindowInsets(midway)
        assertEquals(status, fixture.layout.last().getInsets(statusBars))

        root.dispatchApplyWindowInsets(shown)
        assertEquals(status, fixture.layout.last().getInsets(statusBars))
        root.dispatchApplyWindowInsets(hidden)
        root.dispatchWindowInsetsAnimationProgress(hidden, emptyList())
        assertEquals(Insets.NONE, fixture.layout.last().getInsets(statusBars))
        assertEquals(Insets.NONE, fixture.progress.last().getInsets(statusBars))
    }

    @Test fun existingNativeCallbacksReceiveTheFreezeAndAreRestoredAfterwards() {
        val fixture = ContentWindow()
        val root = fixture.root
        val hostLayout = mutableListOf<WindowInsets>()
        val hostProgress = mutableListOf<WindowInsets>()
        val hostAnimationEvents = mutableListOf<String>()
        root.setOnApplyWindowInsetsListener { _, insets ->
            hostLayout += insets
            insets
        }
        root.setWindowInsetsAnimationCallback(object : WindowInsetsAnimation.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
            override fun onPrepare(animation: WindowInsetsAnimation) { hostAnimationEvents += "prepare" }
            override fun onEnd(animation: WindowInsetsAnimation) { hostAnimationEvents += "end" }
            override fun onProgress(insets: WindowInsets, runningAnimations: List<WindowInsetsAnimation>): WindowInsets {
                hostProgress += insets
                return insets
            }
        })
        val freezer = PlayerStatusBarInsets()
        val freeze = checkNotNull(freezer.freeze(fixture.window, statusBars) {})
        val animation = statusAnimation()
        val hidden = raw(visible = false)

        root.dispatchWindowInsetsAnimationPrepare(animation)
        root.dispatchApplyWindowInsets(hidden)
        root.dispatchWindowInsetsAnimationProgress(hidden, listOf(animation))
        assertEquals(status, hostLayout.single().getInsets(statusBars))
        assertEquals(status, hostProgress.single().getInsets(statusBars))
        assertSame(hostLayout.last(), fixture.layout.last())
        assertSame(hostProgress.last(), fixture.progress.last())
        freeze.close()
        root.dispatchWindowInsetsAnimationEnd(animation)
        root.dispatchApplyWindowInsets(raw(visible = true))
        root.dispatchApplyWindowInsets(hidden)
        root.dispatchWindowInsetsAnimationProgress(hidden, emptyList())
        assertEquals(listOf("prepare", "end"), hostAnimationEvents)
        assertSame(hidden, hostLayout.last())
        assertSame(hidden, hostProgress.last())
        assertSame(hidden, fixture.layout.last())
        assertSame(hidden, fixture.progress.last())
    }

    @Test fun reopeningBeforeShowRetainsTheEarlierWindowStateAndDetachingReleasesIt() {
        val fixture = ContentWindow()
        val root = fixture.root
        val freezer = PlayerStatusBarInsets()
        val restore = mutableListOf<String>()
        val hidden = raw(visible = false)
        assertNull(freezer.freeze(fixture.window, 0) { error("already hidden") })
        root.dispatchApplyWindowInsets(hidden)
        assertEquals(Insets.NONE, fixture.layout.last().getInsets(statusBars))

        val first = checkNotNull(freezer.freeze(fixture.window, statusBars) { restore += "original" })
        first.close()
        val second = checkNotNull(freezer.freeze(fixture.window, 0) { error("superseded state") })
        first.close()
        assertEquals(listOf("original"), restore)
        root.dispatchApplyWindowInsets(raw(visible = true))
        root.dispatchApplyWindowInsets(hidden)
        assertEquals(status, fixture.layout.last().getInsets(statusBars))

        fixture.decor.removeView(root)
        assertEquals(listOf("original", "original"), restore)
        root.dispatchApplyWindowInsets(hidden)
        assertEquals(Insets.NONE, fixture.layout.last().getInsets(statusBars))
        second.close()
        assertEquals(2, restore.size)
    }

    private class ContentWindow {
        val window = Robolectric.buildActivity(Activity::class.java).apply {
            get().setTheme(android.R.style.Theme_Material_Light_NoActionBar)
        }.setup().get().window
        val decor = window.decorView as ViewGroup
        private val content = decor.findViewById<ViewGroup>(android.R.id.content)
        val root = generateSequence(content) { it.parent as? ViewGroup }.first { it.parent === decor }
        val layout = mutableListOf<WindowInsets>()
        val progress = mutableListOf<WindowInsets>()

        init {
            // Use an unfitted content subtree alongside the framework's optional-fitting frame.
            // The latter can stop animation dispatch in a test window without edge-to-edge flags.
            root.fitsSystemWindows = false
            val page = FrameLayout(content.context)
            root.addView(page)
            val child = View(page.context)
            page.addView(child)
            child.apply {
                setOnApplyWindowInsetsListener { _, insets -> insets.also { layout += it } }
                setWindowInsetsAnimationCallback(object : WindowInsetsAnimation.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
                    override fun onProgress(insets: WindowInsets, runningAnimations: List<WindowInsetsAnimation>) =
                        insets.also { progress += it }
                })
            }
        }
    }

    private fun statusAnimation() = WindowInsetsAnimation(statusBars, null, 100)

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
