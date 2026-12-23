package dev.amenhancer.module.hook

import android.app.Activity
import android.os.Looper
import android.view.View
import android.view.WindowInsets
import android.widget.FrameLayout
import dev.amenhancer.glass.GlassHostView
import dev.amenhancer.module.config.TargetConfigClient
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE, qualifiers = "w800dp-h1000dp")
class FragmentChromeFrameTest {
    private val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
    private var insets = WindowInsets.Builder().build()
    private val root = object : FrameLayout(activity) {
        override fun getRootWindowInsets() = insets
    }.also(activity::setContentView)
    private fun layout() {
        root.measure(View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, 800, 1000)
    }

    @Test fun identicalRectangleFlushesRequestedChildLayoutAndRestoresItsOrigin() {
        val layer = FragmentTabletGlassLayer(activity)
        val glass = GlassHostView(activity)
        root.addView(layer)
        layer.attach(glass)
        layout()
        val rect = FragmentTabletGlassPolicy.Bounds(20, 42, 300, 48)
        layer.place(rect)
        assertTrue(layer.isCurrent)
        glass.offsetTopAndBottom(7)
        glass.requestLayout()
        assertTrue(layer.pending)
        layer.place(rect)
        assertTrue(layer.isCurrent)
        assertEquals(42, glass.top)
        assertEquals(300, glass.measuredWidth)
        assertFalse(glass.isLayoutRequested)
    }

    private inner class Host : FragmentPlayerSurfacePort, FragmentTabletChromePort {
        override val activity get() = this@FragmentChromeFrameTest.activity
        override val navigation = object : NavigationPort {
            override fun snapshot() = NavigationSnapshot(emptyList(), null, NavigationPlacement.TOP, 0, false)
            override fun select(id: Int) = snapshot()
            override fun observe(observer: (NavigationSnapshot) -> Unit) = HostSubscription {}
        }
        override val tabletChrome get() = this
        override val pageFamily = HostPageFamily.FRAGMENT_VIEW
        override val viewSessionIdentity get() = root
        var hardware = true
        val source = object : View(activity) { override fun isHardwareAccelerated() = hardware }
        val nav = View(activity)
        var placements = 0
        val top = object : View(activity) {
            override fun getLocationInWindow(outLocation: IntArray) {
                placements++
                super.getLocationInWindow(outLocation)
            }
        }.apply { translationX = 1f }
        val sheet = FrameLayout(activity)
        var player = FrameLayout(activity)
        var content: View? = null
        var blur: View? = null
        var committed = FragmentChromeState()
        var slide = 0f
        var gapChanged = false
        var traversals = 0
        init {
            root.addView(source)
            root.addView(nav, 600, 60)
            root.addView(top, 600, 60)
            root.addView(sheet)
            sheet.addView(player)
        }
        fun replaceMini() {
            blur?.let(root::removeView)
            content?.let(player::removeView)
            blur = View(activity).also { root.addView(it, FrameLayout.LayoutParams(500, 60).apply {
                leftMargin = 100
                topMargin = 900
            }) }
            content = View(activity).also { player.addView(it, 500, 60) }
        }
        override fun regions() = PlayerRegions(nav, NavigationPlacement.TOP, content, sheet, true)
        override fun snapshot() = FragmentPlayerSurfaceSnapshot(root, source, nav, top, content, player, blur,
            sheet, player, null, slide, 1f, 0, 0)
        override fun syncAnchors(): FragmentPlayerSurfaceSnapshot {
            traversals++
            return snapshot()
        }
        override fun commitChrome(state: FragmentChromeState) { committed = state }
        override fun nativeOpacity(view: View) = view.alpha
        override fun transformMini(content: View, sx: Float, sy: Float, x: Float, y: Float) = Unit
        override fun view(region: TabletChromeRegion) = when (region) {
            TabletChromeRegion.NAVIGATION -> nav
            TabletChromeRegion.NAVIGATION_MATERIAL -> top
            TabletChromeRegion.MINI -> content
            TabletChromeRegion.MINI_MATERIAL -> blur
            TabletChromeRegion.BACKDROP -> source
            TabletChromeRegion.SHEET -> sheet
            TabletChromeRegion.PLAYER -> player
        }
        override fun setMiniBottomGap(gapPx: Int) = gapChanged.also { gapChanged = false }
        override fun restore() = Unit
        override fun close() = Unit
    }

