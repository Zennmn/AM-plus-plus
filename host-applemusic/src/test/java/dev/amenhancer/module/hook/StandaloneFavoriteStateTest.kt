package dev.amenhancer.module.hook

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class StandaloneFavoriteStateTest {
    private val main = Handler(Looper.getMainLooper())
    private var timeoutRefreshes = 0
    private val favorite = FavoriteState(main) { timeoutRefreshes++ }
    private val now get() = SystemClock.uptimeMillis()

    private fun advance(ms: Long) = shadowOf(main.looper).idleFor(Duration.ofMillis(ms))

    @Test fun changedWritebackUnlocksBothDirectionsAndCancelsTheTimeout() {
        assertNull(favorite.confirmed)
        favorite.observe(1)
        assertTrue(favorite.submit(1, now) {})
        favorite.observe(0)
        favorite.observe(1)
        assertFalse(favorite.available(1, now))
        assertFalse(favorite.submit(1, now) { fail("Duplicate favorite write") })

        favorite.observe(2)
        assertEquals(true, favorite.confirmed)
        assertTrue(favorite.available(2, now))
        favorite.observe(0)
        assertEquals(true, favorite.confirmed)
        assertFalse(favorite.available(0, now))

        assertTrue(favorite.submit(2, now) {})
        assertFalse(favorite.available(2, now))
        favorite.observe(3)
        assertEquals(false, favorite.confirmed)
        assertTrue(favorite.available(3, now))
        advance(10_000)
        assertEquals(0, timeoutRefreshes)
    }

    @Test fun missingWritebackRefreshesOnceAtTheTenSecondDeadline() {
        assertTrue(favorite.submit(1, now) {})
        advance(9_999)
        assertFalse(favorite.available(1, now))
        assertEquals(0, timeoutRefreshes)

        advance(1)
        assertTrue(favorite.available(1, now))
        assertEquals(1, timeoutRefreshes)
        advance(10_000)
        assertEquals(1, timeoutRefreshes)
    }

    @Test fun switchingTracksCancelsTheOldTimeoutAndAllowsFavoritingAnUnknownTrack() {
        assertTrue(favorite.submit(2, now) {})
        advance(2_500)
        assertFalse(favorite.available(2, now))
        favorite.reset()
        assertNull(favorite.confirmed)

        favorite.observe(0)
        assertEquals(false, favorite.confirmed)
        assertTrue(favorite.available(0, now))
        assertTrue(favorite.submit(0, now) {})
        favorite.observe(1)
        advance(7_500)
        assertEquals(0, timeoutRefreshes)
        assertFalse(favorite.available(1, now))

        advance(2_500)
        assertEquals(1, timeoutRefreshes)
        assertTrue(favorite.available(1, now))
    }

    @Test fun foregroundingRestoresTheDeadlineAndClosingCancelsTheCallback() {
        assertTrue(favorite.submit(1, now) {})
        advance(4_000)
        favorite.cancelTimeout()
        advance(3_000)
        assertFalse(favorite.available(1, now))

        favorite.scheduleTimeout()
        advance(3_000)
        assertEquals(1, timeoutRefreshes)
        assertTrue(favorite.available(1, now))

        assertTrue(favorite.submit(1, now) {})
        favorite.cancelTimeout()
        advance(10_000)
        assertEquals(1, timeoutRefreshes)
    }
}
