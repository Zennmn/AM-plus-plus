package dev.amenhancer.player

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import androidx.compose.foundation.layout.fillMaxWidth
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
    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun scrubKeepsTheLeadTimelineUntilTheHostAcknowledgesTheSeek() {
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
            StandalonePlayerChromeGeometry(Rect.Zero, Rect.Zero, 0f, 0f), initiallyExpanded = true))
        val mix = PlayerAutoMix(AutoMixVisualSample(Stamp(1, Phase.Active, 10), leadId = 7, followId = 8,
            lead = .25f, leadDurationMs = 240_000), null, null)
        var state by mutableStateOf(StandalonePlayerState(queue = PlayerQueueSnapshot(currentQueueId = 7),
            capabilities = PlayerCapabilities(canSeek = true), autoMix = mix))
        var hostPosition = 0L
        var hostDuration: Long? = null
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

        fun advance(count: Int) = repeat(count) {
            Snapshot.sendApplyNotifications()
            looper.idleFor(Duration.ofMillis(16))
            frames.sendFrame(SystemClock.uptimeMillis() * 1_000_000L)
            looper.idle()
        }

        try {
            view.setParentCompositionContext(recomposer)
            view.setContent {
                PlayerUi(state, actions, clock, lyricSeek, Locale.ENGLISH, PlayerLyricsState(), false, false, null,
                    artwork, true, {}, {}, null, null, null, trackSwipe, { _, _ -> }).Progress(Modifier.fillMaxWidth())
            }
            activity.get().setContentView(view)
            advance(10)
            val root = view.getChildAt(0) as ViewRootForTest
            root.measureAndLayoutForTest()
            fun nodes() = root.semanticsOwner.getAllSemanticsNodes(mergingEnabled = true)
            fun assertElapsed(text: String) {
                val labels = nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { label -> label.text } }
                assertTrue("Expected elapsed time $text in $labels", text in labels)
            }
            val rail = nodes().single { it.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo) != null }.boundsInRoot
            val downTime = SystemClock.uptimeMillis()
            fun touch(action: Int, fraction: Float) {
                val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action,
                    rail.left + rail.width * fraction, rail.center.y, 0)
                try { assertTrue(view.dispatchTouchEvent(event)) } finally { event.recycle() }
                advance(4)
            }

            assertElapsed("1:00")
            touch(MotionEvent.ACTION_DOWN, .25f)
            assertElapsed("1:00")
            touch(MotionEvent.ACTION_MOVE, .5f)
            assertElapsed("2:00")
            state = state.copy(autoMix = null)
            advance(4)
            assertElapsed("2:00")
            touch(MotionEvent.ACTION_MOVE, .75f)
            assertElapsed("3:00")
            touch(MotionEvent.ACTION_UP, .75f)
            assertEquals(listOf(180_000L), seeks)
            assertElapsed("3:00")

            hostPosition = 180_000L
            hostDuration = 240_000L
            advance(10)
            hostPosition = 184_000L
            advance(40)
            assertElapsed("3:04")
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