    private inner class Fixture {
        val host = Host()
        val config = TargetConfigClient(activity.getSharedPreferences("glass", 0).apply {
            edit().putBoolean("phone_liquid_glass_enabled", true).commit()
        })
        val errors = mutableListOf<Throwable>()
        val session = FragmentTabletGlassSession(host, config, {}, errors::add, activity)
        val driver = FragmentChromeFrame(root, false, false, { null }, { session }, errors::add).apply { surface = host }
        fun draw() {
            layout()
            assertTrue(driver.onPreDraw())
        }
        fun settle() {
            repeat(3) {
                draw()
                val looper = shadowOf(Looper.getMainLooper())
                val start = host.traversals
                while (!looper.isIdle) {
                    looper.runOneTask()
                    assertTrue("Chrome layout did not settle", host.traversals - start < 20)
                }
                errors.firstOrNull()?.let { throw AssertionError(it) }
            }
            draw()
        }
    }

    @Test fun lateMiniAndRebuiltPlayerCannotInheritSuppressionOnReturn() = with(Fixture()) {
        settle()
        assertFalse(host.committed.miniReady)
        host.replaceMini()
        draw()
        assertFalse(host.committed.miniReady)
        settle()
        assertTrue(host.committed.miniReady)
        session.setStandaloneMotion(1f, sampling = false, transitioning = false)
        draw()
        root.removeView(host.blur)
        host.blur = null
        session.setStandaloneMotion(0f, sampling = true, transitioning = true)
        draw()
        assertTrue(session.playerBackdrop?.ready == true)
        host.sheet.removeView(host.player)
        host.player = FrameLayout(activity).also { host.sheet.addView(it) }
        host.replaceMini()
        session.setStandaloneMotion(null, sampling = false, transitioning = false)
        draw()
        assertFalse(host.committed.miniReady)
        settle()
        assertTrue(host.committed.miniReady)
        assertTrue(errors.isEmpty())
        driver.close()
        session.close()
    }

    @Test fun expandedRestInvalidatesOnInsetsForegroundLayoutAndIdentityChange() = with(Fixture()) {
        host.replaceMini()
        settle()
        session.setStandaloneMotion(1f, sampling = false, transitioning = false)
        settle()
        fun positions(): Int {
            val previous = host.placements
            draw()
            return host.placements - previous
        }
        assertEquals(0, positions())
        insets = WindowInsets.Builder().setInsets(WindowInsets.Type.navigationBars(),
            android.graphics.Insets.of(0, 0, 0, 24)).build()
        assertTrue(positions() > 0)
        assertEquals(0, positions())
        session.foreground(false)
        session.foreground(true)
        assertTrue(positions() > 0)
        host.sheet.offsetTopAndBottom(3)
        assertTrue(positions() > 0)
        host.sheet.offsetTopAndBottom(-3)
        assertTrue(positions() > 0)
        val layer = checkNotNull(session.playerMiniSlot(0)?.material?.parent as? FragmentTabletGlassLayer)
        layer.requestLayout()
        assertTrue(positions() > 0)
        val before = host.placements
        host.content!!.requestLayout()
        assertTrue(driver.onPreDraw())
        assertTrue(host.placements > before)
        host.replaceMini()
        assertTrue(positions() > 0)
        assertFalse(host.committed.miniReady)
        settle()
        session.setStandaloneMotion(0f, sampling = true, transitioning = true)
        draw()
        assertTrue(session.playerBackdrop?.ready == true)
        session.setStandaloneMotion(null, sampling = false, transitioning = false)
        draw()
        assertTrue(host.committed.miniReady)
        driver.close()
        session.close()
    }

    @Test fun fallbackSlideKeepsMotionUntilTheNativeEndpointAndReturnsMaterial() = with(Fixture()) {
        host.replaceMini()
        settle()
        for (p in listOf(.35f, .5f, .725f, 1f, .725f, .5f, 0f)) {
            host.slide = p
            draw()
            assertEquals(p, host.committed.nativeSlide)
            val glass = checkNotNull(session.playerMiniSlot(0)?.material)
            assertEquals(FragmentPlayerSurfaceMotion.tabletFrame(p).alpha, glass.contentAlpha, .001f)
        }
        assertTrue(host.committed.miniReady)
        driver.close()
        session.close()
    }

    @Test fun insetRelayoutUsesMeasuredAnchorAndCaptureFailureReleasesThatFrame() = with(Fixture()) {
        host.replaceMini()
        settle()
        assertTrue(host.committed.miniReady)
        host.gapChanged = true
        draw()
        assertFalse(host.committed.miniReady)
        val blur = checkNotNull(host.blur)
        (blur.layoutParams as FrameLayout.LayoutParams).topMargin = 850
        blur.requestLayout()
        draw()
        val slot = checkNotNull(session.playerMiniSlot(84))
        assertEquals(850, slot.bounds.top)
        assertEquals(850, slot.material!!.top)
        assertTrue(host.committed.miniReady)
        session.foreground(false)
        draw()
        session.foreground(true)
        host.hardware = false
        draw()
        assertFalse(host.committed.miniReady)
        assertEquals(0f, slot.material.contentAlpha, 0f)
        driver.close()
        session.close()
    }
}
