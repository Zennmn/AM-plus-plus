package dev.amenhancer.player

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import dev.amenhancer.player.background.AlbumTextureProcessor
import dev.amenhancer.player.contract.StandalonePlayerChromeGeometry
import dev.amenhancer.player.sheet.ArtworkFrame
import dev.amenhancer.player.sheet.PlayerSheetMotionFrame
import dev.amenhancer.player.sheet.PlayerSheetState
import dev.amenhancer.player.sheet.SheetArtwork
import dev.amenhancer.player.sheet.playerContainerRect
import dev.amenhancer.player.sheet.playerSharedArtworkFrame
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ArtworkContentTest {
    private fun album(
        l: Int = 0, r: Int = l, t: Int = 0, b: Int = t,
        border: Int = Color.rgb(4, 0, 0), inside: Int = Color.CYAN,
    ) = Bitmap.createBitmap(1080, 1080, Bitmap.Config.ARGB_8888).apply {
        eraseColor(border)
        Canvas(this).drawRect(l.toFloat(), t.toFloat(), 1080f - r, 1080f - b, Paint().apply { color = inside })
    }

    @Test fun safeBoxPreservesProportionsWithAndWithoutTrimming() = runBlocking {
        for ((w, h) in listOf(754 to 1080, 809 to 1080, 975 to 1080, 674 to 600)) {
            val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val aspect = bitmap.cardAspect(artworkContent(bitmap, false))
            assertEquals(w.toFloat() / h, aspect, .0001f)
            assertEquals(aspect, bitmap.cardAspect(artworkContent(bitmap, true)), 0f)
            assertNull(bitmap.cachedArtworkContent())
            for (side in listOf(68f, 320f, 560f)) {
                val size = artworkCardSize(side, aspect)
                assertEquals(side, size.maxDimension, .001f)
                assertEquals(aspect, size.width / size.height, .0001f)
            }
        }
        for ((w, h) in listOf(1080 to 1071, 908 to 900, 1071 to 1080, 1080 to 1080)) {
            assertEquals(1f, artworkAspect(w, h, WholeArtwork), 0f)
        }
        assertEquals(.5f, artworkAspect(100, 1080, WholeArtwork), 0f)
        assertEquals(2f, artworkAspect(1080, 100, WholeArtwork), 0f)
    }

    @Test fun trimsOnlyMatchingBlackBarsAndSamplesOnlyThePicture() = runBlocking {
        for (inset in listOf(52, 135)) {
            val cover = album(inset)
            val original = artworkContent(cover, false)
            assertNull(cover.cachedArtworkContent())
            assertEquals(1f, cover.cardAspect(original), 0f)
            val untrimmed = AlbumTextureProcessor.processVariants(cover, original)!!.second
            assertNotEquals(untrimmed.getPixel(16, 16), untrimmed.getPixel(0, 16))
            val region = artworkContent(cover, true)
            val offset = inset / 1080f
            assertEquals(Rect(offset, 0f, 1f - offset, 1f), region)
            assertEquals(1f - 2 * offset, cover.cardAspect(region), .0001f)
            assertEquals(Rect(0f, offset, 1f, 1f - offset), artworkContent(album(t = inset), true))
            assertEquals(WholeArtwork, artworkContent(cover, false))
            val texture = AlbumTextureProcessor.processVariants(cover, region)!!.second
            assertEquals(texture.getPixel(16, 16), texture.getPixel(0, 16))
            cover.eraseColor(Color.BLACK)
            assertEquals(WholeArtwork, artworkContent(cover, true))
        }
    }

    private fun dimBottom(cover: Bitmap) {
        // 270 samples across the bottom, including the black corners and only 53 bright samples.
        val paint = Paint()
        Canvas(cover).apply {
            paint.color = Color.rgb(18, 18, 18)
            drawRect(135f, 1064f, 945f, 1080f, paint)
            paint.color = Color.BLACK
            drawRect(280f, 1064f, 344f, 1080f, paint)
            paint.color = Color.GRAY
            drawRect(540f, 1064f, 752f, 1080f, paint)
        }
    }

    @Test fun darkBottomDoesNotVetoSideBarsOrCountTheirCorners() = runBlocking {
        val cover = album(135).also(::dimBottom)
        assertEquals(Rect(.125f, 0f, .875f, 1f), artworkContent(cover, true))
    }

    @Test fun compressedBarsEndAtTheFirstFullColumnOfDarkArtwork() = runBlocking {
        val cover = album(135)
        // Mojiezuo profile. Each of the 270 measured samples represents four source rows.
        fun column(x: Int, dark: Int, mid: Int, light: Int, peak: Int) {
            val pixels = IntArray(1080) { y ->
                val level = when (y / 4) {
                    in 0 until dark -> 4
                    in dark until dark + mid -> 16
                    in dark + mid until dark + mid + light -> 30
                    else -> peak
                }
                Color.rgb(level, level, level)
            }
            cover.setPixels(pixels, 0, 1, x, 0, 1, 1080)
        }
        column(133, 269, 1, 0, 0)
        column(134, 262, 8, 0, 0)
        column(135, 158, 77, 15, 59)
        column(1079 - 133, 259, 11, 0, 0)
        column(1079 - 134, 196, 74, 0, 0)
        column(1079 - 135, 70, 100, 0, 46)
        for (d in 136..140) {
            // Left mean 35, only 50/270 >= 38. The right edge is much brighter.
            column(d, 38, 130, 52, 112)
            column(1079 - d, 1, 101, 0, 112)
        }
        val expected = Rect(136 / 1080f, 0f, 1f - 136 / 1080f, 1f)
        assertEquals(expected, artworkContent(cover, true))
        dimBottom(cover)
        assertEquals(expected, artworkContent(cover, true))
    }

    @Test fun twoPixelSeamsDoNotRelaxTheOnePixelSymmetryLimit() = runBlocking {
        val cover = album(52, 53)
        val seam = Paint().apply { color = Color.rgb(16, 16, 16) }
        Canvas(cover).apply {
            drawRect(50f, 0f, 52f, 1080f, seam)
            drawRect(1027f, 0f, 1029f, 1080f, seam)
        }
        assertEquals(Rect(52 / 1080f, 0f, 1f - 53 / 1080f, 1f), artworkContent(cover, true))
        assertEquals(WholeArtwork, artworkContent(album(52, 54), true))
    }

    @Test fun aGradualFadeFromBlackHasNoSharpBoundary() = runBlocking {
        val cover = album(52)
        val paint = Paint()
        Canvas(cover).apply {
            for (d in 0 until 32) {
                val level = 4 + 2 * d
                paint.color = Color.rgb(level, level, level)
                drawRect(52f + d, 0f, 53f + d, 1080f, paint)
                drawRect(1027f - d, 0f, 1028f - d, 1080f, paint)
            }
        }
        assertEquals(WholeArtwork, artworkContent(cover, true))
    }

    @Test fun portraitEditorialKeepsASquareHeaderExceptForTheOutgoingStill() = runBlocking {
        val sheet = PlayerSheetState(this, StandalonePlayerChromeGeometry(Rect.Zero, Rect.Zero, 0f, 0f))
        val art = SheetArtwork(sheet, mutableStateOf(true))
        art.bitmap = Bitmap.createBitmap(75, 100, Bitmap.Config.ARGB_8888)
        assertEquals(.75f, art.coverTargetAspect(false, null, false), 0f)
        assertEquals(1f, art.coverTargetAspect(false, null, true), 0f)
        for (ready in listOf(false, true)) {
            val aspect = art.coverTargetAspect(true, null, ready)
            assertEquals(Size(68f, 68f), artworkCardSize(68f, aspect))
        }
        val outgoing = OutgoingArtwork(false, art.bitmap, null)
        assertEquals(.75f, art.coverTargetAspect(true, outgoing, true), 0f)
        assertEquals(1f, art.coverTargetAspect(true, outgoing.copy(portrait = true), true), 0f)
        art.heldAspect = 1.25f
        assertEquals(1.25f, art.coverTargetAspect(false, null, false), 0f)
        assertEquals(1f, art.coverTargetAspect(true, null, true), 0f)
    }

    @Test fun rejectsDarkArtworkFramesAndAsymmetricOrColoredEdges() = runBlocking {
        val textured = album(52, border = Color.BLACK)
        val paint = Paint().apply { color = Color.rgb(9, 9, 9) }
        Canvas(textured).apply {
            drawRect(0f, 0f, 52f, 540f, paint)
            drawRect(1028f, 0f, 1080f, 540f, paint)
        }
        for (image in listOf(
            textured, album(126, 142, 360, 276), album(52, 52, 52, 52), album(52, 0), album(52, 60),
            album(52, border = Color.BLUE), album(52, border = Color.rgb(0, 9, 0)),
            album(52, border = Color.DKGRAY), album(52, border = Color.TRANSPARENT),
            album(52, inside = Color.rgb(18, 18, 18)), album(12), album(300), album(inside = Color.BLACK),
        )) assertEquals(WholeArtwork, artworkContent(image, true))
    }

    // Native Robolectric's bitmap copy emulates HARDWARE with a software ARGB_8888 allocation.
    @Test @GraphicsMode(GraphicsMode.Mode.LEGACY)
    fun hardwareIsNeverReadBackForEdgeDetection() = runBlocking {
        val hardware = checkNotNull(album(52).copy(Bitmap.Config.HARDWARE, false))
        assertEquals(Bitmap.Config.HARDWARE, hardware.config)
        assertEquals(WholeArtwork, artworkContent(hardware, true))
    }

    @Test fun nativeMiniIsFittedOnceInHostCoordinatesAndReturnsToTheSameFrame() = runBlocking {
        val host = Rect(0f, 0f, 400f, 800f)
        val bar = Rect(12f, 700f, 388f, 780f)
        val slot = ArtworkFrame(Rect(20f, 720f, 60f, 760f), 12f)
        val sheet = PlayerSheetState(this, StandalonePlayerChromeGeometry(host, bar, 700f, 0f, nativeArtwork = slot))
        val trim = mutableStateOf(false)
        val nativeAspect = mutableStateOf<Float?>(null)
        val art = SheetArtwork(sheet, trim, nativeAspect)
        for ((width, height) in listOf(754 to 1080, 1080 to 75)) {
            art.bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val aspect = if (width > height) 2f else width.toFloat() / height
            for (value in listOf(false, true)) {
                trim.value = value
                assertEquals(aspect, art.coverTargetAspect(false, null, false), .0001f)
                assertEquals(slot.fitMiniArtwork(aspect), art.startFrame)
            }
        }
        art.bitmap = album(135)
        art.content = artworkContent(art.bitmap, true)
        val start = ArtworkFrame(Rect(25f, 720f, 55f, 760f), 12f)
        val end = ArtworkFrame(Rect(80f, 40f, 320f, 360f), 14f, 18f)
        assertEquals(start, art.startFrame)
        trim.value = false
        assertEquals(slot, art.startFrame)
        assertEquals(1f, art.coverTargetAspect(false, null, false), 0f)
        trim.value = true
        assertEquals(start, art.startFrame)
        sheet.beginDrag()
        for (dy in listOf(0f, -350f, -350f, 350f, 350f)) {
            sheet.dragBy(dy)
            val frame = playerSharedArtworkFrame(checkNotNull(art.startFrame), end, bar, host, sheet.frame, false)
            assertEquals(.75f, frame.bounds.width / frame.bounds.height, .0001f)
            if (sheet.p == 0f) assertEquals(start, frame)
            if (sheet.p == 1f) assertEquals(end, frame)
        }
        art.bitmap = Bitmap.createBitmap(100, 50, Bitmap.Config.ARGB_8888)
        art.content = WholeArtwork
        assertEquals(ArtworkFrame(Rect(20f, 730f, 60f, 750f), 10f), art.startFrame)
        // A new native image can arrive while the full player still holds the previous bitmap.
        nativeAspect.value = .75f
        assertEquals(start, art.startFrame)
        nativeAspect.value = 1f
        assertEquals(slot, art.startFrame)
        nativeAspect.value = null
        trim.value = false
        assertEquals(ArtworkFrame(Rect(20f, 730f, 60f, 750f), 10f), art.startFrame)
    }

    @Test fun squareMiniToRectangleKeepsOneUniformImageScaleAndPhysicalRadius() {
        val mini = ArtworkFrame(Rect(20f, 720f, 60f, 760f), 6f)
        val bar = Rect(12f, 700f, 388f, 780f)
        val host = Rect(0f, 0f, 400f, 800f)
        for (source in listOf(Size(754f, 1080f), Size(674f, 600f), Size(1080f, 1080f))) {
            val crop = if (source.width == source.height) Rect(.125f, 0f, .875f, 1f) else WholeArtwork
            val card = artworkCardSize(320f, source.width * crop.width / (source.height * crop.height))
            val end = ArtworkFrame(Rect(40f, 100f, 40f + card.width, 100f + card.height), 12f, 18f)
            for (p in listOf(0f, .25f, .5f, .75f, 1f)) {
                val motion = PlayerSheetMotionFrame(playerContainerRect(bar, host, p), p)
                val pose = playerSharedArtworkFrame(mini, end, bar, host, motion, false)
                val destination = artworkDestination(source, crop, pose.bounds.size)
                assertEquals(destination.width / source.width, destination.height / source.height, .0001f)
                assertEquals(6f + 6f * p, pose.cornerRadius(), .001f)
                assertEquals(18f * p, pose.shadow, .001f)
                assertTrue(destination.width * crop.width + .001f >= pose.bounds.width)
                assertTrue(destination.height * crop.height + .001f >= pose.bounds.height)
                if (p == 1f) {
                    assertEquals(card.width, destination.width * crop.width, .001f)
                    assertEquals(card.height, destination.height * crop.height, .001f)
                }
            }
        }
    }
}
