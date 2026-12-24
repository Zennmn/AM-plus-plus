package dev.amenhancer.player

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.IntSize
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import dev.amenhancer.module.hook.PlaybackTitleAction
import dev.amenhancer.module.hook.PlaybackTitleDestination
import dev.amenhancer.player.contract.*
import dev.amenhancer.player.sheet.PlayerSheetState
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
class PlayerTitleClickRegressionTest {
    @Test fun portraitTitleNavigatesBeforeTheNextLayoutAfterHostMetadataArrives() =
        checkTitleNavigation(selectAlbum = true)

    @Test
    @Config(qualifiers = "w1024dp-h700dp-land-mdpi")
    fun tabletTitleNavigatesBeforeTheNextLayoutAfterHostMetadataArrives() =
        checkTitleNavigation(selectAlbum = false)

    @OptIn(ExperimentalComposeUiApi::class)
    private fun checkTitleNavigation(selectAlbum: Boolean) {
        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        val owner = ComposeOwner()
        val host = ComposeView(activity.get()).apply {
            setViewTreeLifecycleOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
        }
        val clock = object : StandalonePlayerClock {
            override fun positionMs() = 0L
            override fun durationMs() = null
        }
        val frames = BroadcastFrameClock()
        val context = Handler(Looper.getMainLooper()).asCoroutineDispatcher().immediate + frames
        val scope = CoroutineScope(context + Job())
        val recomposer = Recomposer(context)
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        val looper = shadowOf(Looper.getMainLooper())
        var frameNanos = 0L
        fun frame() {
            Snapshot.sendApplyNotifications()
            looper.idleFor(Duration.ofMillis(16))
            frameNanos += 16_000_000L
            frames.sendFrame(frameNanos)
            looper.idle()
        }

        try {
            looper.idleFor(Duration.ofMillis(80))
            val content = activity.get().findViewById<View>(android.R.id.content)
            val width = content.width.toFloat()
            val height = content.height.toFloat()
            val miniTop = height - 56f
            val sheet = PlayerSheetState(scope, StandalonePlayerChromeGeometry(
                Rect(0f, 0f, width, height), Rect(0f, miniTop, width, height), miniTop, 0f),
                initiallyExpanded = true)

            var state by mutableStateOf(StandalonePlayerState(title = "Test track", artist = "Test artist",
                queue = PlayerQueueSnapshot(currentQueueId = 7),
                artwork = PlayerArtworkState(pending = true),
                page = PlayerPageState(tabletDetailOpen = false)))
            val opened = mutableListOf<Long>()
            val closed = mutableListOf<Int?>()
            val actions = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(StandalonePlayerActions::class.java)) {
                    proxy, method, args ->
                when (method.name) {
                    "equals" -> proxy === args[0]
                    "hashCode" -> System.identityHashCode(proxy)
                    "openTitleNavigation" -> {
                        opened.add(args[0] as Long)
                        state = state.copy(page = state.page.copy(overlay = PlayerOverlay.TitleNavigation), titleActions = listOf(
                            PlaybackTitleAction(PlaybackTitleDestination.Artist, "Test artist") {},
                            PlaybackTitleAction(PlaybackTitleDestination.Album, "Test album") {},
                        ))
                        null
                    }
                    "closeOverlay", "selectTitleAction" -> {
                        closed.add(if (method.name == "selectTitleAction") args[0] as Int else null)
                        state = state.copy(page = state.page.copy(overlay = null), titleActions = emptyList())
                        null
                    }
                    else -> error("Unexpected player action ${method.name}")
                }
            } as StandalonePlayerActions
            host.setParentCompositionContext(recomposer)
            val window = object : WindowInfo {
                override val isWindowFocused = true
                override val containerSize = IntSize(width.toInt(), height.toInt())
            }
            // Keep the pending artwork background asleep. The test drives the real title and overlay layouts.
            host.setContent {
                val current = state
                CompositionLocalProvider(LocalWindowInfo provides window) {
                    StandalonePlayerRoot(current, clock, actions, sheet, Locale.ENGLISH, visible = false)
                }
            }
            activity.get().setContentView(host)
            repeat(10) { frame() }
            val root = host.getChildAt(0) as ViewRootForTest
            root.measureAndLayoutForTest()

            fun titleClick() = root.semanticsOwner.getAllSemanticsNodes(mergingEnabled = true).firstNotNullOfOrNull { node ->
                node.config.getOrNull(SemanticsActions.OnClick)?.action?.takeIf {
                    node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "Test track" } == true
                }
            }
            // The host makes the existing title clickable without changing its text or size.
            state = state.copy(capabilities = PlayerCapabilities(canNavigateTitle = true))
            repeat(12) { if (titleClick() == null) frame() }
            assertTrue(checkNotNull(titleClick()) {
                "The title did not become clickable in the ${width}x$height player (${recomposer.currentState.value})"
            }.invoke())
            assertEquals(listOf(7L), opened)
            frame()
            assertTrue("The overlay closed on its first frame", closed.isEmpty())

            fun advance(count: Int) = repeat(count) {
                frame()
                root.measureAndLayoutForTest()
            }
            advance(45)
            assertTrue(closed.isEmpty())
            val album = root.semanticsOwner.getAllSemanticsNodes(mergingEnabled = true).single { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "Go to Album" } == true
            }
            assertEquals(null, album.config.getOrNull(SemanticsProperties.Disabled))
            if (selectAlbum) {
                assertTrue(checkNotNull(album.config.getOrNull(SemanticsActions.OnClick)?.action).invoke())
            } else {
                val downTime = SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, 1f, height / 2f, 0)
                    try {
                        assertTrue(host.dispatchTouchEvent(event))
                    } finally {
                        event.recycle()
                    }
                }
            }
            advance(4)
            assertTrue("The close callback ran while the morph was still returning", closed.isEmpty())
            advance(100)
            assertEquals(listOf<Int?>(if (selectAlbum) 1 else null), closed)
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
