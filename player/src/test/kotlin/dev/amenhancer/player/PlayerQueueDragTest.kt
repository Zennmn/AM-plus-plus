package dev.amenhancer.player

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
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
import dev.amenhancer.player.contract.*
import dev.amenhancer.player.sheet.PlayerSheetState
import dev.amenhancer.player.sheet.SheetArtwork
import java.lang.reflect.Proxy
import java.time.Duration
import java.util.Locale
import kotlinx.coroutines.*
import kotlinx.coroutines.android.asCoroutineDispatcher
import org.junit.Assert.*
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
class PlayerQueueDragTest {
    private val tracks = (1L..40L).map { PlayerQueueItem(it, null, "Song $it", "") }
    private val history = (1L..16L).map { PlayerQueueItem(-it, null, "History $it", "") }

    @OptIn(ExperimentalComposeUiApi::class)
    private class QueueScreen(
        val view: ComposeView,
        queueState: MutableState<PlayerQueueSnapshot>,
        val moves: List<Pair<Long, Long>>,
        val advance: (Int) -> Unit,
    ) {
        var queue by queueState
        private val root = view.getChildAt(0) as ViewRootForTest
        fun nodes() = root.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false)
        fun titleY(id: Int) = nodes().single {
            it.config.getOrNull(SemanticsProperties.Text)?.singleOrNull()?.text == "Song $id"
        }.boundsInRoot.center.y
        fun handles() = nodes().filter { it.config.getOrNull(SemanticsProperties.ContentDescription) == listOf("Reorder") }
            .map { it.boundsInRoot }.filterNot { it.isEmpty }.sortedBy { it.top }
        private var down = 0L
        private val x by lazy { handles().first().center.x }
        fun touch(action: Int, y: Float) {
            if (action == MotionEvent.ACTION_DOWN) down = SystemClock.uptimeMillis()
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
            try {
                val handled = view.dispatchTouchEvent(event)
                if (action != MotionEvent.ACTION_CANCEL) assertTrue(handled)
            } finally { event.recycle() }
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    private fun withQueue(
        initial: PlayerQueueSnapshot, fade: ClosedFloatingPointRange<Float>? = null, test: QueueScreen.() -> Unit,
    ) {
        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        val owner = object : SavedStateRegistryOwner {
            override val lifecycle = LifecycleRegistry(this)
            private val controller = SavedStateRegistryController.create(this)
            override val savedStateRegistry get() = controller.savedStateRegistry
            init {
                controller.performAttach()
                controller.performRestore(null)
                lifecycle.currentState = Lifecycle.State.RESUMED
            }
        }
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
        val clock = object : StandalonePlayerClock {
            override fun positionMs() = 0L
            override fun durationMs() = null
        }
        val moves = mutableListOf<Pair<Long, Long>>()
        val actions = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(StandalonePlayerActions::class.java)) { proxy, method, args ->
            when (method.name) {
                "equals" -> proxy === args[0]
                "moveQueueItem" -> moves.add((args[0] as Long) to (args[1] as Long))
                else -> error(method.name)
            }
        } as StandalonePlayerActions
        val queue = mutableStateOf(initial)
        val swipe = PlayerTrackSwipeState(scope)
        val seek = LyricSeek {}
        fun advance(count: Int) = repeat(count) {
            Snapshot.sendApplyNotifications()
            looper.idleFor(Duration.ofMillis(16))
            frames.sendFrame(SystemClock.uptimeMillis() * 1_000_000L)
            looper.idle()
            (view.getChildAt(0) as ViewRootForTest).measureAndLayoutForTest()
        }

        try {
            view.setParentCompositionContext(recomposer)
            view.setContent {
                PlayerUi(StandalonePlayerState(queue = queue.value, autoplay = true, shuffleEnabled = true,
                    autoMixEnabled = true), actions, clock, seek, Locale.ENGLISH, PlayerLyricsState(),
                    false, true, PlayerDetail.Queue, artwork, true, {}, {}, null, null, null, swipe, { _, _ -> })
                    .PlayerQueuePage(Modifier.fillMaxSize(), PlayerLayout.Portrait, 60.dp, null, false, fade, true)
            }
            activity.get().setContentView(view)
            advance(10)
            QueueScreen(view, queue, moves, ::advance).test()
        } finally {
            activity.pause().stop().destroy()
            owner.lifecycle.currentState = Lifecycle.State.DESTROYED
            recomposer.cancel()
            scope.cancel()
            looper.idle()
        }
    }

    @Config(qualifiers = "w420dp-h780dp-xxhdpi")
    @Test fun smallDragAfterHistoryArrivesStaysInTheSameUpcomingSlot() {
        withQueue(PlayerQueueSnapshot(currentQueueId = 0, upNext = tracks.take(32), autoplay = tracks.drop(32),
            isTruncated = true, canMove = true), fade = 1140f..1350f) {
            queue = queue.copy(generation = 1, history = history)
            advance(36)
            val source = handles()[2].center.y
            assertEquals(168f, source - handles()[1].center.y, 1f)
            val before = (1..4).map { titleY(it) }
            touch(MotionEvent.ACTION_DOWN, source)
            advance(50)
            assertEquals(before[2], titleY(3), 1f)
            touch(MotionEvent.ACTION_MOVE, source - 15f)
            repeat(12) { frame ->
                advance(1)
                assertEquals("drag frame $frame", before[2] - 15f, titleY(3), 1f)
                assertEquals(before[0], titleY(1), 1f)
                assertEquals(before[1], titleY(2), 1f)
                assertEquals(before[3], titleY(4), 1f)
            }
            touch(MotionEvent.ACTION_UP, source - 15f)
            assertTrue("Unexpected move $moves", moves.isEmpty())
            advance(40)
            assertEquals(before, (1..4).map { titleY(it) })
        }
    }

