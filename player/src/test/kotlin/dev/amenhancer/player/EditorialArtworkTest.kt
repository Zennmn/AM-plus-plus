package dev.amenhancer.player

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import dev.amenhancer.glass.GlassHostView
import dev.amenhancer.module.hook.PlaybackEditorialArtwork
import dev.amenhancer.module.hook.TabletArtworkLayoutPolicy
import dev.amenhancer.player.contract.PlayerDetail
import dev.amenhancer.player.contract.PlayerInsets
import dev.amenhancer.player.contract.PlayerSheetStatus
import dev.amenhancer.player.contract.StandalonePlayerChromeGeometry
import dev.amenhancer.player.sheet.ArtworkFrame
import dev.amenhancer.player.sheet.PlayerSheetMotionFrame
import dev.amenhancer.player.sheet.PlayerSheetState
import dev.amenhancer.player.sheet.containsPoint
import dev.amenhancer.player.sheet.playerArtworkRect
import dev.amenhancer.player.sheet.playerBackgroundAlpha
import dev.amenhancer.player.sheet.playerContainerRect
import dev.amenhancer.player.sheet.playerSharedArtworkFrame
import dev.amenhancer.player.sheet.shellDrawBounds
import dev.amenhancer.player.sheet.SheetArtwork
import java.time.Duration
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

class EditorialArtworkTest {
    @Test fun tabletArtworkTracksTheExistingColumnWithoutResizing() {
        for ((w, h) in listOf(2560 to 1600, 2400 to 1800, 1920 to 1080, 1600 to 1500)) {
            val chrome = StandalonePlayerChromeGeometry(Rect(0f, 0f, w.toFloat(), h.toFloat()), Rect.Zero, h - 90f, 0f,
                systemBars = PlayerInsets(top = 40, bottom = 32), cutout = PlayerInsets(left = 66, right = 16))
            val column = TabletArtworkLayoutPolicy.songColumn(w - 82, h - 72, nativeProgressLabelHeightPx = 48)!!
            for (rtl in listOf(false, true)) for (portrait in listOf(false, true)) {
                val frame = tabletArtFrame(chrome, portrait, rtl)!!
                if (!portrait) assertEquals(column.contentWidth, frame.width)
                assertEquals(if (portrait) .75f else 1f, frame.width.toFloat() / frame.height, .001f)
                assertTrue(frame.top + frame.visibleHeight <= 40 + column.metadataTop)
                assertTrue(frame.top >= 0 && frame.visibleHeight in 1 until frame.height)
                assertEquals((w + 50) / 2f, frame.left(0f) + frame.width / 2f, .51f)
                assertEquals(column.contentLeft,
                    if (rtl) w - 16 - frame.left(1f) - frame.width else frame.left(1f) - 66)
                for (step in 0..10) {
                    val offset = frame.left(step / 10f) - frame.anchor
                    assertTrue(offset <= 0 && offset + frame.extent.width >= w)
                }
            }
        }
    }

    @Test fun tallTabletArtIncludesTheStatusBarAndKeepsItsLetteringBelowTheHandle() {
        val chrome = StandalonePlayerChromeGeometry(Rect(0f, 0f, 3392f, 2400f), Rect.Zero, 2190f, 0f,
            density = 2.625f, systemBars = PlayerInsets(top = 106, bottom = 42))
        val frame = tabletArtFrame(chrome, portrait = true, rtl = false)!!
        val column = TabletArtworkLayoutPolicy.songColumn(3392, 2252)!!
        assertEquals(1367, frame.width)
        assertEquals(111, frame.split)
        assertTrue(frame.top in 79..155)
        assertTrue(frame.top + frame.width * .08f > 106 + column.thumbCenterY + column.thumbHeight / 2f)
        assertTrue(frame.top + frame.visibleHeight in 1620..1740)
    }

    @Test fun landscapeKeepsTheTopOfTheTallVideoAndLeavesRoomForBothEdges() {
        assertEquals(IntRect(58, 0, 418, 480), landscapeArtworkBounds(IntSize(932, 430)))
        for (size in listOf(IntSize(2376, 1080), IntSize(2622, 1206), IntSize(2796, 1290),
            IntSize(1920, 1080), IntSize(1100, 1000), IntSize(2560, 1080))) {
            val frame = landscapeArtworkBounds(size)
            assertEquals(0, frame.top)
            assertTrue(frame.bottom >= size.height)
            assertTrue(frame.left > 0 && frame.right < size.width * .47f)
            assertEquals(size.width * .255f, frame.left + frame.width / 2f, .51f)
            if (size.width >= size.height * 2) {
                assertEquals(.75f, frame.width.toFloat() / frame.height, .001f)
                assertTrue(frame.height <= size.height * 1.121f)
            }
        }
    }

