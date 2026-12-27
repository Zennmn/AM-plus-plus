package dev.amenhancer.module.hook

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.View
import android.widget.FrameLayout
import java.util.IdentityHashMap
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class FragmentTabletMiniAlphaTest {
    private val window = Robolectric.buildActivity(Activity::class.java).setup()

    @After fun releaseWindow() {
        window.pause().stop().destroy()
    }

    private val ids = listOf("topNavigation", "bottomNavigation", "topNavigationBlur", "bottomNavigationBlur",
        "miniContent", "miniTouchPanel", "miniBlur", "playerSheet", "playerContent", "playerRoot",
        "playerBackground", "playerMotion", "backdropSource")
    private inner class FakeResources(base: Resources) : Resources(base.assets, base.displayMetrics, base.configuration) {
        override fun getIdentifier(name: String?, defType: String?, defPackage: String?): Int =
            if (defType == "id" && name in ids) 100 + ids.indexOf(name) else 0
    }
    fun playerOf(): Any? = null

    private inner class CountingRoot(base: Context) : FrameLayout(
        object : ContextWrapper(base) {
            private val fakeResources = FakeResources(base.resources)
            override fun getResources(): Resources = fakeResources
        },
    ) {
        var invalidations = 0
        override fun invalidate() {
            invalidations++
            super.invalidate()
        }
    }

    private inner class Fixture(tablet: Boolean = true) {
        val activity = window.get()
        val root = CountingRoot(activity)
        fun id(key: String) = 100 + ids.indexOf(key)
        fun child(key: String, parent: FrameLayout = root) = FrameLayout(activity).apply {
            id = id(key)
            parent.addView(this)
        }
        val nav = child(if (tablet) "topNavigation" else "bottomNavigation")
        val navBlur = child(if (tablet) "topNavigationBlur" else "bottomNavigationBlur")
        val coordinator = child("coordinator")
        val sheet = child("playerSheet", coordinator)
        val player = child("playerRoot", sheet)
        val motion = child("playerMotion", player)
        val panel = child("miniTouchPanel", player)
        val content = child("miniContent", panel)
        val blur = child("miniBlur")
        val binding: FragmentSurfaceBinding
        init {
            activity.setContentView(root)
            child("backdropSource")
            // Only reflection metadata is stubbed. Binding construction and every anchor lookup are real.
            val type = FragmentContentContract::class.java
            val unsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }
                .get(null) as sun.misc.Unsafe
            val contract = unsafe.allocateInstance(type) as FragmentContentContract
            fun put(key: String, value: Any) = type.getDeclaredField(key).apply { isAccessible = true }.set(contract, value)
            put("resources", JSONObject().apply { ids.forEach { this.put(it, it) } })
            put("names", JSONObject().put("accentColor", "unused"))
            put("playerOf", FragmentTabletMiniAlphaTest::class.java.getMethod("playerOf"))
            binding = FragmentSurfaceBinding(this@FragmentTabletMiniAlphaTest, activity, root, contract,
                IdentityHashMap(), null) { error("Unexpected structural rebind") }
            fun bind(key: String, value: Any) = FragmentSurfaceBinding::class.java.getDeclaredField(key)
                .apply { isAccessible = true }.set(binding, value)
            bind("hasTabletChrome", tablet)
            bind("coordinator", coordinator)
            @Suppress("UNCHECKED_CAST")
            val keys = FragmentSurfaceBinding::class.java.getDeclaredField("ids").apply { isAccessible = true }
                .get(binding) as MutableMap<String, Int>
            keys["nativeMini"] = panel.id
            binding.syncAnchors()
        }
    }

    @Test fun suppressedZeroToZeroWakesRootAndRestoresCurrentHostOpacity() = with(Fixture()) {
        binding.ownPlayer { true }
        assertEquals(1f, blur.alpha, 0f)
        binding.commitChrome(FragmentChromeState())
        assertEquals(0f, blur.alpha, 0f)
        assertEquals(View.INVISIBLE, motion.visibility)
        assertTrue(binding.blocksPlayerTouch(coordinator))
        assertEquals(0f, binding.nativeAlphaWrite(blur, 0f))
        root.invalidations = 0
        assertEquals(0f, binding.nativeAlphaWrite(blur, 1f))
        assertEquals(1, root.invalidations)
        binding.syncAnchors()
        assertEquals(1f, binding.nativeOpacity(blur), 0f)
        binding.ownPlayer(null)
        binding.commitChrome(FragmentChromeState(miniReady = true, nativeSlide = 0f))
        assertTrue(binding.replacesBlur(blur))
        assertFalse(binding.blocksPlayerTouch(coordinator))
        assertEquals(View.VISIBLE, motion.visibility)
        binding.commitChrome(FragmentChromeState())
        assertEquals(1f, blur.alpha, 0f)
        assertFalse(binding.replacesBlur(blur))
    }

    @Test fun replacementAndLateContentReturnTheOldMaterialAndPressInTheSameFrame() = with(Fixture()) {
        val glass = FragmentChromeState(miniReady = true, nativeSlide = 0f)
        content.scaleX = .8f
        binding.commitChrome(glass)
        binding.transformMini(content, .5f, 1f, 2f, 3f)
        assertEquals(.4f, content.scaleX, 0f)
        panel.removeView(content)
        root.removeView(blur)
        val replacement = child("miniBlur")
        assertEquals(null, binding.syncAnchors()!!.miniContent)
        binding.commitChrome(FragmentChromeState())
        assertEquals(.8f, content.scaleX, 0f)
        assertEquals(1f, blur.alpha, 0f)
        assertEquals(1f, replacement.alpha, 0f)
        assertFalse(binding.replacesBlur(replacement))
        val next = child("miniContent", panel)
        assertTrue(binding.syncAnchors()!!.miniContent === next)
        binding.commitChrome(glass)
        binding.transformMini(content, 2f, 2f, 1f, 2f)
        assertEquals(1f, next.scaleX, 0f)
        assertFalse(binding.replacesBlur(blur))
        assertTrue(binding.replacesBlur(replacement))
    }

    @Test fun phoneMenuReadinessIsIndependentOfMiniAndNativeMotionFactors() = with(Fixture(false)) {
        panel.translationY = 5f
        motion.alpha = .8f
        val glass = FragmentChromeState(miniReady = true, nativeSlide = .725f, miniOffset = 9f)
        binding.commitChrome(glass)
        assertEquals(.4f, motion.alpha, .001f)
        assertEquals(14f, panel.translationY, 0f)
        assertFalse(binding.replacesBlur(navBlur))
        assertEquals(1f, navBlur.alpha, 0f)
        binding.commitChrome(glass.copy(navReady = true))
        assertTrue(binding.replacesBlur(navBlur))
        assertEquals(14f, panel.translationY, 0f)
        panel.translationY = 22f
        nav.visibility = View.INVISIBLE
        binding.commitChrome(FragmentChromeState())
        assertEquals(22f, panel.translationY, 0f)
        assertEquals(.8f, motion.alpha, 0f)
        assertEquals(View.INVISIBLE, nav.visibility)
    }

    @Test fun droppingGlassWhileOwnedKeepsBlurSuppressedUntilRelease() = with(Fixture()) {
        val background = ColorDrawable(Color.RED)
        content.background = background
        binding.ownPlayer { true }
        binding.commitChrome(FragmentChromeState(true, true))
        binding.commitChrome(FragmentChromeState())
        assertEquals(0f, blur.alpha, 0f)
        assertTrue(binding.replacesBlur(blur))
        assertNull(content.background)
        binding.ownPlayer(null)
        binding.commitChrome(FragmentChromeState())
        assertEquals(1f, blur.alpha, 0f)
        assertFalse(binding.replacesBlur(blur))
        assertSame(background, content.background)
    }

    @Test fun collapsedEndpointRestoresShownContentAndAlphaAcrossRepeatedHandoffs() = with(Fixture()) {
        for (alpha in listOf(0f, .4f, 1f)) {
            content.visibility = View.INVISIBLE
            panel.alpha = alpha
            binding.nativeEndpoint(0f, 4)
            binding.syncAnchors()
            assertTrue(content.isShown)
            assertEquals(1f, panel.alpha, 0f)
        }
    }

    @Test @Config(qualifiers = "w1280dp-h800dp-land")
    fun tabletHandoffKeepsBothFullScreenLayersHiddenWhileTheMiniRemounts() = with(Fixture()) {
        val background = child("playerBackground", player)
        binding.syncAnchors()
        binding.ownPlayer { true }
        binding.commitChrome(FragmentChromeState())
        // The host writes INVISIBLE over our own INVISIBLE, then exits early on an unmeasured cover.
        motion.visibility = View.INVISIBLE
        background.alpha = 1f
        binding.nativeAlphaWrite(blur, 0f)
        binding.nativeEndpoint(0f, 4)
        binding.ownPlayer(null)
        for (ready in listOf(false, true, false, true)) {
            binding.syncAnchors()
            binding.commitChrome(FragmentChromeState(miniReady = ready, nativeSlide = 0f.takeIf { ready }))
            assertFalse(motion.isShown)
            assertFalse(background.isShown)
            assertTrue(content.isShown)
            assertEquals(1f, binding.nativeOpacity(blur), 0f)
            assertEquals(if (ready) 0f else 1f, blur.alpha, 0f)
            assertEquals(1f, panel.alpha, 0f)
            // A late host rebind can also write visibility after the endpoint.
            motion.visibility = View.VISIBLE
            background.visibility = View.VISIBLE
        }
        binding.slide(.5f)
        binding.commitChrome(FragmentChromeState())
        assertTrue(motion.isShown)
        assertTrue(background.isShown)
    }

    @Test fun expandedHiddenAndMovingSheetsKeepNativeVisibility() = with(Fixture()) {
        panel.alpha = 0f
        content.visibility = View.INVISIBLE
        for ((endpoint, state) in listOf(1f to 3, 1f to 4, 0f to 5, 0f to 3, 0f to 2, 0f to 1)) {
            binding.nativeEndpoint(endpoint, state)
            binding.syncAnchors()
            assertEquals(View.INVISIBLE, content.visibility)
            assertEquals(0f, panel.alpha, 0f)
        }
        panel.visibility = View.GONE
        binding.nativeEndpoint(0f, 4)
        binding.syncAnchors()
        assertEquals(View.INVISIBLE, content.visibility)
        assertEquals(0f, panel.alpha, 0f)
    }

    @Test @Config(qualifiers = "w1280dp-h800dp-land")
    fun tabletWaitsForTheVisiblePanelAndReconcilesAReplacementBlur() = with(Fixture()) {
        panel.visibility = View.GONE
        panel.alpha = 0f
        binding.nativeEndpoint(0f, 4)
        binding.syncAnchors()
        assertEquals(View.GONE, panel.visibility)
        assertEquals(0f, panel.alpha, 0f)
        panel.visibility = View.VISIBLE
        binding.syncAnchors()
        assertEquals(1f, panel.alpha, 0f)

        root.removeView(blur)
        val next = child("miniBlur").apply { alpha = 0f }
        binding.syncAnchors()
        assertEquals(1f, next.alpha, 0f)
        binding.nativeEndpoint(1f, 3)
        binding.commitChrome(FragmentChromeState())
        assertTrue(motion.isShown)
    }

    @Test @Config(qualifiers = "w840dp-h390dp-land")
    fun topNavigationOnALandscapePhoneDoesNotChangeTheHostArtwork() = with(Fixture()) {
        binding.nativeEndpoint(0f, 4)
        binding.syncAnchors()
        binding.commitChrome(FragmentChromeState())
        assertTrue(motion.isShown)
    }
}