    @Test fun dragUsesNewQueueAndAutoplayBoundaryEvenWhenHistoryChangesDuringTheGesture() {
        withQueue(PlayerQueueSnapshot(currentQueueId = 0, canMove = true), fade = 550f..660f) {
            queue = queue.copy(generation = 1, queued = tracks.take(4), autoplay = tracks.drop(4), isTruncated = true)
            advance(36)
            val source = handles()[2].center.y
            val original = titleY(3)
            touch(MotionEvent.ACTION_DOWN, source)
            advance(50)
            touch(MotionEvent.ACTION_MOVE, source - 8f)
            advance(2)
            queue = queue.copy(generation = 2, history = history, queued = tracks.take(3), autoplay = tracks.drop(3))
            repeat(36) { frame ->
                advance(1)
                assertEquals("history update frame $frame", original - 8f, titleY(3), 1f)
            }
            val target = handles()[4].center.y
            val destination = titleY(5)
            touch(MotionEvent.ACTION_MOVE, target - 8f)
            advance(3)
            assertEquals(destination - 8f, titleY(3), 1f)
            assertTrue(moves.isEmpty())
            touch(MotionEvent.ACTION_UP, target - 8f)
            assertEquals(listOf(3L to 5L), moves)
            queue = queue.copy(generation = 3, queued = listOf(tracks[0], tracks[1], tracks[3]),
                autoplay = listOf(tracks[4], tracks[2]) + tracks.drop(5))
            advance(36)
            assertEquals(destination, titleY(3), 1f)
        }
    }

    @Test fun handleSurvivesBothScrollDirectionsAndHostRefreshWithoutASecondPlacement() {
        withQueue(PlayerQueueSnapshot(currentQueueId = 0,
            upNext = tracks.take(12), autoplay = tracks.drop(12), canMove = true)) {
            queue = queue.copy(history = history)
            advance(36)
            val handle = handles()[3].center

            touch(MotionEvent.ACTION_DOWN, handle.y)
            advance(40)
            touch(MotionEvent.ACTION_MOVE, view.height - 4f)
            advance(3)
            val atBottom = titleY(4)
            assertTrue(atBottom > view.height - 60f)
            repeat(87) { frame ->
                advance(1)
                assertEquals("downward scroll frame $frame", atBottom, titleY(4), 1f)
            }
            val visible = nodes().mapNotNull { it.config.getOrNull(SemanticsProperties.Text)?.singleOrNull()?.text }
            assertTrue(visible.toString(), visible.any { (it.removePrefix("Song ").toIntOrNull() ?: 0) > 20 })
            queue = queue.copy(generation = 1, upNext = queue.upNext.map { it.copy(artist = "Updated") })
            advance(4)
            touch(MotionEvent.ACTION_MOVE, 8f)
            advance(3)
            val atTop = titleY(4)
            repeat(147) { frame ->
                advance(1)
                assertEquals("upward scroll frame $frame", atTop, titleY(4), 1f)
            }
            assertTrue(atTop > 56f && atTop < titleY(1))
            assertTrue(moves.isEmpty())
            touch(MotionEvent.ACTION_UP, 8f)
            assertEquals(listOf(4L to 1L), moves)
            repeat(50) { frame ->
                if (frame == 4) queue = queue.copy(generation = 2)
                if (frame == 12) queue = queue.copy(generation = 3,
                    upNext = queue.upNext.toMutableList().apply { add(0, removeAt(3)) })
                advance(1)
                assertEquals("release frame $frame", atTop, titleY(4), 1f)
            }

            val source = handles()[2].center.y
            val original = titleY(2)
            val target = handles()[5].center.y
            val destination = titleY(6)
            fun moveDown() {
                touch(MotionEvent.ACTION_DOWN, source)
                advance(40)
                touch(MotionEvent.ACTION_MOVE, target - 15f)
                advance(3)
                assertEquals(destination - 15f, titleY(2), 1f)
            }
            moveDown()
            touch(MotionEvent.ACTION_CANCEL, target - 15f)
            advance(36)
            assertEquals(original, titleY(2), 1f)
            assertEquals(1, moves.size)

            // The host rejects the next move. Only the residual 15 px should animate before timeout.
            moveDown()
            touch(MotionEvent.ACTION_UP, target - 15f)
            assertEquals(listOf(4L to 1L, 2L to 6L), moves)
            var previous = titleY(2)
            repeat(32) {
                advance(1)
                val y = titleY(2)
                assertTrue("settling from $previous to $y", y in (previous - 1f)..(destination + 1f))
                previous = y
            }
            assertEquals(destination, previous, 1f)
            advance(165)
            assertEquals(original, titleY(2), 1f)

            val edge = handles().last().center.y
            touch(MotionEvent.ACTION_DOWN, edge)
            advance(64)
            touch(MotionEvent.ACTION_UP, edge)
            advance(36)
            assertEquals(original, titleY(2), 1f)
            moveDown()
            queue = queue.copy(upNext = queue.upNext.filterNot { it.queueId == 2L })
            advance(4)
            touch(MotionEvent.ACTION_UP, target)
            assertEquals(2, moves.size)
        }
    }
}