    @Test fun staleFramesCannotRevealTheNextMediaItemOrReboundOutput() {
        val output = Any()
        assertTrue(acceptsEditorialFrame("1", "1", output, output))
        assertFalse(acceptsEditorialFrame("2", "1", output, output))
        assertFalse(acceptsEditorialFrame("2", "2", Any(), output))
        assertFalse(acceptsEditorialFrame(null, null, output, output))
    }

    @Test fun temporaryErrorsBackOffAndRefilledUrlsRecoverExhaustedPlayback() {
        val art = PlaybackEditorialArtwork("old", null)
        val choice = EditorialSelection(art.source(42)!!)
        val newer = art.copy(updatedTallUrl = "new")
        assertFalse(choice.refresh(newer))
        assertEquals(500L, choice.retry(art, false))
        assertEquals(1000L, choice.retry(art, false))
        assertNull(choice.retry(art, false))
        assertTrue(choice.exhausted)
        assertTrue(choice.refresh(newer))
        assertFalse(choice.exhausted)
        assertEquals("new", choice.current.url)
        assertEquals(500L, choice.retry(newer, false))
        assertFalse(choice.refresh(newer))
    }

    @Test fun freshPreferredUrlCanRecoverAfterTheAlternateAlsoFailed() {
        val art = PlaybackEditorialArtwork("old", "square")
        val choice = EditorialSelection(art.source(42)!!)
        assertEquals(0L, choice.retry(art, true))
        assertNull(choice.retry(art, true))
        val update = art.copy(updatedTallUrl = "new")
        assertTrue(choice.refresh(update))
        assertEquals(EditorialArtworkSource(42, "new", true), choice.current)
        assertNull(choice.retry(update, true))
        assertFalse(choice.refresh(update))
    }

    @Test fun allLayoutsPreferTallAndKeepQueueIdentity() {
        val covers = PlaybackEditorialArtwork("tall.m3u8", "square.mp4")
        assertEquals(EditorialArtworkSource(4, "tall.m3u8", true), covers.source(4))
        assertEquals(covers.source(4), covers.copy(squareUrl = null).source(4))
        assertEquals(EditorialArtworkSource(4, "square.mp4", false), covers.copy(tallUrl = null).source(4))
        assertNotEquals(covers.source(4), covers.source(5))
    }

    @Test fun collapsedAndMovingSheetsWarmWhileBackgroundAndMusicVideoRelease() {
        fun target(
            status: PlayerSheetStatus = PlayerSheetStatus.EXPANDED, transitioning: Boolean = false,
            visible: Boolean = true, focused: Boolean = true, video: Boolean = false,
            detail: PlayerDetail? = null,
        ) = editorialArtworkTarget(status, transitioning, visible, focused, video, PlayerLayout.Portrait, detail)
        val paused = EditorialArtworkTarget.Paused
        val released = EditorialArtworkTarget.Released
        assertEquals(paused, target(PlayerSheetStatus.COLLAPSED))
        assertEquals(paused, target(PlayerSheetStatus.SETTLING, transitioning = true))
        assertEquals(paused, target(transitioning = true))
        assertEquals(paused, target(focused = false))
        assertEquals(paused, target(detail = PlayerDetail.Lyrics))
        assertEquals(paused, target(detail = PlayerDetail.Queue))
        assertEquals(EditorialArtworkTarget.Playing, target())
        assertEquals(released, target(visible = false))
        assertEquals(released, target(PlayerSheetStatus.COLLAPSED, video = true))
    }

