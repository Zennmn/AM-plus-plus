@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE") // Exercise backdrop internals in the existing JVM suite.

package dev.amenhancer.glass

import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.toSize
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.emptyBackdrop
import com.kyant.backdrop.regular.NativeGlassMipAtlas
import com.kyant.backdrop.regular.NavigationGlassMaterial
import com.kyant.backdrop.regular.NavigationGlassOptics
import com.kyant.backdrop.regular.TransitionCaptureScale
import com.kyant.backdrop.regular.TransitionGlassCapture
import com.kyant.backdrop.regular.TransitionGlassMaterial
import com.kyant.backdrop.regular.TransitionGlassInput
import com.kyant.backdrop.regular.TransitionGlassRecording
import com.kyant.backdrop.regular.nativeGlassMipRectCount
import com.kyant.backdrop.regular.navigationGlassAtlasBaseSize
import com.kyant.backdrop.regular.navigationGlassCaptureScale
import com.kyant.backdrop.regular.navigationGlassGeometry
import com.kyant.backdrop.regular.navigationGlassOutputSize
import com.kyant.backdrop.regular.navigationMaterialExtent
import com.kyant.backdrop.regular.navigationNativeShadowProfile
import com.kyant.backdrop.regular.paddedCaptureSize
import com.kyant.backdrop.regular.regularCapturePadding
import com.kyant.backdrop.regular.regularOutputGuard
import com.kyant.backdrop.regular.transitionGlassBlurProgram
import com.kyant.backdrop.regular.transitionGlassBounds
import com.kyant.backdrop.regular.transitionGlassInputSamples
import com.kyant.backdrop.regular.transitionGlassProgram
import com.kyant.backdrop.regular.transitionGlassRegion
import com.kyant.backdrop.regular.transitionGlassShadowBounds
import com.kyant.backdrop.regular.transitionLayerCapacity
import kotlin.math.ceil
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    @Test fun tabletMorphCapturesAndBakesOnceAcrossThirtyBackdropGenerations() {
        val recording = TransitionGlassRecording<Int> {}
        val capture = TransitionGlassCapture(emptyBackdrop(), Size(2560f, 1600f), 2f, LayoutDirection.Ltr,
            60f, Offset.Zero, Offset(1f, 0f), Offset(0f, 1f))
        val generation = mutableLongStateOf(0L)
        val capturedGenerations = mutableListOf<Long>()
        var bakes = 0
        var observed = 0
        val frames = (0 until 30).map { frame ->
            generation.longValue++
            transitionGlassBounds(.5f) {
                Rect(680f - 20f * frame, 1436f - 40f * frame, 1880f + 20f * frame, 1564f)
            }.also {
                Snapshot.observe(readObserver = { if (it === generation) observed++ }) {
                    assertEquals(1, recording.recordIfNeeded(capture.copy()) {
                        capturedGenerations += generation.longValue
                        ++bakes
                    })
                }
            }
        }
        assertEquals(30, frames.distinct().size)
        assertEquals(30L, generation.longValue)
        assertEquals(listOf(1L), capturedGenerations)
        assertEquals(1, bakes)
        assertEquals(0, observed)
    }

    @Test fun transitionWaitsForAReadyBackdropBeforeBakingTheSameCapture() {
        val released = mutableListOf<Int>()
        val recording = TransitionGlassRecording<Int> { released.add(it) }
        val capture = TransitionGlassCapture(emptyBackdrop(), Size(2560f, 1600f), 2f, LayoutDirection.Ltr,
            60f, Offset.Zero, Offset(1f, 0f), Offset(0f, 1f))
        repeat(2) {
            assertNull(recording.recordIfNeeded(capture, ready = false) { error("No backdrop yet") })
        }

        assertEquals(1, recording.recordIfNeeded(capture, ready = true) { 1 })
        assertEquals(1, recording.recordIfNeeded(capture.copy(), ready = true) { error("Already baked") })
        recording.release()
        assertEquals(listOf(1), released)
    }

    @Test fun tabletCaptureReplacesAndReleasesOnlyWhenItsSourceOrViewportChanges() {
        val released = mutableListOf<Int>()
        val recording = TransitionGlassRecording<Int> { released.add(it) }
        val source = EqualBackdrop()
        val capture = TransitionGlassCapture(source, Size(2560f, 1600f), 2f, LayoutDirection.Ltr,
            60f, Offset.Zero, Offset(1f, 0f), Offset(0f, 1f))
        val replacement = EqualBackdrop()
        assertEquals(source, replacement)
        val changes = listOf<(TransitionGlassCapture) -> TransitionGlassCapture>(
            { it.copy(source = replacement) },
            { it.copy(viewport = Size(1600f, 2560f)) },
            { it.copy(density = 3f) },
            { it.copy(direction = LayoutDirection.Rtl) },
            { it.copy(padding = 70f) },
            { it.copy(origin = Offset(20f, 33f)) },
            { it.copy(x = Offset(2f, 0f)) },
            { it.copy(y = Offset(0f, 2f)) },
        )
        var key = capture
        var bakes = 0
        assertEquals(1, recording.recordIfNeeded(key) { ++bakes })
        changes.forEachIndexed { index, change ->
            key = change(key)
            repeat(3) { assertEquals(index + 2, recording.recordIfNeeded(key) { ++bakes }) }
        }
        val captures = changes.size + 1
        assertEquals((1 until captures).toList(), released)
        recording.release()
        recording.release()
        assertEquals((1..captures).toList(), released)
        assertEquals(captures + 1, recording.recordIfNeeded(key) { ++bakes })
        recording.release()
        assertEquals((1..(captures + 1)).toList(), released)
    }

    @Test fun tabletConsumerStaysWithinTheShellAndKeepsTheHalfPixelPhaseWhenReversing() {
        val viewport = Size(2560f, 1600f)
        val padding = 97f
        val texture = paddedCaptureSize(viewport * TransitionCaptureScale, padding)
        val visible = Rect(Offset.Zero, viewport)
        val small = Rect(679f, 1435f, 1881f, 1565f)
        val large = Rect(256f, -37f, 2304f, 1599f)
        val sliver = Rect(2555f, 1587f, 2568f, 1602f)
        for (bounds in listOf(small, large, sliver, large, small)) {
            val finish = bounds.inflate(3f).intersect(visible)
            val region = transitionGlassRegion(finish, viewport, texture, padding, lensOutset = 32.5f, levelCount = 5)
            assertTrue(region.storage.width < viewport.width)
            assertTrue(region.storage.height <= viewport.height)
            assertTrue(region.origin.x + region.storage.width <= viewport.width)
            assertTrue(region.origin.y + region.storage.height <= viewport.height)
            assertTrue(region.storage.width >= finish.width && region.storage.height >= finish.height)
            val pixel = finish.topLeft + Offset(.5f, .5f)
            val cropped = region.sampleOrigin + (pixel - region.origin) * TransitionCaptureScale
            assertEquals(pixel * TransitionCaptureScale + Offset(padding, padding),
                cropped + Offset(region.samples.left.toFloat(), region.samples.top.toFloat()))
            assertTrue(cropped.x >= 32.5f && cropped.y >= 32.5f)
            assertTrue(cropped.x + 32.5f <= region.samples.width && cropped.y + 32.5f <= region.samples.height)
        }
    }

    @Test fun transitionLayerCapacityReusesBucketsAcrossReversalsAndKeepsEdgeSupport() {
        val viewport = Size(2560f, 1600f)
        val screen = Rect(Offset.Zero, viewport)
        val padding = 97f
        val texture = paddedCaptureSize(viewport * TransitionCaptureScale, padding)
        val finishes = (246..266).map { width ->
            Rect(2560f - width, 1424f, 2564f, 1604f).intersect(screen)
        }
        val capacities = mutableListOf<IntSize>()
        var capacity = IntSize.Zero
        for (finish in finishes + finishes.asReversed()) {
            val region = transitionGlassRegion(finish, viewport, texture, padding, lensOutset = 32.5f, levelCount = 5)
            capacity = transitionLayerCapacity(region.storage, capacity)
            capacities += capacity
            assertTrue(capacity.width >= region.storage.width && capacity.height >= region.storage.height)
            val localFinish = finish.translate(-region.origin)
            assertTrue(localFinish.left >= 0f && localFinish.top >= 0f)
            assertTrue(localFinish.right <= capacity.width && localFinish.bottom <= capacity.height)
            val pixel = finish.bottomRight - Offset(.5f, .5f)
            val sample = region.sampleOrigin + (pixel - region.origin) * TransitionCaptureScale
            assertEquals(pixel * TransitionCaptureScale + Offset(padding, padding),
                sample + Offset(region.samples.left.toFloat(), region.samples.top.toFloat()))
            assertTrue(sample.x + 32.5f <= region.samples.width && sample.y + 32.5f <= region.samples.height)
        }
        assertTrue(capacities.all { it.width >= 128 && it.height >= 128 })
        assertTrue(capacities.last().width >= capacities.first().width)
    }

    @Test fun consumerInputKeepsItsRecordingUntilTheRefractionFootprintMovesOutsideIt() {
        val texture = IntSize(1420, 900)
        val capacity = IntSize(384, 256)
        val start = IntRect(1150, 739, 1396, 894)
        val cached = transitionGlassInputSamples(start, capacity, texture, null, levelCount = 5)
        assertTrue(cached.left <= start.left && cached.right >= start.right)
        for (i in listOf(1, 4, 12, 24, 8, 0, -16)) {
            val samples = IntRect(start.left + i, start.top + i / 4, start.right + i, start.bottom + i / 4)
            val retained = transitionGlassInputSamples(samples, capacity, texture, cached, levelCount = 5)
            assertTrue(retained.left <= samples.left && retained.right >= samples.right)
            if (cached.left <= samples.left && cached.right >= samples.right) assertEquals(cached, retained)
        }
        val moved = IntRect(1090, 739, 1336, 894)
        val next = transitionGlassInputSamples(moved, capacity, texture, cached, levelCount = 5)
        assertTrue(next.left < cached.left && next.right < cached.right)
    }

    @Test fun tabletInteriorReadsOneBakedTexelAndRefractionIsConfinedToTheEdge() {
        for (mixing in listOf(false, true)) {
            val program = transitionGlassProgram(mixing)
            val interior = program.substringAfter("half4 transitionInterior").substringBefore("half4 transitionEdge")
            assertEquals(1, Regex("readBlurred\\(").findAll(interior).count())
            assertEquals(2, Regex("content\\.eval\\(").findAll(program).count())
            assertTrue(program.contains("nativeAtlasFiltered"))
            assertFalse(interior.contains("nativeGlassDisplacement"))
            assertTrue(interior.contains("nativeTint"))
            val edge = program.substringAfter("half4 transitionEdge").substringBefore("half4 main")
            assertTrue(edge.contains("nativeAtlasFiltered(address, rawField)"))
            assertFalse(edge.contains("edgeFillWeights"))
            assertFalse(edge.contains("min(filtered.rgb, local.rgb)"))
            assertFalse(edge.contains("max(filtered.rgb, local.rgb)"))
            assertTrue(edge.contains("nativeGlassShapeCoverage(field, 1.0)"))
            assertTrue(edge.contains("nativeCasdfHighlightCoverage"))
            assertTrue(program.contains("if (field.x <= -edgeDepth) return transitionInterior(address);"))
            assertEquals(mixing, program.contains("uniform float materialAppearanceMix;"))
        }
        val bake = transitionGlassBlurProgram(NativeGlassMipAtlas(IntSize(1280, 800), 5, false).samplingShader())
        assertTrue(bake.contains("nativeAtlasFiltered(p, float3(interiorDistance, 0.0, 0.0))"))
        assertTrue(bake.contains("nativeGlassLod(nativeAtlasRadii.y)"))
        assertTrue(bake.contains("nativeAtlasFillWeights"))
    }

    @Test fun transitionSourcesKeepOneBakedInteriorAndClampedMipEdges() {
        val program = transitionGlassProgram(levelCount = 5, mixing = false)
        val interior = program.substringAfter("half4 transitionInterior").substringBefore("half4 transitionEdge")
        assertEquals(1, Regex("readBlurred\\(").findAll(interior).count())
        assertTrue(program.contains("uniform float4 mipClamps[4]"))
        assertEquals(1, Regex("uniform float nativeAtlasLastLevel;").findAll(program).count())
        assertTrue(program.contains("clamp(coordinate, bounds.xy, bounds.zw)"))
        assertFalse(program.contains("uniform float3 edgeFillWeights"))
        val layout = TransitionGlassInput(IntRect(1118, 707, 1396, 894), IntSize(1420, 900), 5)
        assertEquals(4, layout.mips.size)
        assertTrue(layout.mips.all { it.left >= 0 && it.top >= 0 && it.right <= 1420 && it.bottom <= 900 })
        assertTrue(layout.clamps.indices.filter { it % 4 == 0 }.all { layout.clamps[it + 2] > layout.clamps[it] })
        assertTrue(layout.clamps.indices.filter { it % 4 == 1 }.all { layout.clamps[it + 2] > layout.clamps[it] })
    }

    @Test fun transitionShaderShapeFollowsViewportOpticsForSingleAndMultiLevelMaterials() {
        val viewport = Size(1440f, 3000f)
        val mini = Size(1200f, 224f)
        val regular = TransitionGlassMaterial(mini, diffusion = .8f, clear = false, density = 4f)
        val clear = TransitionGlassMaterial(mini, diffusion = 0f, clear = true, density = 4f)
        val regularLevels = regular.levelCount(regular.captureSize(viewport))
        val clearLevels = clear.levelCount(clear.captureSize(viewport))
        assertEquals(6, regularLevels)
        assertEquals(1, clearLevels)
        assertTrue(transitionGlassProgram(regularLevels, mixing = true).contains("uniform float materialAppearanceMix;"))
        assertTrue(transitionGlassProgram(regularLevels, mixing = false).contains("uniform float4 mipClamps[5]"))
        assertFalse(transitionGlassProgram(clearLevels, mixing = false).contains("uniform float4 mipClamps["))
    }

    private class EqualBackdrop : Backdrop by emptyBackdrop() {
        override fun equals(other: Any?) = other is EqualBackdrop
        override fun hashCode() = 0
    }

    @Test fun tabletMipTexturesShrinkPerAxisFromAHalfResolutionViewport() {
        val base = paddedCaptureSize(Size(2561f, 1601f) * TransitionCaptureScale, padding = 0f)
        val atlas = NativeGlassMipAtlas(base, nativeGlassMipRectCount(base, 3.5f), reserved = false)
        assertEquals(listOf(IntSize(1281, 801), IntSize(640, 400), IntSize(320, 200), IntSize(160, 100),
            IntSize(80, 50)), atlas.rects.map { it.size })
        assertFalse(atlas.recordsSourceSize)

        val thin = IntSize(5, 1)
        val thinAtlas = NativeGlassMipAtlas(thin, nativeGlassMipRectCount(thin, 9f), reserved = false)
        assertEquals(listOf(thin, IntSize(2, 1), IntSize(1, 1)), thinAtlas.rects.map { it.size })
    }

    @Test fun regularAndClearUseTheirOwnOpticsAndFinishGuard() {
        val mini = Size(1200f, 256f)
        val regular = TransitionGlassMaterial(mini, .5f, clear = false, density = 2f)
        val clear = TransitionGlassMaterial(mini, .5f, clear = true, density = 2f)
        val clearWithoutFrost = TransitionGlassMaterial(mini, 0f, clear = true, density = 2f)
        val clearWithFill = TransitionGlassMaterial(mini, .6f, clear = true, density = 2f)
        assertEquals(5f, regular.optics.radius, 0f)
        assertEquals(8f, regular.optics.fillRadius, 0f)
        assertEquals(.6f, regular.optics.outerOpacity, 0f)
        assertEquals(.75f, clear.optics.radius, 0f)
        assertEquals(0f, clear.optics.fillRadius, 0f)
        assertEquals(0f, clear.optics.outerOpacity, 0f)
        assertEquals(0f, clearWithoutFrost.optics.maximumLod, 0f)
        assertEquals(regular.optics.maximumLod, clearWithFill.optics.maximumLod, 0f)
        assertNull(clear.shadow)
        assertTrue(regularOutputGuard(2f, checkNotNull(regular.shadow)) > regular.edgeGuard)
        assertEquals(clear.edgeGuard, regular.edgeGuard, 0f)
    }

    @Test fun opaqueHandoffSkipsBothPassesAndTheVisibleShadowFitsInAHalfSizeMask() {
        assertNull(transitionGlassBounds(1f) { error("the opaque handoff should not read shell bounds") })
        val shell = checkNotNull(transitionGlassBounds(.98f) { Rect(15.6f, 30.4f, 1215.9f, 286.6f) })
        assertEquals(Rect(16f, 30f, 1216f, 286f), shell)
        val profile = navigationNativeShadowProfile(128f)
        val mask = transitionGlassShadowBounds(shell, Size(2560f, 1600f), 2f, profile)
        assertEquals(0f, mask.left, 0f)
        assertEquals(0f, mask.top, 0f)
        assertEquals(shell.right + regularOutputGuard(2f, profile), mask.right, 0f)
        assertEquals(shell.bottom + regularOutputGuard(2f, profile), mask.bottom, 0f)
        val raster = paddedCaptureSize(mask.size * TransitionCaptureScale, padding = 0f)
        assertEquals(ceil(mask.width * .5f).toInt(), raster.width)
        assertEquals(ceil(mask.height * .5f).toInt(), raster.height)
    }

    @Test fun phoneMiniTransitionUsesTheRestingCapsuleOpticsAtBothFoldWidths() {
        val density = 3f
        val heightDp = GlassPolicy.MINI_HEIGHT_DP.toFloat()
        val nativeDensity = density * navigationGlassCaptureScale(heightDp, density)
        val transitionDensity = density * TransitionCaptureScale
        for (width in listOf(984f, 672f)) {
            for (clear in listOf(false, true)) {
                val material = TransitionGlassMaterial(Size(width, heightDp * density), .6f, clear, density)
                val profile = navigationGlassGeometry(heightDp, clear)
                val native = NavigationGlassOptics(profile, nativeDensity, .6f, clear)
                assertEquals(native.radius / nativeDensity, material.optics.radius / transitionDensity, .00001f)
                assertEquals(native.fillRadius / nativeDensity, material.optics.fillRadius / transitionDensity, .00001f)
                assertEquals(native.outerOpacity, material.optics.outerOpacity, 0f)
                assertEquals(NavigationGlassMaterial.resolve(heightDp, false, Color.Transparent, .6f, clear), material.light)
                assertEquals(NavigationGlassMaterial.resolve(heightDp, true, Color.Transparent, .6f, clear), material.dark)
                if (clear) assertNull(material.shadow)
                else assertEquals(navigationNativeShadowProfile(heightDp), material.shadow)
            }
        }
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
