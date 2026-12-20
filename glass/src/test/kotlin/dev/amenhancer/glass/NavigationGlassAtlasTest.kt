@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE") // Exercise backdrop internals in the existing JVM suite.

package dev.amenhancer.glass

import androidx.compose.ui.geometry.Size
import com.kyant.backdrop.regular.navigationMaterialExtent
import com.kyant.backdrop.regular.TransitionCaptureScale
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.toSize
import com.kyant.backdrop.regular.NativeGlassMipAtlas
import com.kyant.backdrop.regular.nativeGlassMipRectCount
import com.kyant.backdrop.regular.navigationGlassAtlasBaseSize
import com.kyant.backdrop.regular.navigationGlassCaptureScale
import com.kyant.backdrop.regular.navigationGlassGeometry
import com.kyant.backdrop.regular.navigationGlassLayerBackingSize
import com.kyant.backdrop.regular.navigationGlassOutputSize
import com.kyant.backdrop.regular.navigationGlassTransitionFinishScale
import com.kyant.backdrop.regular.navigationNativeShadowProfile
import com.kyant.backdrop.regular.regularCapturePadding
import com.kyant.backdrop.regular.regularOutputGuard
import kotlin.math.ceil
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigationGlassAtlasTest {
    @Test fun morphUsesMiniOpticsWhileOrdinaryGlassTracksLiveSize() {
        val mini = Size(960f, 168f)
        val host = Size(1080f, 2400f)
        val extent = navigationMaterialExtent(host, 3f, mini)
        assertEquals(56f, extent, 0f)
        assertEquals(360f, navigationMaterialExtent(host, 3f, null), 0f)
        assertEquals(.5f, TransitionCaptureScale, 0f)
        for (clear in listOf(true, false)) {
            assertEquals(navigationGlassGeometry(56f, clear), navigationGlassGeometry(extent, clear))
            assertFalse(navigationGlassGeometry(360f, clear) == navigationGlassGeometry(extent, clear))
        }
        assertEquals(navigationNativeShadowProfile(56f), navigationNativeShadowProfile(extent))
    }

    @Test fun foldingSurfacesKeepTheSameAtlasAndMipChain() {
        val policy = GlassBarCollapsePolicy
        for (density in listOf(1f, 2.625f, 3.5f)) {
            val width = (344f * density).roundToInt()
            val height = 64f * density
            val control = policy.CONTROL_DP * density
            val gap = policy.GAP_DP * density
            val progress = (-9..109).map { it / 100f }
            val frames = progress.map { p ->
                GlassBarCollapseLayout.controls(width.toFloat(), height, density, tabsCount = 4, progress = p)
            }

            val panelFloor = IntSize(
                (width + gap).roundToInt(),
                policy.capsuleHeight(height, control, -policy.SPRING_OVERSHOOT_LIMIT).roundToInt(),
            )
            assertStableAtlas(frames.map { IntSize(it.capsuleWidth.roundToInt(), it.height.roundToInt()) }, panelFloor, density)

            val searchFloor = IntSize(
                (maxOf(GlassTabGeometry(width.toFloat(), 4f * density, 0f, 4).tabWidth, control) + gap).roundToInt(),
                height.roundToInt(),
            )
            val searchFrames = frames.zip(progress).filter { (_, p) -> policy.searchAlpha(p) > 0.001f }
            assertStableAtlas(
                searchFrames.map { (frame, _) -> IntSize(frame.searchWidth.roundToInt(), frame.height.roundToInt()) },
                searchFloor, density,
            )

            val margin = (16f * density).roundToInt().toFloat()
            val screenWidth = width + 2 * margin.toInt()
            val miniFloor = IntSize(screenWidth, control.roundToInt())
            val miniFrames = progress.map { p ->
                val start = policy.miniStartMargin(margin, control, gap, p).roundToInt().coerceAtLeast(0)
                val end = policy.miniEndMargin(margin, control + gap, p).roundToInt().coerceAtLeast(0)
                IntSize(screenWidth - start - end, miniFloor.height)
            }
            assertStableAtlas(miniFrames, miniFloor, density)
        }
    }

    @Test fun zeroFloorKeepsTheLiveBaseWithoutExtraPixels() {
        val density = 2f
        val maximumLod = 2.8f
        for (viewport in listOf(IntSize(245, 128), IntSize(86, 86))) {
            val extent = minOf(viewport.width, viewport.height) / density
            val scale = navigationGlassCaptureScale(extent, density)
            val rawBase = rawBase(viewport, density, scale, extent, maximumLod, clear = false)
            val base = navigationGlassAtlasBaseSize(
                rawBase, IntSize.Zero, extent, density, scale, maximumLod, clear = false, exteriorShadow = true,
            )
            val guard = regularOutputGuard(density, navigationNativeShadowProfile(extent))
            val output = navigationGlassOutputSize(
                viewport.toSize(), IntSize.Zero, extent, density, guard, clear = false, exteriorShadow = true,
            )
            assertEquals(IntSize(ceil(viewport.width + 2f * guard).toInt(), ceil(viewport.height + 2f * guard).toInt()), output)
            assertEquals(rawBase, base)
            val atlas = NativeGlassMipAtlas(base, nativeGlassMipRectCount(base, maximumLod), reserved = false)
            assertFalse(atlas.recordsSourceSize)
            val packedSize = if (base.width <= base.height) IntSize(base.width, base.height + base.height / 2)
                else IntSize(base.width + base.width / 2, base.height)
            assertEquals(packedSize, atlas.size)
        }
    }

    @Test fun tabletMorphReusesTheAtlasAndOutputBackingAcrossNearbyFrames() {
        val density = 2f
        val mini = Size(1200f, 128f)
        val lod = 3.5f
        val extent = navigationMaterialExtent(mini, density, mini)
        val guard = regularOutputGuard(density, navigationNativeShadowProfile(extent))
        val firstViewport = IntSize(2048, 960)
        val viewports = listOf(firstViewport, IntSize(2050, 962), IntSize(2048, 960), IntSize(2304, 1152))
        fun liveBase(viewport: IntSize) = rawBase(viewport, density, TransitionCaptureScale, extent, lod, clear = false)
        fun liveOutput(viewport: IntSize) = navigationGlassOutputSize(
            viewport.toSize(), IntSize.Zero, extent, density, guard, clear = false, exteriorShadow = true,
        )

        val firstBase = navigationGlassLayerBackingSize(liveBase(firstViewport), reuseTransitionLayers = true)
        val firstAtlas = NativeGlassMipAtlas(firstBase, nativeGlassMipRectCount(firstBase, lod), reserved = true)
        val firstOutput = navigationGlassLayerBackingSize(liveOutput(firstViewport), reuseTransitionLayers = true)
        assertTrue(firstAtlas.recordsSourceSize)
        assertTrue(liveBase(viewports[1]) != liveBase(firstViewport))
        for ((index, viewport) in viewports.withIndex()) {
            val raw = liveBase(viewport)
            val output = liveOutput(viewport)
            val base = navigationGlassLayerBackingSize(raw, reuseTransitionLayers = true)
            val backing = navigationGlassLayerBackingSize(output, reuseTransitionLayers = true)
            assertTrue(base.width - raw.width in 0..63 && base.height - raw.height in 0..63)
            assertTrue(backing.width - output.width in 0..63 && backing.height - output.height in 0..63)
            assertEquals(raw, navigationGlassLayerBackingSize(raw, reuseTransitionLayers = false))
            assertEquals(index < viewports.lastIndex, firstAtlas.matches(base, nativeGlassMipRectCount(base, lod), reserved = true))
            assertEquals(index < viewports.lastIndex, firstOutput == backing)
        }
    }

    @Test fun largeMorphScalesCaptureAndFinishWithoutChangingTheLogicalShadowOutset() {
        val compact = IntSize(1200, 128)
        val large = IntSize(2560, 1600)
        val density = 2f
        val extent = navigationMaterialExtent(large.toSize(), density, compact.toSize())
        val guard = regularOutputGuard(density, navigationNativeShadowProfile(extent))
        assertEquals(1f, navigationGlassTransitionFinishScale(compact.toSize()), 0f)
        assertEquals(1f, navigationGlassTransitionFinishScale(Size(1024f, 512f)), 0f)
        assertTrue(navigationGlassTransitionFinishScale(Size(1025f, 512f)) in .999f..<1f)

        val finishScale = navigationGlassTransitionFinishScale(large.toSize())
        val captureScale = TransitionCaptureScale * finishScale
        assertEquals(.5f, finishScale, 0f)
        assertEquals(.25f, captureScale, 0f)
        val full = navigationGlassOutputSize(large.toSize(), IntSize.Zero, extent, density, guard,
            clear = false, exteriorShadow = true)
        val scaled = navigationGlassOutputSize(large.toSize(), IntSize.Zero, extent, density, guard,
            clear = false, exteriorShadow = true, finishScale = finishScale)
        assertEquals(full.width, (scaled.width / finishScale).toInt())
        assertEquals(full.height, (scaled.height / finishScale).toInt())
        assertEquals(full.width * full.height / 4, scaled.width * scaled.height)
        val raw = rawBase(large, density, captureScale, extent, lod = 3f, clear = false)
        val backing = navigationGlassLayerBackingSize(raw, reuseTransitionLayers = true)
        assertTrue(backing.width - raw.width in 0..63 && backing.height - raw.height in 0..63)
        assertTrue(backing.width < scaled.width)
    }

    private fun assertStableAtlas(viewports: List<IntSize>, floor: IntSize, density: Float) {
        for ((clear, maximumLod) in listOf(false to 3.5f, true to .55f)) {
            var atlas: NativeGlassMipAtlas? = null
            var backing: IntSize? = null
            for (viewport in viewports) {
                val extent = minOf(viewport.width, viewport.height) / density
                val scale = navigationGlassCaptureScale(extent, density)
                val guard = if (clear) regularOutputGuard(density, null)
                    else regularOutputGuard(density, navigationNativeShadowProfile(extent))
                val rawBase = rawBase(viewport, density, scale, extent, maximumLod, clear)
                val base = navigationGlassAtlasBaseSize(
                    rawBase, floor, extent, density, scale, maximumLod, clear, exteriorShadow = true,
                )
                val output = navigationGlassOutputSize(
                    viewport.toSize(), floor, extent, density, guard, clear, exteriorShadow = true,
                )
                val count = nativeGlassMipRectCount(base, maximumLod)
                val first = atlas ?: NativeGlassMipAtlas(base, count, reserved = true).also { atlas = it }
                assertTrue("viewport=$viewport floor=$floor base=$base", first.matches(base, count, reserved = true))
                val frameBacking = IntSize(
                    maxOf(first.size.width, output.width, floor.width),
                    maxOf(first.size.height, output.height, floor.height),
                )
                val firstBacking = backing ?: frameBacking.also { backing = it }
                assertEquals("viewport=$viewport floor=$floor backing=$frameBacking", firstBacking, frameBacking)
                assertTrue(base.width >= rawBase.width && base.height >= rawBase.height)
                assertEquals(nativeGlassMipRectCount(rawBase, maximumLod), count)
            }
        }
    }

    private fun rawBase(viewport: IntSize, density: Float, scale: Float, extent: Float, lod: Float, clear: Boolean): IntSize {
        val guard = if (clear) regularOutputGuard(density, null)
            else regularOutputGuard(density, navigationNativeShadowProfile(extent))
        val padding = regularCapturePadding(
            navigationGlassGeometry(extent, clear), density * scale, scale, lod, guard,
        )
        return IntSize(
            ceil(viewport.width * scale + 2f * padding).toInt(),
            ceil(viewport.height * scale + 2f * padding).toInt(),
        )
    }
}