    @Test fun bothLandscapeLayoutsKeepArtworkPlayingBesideBothDetailPages() {
        val host = Rect(0f, 0f, 2400f, 1350f)
        val geometry = StandalonePlayerChromeGeometry(host, Rect(0f, 1000f, 800f, 1100f), 1000f, 0f, density = 2f)
        for ((viewport, layout) in listOf(geometry to PlayerLayout.Tablet,
            geometry.copy(hostBounds = Rect(0f, 0f, 2400f, 1000f)) to PlayerLayout.Narrow)) {
            assertEquals(layout, viewport.playerLayout())
            for (detail in listOf(null, PlayerDetail.Lyrics, PlayerDetail.Queue)) {
                assertEquals(EditorialArtworkTarget.Playing, editorialArtworkTarget(PlayerSheetStatus.EXPANDED,
                    transitioning = false, visible = true, focused = true, isVideo = false, layout, detail))
            }
        }
    }

    @Test fun incompatibleVideoOnlyTriesOneOtherFlavor() {
        val art = PlaybackEditorialArtwork("tall", "square")
        val choice = EditorialSelection(art.source(42)!!)
        assertEquals(0L, choice.retry(art, true))
        assertEquals(EditorialArtworkSource(42, "square", false), choice.current)
        assertNull(choice.retry(art, true))
        assertTrue(choice.exhausted)
    }

    @Test fun portraitSharedCoverFollowsTheOriginalFlightAndComplementsTheBackground() {
        val host = Rect(25f, 30f, 425f, 830f)
        val bar = Rect(90f, 750f, 360f, 798f)
        val mini = ArtworkFrame(Rect(104f, 760f, 132f, 788f), 9f)
        val card = ArtworkFrame(Rect(35f, 100f, 365f, 430f), 12f, 18f)
        for (step in 0..100) {
            val p = step / 100f
            val frame = PlayerSheetMotionFrame(playerContainerRect(bar, host, p), p)
            val ordinary = playerSharedArtworkFrame(mini, card, bar, host, frame, portraitHandoff = false)
            val portrait = playerSharedArtworkFrame(mini, card.copy(opacity = 0f), bar, host, frame, portraitHandoff = true)
            assertEquals(playerArtworkRect(mini.bounds, card.bounds.translate(host.topLeft), bar, host, frame), portrait.bounds)
            assertEquals(ordinary.copy(opacity = 1f - playerBackgroundAlpha(p)), portrait)
            if (step == 0) assertEquals(mini, portrait)
            if (step == 100) assertEquals(0f, portrait.opacity, 0f)
        }
        val halfway = PlayerSheetMotionFrame(playerContainerRect(bar, host, .5f), .5f)
        val header = card.copy(bounds = Rect(8f, 20f, 76f, 88f), opacity = .4f)
        assertEquals(.7f, playerSharedArtworkFrame(mini, header, bar, host, halfway, portraitHandoff = false).opacity, .001f)
        val unmeasured = playerSharedArtworkFrame(mini, null, bar, host, halfway, portraitHandoff = true)
        assertEquals(mini.bounds.translate(halfway.bounds.topLeft - bar.topLeft), unmeasured.bounds)
        assertEquals(1f, unmeasured.opacity + playerBackgroundAlpha(.5f), .001f)
    }

    @Test fun portraitCoverUsesTheGlassShellDuringExpansionAndReturnsToTheNativeSlot() = runBlocking(TestFrameClock()) {
        val host = Rect(24f, 32f, 424f, 832f)
        val bar = Rect(88f, 752f, 360f, 800f)
        val mini = ArtworkFrame(Rect(104f, 760f, 136f, 792f), 9f)
        val geometry = StandalonePlayerChromeGeometry(host, bar, 752f, 32f, nativeArtwork = mini)
        val sheet = PlayerSheetState(this, geometry)
        val card = ArtworkFrame(Rect(35f, 100f, 365f, 430f), 12f, opacity = 0f)
        fun sharedCover() = playerSharedArtworkFrame(mini, card, sheet.miniMaterial, host, sheet.frame, portraitHandoff = true)

        sheet.beginDrag()
        assertEquals(mini, sharedCover())
        sheet.dragBy(-180f)
        val shell = playerContainerRect(bar, host, .25f)
        assertEquals(PlayerSheetMotionFrame(shell, .25f), sheet.frame)
        assertEquals(shell.translate(-host.topLeft), sheet.shellDrawBounds(host))
        assertTrue(sheet.containsPoint(shell.center))
        assertTrue(sheet.needsGlass)
        assertEquals(1f, sharedCover().opacity + playerBackgroundAlpha(sheet.morphProgress), .001f)
        sheet.endDrag(-1000f)
        awaitSettled(sheet)
        assertEquals(host, sheet.frame.bounds)
        assertEquals(0f, sharedCover().opacity, 0f)

        sheet.beginDrag()
        sheet.dragBy(180f)
        assertEquals(PlayerSheetMotionFrame(host.translate(0f, 180f), 1f), sheet.frame)
        assertEquals(.75f, sheet.p, 0f)
        assertEquals(0f, sharedCover().opacity, 0f)
        sheet.endDrag(1000f)
        awaitSettled(sheet)
        assertEquals(PlayerSheetStatus.COLLAPSED, sheet.status)
        assertEquals(bar, sheet.frame.bounds)
        assertEquals(mini, sharedCover())
    }

