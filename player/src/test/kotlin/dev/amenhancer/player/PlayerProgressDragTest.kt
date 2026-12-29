package dev.amenhancer.player

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import dev.amenhancer.module.automix.AutoMixProgressMorph.Phase
import dev.amenhancer.module.automix.AutoMixProgressMorph.Stamp
import dev.amenhancer.module.hook.AutoMixVisualSample
import dev.amenhancer.player.contract.*
import dev.amenhancer.player.sheet.PlayerSheetState
import dev.amenhancer.player.sheet.SheetArtwork
import io.github.zennmn.lyrickt.LyricLine
import io.github.zennmn.lyrickt.LyricSong
import io.github.zennmn.lyrickt.LyricVoice
import io.github.zennmn.lyrickt.NativeLyricsView
import java.lang.reflect.Proxy
import java.time.Duration
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE, qualifiers = "w420dp-h780dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PlayerProgressDragTest {
    @Test fun scrubKeepsTheLeadTimelineUntilTheHostAcknowledgesTheSeek() = checkSeek(buffering = false)

    @Test fun bufferedSeekKeepsTheTargetThroughCommandLossAndClockRecovery() = checkSeek(buffering = true)

    @OptIn(ExperimentalComposeUiApi::class)
    private fun checkSeek(buffering: Boolean) {
        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        val owner = ComposeOwner()
        val view = ComposeView(activity.get()).apply {
            setViewTreeLifecycleOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
        }
        val looper = shadowOf(Looper.getMainLooper())
        val frames = BroadcastFrameClock()
        val context = Handler(Looper.getMainLooper()).asCoroutineDispatcher().immediate + frames
        val scope = CoroutineScope(context + Job())
        val recomposer = Recomposer(context)
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        val artwork = SheetArtwork(PlayerSheetState(scope,
            StandalonePlayerChromeGeometry(Rect(0f, 0f, 420f, 780f), Rect(0f, 700f, 420f, 770f), 700f, 0f),
            initiallyExpanded = true))
        val mix = if (buffering) null else PlayerAutoMix(AutoMixVisualSample(Stamp(1, Phase.Active, 10), leadId = 7, followId = 8,
            lead = .25f, leadDurationMs = 240_000), null, null)
        var state by mutableStateOf(StandalonePlayerState(queue = PlayerQueueSnapshot(currentQueueId = 7),
            page = PlayerPageState(detailVisible = true, lyrics = LyricsAvailability.Available),
            capabilities = PlayerCapabilities(canSeek = true), autoMix = mix))
        val lyrics = PlayerLyricsState(song = LyricSong("Line", lines = List(24) {
            LyricLine(it * 10_000L, (it + 1) * 10_000L, LyricVoice("line $it"))
        }), lightweight = true)
        var hostPosition = if (buffering) 60_000L else 0L
        var hostDuration: Long? = if (buffering) 240_000L else null
        val clock = object : StandalonePlayerClock {
            override fun positionMs() = hostPosition
            override fun durationMs() = hostDuration
        }
        val actions = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(StandalonePlayerActions::class.java)) { _, method, _ ->
            error("Unexpected player action ${method.name}")
        } as StandalonePlayerActions
        val seeks = mutableListOf<Long>()
        val lyricSeek = LyricSeek { seeks += it }
        val trackSwipe = PlayerTrackSwipeState(scope)

        fun advance(count: Int, afterFrame: () -> Unit = {}) = repeat(count) {
            Snapshot.sendApplyNotifications()
            looper.idleFor(Duration.ofMillis(16))
            frames.sendFrame(SystemClock.uptimeMillis() * 1_000_000L)
            looper.idle()
            afterFrame()
        }

        try {
            view.setParentCompositionContext(recomposer)
            view.setContent {
                val ui = PlayerUi(state, actions, clock, lyricSeek, Locale.ENGLISH, lyrics, true, false, PlayerDetail.Lyrics,
                    artwork, true, {}, {}, null, null, null, trackSwipe, { _, _ -> })
                Column {
                    ui.Progress(Modifier.fillMaxWidth())
                    ui.LyricsPage(Modifier.fillMaxWidth().height(400.dp), PlayerLayout.Portrait, null, 0f,
                        selected = true, fade = { it..it })
                }
            }
            activity.get().setContentView(view)
            advance(10)
            val root = view.getChildAt(0) as ViewRootForTest
            root.measureAndLayoutForTest()
            val deadline = System.nanoTime() + 5_000_000_000L
            while (!lyricSeek.pollingLyrics && System.nanoTime() < deadline) advance(1)
            fun findLyrics(node: View): LyricHost? = when (node) {
                is LyricHost -> node
                is ViewGroup -> (0 until node.childCount).firstNotNullOfOrNull { findLyrics(node.getChildAt(it)) }
                else -> null
            }
            val host = checkNotNull(findLyrics(view))
            assertTrue(lyricSeek.pollingLyrics && host.hasInstalledSong(7L))
            val position = NativeLyricsView::class.java.getDeclaredField("position").apply { isAccessible = true }
            fun assertLyric(time: Long, scrubbing: Boolean = false) {
                assertEquals("At ${position.getLong(host)} with drag=${lyricSeek.dragPositionMs}", scrubbing, host.isScrubbing)
                assertEquals(time, position.getLong(host))
            }
            fun nodes() = root.semanticsOwner.getAllSemanticsNodes(mergingEnabled = true)
            fun assertTimes(elapsed: String, remaining: String) {
                val labels = nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { label -> label.text } }
                assertTrue("Expected $elapsed and $remaining in $labels", elapsed in labels && remaining in labels)
            }
            val rail = nodes().single { it.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo) != null }.boundsInRoot
            var downTime = 0L
            fun touch(action: Int, fraction: Float, frames: Int = 4) {
                if (action == MotionEvent.ACTION_DOWN) downTime = SystemClock.uptimeMillis()
                val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action,
                    rail.left + rail.width * fraction, rail.center.y, 0)
                try {
                    val handled = view.dispatchTouchEvent(event)
                    if (action != MotionEvent.ACTION_CANCEL) assertTrue(handled)
                } finally { event.recycle() }
                advance(frames)
            }

            assertTimes("1:00", "-3:00")
            touch(MotionEvent.ACTION_DOWN, .25f)
            assertTimes("1:00", "-3:00")
            assertEquals(null, lyricSeek.dragPositionMs)
            touch(MotionEvent.ACTION_MOVE, .5f)
            assertTimes("2:00", "-2:00")
            assertEquals(120_000L, lyricSeek.dragPositionMs)
            assertLyric(120_000L, scrubbing = true)
            assertTrue(seeks.isEmpty())
            state = state.copy(autoMix = null)
            advance(4)
            assertTimes("2:00", "-2:00")
            touch(MotionEvent.ACTION_MOVE, .75f)
            assertTimes("3:00", "-1:00")
            assertEquals(180_000L, lyricSeek.dragPositionMs)
            assertLyric(180_000L, scrubbing = true)
            assertTrue(seeks.isEmpty())
            touch(MotionEvent.ACTION_UP, .75f)
            assertEquals(null, lyricSeek.dragPositionMs)
            assertLyric(180_000L)
            assertEquals(listOf(180_000L), seeks)
            assertTimes("3:00", "-1:00")

            if (buffering) {
                fun advanceWhilePending(count: Int) = advance(count) {
                    assertTimes("3:00", "-1:00")
                    assertLyric(180_000L)
                }
                hostPosition = 0L
                hostDuration = null
                state = state.copy(isBuffering = true, capabilities = state.capabilities.copy(canSeek = false))
                advanceWhilePending(10)

                state = state.copy(capabilities = state.capabilities.copy(canSeek = true))
                // Even a target sample during buffering can be followed by an unavailable clock.
                hostPosition = 180_000L
                hostDuration = 240_000L
                advanceWhilePending(175) // Beyond the ordinary tap receipt timeout.
                hostPosition = 0L
                hostDuration = null
                advanceWhilePending(10)

                state = state.copy(isBuffering = false)
                hostPosition = 60_000L
                hostDuration = 240_000L
                advanceWhilePending(10)

                touch(MotionEvent.ACTION_DOWN, .75f)
                touch(MotionEvent.ACTION_MOVE, .5f)
                assertTimes("2:00", "-2:00")
                touch(MotionEvent.ACTION_CANCEL, .5f)
                assertEquals(null, lyricSeek.dragPositionMs)
                assertLyric(180_000L)
                assertEquals(listOf(180_000L), seeks)
                assertTimes("3:00", "-1:00")

                touch(MotionEvent.ACTION_DOWN, .75f)
                touch(MotionEvent.ACTION_MOVE, .5f)
                touch(MotionEvent.ACTION_UP, .5f)
                assertEquals(listOf(180_000L, 120_000L), seeks)
                hostPosition = 180_000L
                advance(10) {
                    assertTimes("2:00", "-2:00")
                    assertLyric(120_000L)
                }
            }

            val target = seeks.last()
            hostPosition = target
            hostDuration = 240_000L
            advance(10)
            hostPosition = target + 4_000L
            advance(40)
            assertLyric(hostPosition)
            if (buffering) assertTimes("2:04", "-1:56") else assertTimes("3:04", "-0:56")

            if (buffering) {
                touch(MotionEvent.ACTION_DOWN, .5f)
                touch(MotionEvent.ACTION_MOVE, .375f, frames = 0)
                touch(MotionEvent.ACTION_UP, .25f)
                assertEquals(listOf(180_000L, 120_000L, 60_000L), seeks)
                assertTimes("1:00", "-3:00")
                assertLyric(60_000L)

                state = state.copy(mediaId = "next")
                hostPosition = 12_000L
                advance(10)
                assertTimes("0:12", "-3:48")
            } else {
                touch(MotionEvent.ACTION_DOWN, .75f)
                touch(MotionEvent.ACTION_MOVE, .25f)
                assertLyric(60_000L, scrubbing = true)
                state = state.copy(mediaId = "next")
                hostPosition = 12_000L
                advance(10)
                assertEquals(null, lyricSeek.dragPositionMs)
                assertLyric(12_000L)
                assertEquals(listOf(180_000L), seeks)
            }
        } finally {
            activity.pause().stop().destroy()
            owner.registry.currentState = Lifecycle.State.DESTROYED
            recomposer.cancel()
            scope.cancel()
            looper.idle()
        }
    }

    private class ComposeOwner : SavedStateRegistryOwner {
        val registry = LifecycleRegistry(this)
        private val state = SavedStateRegistryController.create(this)
        override val lifecycle get() = registry
        override val savedStateRegistry get() = state.savedStateRegistry

        init {
            state.performAttach()
            state.performRestore(null)
            registry.currentState = Lifecycle.State.RESUMED
        }
    }
}
