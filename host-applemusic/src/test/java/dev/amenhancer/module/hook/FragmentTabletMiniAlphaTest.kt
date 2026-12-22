package dev.amenhancer.module.hook

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import dev.amenhancer.module.host.OwnedHostProperty
import java.lang.reflect.Field
import java.util.IdentityHashMap
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class FragmentTabletMiniAlphaTest {
    private class FakeBehavior {
        @JvmField var peek = 120
        @JvmField var autoPeek = false
        fun writePeek(@Suppress("UNUSED_PARAMETER") value: Int, @Suppress("UNUSED_PARAMETER") animate: Boolean) = Unit
    }

    private class FakeResources(base: Resources) : Resources(
        base.assets, base.displayMetrics, base.configuration,
    ) {
        override fun getIdentifier(name: String?, defType: String?, defPackage: String?): Int =
            if (name == "mini_gap" && defType == "dimen") 0x7f070001 else super.getIdentifier(name, defType, defPackage)

        override fun getDimensionPixelSize(id: Int): Int =
            if (id == 0x7f070001) 10 else super.getDimensionPixelSize(id)
    }

    private class CountingRoot(base: Context) : FrameLayout(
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

    private class Fixture {
        val activity: Activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val root = CountingRoot(activity).apply {
            layout(0, 0, 1200, 1600)
        }
        val coordinator = FrameLayout(activity).apply { layout(0, 0, 1200, 1600) }
        val nav = View(activity).apply { layout(0, 0, 800, 100) }
        val navBlur = View(activity).apply { layout(0, 0, 800, 100) }
        val miniBlur = View(activity).apply { layout(100, 1400, 600, 1500) }
        val miniContent = View(activity).apply { layout(100, 1400, 600, 1500) }
        val behavior = FakeBehavior()
        val contract: FragmentChromeContract = allocateContract()
        val tabletChrome: FragmentTabletChromeBinding

        init {
            activity.setContentView(root)
            root.addView(nav)
            root.addView(navBlur)
            root.addView(coordinator)
            root.addView(miniBlur)
            coordinator.addView(miniContent)
            tabletChrome = FragmentTabletChromeBinding(
                root = root,
                region = { region ->
                    when (region) {
                        TabletChromeRegion.NAVIGATION -> nav
                        TabletChromeRegion.NAVIGATION_MATERIAL -> navBlur
                        TabletChromeRegion.MINI -> miniContent
                        TabletChromeRegion.MINI_MATERIAL -> miniBlur
                        else -> null
                    }
                },
                layer = { null },
                coverReady = null,
                contract = contract,
                behavior = { behavior },
            )
        }

        fun surfaceBinding(): FragmentSurfaceBinding = allocateSurfaceBinding(this)
    }

    @Test
    fun suppressedMiniMaterialAlphaRecoveryInvalidatesRootForPreDraw() {
        val fixture = Fixture()
        fixture.tabletChrome.replaceMini(true)
        assertEquals(0f, fixture.miniBlur.alpha, 0f)
        assertEquals(1f, fixture.tabletChrome.opacity(fixture.miniBlur), 0f)

        fixture.root.invalidations = 0
        assertEquals(0f, fixture.tabletChrome.alphaWrite(fixture.miniBlur, 0f))
        assertEquals(0f, fixture.tabletChrome.opacity(fixture.miniBlur), 0f)
        assertEquals(1, fixture.root.invalidations)

        // Android View.setAlpha(0f) is a no-op when mAlpha is already 0f, so
        // FragmentTabletChromeBinding must invalidate root when native crosses 0.001f.
        fixture.root.invalidations = 0
        assertEquals(0f, fixture.tabletChrome.alphaWrite(fixture.miniBlur, 1f))
        assertEquals(1f, fixture.tabletChrome.opacity(fixture.miniBlur), 0f)
        assertEquals(1, fixture.root.invalidations)

        // Continuous fade updates staying above 0.001f should not spuriously invalidate root.
        fixture.root.invalidations = 0
        assertEquals(0f, fixture.tabletChrome.alphaWrite(fixture.miniBlur, 0.8f))
        assertEquals(0f, fixture.tabletChrome.alphaWrite(fixture.miniBlur, 0.5f))
        assertEquals(0, fixture.root.invalidations)

        fixture.tabletChrome.close()
    }

    @Test
    fun standaloneOwnershipBeforeReplaceMiniDoesNotPoisonTabletMiniOpacity() {
        val fixture = Fixture()
        val binding = fixture.surfaceBinding()

        // Standalone player takes ownership before tablet glass calls replaceMini(true).
        binding.ownPlayer { true }
        assertEquals(0f, fixture.miniBlur.alpha, 0f)

        // Tablet glass now replaces mini material while standalone player owns the sheet.
        fixture.tabletChrome.replaceMini(true)
        assertEquals(1f, fixture.tabletChrome.opacity(fixture.miniBlur), 0f)

        // Standalone player releases back to collapsed mini; mini material must still report native alpha 1f.
        binding.ownPlayer(null)
        assertEquals(1f, fixture.tabletChrome.opacity(fixture.miniBlur), 0f)

        // Removing tablet glass restores native alpha 1f.
        fixture.tabletChrome.close()
        assertEquals(1f, fixture.miniBlur.alpha, 0f)
    }

    @Test
    fun restoreWhileStandalonePlayerOwnsSheetKeepsMiniMaterialHiddenUntilReleased() {
        val fixture = Fixture()
        val binding = fixture.surfaceBinding()

        binding.ownPlayer { true }
        fixture.tabletChrome.replaceMini(true)
        assertEquals(0f, fixture.miniBlur.alpha, 0f)

        // Removing glass materials while standalone player still owns the sheet must keep miniBlur hidden.
        fixture.tabletChrome.restore()
        assertEquals(0f, fixture.miniBlur.alpha, 0f)
        assertEquals(1f, fixture.tabletChrome.opacity(fixture.miniBlur), 0f)

        binding.ownPlayer(null)
        assertEquals(1f, fixture.miniBlur.alpha, 0f)
        fixture.tabletChrome.close()
    }

    @Test
    fun tabletMaterialBlursAreOwnedOnlyByTabletChromeNotSurfaceBinding() {
        val fixture = Fixture()
        val binding = fixture.surfaceBinding()
        @Suppress("UNCHECKED_CAST")
        val alphas = field(FragmentSurfaceBinding::class.java, "alphas").get(binding) as IdentityHashMap<View, FragmentNativeAlphaLease>

        assertFalse(alphas.containsKey(fixture.miniBlur))
        assertFalse(alphas.containsKey(fixture.navBlur))
        assertTrue(alphas.containsKey(fixture.nav))

        fixture.tabletChrome.replaceMini(true)
        fixture.tabletChrome.replaceNavigation(true)
        binding.ownPlayer { true }
        assertFalse(alphas.containsKey(fixture.miniBlur))
        assertFalse(alphas.containsKey(fixture.navBlur))
        assertEquals(0f, fixture.miniBlur.alpha, 0f)

        // Host writes 1f while suppressed; tabletChrome keeps native = 1f.
        val rewritten = binding.nativeAlphaWrite(fixture.miniBlur, 1f)
        assertEquals(0f, rewritten)
        assertEquals(1f, fixture.tabletChrome.opacity(fixture.miniBlur), 0f)

        binding.ownPlayer(null)
        fixture.tabletChrome.close()
        assertEquals(1f, fixture.miniBlur.alpha, 0f)
        assertEquals(1f, fixture.navBlur.alpha, 0f)
    }

    companion object {
        private val unsafe = Class.forName("sun.misc.Unsafe")
            .getDeclaredField("theUnsafe")
            .apply { isAccessible = true }
            .get(null) as sun.misc.Unsafe

        private fun field(owner: Class<*>, name: String): Field {
            var current: Class<*>? = owner
            while (current != null) {
                runCatching { current.getDeclaredField(name) }.getOrNull()?.let {
                    it.isAccessible = true
                    return it
                }
                current = current.superclass
            }
            error("Missing field $name on $owner")
        }

        private fun allocateContract(): FragmentChromeContract {
            val contract = unsafe.allocateInstance(FragmentChromeContract::class.java) as FragmentChromeContract
            val names = JSONObject().put("tablet", JSONObject().put("miniBottomGapDimension", "mini_gap"))
            field(FragmentContentContract::class.java, "names").set(contract, names)
            field(FragmentChromeContract::class.java, "peek").set(contract, FakeBehavior::class.java.getDeclaredField("peek"))
            field(FragmentChromeContract::class.java, "autoPeek").set(contract, FakeBehavior::class.java.getDeclaredField("autoPeek"))
            field(
                FragmentChromeContract::class.java,
                "writePeek",
            ).set(contract, FakeBehavior::class.java.getDeclaredMethod("writePeek", Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType))
            return contract
        }

        private fun allocateSurfaceBinding(fixture: Fixture): FragmentSurfaceBinding {
            val binding = unsafe.allocateInstance(FragmentSurfaceBinding::class.java) as FragmentSurfaceBinding
            val type = FragmentSurfaceBinding::class.java
            val alphas = IdentityHashMap<View, FragmentNativeAlphaLease>()
            alphas[fixture.nav] = FragmentNativeAlphaLease({ fixture.nav.alpha }, { fixture.nav.alpha = it })
            field(type, "activity").set(binding, fixture.activity)
            field(type, "root").set(binding, fixture.root)
            field(type, "nav").set(binding, fixture.nav)
            field(type, "navBlur").set(binding, fixture.navBlur)
            field(type, "miniBlur").set(binding, fixture.miniBlur)
            field(type, "mini").set(binding, fixture.miniContent)
            field(type, "coordinator").set(binding, fixture.coordinator)
            field(type, "placement").set(binding, NavigationPlacement.TOP)
            field(type, "chrome").set(binding, fixture.contract)
            field(type, "hasTabletChrome").set(binding, true)
            field(type, "alphas").set(binding, alphas)
            field(type, "backgrounds").set(binding, IdentityHashMap<View, OwnedHostProperty<android.graphics.drawable.Drawable?>>())
            field(type, "accessibility").set(
                binding,
                OwnedHostProperty({ fixture.nav.importantForAccessibility }, { fixture.nav.importantForAccessibility = it }),
            )
            field(type, "hidden").set(binding, IdentityHashMap<View, OwnedHostProperty<Int>>())
            field(type, "hiddenBackgrounds").set(binding, IdentityHashMap<View, OwnedHostProperty<Int>>())
            field(type, "tabletChrome\$delegate").set(binding, lazyOf(fixture.tabletChrome))
            return binding
        }
    }
}