    @Test fun surfaceBootstrapDrawsOnlyTheTextureUntilTheFirstFrameFadesIn() {
        assertEquals(1f / 255f, editorialTextureAlpha(true, 0f), 0f)
        assertEquals(0f, editorialTextureAlpha(false, 0f), 0f)
        assertEquals(.5f, editorialTextureAlpha(false, .5f), 0f)
        assertFalse(portraitVideoBlurVisible(true, 0f, true, 1f))
        assertFalse(portraitVideoBlurVisible(true, 0f, false, 0f))
        assertTrue(portraitVideoBlurVisible(true, 0f, false, .01f))
        assertTrue(portraitVideoBlurVisible(true, .75f, false, 1f))
        assertFalse(portraitVideoBlurVisible(true, 1f, false, 1f))
        assertFalse(portraitVideoBlurVisible(false, 0f, false, 1f))
    }

    @Test fun portraitBandBlendsBeforeTheJoinAndFitsAboveTheTitle() {
        for (height in listOf(500f, 1_000f, 1_600f)) {
            val band = portraitArtworkBand(375f, height, 305f)
            assertEquals(500f, band.videoHeight, 0f)
            assertTrue(band.blurTop in 0f..band.opaqueTop)
            assertTrue(band.opaqueTop < band.videoHeight)
            assertTrue(band.opaqueTop <= 305f)
            assertTrue(band.opaqueTop <= height)
            assertTrue(band.blurEnd in band.opaqueTop..height)
            assertEquals(215f, band.blurTop, .001f)
            assertEquals(267.5f, band.opaqueTop, .001f)
            assertEquals(455f, band.blurEnd, .001f)
        }
    }

    @Test fun portraitShrinksProportionallyIntoTheHeaderAsTheStillTakesOver() {
        val viewport = Size(400f, 900f)
        val header = Rect(34f, 80f, 102f, 148f)
        assertEquals(Rect(0f, 0f, 400f, 900f), portraitArtworkBounds(viewport, header, 0f))
        val midway = portraitArtworkBounds(viewport, header, .5f)
        assertEquals(17f, midway.left, 0f)
        assertEquals(viewport.height / viewport.width, midway.height / midway.width, .001f)
        val end = portraitArtworkBounds(viewport, header, 1f)
        assertEquals(header.topLeft, end.topLeft)
        assertEquals(header.width, end.width, 0f)
        assertEquals(0f, portraitCardAlpha(.5f), 0f)
        assertEquals(1f, portraitCardAlpha(1f), 0f)
    }

