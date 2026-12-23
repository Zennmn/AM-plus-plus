package dev.amenhancer.player

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import dev.amenhancer.glass.GlassHostView
import dev.amenhancer.glass.LiquidTranslationBounds
import dev.amenhancer.glass.LiquidTranslationMenu
import dev.amenhancer.glass.LiquidTranslationRow
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE, qualifiers = "w420dp-h380dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PlayerLyricsMenuTouchTest {
    private var clockWasPaused = false

    @Before fun pauseClock() {
        clockWasPaused = ShadowChoreographer.isPaused()
        ShadowChoreographer.setPaused(true)
    }

    @After fun restoreClock() {
        ShadowChoreographer.setPaused(clockWasPaused)
    }

    @Test fun movingTouchCanReverseTheMenuBeforeEitherAnimationSettles() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val view = GlassHostView(activity, bleedDp = 0)
        val looper = shadowOf(Looper.getMainLooper())
        val touch = IntRect(352, 50, 400, 98)
        val bounds = checkNotNull(LiquidTranslationBounds.place(touch, IntRect(0, 0, 420, 380), 1f,
            LiquidTranslationBounds.menuSize(1f, 1)))
        var expanded by mutableStateOf(false)
        var movingTouch: (() -> IntRect)? = null
        var envelope = false
        var selected: Int? = null
        val icon = ColorDrawable(Color.BLACK)
        view.content {
            Box(Modifier.fillMaxSize()) {
                if (expanded) Box(Modifier.matchParentSize().clickable { expanded = false })
                LiquidTranslationMenu(null, bounds, icon, "Translation", listOf(LiquidTranslationRow("Lyrics")),
                    false, expanded, 1f, false, false, onToggle = { expanded = !expanded },
                    onSelect = {
                        selected = it
                        expanded = false
                    },
                    onEnvelopeChanged = { envelope = it }, onMovingTouchChanged = { movingTouch = it })
            }
        }

        fun dispatch(point: IntOffset, downTime: Long, action: Int) {
            val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, point.x.toFloat(), point.y.toFloat(), 0)
            try {
                assertTrue(view.dispatchTouchEvent(event))
            } finally {
                event.recycle()
            }
        }

        fun tap(point: IntOffset) {
            val time = SystemClock.uptimeMillis()
            dispatch(point, time, MotionEvent.ACTION_DOWN)
            dispatch(point, time, MotionEvent.ACTION_UP)
        }

        fun advanceUntil(condition: () -> Boolean) {
            repeat(180) {
                if (condition()) return
                looper.idleFor(Duration.ofMillis(16))
            }
            assertTrue("expanded=$expanded, envelope=$envelope, moving touch=${movingTouch?.invoke()}", condition())
        }

        fun awaitMovingPoint(): IntOffset {
            fun movingPoint() = movingTouch?.invoke()?.let { IntOffset(it.left + 4, it.center.y) }
            looper.idleFor(Duration.ofMillis(32))
            advanceUntil { movingPoint()?.let { !touch.contains(it) } == true }
            return checkNotNull(movingPoint())
        }

        try {
            activity.setContentView(view)
            looper.idleFor(Duration.ofMillis(80))
            tap(touch.center)
            assertTrue(expanded)
            tap(awaitMovingPoint())
            assertFalse(expanded)
            tap(awaitMovingPoint())
            assertTrue(expanded)

            val point = awaitMovingPoint()
            val time = SystemClock.uptimeMillis()
            dispatch(point, time, MotionEvent.ACTION_DOWN)
            advanceUntil { movingTouch == null }
            dispatch(point, time, MotionEvent.ACTION_UP)
            assertFalse(expanded)
            advanceUntil { !envelope }

            tap(touch.center)
            // At 240ms the menu is readable and the opening spring is still running.
            repeat(15) { looper.idleFor(Duration.ofMillis(16)) }
            val rowInAnchor = IntOffset(touch.center.x, bounds.menu.center.y)
            assertTrue(touch.contains(rowInAnchor) && bounds.menu.contains(rowInAnchor))
            tap(rowInAnchor)
            assertEquals(0, selected)
            assertFalse(expanded)
            advanceUntil { !envelope }
            selected = null

            tap(touch.center)
            repeat(15) { looper.idleFor(Duration.ofMillis(16)) }
            tap(IntOffset(bounds.menu.right + 8, bounds.menu.center.y))
            assertFalse(expanded)
            assertNull(selected)
            advanceUntil { !envelope }
        } finally {
            controller.pause().stop().destroy()
            looper.idle()
        }
    }
}
