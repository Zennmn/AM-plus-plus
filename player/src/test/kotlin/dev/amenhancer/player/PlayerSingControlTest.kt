package dev.amenhancer.player

import android.os.Looper
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.TimeUnit.MILLISECONDS

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class PlayerSingControlTest {
    @Test
    fun previewsImmediatelyCoalescesAt300msAndFlushesOnRelease() {
        val sends = mutableListOf<Float>()
        val gesture = PlayerSingGesture { sends += it }
        val looper = shadowOf(Looper.getMainLooper())
        gesture.press()
        gesture.expand()
        gesture.drag(.5f, -20f, 100f)
        assertEquals(.7f, checkNotNull(gesture.preview), .0001f)
        looper.idleFor(200, MILLISECONDS)
        gesture.drag(.5f, -30f, 100f)
        looper.idleFor(99, MILLISECONDS)
        assertTrue(sends.isEmpty())
        looper.idleFor(1, MILLISECONDS)
        assertEquals(listOf(.8f), sends)

        gesture.drag(.5f, 25f, 100f)
        gesture.release()
        assertEquals(listOf(.8f, .25f), sends)
        assertNull(gesture.preview)
        assertEquals(.25f, checkNotNull(gesture.awaitingLevel), 0f)
        gesture.confirm(.25f)
        assertNull(gesture.awaitingLevel)
        assertFalse(gesture.adjusting)
        looper.idleFor(300, MILLISECONDS)
        assertEquals(2, sends.size)
    }

    @Test
    fun clampsVerticalDragAndCancelsPendingPreview() {
        val sends = mutableListOf<Float>()
        val gesture = PlayerSingGesture { sends += it }
        gesture.press()
        gesture.expand()
        gesture.drag(.5f, -75f, 100f)
        assertEquals(1f, checkNotNull(gesture.preview), 0f)
        assertTrue(gesture.overflow > 0)
        gesture.drag(.5f, 60f, 100f)
        assertEquals(.064f, checkNotNull(gesture.preview), 0f)
        assertTrue(gesture.overflow < 0)

        gesture.cancel()
        shadowOf(Looper.getMainLooper()).idleFor(300, MILLISECONDS)
        assertTrue(sends.isEmpty())
        assertNull(gesture.preview)
        assertFalse(gesture.pressed)
        assertEquals(0f, gesture.overflow, 0f)
    }

    @Test
    fun tabletTranslationFollowsCapsuleWithClearanceAndKeepsLegacyCornerWhenUnavailable() {
        val viewport = IntRect(0, 0, 1000, 600)
        val anchor = Offset(947f, TabletLyricsMenuTopInset.value)
        fun bounds(on: Float, lift: Float, stretch: Float = 0f) =
            checkNotNull(playerSingBounds(anchor, viewport, 1f, true, true, on, lift, 0f, stretch))
        fun menu(bottom: Int? = null) =
            checkNotNull(playerLyricsMenuBounds(anchor, viewport, 1f, PlayerLayout.Tablet, 2, bottom))

        assertEquals(IntRect(905, 71, 947, 113), menu().circle)
        val closed = bounds(0f, 0f)
        val open = bounds(1f, 0f)
        val expanded = bounds(1f, 1f)
        assertEquals(42, closed.visual.height)
        assertEquals(48, closed.touch.height)
        assertEquals(78, open.visual.height)
        assertEquals(156, expanded.visual.height)
        assertEquals(72, expanded.visual.width)

        val down = bounds(1f, 1f, -40f)
        val up = bounds(1f, 1f, 40f)
        assertTrue(down.visual.bottom > expanded.visual.bottom)
        assertTrue(up.visual.top < expanded.visual.top)
        assertEquals(expanded.visual.bottom, up.visual.bottom)
        for (sing in listOf(closed, open, expanded, down, up)) {
            val translation = menu(sing.visual.bottom)
            assertEquals(13, translation.circle.top - sing.visual.bottom)
            assertEquals(menu().circle.left, translation.circle.left)
            assertTrue(sing.touch.bottom <= translation.touch.top)
        }
    }

    @Test
    fun shortLandscapeFitsTheSafeViewportAndExpandsUpwards() {
        val viewport = IntRect(64, 40, 630, 210)
        val anchor = Offset(620f, 150f)
        val closed = checkNotNull(playerSingBounds(anchor, viewport, 1f, false, true, 0f, 0f, 0f, 0f))
        val lifted = checkNotNull(playerSingBounds(anchor, viewport, 1f, false, true, 1f, 1f, 1f, 0f))
        assertEquals(37, closed.visual.width)
        assertEquals(48, closed.touch.width)
        assertEquals(closed.visual.bottom, lifted.visual.bottom)
        assertTrue(lifted.visual.top < closed.visual.top)
        assertTrue(lifted.travel < 156f)
        assertTrue(lifted.touch.top >= viewport.top && lifted.touch.right <= viewport.right)
    }
}