    @Test fun centerCropKeepsTallAndWideVideoProportions() {
        assertEquals(Size(1f, 4f / 3f), editorialCenterCrop(Size(300f, 300f), .75f))
        assertEquals(Size(2f, 1f), editorialCenterCrop(Size(300f, 400f), 1.5f))
        assertEquals(Size(1f, 1f), editorialCenterCrop(Size(300f, 400f), .75f))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class EditorialOverlayTest {
    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun tabletLightUsesBothSidesAndTheBottomOfTheWholePoster() {
        val chrome = StandalonePlayerChromeGeometry(Rect(0f, 0f, 2560f, 1600f), Rect.Zero, 1500f, 0f)
        val frame = tabletArtFrame(chrome, portrait = true, rtl = false)!!
        val image = Bitmap.createBitmap(288, 384, Bitmap.Config.ARGB_8888)
        val paint = android.graphics.Paint()
        Canvas(image).apply {
            drawColor(Color.BLUE)
            drawRect(0f, 230f, 144f, 384f, paint.apply { color = Color.GREEN })
            drawRect(144f, 230f, 288f, 384f, paint.apply { color = Color.RED })
        }
        for (live in listOf(false, true)) for (preview in listOf(true, false)) {
            val light = tabletLight(frame, image, WholeArtwork, Color.DKGRAY, live, preview)
            for (panel in listOf(light.centered, light.split)) {
                val bitmap = panel.asAndroidBitmap()
                fun at(x: Float, y: Float) = bitmap.getPixel(
                    ((frame.anchor + x * frame.width) * bitmap.width / frame.extent.width).toInt(),
                    (y * bitmap.height).toInt())
                val sky = at(1.4f, .12f)
                val left = at(-.45f, .95f)
                val right = at(1.45f, .95f)
                assertTrue(Color.blue(sky) > Color.red(sky) * 2)
                assertTrue(Color.green(left) > Color.blue(left) * 2)
                assertTrue(Color.red(right) > Color.blue(right) * 2)
                assertEquals(255, Color.alpha(left))
                assertEquals(255, Color.alpha(right))
                assertTrue(Color.alpha(at(.5f, .35f)) < 24)
            }
        }
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun tabletPastelArtPreservesTheWarmSkyAndCoolFootInTheReadingArea() {
        val frame = TabletArtFrame(IntSize(1040, 720), 311, 40, 24, 419, 559, 466)
        val image = Bitmap.createBitmap(96, 128, Bitmap.Config.ARGB_8888)
        Canvas(image).apply {
            drawColor(Color.rgb(226, 192, 208))
            drawRect(0f, 88f, 96f, 128f, android.graphics.Paint().apply { color = Color.rgb(174, 176, 192) })
        }
        for (preview in listOf(true, false)) {
            val light = tabletLight(frame, image, WholeArtwork, Color.DKGRAY, live = true, preview)
            val split = light.split.asAndroidBitmap()
            val x = split.width * 9 / 10
            val sky = split.getPixel(x, split.height / 8)
            val foot = split.getPixel(x, split.height * 9 / 10)
            assertTrue(Color.green(sky) in 78..98)
            assertTrue(Color.red(sky) > Color.blue(sky))
            assertTrue(Color.green(foot) in 70..88)
            assertTrue(Color.blue(foot) > Color.red(foot))
            assertTrue(Color.green(light.centered.asAndroidBitmap().getPixel(x, split.height / 8)) > Color.green(sky))
        }
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun tabletWhitePosterKeepsTheCenterClearAndProtectsTheTitleAndReadingArea() {
        val frame = TabletArtFrame(IntSize(1040, 720), 311, 40, 24, 419, 559, 466)
        val image = Bitmap.createBitmap(96, 128, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val light = tabletLight(frame, image, WholeArtwork, Color.WHITE, live = true)
        fun brightness(panel: Bitmap, x: Int, y: Int): Int {
            val pixel = panel.getPixel(x * panel.width / frame.extent.width, y * panel.height / frame.extent.height)
            return 255 - (255 - Color.red(pixel)) * Color.alpha(pixel) / 255
        }
        val center = light.centered.asAndroidBitmap()
        val split = light.split.asAndroidBitmap()
        assertEquals(255, brightness(center, 520, 250))
        assertTrue(brightness(center, 520, 490) in 80..120)
        assertTrue(brightness(split, 500 + frame.anchor - frame.split, 260) < 120)
        assertTrue(brightness(split, 520, 640) < brightness(center, 520, 640))
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun landscapePastelsKeepTheirLightAndColourWithoutLiftingMidtones() {
        val size = IntSize(2376, 1080)
        val image = Bitmap.createBitmap(96, 128, Bitmap.Config.ARGB_8888)
        image.eraseColor(Color.rgb(226, 192, 208))
        Canvas(image).drawRect(0f, 76f, 96f, 128f, android.graphics.Paint().apply {
            color = Color.rgb(166, 174, 196)
        })
        val light = landscapeSurround(image, WholeArtwork, size, rtl = false)
        for (layer in listOf(light.still, light.moving)) {
            val panel = layer.asAndroidBitmap()
            val x = panel.width * 9 / 10
            val sky = panel.getPixel(x, panel.height / 8)
            val foot = panel.getPixel(x, panel.height * 9 / 10)
            assertTrue(Color.green(sky) in 78..98)
            assertTrue(Color.red(sky) > Color.blue(sky))
            assertTrue(Color.green(foot) in 70..88)
            assertTrue(Color.blue(foot) > Color.red(foot))
        }
        image.eraseColor(Color.rgb(130, 130, 130))
        val mid = landscapeSurround(image, WholeArtwork, size, rtl = false).moving.asAndroidBitmap()
        assertTrue(Color.green(mid.getPixel(mid.width * 9 / 10, mid.height / 2)) in 54..55)
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun landscapeWhiteEdgeDoesNotWashOutTheStartOfTheTitle() {
        val image = Bitmap.createBitmap(96, 128, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(180, 165, 182))
            Canvas(this).drawRect(75f, 0f, 96f, 128f, android.graphics.Paint().apply { color = Color.WHITE })
        }
        val light = landscapeSurround(image, WholeArtwork, IntSize(1920, 1080), rtl = false)
        val panel = light.still.asAndroidBitmap()
        // In a 640 × 360 dp window, the first letter is just past the midpoint.
        val title = panel.getPixel((panel.width * .506f).toInt(), panel.height / 5)
        assertTrue(Color.green(title) < 150)
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun movingCoverFadesIntoThePanelWithoutVerticalBands() {
        checkLandscapeFade(190)
        checkLandscapeFade(255)
    }

    private fun checkLandscapeFade(level: Int) {
        val size = IntSize(2376, 1080)
        val color = Color.rgb(level, level, level)
        val image = Bitmap.createBitmap(72, 96, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        val overlay = landscapeSurround(image, WholeArtwork, size, rtl = false).moving.asAndroidBitmap()
        // Measure the cached 8-bit mask without rounding the composite to 8 bits again.
        val panel = Bitmap.createBitmap(overlay.width, overlay.height, Bitmap.Config.RGBA_F16)
        panel.eraseColor(color)
        Canvas(panel).drawBitmap(overlay, 0f, 0f, null)

        // Average out subpixel rounding and check the slope on both sides of the video edge.
        val edge = landscapeArtworkBounds(size).right * panel.width / size.width
        val levels = (edge - panel.width / 10..edge + panel.width / 5).map { x ->
            (0 until panel.height).sumOf { y -> panel.getColor(x, y).red().toDouble() }.toFloat() * 255f / panel.height
        }
        assertTrue(levels.first() > level - 15f && levels.last() < 100f)
        val drops = levels.zipWithNext { a, b -> a - b }
        assertTrue(drops.all { it >= -.15f })
        assertTrue(drops.zipWithNext().all { (a, b) -> kotlin.math.abs(a - b) < .6f })
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun brightPostersShadeEarlierWithoutVeilingDarkArtwork() {
        val size = IntSize(2376, 1080)
        val frame = landscapeArtworkBounds(size)
        val image = Bitmap.createBitmap(72, 96, Bitmap.Config.ARGB_8888)
        fun shoulder(color: Int): Int {
            image.eraseColor(color)
            val overlay = landscapeSurround(image, WholeArtwork, size, rtl = false).still.asAndroidBitmap()
            val x = (frame.right - frame.width / 8) * overlay.width / size.width
            return Color.alpha(overlay.getPixel(x, overlay.height / 2))
        }
        assertEquals(0, shoulder(Color.BLACK))
        assertTrue(shoulder(Color.WHITE) in 1..64)
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun landscapeSurroundLeavesVideoClearAndDarkensOnlyTheControlSide() {
        val image = Bitmap.createBitmap(72, 96, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        val paint = android.graphics.Paint()
        image.eraseColor(Color.rgb(80, 150, 220))
        paint.color = Color.rgb(210, 140, 60)
        canvas.drawRect(0f, 50f, 72f, 96f, paint)
        val size = IntSize(2376, 1080)
        val frame = landscapeArtworkBounds(size)
        for (rtl in listOf(false, true)) {
            val result = landscapeSurround(image, WholeArtwork, size, rtl).still.asAndroidBitmap()
            fun at(x: Int, y: Float): Int {
                val index = x * result.width / size.width
                return result.getPixel(if (rtl) result.width - 1 - index else index, (y * result.height).toInt())
            }
            assertEquals(0, Color.alpha(at(frame.left + frame.width / 2, .5f)))
            assertEquals(255, Color.alpha(at(frame.left, .5f)))
            assertEquals(255, Color.alpha(at(frame.right, .5f)))
            assertTrue(Color.alpha(at(frame.right - frame.width / 25, .5f)) in 1..254)
            val panel = size.width * 3 / 4
            assertTrue(Color.blue(at(panel, .1f)) > Color.red(at(panel, .1f)))
            assertTrue(Color.red(at(panel, .9f)) > Color.blue(at(panel, .9f)))
            assertTrue(Color.blue(at(panel, .1f)) < Color.blue(at(0, .1f)))
        }
    }

    @Test fun portraitSquareAndStaticTracksShareOneMountedTexture() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val host = GlassHostView(activity, bleedDp = 0)
        val player = EditorialArtworkPlayer(activity, { _, _ -> error("Unexpected prepare") }, { false })
        val sheet = PlayerSheetState(CoroutineScope(EmptyCoroutineContext),
            StandalonePlayerChromeGeometry(Rect(0f, 0f, 300f, 600f), Rect(0f, 540f, 300f, 600f), 540f, 0f),
            initiallyExpanded = true)
        val artwork = SheetArtwork(sheet)
        val tall = EditorialArtworkSource(1, "tall", true)
        val source = mutableStateOf<EditorialArtworkSource?>(tall)
        val progress = mutableStateOf(0f)
        val landscape = mutableStateOf(false)
        val tablet = mutableStateOf<TabletArtwork?>(null)
        val fade = mutableStateOf(0f)
        fun findTexture(view: View): EditorialTextureView? {
            if (view is EditorialTextureView) return view
            if (view is ViewGroup) for (index in 0 until view.childCount) {
                findTexture(view.getChildAt(index))?.let { return it }
            }
            return null
        }
        var composed: EditorialArtworkSource? = null
        fun render(): EditorialTextureView {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(64))
            assertEquals(source.value, composed)
            // Dispatch drawing to flush Compose child placement. Robolectric has no GPU TextureLayer.
            host.draw(Canvas())
            return checkNotNull(findTexture(host))
        }
        try {
            host.content {
                val item = source.value
                EditorialOverlay(player, item, false, artwork, 300f, null, progress.takeUnless { landscape.value }, fade,
                    tablet = tablet.value)
                SideEffect { composed = item }
            }
            activity.setContentView(host, ViewGroup.LayoutParams(300, 600))
            val texture = render()
            assertEquals(300, texture.width)
            assertEquals(400, texture.height)
            val surface = SurfaceTexture(0)
            texture.setSurfaceTexture(surface)
            texture.showPlayback(false)
            fade.value = 1f
            assertSame(texture, render())
            landscape.value = true
            host.layoutParams = host.layoutParams.apply { width = 600; height = 300 }
            assertSame(texture, render())
            assertEquals(232, texture.width)
            assertEquals(309, texture.height)
            val frame = TabletArtFrame(IntSize(1040, 720), 311, 40, 24, 419, 559, 466)
            val pane = mutableStateOf(0f)
            tablet.value = TabletArtwork(frame, pane, tabletLight(frame, null, WholeArtwork, Color.DKGRAY, false, true))
            host.layoutParams = host.layoutParams.apply { width = 1040; height = 720 }
            for (fraction in listOf(0f, .5f, 1f, .25f, 0f)) {
                pane.value = fraction
                assertSame(texture, render())
                assertEquals(frame.width, texture.width)
                assertEquals(frame.height, texture.height)
                assertSame(surface, texture.surfaceTexture)
            }
            tablet.value = null
            landscape.value = false
            host.layoutParams = host.layoutParams.apply { width = 300; height = 600 }
            assertSame(texture, render())
            assertEquals(400, texture.height)
            progress.value = 1f
            assertSame(texture, render())
            progress.value = 0f
            source.value = EditorialArtworkSource(2, "square", false)
            assertSame(texture, render())
            assertEquals(300, texture.height)
            source.value = null
            assertSame(texture, render())
            source.value = tall.copy(queueId = 3)
            assertSame(texture, render())
            assertEquals(400, texture.height)
            assertSame(surface, texture.surfaceTexture)
        } finally {
            player.release()
            controller.pause().stop().destroy()
        }
    }
}
