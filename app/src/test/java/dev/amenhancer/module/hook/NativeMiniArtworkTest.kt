package dev.amenhancer.module.hook

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.View
import android.widget.FrameLayout
import dev.amenhancer.player.NativeMiniArtwork
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NativeMiniArtworkTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private fun cover(width: Int, height: Int, color: Int) =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }

    @Test fun wholeSlotIsHiddenAndNeitherPictureIsRecordedDuringHandoff() = runBlocking {
        val mini = FrameLayout(context).apply { setBackgroundColor(Color.GREEN) }
        val slot = FrameLayout(context).apply {
            setBackgroundColor(Color.MAGENTA)
            foreground = ColorDrawable(Color.BLUE)
            clipToOutline = true
            elevation = 4f
            addView(View(context).apply { setBackgroundColor(Color.BLACK) }, 64, 64)
        }
        val background = slot.background
        val foreground = slot.foreground
        mini.addView(slot, 64, 64)
        mini.layout(0, 0, 128, 80)
        slot.layout(8, 8, 72, 72)
        val pixels = cover(128, 80, Color.TRANSPARENT)
        val canvas = Canvas(pixels)
        val artwork = NativeMiniArtwork(this)
        val tall = cover(60, 100, Color.RED)
        artwork.update(slot, tall, 6f)
        assertEquals(.6f, artwork.displayedAspect!!, .0001f)
        mini.draw(canvas)
        assertEquals(Color.RED, pixels.getPixel(40, 40))
        assertEquals(Color.GREEN, pixels.getPixel(12, 40))
        assertEquals(Color.GREEN, pixels.getPixel(68, 40))
        assertEquals(0f, slot.alpha, 0f)

        val recording = recordMiniWithoutArtwork(mini, slot)
        pixels.eraseColor(Color.TRANSPARENT)
        canvas.drawPicture(recording)
        assertEquals(Color.GREEN, pixels.getPixel(40, 40))
        assertEquals(Color.GREEN, pixels.getPixel(12, 40))
        assertEquals(View.VISIBLE, slot.visibility)
        mini.draw(canvas)
        assertEquals(Color.RED, pixels.getPixel(40, 40))

        artwork.update(slot, cover(100, 60, Color.YELLOW), 6f)
        mini.draw(canvas)
        assertEquals(Color.YELLOW, pixels.getPixel(40, 40))
        assertEquals(Color.GREEN, pixels.getPixel(40, 12))
        assertEquals(Color.GREEN, pixels.getPixel(40, 68))
        artwork.close()
        mini.draw(canvas)
        assertEquals(Color.BLUE, pixels.getPixel(40, 40))
        assertEquals(1f, slot.alpha, 0f)
        assertSame(background, slot.background)
        assertSame(foreground, slot.foreground)
        assertTrue(slot.clipToOutline)
        assertEquals(4f, slot.elevation, 0f)
        assertEquals(View.VISIBLE, slot.getChildAt(0).visibility)
        assertFalse(tall.isRecycled)
    }

    @Test fun blackBarsRefreshAfterInPlaceChangesAndLateAnalysisCannotReplaceANewTrack() = runBlocking {
        val mini = FrameLayout(context).apply { setBackgroundColor(Color.GREEN) }
        val slot = View(context).apply { setBackgroundColor(Color.BLUE) }
        mini.addView(slot)
        mini.layout(0, 0, 64, 64)
        slot.layout(0, 0, 64, 64)
        val artwork = NativeMiniArtwork(this)
        val padded = cover(144, 144, Color.rgb(4, 0, 0))
        fun paintBars() {
            Canvas(padded).drawRect(18f, 0f, 126f, 144f, android.graphics.Paint().apply { color = Color.RED })
        }
        paintBars()
        artwork.update(slot, padded, 5f)
        assertEquals(1f, artwork.displayedAspect!!, 0f)
        assertEquals(1f, slot.alpha, 0f)
        artwork.update(slot, padded, 5f, trimBlackBars = true)
        coroutineContext.job.children.toList().joinAll()
        assertEquals(.75f, artwork.displayedAspect!!, .001f)
        val pixels = cover(64, 64, Color.TRANSPARENT)
        mini.draw(Canvas(pixels))
        assertEquals(Color.GREEN, pixels.getPixel(4, 32))
        assertEquals(Color.RED, pixels.getPixel(9, 32))
        artwork.update(slot, padded, 5f)
        mini.draw(Canvas(pixels))
        assertEquals(Color.BLUE, pixels.getPixel(9, 32))
        assertEquals(1f, slot.alpha, 0f)
        assertEquals(1f, artwork.displayedAspect!!, 0f)
        artwork.update(slot, padded, 5f, trimBlackBars = true)
        coroutineContext.job.children.toList().joinAll()
        assertEquals(.75f, artwork.displayedAspect!!, .001f)
        padded.eraseColor(Color.BLUE)
        artwork.update(slot, padded, 5f, trimBlackBars = true)
        coroutineContext.job.children.toList().joinAll()
        assertEquals(1f, slot.alpha, 0f)
        assertEquals(1f, artwork.displayedAspect!!, 0f)
        padded.eraseColor(Color.BLACK)
        paintBars()
        artwork.update(slot, padded, 5f, trimBlackBars = true)
        artwork.update(slot, cover(100, 60, Color.YELLOW), 5f)
        coroutineContext.job.children.toList().joinAll()
        mini.draw(Canvas(pixels))
        assertEquals(Color.YELLOW, pixels.getPixel(4, 32))
        assertEquals(Color.GREEN, pixels.getPixel(32, 4))
        artwork.close()
        assertEquals(1f, slot.alpha, 0f)
    }

    @Test fun lateLayoutRebindAndSquareDeliveryRestoreThePreviousSlot() = runBlocking {
        val mini = FrameLayout(context)
        val slot = View(context).apply { alpha = .7f }
        val other = View(context)
        val image = cover(90, 60, Color.RED)
        val artwork = NativeMiniArtwork(this)
        artwork.update(null, image, 5f)
        mini.addView(slot)
        artwork.update(slot, image, 5f)
        mini.layout(0, 0, 120, 64)
        slot.layout(0, 0, 60, 60)
        val pixels = cover(120, 64, Color.TRANSPARENT)
        mini.draw(Canvas(pixels))
        assertEquals(Color.argb(179, 255, 0, 0), pixels.getPixel(30, 30))
        mini.addView(other)
        other.layout(60, 0, 120, 60)
        artwork.update(other, image, 5f)
        assertEquals(.7f, slot.alpha, 0f)
        assertEquals(0f, other.alpha, 0f)
        artwork.update(other, cover(32, 32, Color.BLACK), 5f)
        assertEquals(1f, other.alpha, 0f)
        artwork.update(slot, image, 5f)
        artwork.update(slot, null, 5f)
        assertEquals(.7f, slot.alpha, 0f)
        assertEquals(1f, artwork.displayedAspect!!, 0f)
        artwork.close()
        assertNull(artwork.displayedAspect)
    }
}
