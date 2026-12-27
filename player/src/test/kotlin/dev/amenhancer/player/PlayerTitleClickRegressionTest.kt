package dev.amenhancer.player

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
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
import androidx.compose.ui.unit.dp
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
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
    @Config(qualifiers = "w932dp-h430dp-land-mdpi")
    fun phoneLandscapePlayPauseKeepsTheTitleAndThreeTransportControls() =
        checkTitleNavigation(selectAlbum = false, exerciseTransport = true)

    @Test
    @Config(qualifiers = "w792dp-h360dp-land-mdpi")
    fun shortLandscapeKeepsHeaderTargetsInsideTheWindow() =
        checkTitleNavigation(selectAlbum = false, exerciseTransport = true)

    @Test
    @Config(qualifiers = "w1024dp-h700dp-land-mdpi")
    fun tabletTitleNavigatesBeforeTheNextLayoutAfterHostMetadataArrives() =
        checkTitleNavigation(selectAlbum = false)

    @Test
    @Config(shadows = [SnapshotRuntimeShaderShadow::class])
    fun trimmingOnlyChangesPaddedSquaresAndKeepsTheTitleInPlace() =
        checkTitleNavigation(selectAlbum = true, exerciseArtwork = true)

    @Test
    @Config(shadows = [SnapshotRuntimeShaderShadow::class])
    fun portraitMiniKeepsItsSlotAndFliesFromTheFittedPicture() = checkTitleNavigation(true, miniSide = 28)

    @Test
    @Config(qualifiers = "w1024dp-h700dp-land-mdpi", shadows = [SnapshotRuntimeShaderShadow::class])
    fun wideMiniKeepsItsSlotAndFliesFromTheFittedPicture() = checkTitleNavigation(false, miniSide = 46)

    @OptIn(ExperimentalComposeUiApi::class)
    private fun checkTitleNavigation(
        selectAlbum: Boolean, exerciseArtwork: Boolean = false, miniSide: Int? = null, exerciseTransport: Boolean = false,
    ) {
        val activity = Robolectric.buildActivity(Activity::class.java)
        // Match the expanded phone player. The default test activity reserves 48dp for system chrome.
        if (exerciseTransport) activity.get().setTheme(android.R.style.Theme_Material_NoActionBar_Fullscreen)
        activity.setup()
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
                initiallyExpanded = miniSide == null)

            var state by mutableStateOf(StandalonePlayerState(title = "Test track", artist = "Test artist",
                queue = PlayerQueueSnapshot(currentQueueId = 7),
                capabilities = PlayerCapabilities(canPlayPause = exerciseTransport, canFavorite = exerciseTransport,
                    canShowMore = exerciseTransport),
                artwork = PlayerArtworkState(pending = true),
                page = PlayerPageState(tabletDetailOpen = false)))
            val opened = mutableListOf<Long>()
            val closed = mutableListOf<Int?>()
            val actions = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(StandalonePlayerActions::class.java)) {
                    proxy, method, args ->
                when (method.name) {
                    "equals" -> proxy === args[0]
                    "hashCode" -> System.identityHashCode(proxy)
                    "togglePlayPause" -> {
                        state = state.copy(isPlaying = !state.isPlaying)
                        null
                    }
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
            var trimBlackBars by mutableStateOf(false)
            val mini = if (exerciseArtwork) FrameLayout(activity.get()).apply {
                setBackgroundColor(Color.BLACK)
                addView(View(this.context).apply { setBackgroundColor(Color.MAGENTA) }, 64, 64)
                layout(0, 0, 64, 64)
                getChildAt(0).layout(0, 0, 64, 64)
            } else null
            // Keep the pending background asleep. During Mini measurements, mount the full
            // controls only on drag so background prewarming cannot change the semantics tree.
            host.setContent {
                val current = state
                CompositionLocalProvider(LocalWindowInfo provides window) {
                    StandalonePlayerRoot(current, clock, actions, sheet, Locale.ENGLISH, foreground = miniSide == null, visible = false,
                        trimBlackBars = trimBlackBars)
                    if (exerciseArtwork && current.artwork.bitmap != null) Box {
                        Artwork(current.artwork, Modifier.size(48.dp), 4.dp, 48.dp, trimBlackBars = trimBlackBars)
                    }
                }
            }
            activity.get().setContentView(host)
            repeat(10) { frame() }
            val root = host.getChildAt(0) as ViewRootForTest
            root.measureAndLayoutForTest()

            if (exerciseTransport) {
                assertEquals(PlayerLayout.Narrow, sheet.geometry.playerLayout())
                assertEquals(activity.get().resources.configuration.screenHeightDp.toFloat(), height, 1f)
                val nodes = root.semanticsOwner.getAllSemanticsNodes(mergingEnabled = true)
                fun action(label: String) = nodes.single {
                    label in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                }.boundsInRoot
                val star = action("Favorite")
                val more = action("More")
                assertTrue(star.right < more.left && more.right <= width)
                assertTrue(star.width >= 34f && more.width >= 34f)
                assertEquals(.919f * width, more.center.x, 1f)
                assertEquals(.245f * height, more.center.y, 1f)
                for (play in listOf(true, false, true)) {
                    val button = root.semanticsOwner.getAllSemanticsNodes(mergingEnabled = true).single {
                        (if (play) "Play" else "Pause") in
                            it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                    }
                    assertTrue(checkNotNull(button.config[SemanticsActions.OnClick].action).invoke())
                    assertEquals(play, state.isPlaying)
                    repeat(4) { frame(); root.measureAndLayoutForTest() }
                    val controls = root.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false)
                        .flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
                    assertTrue(controls.toString(), controls.containsAll(listOf("Previous track", "Next track", "Media volume",
                        if (play) "Pause" else "Play")))
                    assertTrue(controls.none { it == "Repeat" || it == "Shuffle" || it == if (play) "Play" else "Pause" })
                }
            }

            val blackBar = Color.rgb(4, 0, 0)
            fun deliverPadded(color: Int) {
                val padded = Bitmap.createBitmap(144, 144, Bitmap.Config.ARGB_8888).apply {
                    eraseColor(blackBar)
                    Canvas(this).drawRect(18f, 0f, 126f, 144f, android.graphics.Paint().apply { this.color = color })
                }
                // Resolve the thumbnail on the background dispatcher before stepping the virtual frame clock.
                runBlocking { artworkContent(padded, true) }
                state = state.copy(artwork = PlayerArtworkState(queueId = 7, bitmap = padded))
            }

            if (miniSide != null) {
                val screen = Bitmap.createBitmap(host.width, host.height, Bitmap.Config.ARGB_8888)
                fun bounds(): android.graphics.Rect {
                    repeat(6) { frame(); root.measureAndLayoutForTest() }
                    screen.eraseColor(Color.TRANSPARENT)
                    host.draw(Canvas(screen))
                    val result = android.graphics.Rect()
                    for (y in miniTop.toInt() until screen.height) for (x in 0 until screen.width) {
                        val pixel = screen.getPixel(x, y)
                        if (pixel == Color.RED || pixel == blackBar) result.union(x, y, x + 1, y + 1)
                    }
                    return result
                }
                fun labels() = root.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false).filter {
                    it.config.getOrNull(SemanticsProperties.Text) != null ||
                        it.config.getOrNull(SemanticsProperties.ContentDescription) != null
                }.map { it.boundsInRoot }
                fun deliver(w: Int, h: Int) {
                    val image = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
                    state = state.copy(artwork = PlayerArtworkState(queueId = 7, bitmap = image))
                }
                deliver(100, 100)
                val square = bounds()
                val original = labels()
                assertTrue(original.size >= 3)
                assertEquals(miniSide, square.width())
                assertEquals(miniSide, square.height())
                deliver(754, 1080)
                val tall = bounds()
                val tallWidth = (miniSide * 754f / 1080f).roundToInt()
                assertEquals(tallWidth.toFloat(), tall.width().toFloat(), 1f)
                assertEquals(square.height(), tall.height())
                assertEquals(square.exactCenterX(), tall.exactCenterX(), 1f)
                assertEquals(original, labels())
                deliver(1080, 75)
                val wide = bounds()
                assertEquals(square.width(), wide.width())
                assertEquals(miniSide * .5f, wide.height().toFloat(), 1f)
                assertEquals(square.exactCenterY(), wide.exactCenterY(), 1f)
                assertEquals(original, labels())
                sheet.beginDrag()
                assertEquals(wide, bounds())
                sheet.reset(false)
                assertEquals(wide, bounds())
                assertEquals(original, labels())
                trimBlackBars = true
                assertEquals(wide, bounds())
                assertEquals(original, labels())
                trimBlackBars = false
                assertEquals(wide, bounds())
                deliver(100, 100)
                assertEquals(square, bounds())
                assertEquals(original, labels())
                deliverPadded(Color.RED)
                assertEquals(square, bounds())
                trimBlackBars = true
                val trimmed = bounds()
                assertEquals(miniSide * .75f, trimmed.width().toFloat(), 1f)
                assertEquals(square.height(), trimmed.height())
                assertEquals(square.exactCenterX(), trimmed.exactCenterX(), 1f)
                assertEquals(original, labels())
                sheet.beginDrag()
                assertEquals(trimmed, bounds())
                sheet.reset(false)
                trimBlackBars = false
                assertEquals(square, bounds())
                return
            }

            if (mini != null) {
                val binding = NativeMiniArtwork(scope)
                fun titleBounds() = root.semanticsOwner.getAllSemanticsNodes(mergingEnabled = true).first {
                    it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == "Test track" } == true
                }.boundsInRoot
                val title = titleBounds()
                val target = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(target)
                val screen = Bitmap.createBitmap(host.width, host.height, Bitmap.Config.ARGB_8888)
                fun checkArtwork(color: Int, aspect: Float) {
                    repeat(35) {
                        frame()
                        root.measureAndLayoutForTest()
                    }
                    binding.update(mini.getChildAt(0), state.artwork.bitmap, 6f, trimBlackBars)
                    mini.draw(canvas)
                    assertEquals(aspect, binding.displayedAspect!!, .001f)
                    assertEquals(if (aspect == 1f) Color.MAGENTA else color, target.getPixel(32, 32))
                    assertEquals(when { aspect == 1f -> Color.MAGENTA; aspect < 1f -> Color.BLACK; else -> color },
                        target.getPixel(4, 32))
                    assertEquals(when { aspect == 1f -> Color.MAGENTA; aspect > 1f -> Color.BLACK; else -> color },
                        target.getPixel(32, 4))
                    assertEquals(title, titleBounds())
                    screen.eraseColor(Color.TRANSPARENT)
                    host.draw(Canvas(screen))
                    // The queue thumbnail stays square. Its edge samples the same effective source.
                    assertEquals(if (aspect == 1f) blackBar else color, screen.getPixel(2, 24))
                    assertEquals(color, screen.getPixel(24, 2))
                    val rows = (0 until title.top.toInt()).filter { screen.getPixel(screen.width / 2, it) == color }
                    assertTrue("Cover missing", rows.isNotEmpty())
                    val middle = rows[rows.size / 2]
                    val pixels = (0 until screen.width).count {
                        val pixel = screen.getPixel(it, middle)
                        pixel == color || pixel == blackBar
                    }
                    assertEquals(aspect, pixels.toFloat() / rows.size, .02f)
                }
                fun deliver(w: Int, h: Int, color: Int) {
                    val image = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
                    state = state.copy(artwork = PlayerArtworkState(queueId = 7, bitmap = image))
                }
                deliver(754, 1080, Color.RED)
                checkArtwork(Color.RED, 754f / 1080f)
                trimBlackBars = true
                checkArtwork(Color.RED, 754f / 1080f)
                trimBlackBars = false
                deliverPadded(Color.GREEN)
                checkArtwork(Color.GREEN, 1f)
                trimBlackBars = true
                checkArtwork(Color.GREEN, .75f)
                trimBlackBars = false
                checkArtwork(Color.GREEN, 1f)
                trimBlackBars = true
                deliver(108, 75, Color.CYAN)
                checkArtwork(Color.CYAN, 108f / 75f)
                trimBlackBars = false
                checkArtwork(Color.CYAN, 108f / 75f)
                deliver(1080, 75, Color.RED)
                checkArtwork(Color.RED, 2f)
                binding.close()
            }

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
