package dev.amenhancer.player

import androidx.compose.animation.core.Animatable
import androidx.compose.runtime.BroadcastFrameClock
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class IosAlertMotionTest {
    @Test
    fun timingMatchesGlasmioSettlingCurve() {
        assertEquals(1.2f, IosAlertMotion.InitialScale, 0f)
        assertEquals(404, IosAlertMotion.DurationMillis)
        val timing = IosAlertMotion.Timing
        assertEquals(0f, timing.transform(0f), 0f)
        assertEquals(.67106754f, timing.transform(.25f), .000001f)
        assertEquals(.9444772f, timing.transform(.5f), .000001f)
        assertEquals(1f, timing.transform(1f), 0f)
    }

    @Test(timeout = 5000)
    fun dismissalKeepsTheInterruptedScaleAndFadesBothChannelsTogether() = runBlocking {
        val clock = BroadcastFrameClock()
        val scale = Animatable(IosAlertMotion.InitialScale)
        val opacity = Animatable(0f)
        val dimming = Animatable(0f)
        suspend fun frame(millis: Long) {
            yield()
            clock.sendFrame(millis * 1_000_000L)
            yield()
        }

        val enter = launch(clock, start = CoroutineStart.UNDISPATCHED) {
            IosAlertMotion.animate(true, scale, opacity, dimming)
        }
        frame(0)
        frame(101)
        val fraction = IosAlertMotion.Timing.transform(.25f)
        val interruptedScale = scale.value
        assertEquals(1.2f - .2f * fraction, interruptedScale, .000001f)
        assertEquals(fraction, opacity.value, .000001f)
        assertEquals(opacity.value, dimming.value, 0f)
        enter.cancelAndJoin()

        val exit = launch(clock, start = CoroutineStart.UNDISPATCHED) {
            IosAlertMotion.animate(false, scale, opacity, dimming)
        }
        frame(101)
        frame(202)
        assertEquals(interruptedScale, scale.value, 0f)
        assertEquals(fraction * (1f - fraction), opacity.value, .000001f)
        assertEquals(opacity.value, dimming.value, 0f)
        assertTrue(exit.isActive)

        frame(505)
        exit.join()
        assertEquals(interruptedScale, scale.value, 0f)
        assertEquals(0f, opacity.value, 0f)
        assertEquals(0f, dimming.value, 0f)
    }
}
