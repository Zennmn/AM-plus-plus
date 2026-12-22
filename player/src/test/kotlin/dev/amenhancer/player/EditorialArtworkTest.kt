package dev.amenhancer.player

import android.app.Activity
import android.graphics.Canvas
import android.graphics.SurfaceTexture
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import dev.amenhancer.glass.GlassHostView
import dev.amenhancer.module.hook.PlaybackEditorialArtwork
import dev.amenhancer.player.contract.PlayerDetail
import dev.amenhancer.player.contract.PlayerSheetStatus
import dev.amenhancer.player.contract.StandalonePlayerChromeGeometry
import dev.amenhancer.player.sheet.ArtworkFrame
import dev.amenhancer.player.sheet.PlayerSheetMotionFrame
import dev.amenhancer.player.sheet.PlayerSheetState
import dev.amenhancer.player.sheet.containsPoint
import dev.amenhancer.player.sheet.playerArtworkRect
import dev.amenhancer.player.sheet.playerBackgroundAlpha
import dev.amenhancer.player.sheet.playerContainerRect
import dev.amenhancer.player.sheet.playerSharedArtworkFrame
import dev.amenhancer.player.sheet.shellDrawBounds
import dev.amenhancer.player.sheet.SheetArtwork
import java.time.Duration
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

class EditorialArtworkTest {
    @Test fun staleFramesCannotRevealTheNextMediaItemOrReboundOutput() {
        val output = Any()
        assertTrue(acceptsEditorialFrame("1", "1", output, output))
        assertFalse(acceptsEditorialFrame("2", "1", output, output))
        assertFalse(acceptsEditorialFrame("2", "2", Any(), output))
        assertFalse(acceptsEditorialFrame(null, null, output, output))
    }

    @Test fun temporaryErrorsBackOffAndRefilledUrlsRecoverExhaustedPlayback() {
        val art = PlaybackEditorialArtwork("old", null)
        val choice = EditorialSelection(art.source(42, true)!!, true)
        val newer = art.copy(updatedTallUrl = "new")
        assertFalse(choice.refresh(newer))
        assertEquals(500L, choice.retry(art, false))
        assertEquals(1000L, choice.retry(art, false))
        assertNull(choice.retry(art, false))
        assertTrue(choice.exhausted)
        assertTrue(choice.refresh(newer))
        assertFalse(choice.exhausted)
        assertEquals("new", choice.current.url)
        assertEquals(500L, choice.retry(newer, false))
        assertFalse(choice.refresh(newer))
    }

    @Test fun freshPreferredUrlCanRecoverAfterTheAlternateAlsoFailed() {
        val art = PlaybackEditorialArtwork("old", "square")
        val choice = EditorialSelection(art.source(42, true)!!, true)
        assertEquals(0L, choice.retry(art, true))
        assertNull(choice.retry(art, true))
        val update = art.copy(updatedTallUrl = "new")
        assertTrue(choice.refresh(update))
        assertEquals(EditorialArtworkSource(42, "new", true), choice.current)
        assertNull(choice.retry(update, true))
        assertFalse(choice.refresh(update))
    }

    @Test fun orientationChoosesTheAvailableVariantAndKeepsQueueIdentity() {
        val covers = PlaybackEditorialArtwork("tall.m3u8", "square.mp4")
        assertEquals(EditorialArtworkSource(4, "tall.m3u8", true), covers.source(4, portraitLayout = true))
        assertEquals(EditorialArtworkSource(4, "square.mp4", false), covers.source(4, portraitLayout = false))
        assertEquals(EditorialArtworkSource(4, "tall.m3u8", false),
            covers.copy(squareUrl = null).source(4, portraitLayout = false))
        assertEquals(EditorialArtworkSource(4, "square.mp4", false),
            covers.copy(tallUrl = null).source(4, portraitLayout = true))
        assertNotEquals(covers.source(4, true), covers.source(5, true))
    }

    @Test fun collapsedAndMovingSheetsWarmWhileBackgroundAndMusicVideoRelease() {
        fun target(
            status: PlayerSheetStatus = PlayerSheetStatus.EXPANDED, transitioning: Boolean = false,
            visible: Boolean = true, focused: Boolean = true, video: Boolean = false,
            detail: PlayerDetail? = null,
        ) = editorialArtworkTarget(status, transitioning, visible, focused, video, PlayerLayout.Portrait, detail)
        val paused = EditorialArtworkTarget.Paused
        val released = EditorialArtworkTarget.Released
        assertEquals(paused, target(PlayerSheetStatus.COLLAPSED))
        assertEquals(paused, target(PlayerSheetStatus.SETTLING, transitioning = true))
        assertEquals(paused, target(transitioning = true))
        assertEquals(paused, target(focused = false))
        assertEquals(paused, target(detail = PlayerDetail.Lyrics))
        assertEquals(paused, target(detail = PlayerDetail.Queue))
        assertEquals(EditorialArtworkTarget.Playing, target())
        assertEquals(released, target(visible = false))
        assertEquals(released, target(PlayerSheetStatus.COLLAPSED, video = true))
    }

    @Test fun wideLayoutsKeepTheSquarePlayingBesideBothDetailPages() {
        val host = Rect(0f, 0f, 2400f, 1350f)
        val geometry = StandalonePlayerChromeGeometry(host, Rect(0f, 1000f, 800f, 1100f), 1000f, 0f, density = 2f)
        val artwork = PlaybackEditorialArtwork("https://example.test/tall.m3u8", "https://example.test/square.m3u8")
        for ((viewport, layout) in listOf(geometry to PlayerLayout.Tablet,
            geometry.copy(hostBounds = Rect(0f, 0f, 2400f, 1000f)) to PlayerLayout.Narrow)) {
            assertEquals(layout, viewport.playerLayout())
            assertEquals(artwork.squareUrl, artwork.source(24, layout == PlayerLayout.Portrait)?.url)
            for (detail in listOf(null, PlayerDetail.Lyrics, PlayerDetail.Queue)) {
                assertEquals(EditorialArtworkTarget.Playing, editorialArtworkTarget(PlayerSheetStatus.EXPANDED,
                    transitioning = false, visible = true, focused = true, isVideo = false, layout, detail))
            }
        }
    }

    @Test fun incompatibleVideoOnlyTriesOneOtherFlavor() {
        val art = PlaybackEditorialArtwork("tall", "square")
        for (phone in listOf(true, false)) {
            val choice = EditorialSelection(art.source(42, phone)!!, phone)
            assertEquals(0L, choice.retry(art, true))
            assertEquals(if (phone) "square" else "tall", choice.current.url)
            assertFalse(choice.current.portrait)
            assertNull(choice.retry(art, true))
            assertTrue(choice.exhausted)
        }
    }

    @Test fun portraitSharedCoverFollowsTheOriginalFlightAndComplementsTheBackground() {
        val host = Rect(25f, 30f, 425f, 830f)
        val bar = Rect(90f, 750f, 360f, 798f)
        val mini = ArtworkFrame(Rect(104f, 760f, 132f, 788f), 9f)
        val card = ArtworkFrame(Rect(35f, 100f, 365f, 430f), 12f, 18f)
        for (step in 0..100) {
            val p = step / 100f
            val frame = PlayerSheetMotionFrame(playerContainerRect(bar, host, p), p)
            val ordinary = playerSharedArtworkFrame(mini, card, bar, host, frame, portraitHandoff = false)
            val portrait = playerSharedArtworkFrame(mini, card.copy(opacity = 0f), bar, host, frame, portraitHandoff = true)
            assertEquals(playerArtworkRect(mini.bounds, card.bounds.translate(host.topLeft), bar, host, frame), portrait.bounds)
            assertEquals(ordinary.copy(opacity = 1f - playerBackgroundAlpha(p)), portrait)
            if (step == 0) assertEquals(mini, portrait)
            if (step == 100) assertEquals(0f, portrait.opacity, 0f)
        }
        val halfway = PlayerSheetMotionFrame(playerContainerRect(bar, host, .5f), .5f)
        val header = card.copy(bounds = Rect(8f, 20f, 76f, 88f), opacity = .4f)
        assertEquals(.7f, playerSharedArtworkFrame(mini, header, bar, host, halfway, portraitHandoff = false).opacity, .001f)
        val unmeasured = playerSharedArtworkFrame(mini, null, bar, host, halfway, portraitHandoff = true)
        assertEquals(mini.bounds.translate(halfway.bounds.topLeft - bar.topLeft), unmeasured.bounds)
        assertEquals(1f, unmeasured.opacity + playerBackgroundAlpha(.5f), .001f)
    }

    @Test fun portraitCoverUsesTheGlassShellDuringExpansionAndReturnsToTheNativeSlot() = runBlocking(TestFrameClock()) {
        val host = Rect(24f, 32f, 424f, 832f)
        val bar = Rect(88f, 752f, 360f, 800f)
        val mini = ArtworkFrame(Rect(104f, 760f, 136f, 792f), 9f)
        val geometry = StandalonePlayerChromeGeometry(host, bar, 752f, 32f, nativeArtwork = mini)
        val sheet = PlayerSheetState(this, geometry)
        val card = ArtworkFrame(Rect(35f, 100f, 365f, 430f), 12f, opacity = 0f)
        fun sharedCover() = playerSharedArtworkFrame(mini, card, sheet.miniMaterial, host, sheet.frame, portraitHandoff = true)

        sheet.beginDrag()
        assertEquals(mini, sharedCover())
        sheet.dragBy(-180f)
        val shell = playerContainerRect(bar, host, .25f)
        assertEquals(PlayerSheetMotionFrame(shell, .25f), sheet.frame)
        assertEquals(shell.translate(-host.topLeft), sheet.shellDrawBounds(host))
        assertTrue(sheet.containsPoint(shell.center))
        assertTrue(sheet.needsGlass)
        assertEquals(1f, sharedCover().opacity + playerBackgroundAlpha(sheet.morphProgress), .001f)
        sheet.endDrag(-1000f)
        awaitSettled(sheet)
        assertEquals(host, sheet.frame.bounds)
        assertEquals(0f, sharedCover().opacity, 0f)

        sheet.beginDrag()
        sheet.dragBy(180f)
        assertEquals(PlayerSheetMotionFrame(host.translate(0f, 180f), 1f), sheet.frame)
        assertEquals(.75f, sheet.p, 0f)
        assertEquals(0f, sharedCover().opacity, 0f)
        sheet.endDrag(1000f)
        awaitSettled(sheet)
        assertEquals(PlayerSheetStatus.COLLAPSED, sheet.status)
        assertEquals(bar, sheet.frame.bounds)
        assertEquals(mini, sharedCover())
    }

    @Test fun surfaceBootstrapDrawsOnlyTheTextureUntilTheFirstFrameFadesIn() {
        assertEquals(1f / 255f, editorialTextureAlpha(true, 0f), 0f)
        assertEquals(0f, editorialTextureAlpha(false, 0f), 0f)
        assertEquals(.5f, editorialTextureAlpha(false, .5f), 0f)
        assertFalse(portraitVideoBlurVisible(true, 0f, true, 1f))
        assertFalse(portraitVideoBlurVisible(true, 0f, false, 0f))
        assertTrue(portraitVideoBlurVisible(true, 0f, false, .01f))
        assertTrue(portraitVideoBlurVisible(true, .75f, false, 1f))
        assertFalse(portraitVideoBlurVisible(true, 1f, false, 1f))
        assertFalse(portraitVideoBlurVisible(false, 0f, false, 1f))
    }

    @Test fun portraitBandBlendsBeforeTheJoinAndFitsAboveTheTitle() {
        for (height in listOf(500f, 1_000f, 1_600f)) {
            val band = portraitArtworkBand(375f, height, 305f)
            assertEquals(500f, band.videoHeight, 0f)
            assertTrue(band.blurTop in 0f..band.opaqueTop)
            assertTrue(band.opaqueTop < band.videoHeight)
            assertTrue(band.opaqueTop <= 305f)
            assertTrue(band.opaqueTop <= height)
            assertTrue(band.blurEnd in band.opaqueTop..height)
            assertEquals(215f, band.blurTop, .001f)
            assertEquals(267.5f, band.opaqueTop, .001f)
            assertEquals(455f, band.blurEnd, .001f)
        }
    }

    @Test fun portraitShrinksProportionallyIntoTheHeaderAsTheStillTakesOver() {
        val viewport = Size(400f, 900f)
        val header = Rect(34f, 80f, 102f, 148f)
        assertEquals(Rect(0f, 0f, 400f, 900f), portraitArtworkBounds(viewport, header, 0f))
        val midway = portraitArtworkBounds(viewport, header, .5f)
        assertEquals(17f, midway.left, 0f)
        assertEquals(viewport.height / viewport.width, midway.height / midway.width, .001f)
        val end = portraitArtworkBounds(viewport, header, 1f)
        assertEquals(header.topLeft, end.topLeft)
        assertEquals(header.width, end.width, 0f)
        assertEquals(0f, portraitCardAlpha(.5f), 0f)
        assertEquals(1f, portraitCardAlpha(1f), 0f)
    }

    @Test fun centerCropKeepsTallAndWideVideoProportions() {
        assertEquals(Size(1f, 4f / 3f), editorialCenterCrop(Size(300f, 300f), .75f))
        assertEquals(Size(2f, 1f), editorialCenterCrop(Size(300f, 400f), 1.5f))
        assertEquals(Size(1f, 1f), editorialCenterCrop(Size(300f, 400f), .75f))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class EditorialOverlayTest {
    @Test fun portraitSquareAndStaticTracksShareOneMountedTexture() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val host = GlassHostView(activity, bleedDp = 0)
        val player = EditorialArtworkPlayer(activity, { _, _ -> error("Unexpected prepare") }, { false })
        val sheet = PlayerSheetState(CoroutineScope(EmptyCoroutineContext),
            StandalonePlayerChromeGeometry(Rect(0f, 0f, 300f, 600f), Rect(0f, 540f, 300f, 600f), 540f, 0f),
            initiallyExpanded = true)
        val artwork = SheetArtwork(sheet)
        val tall = EditorialArtworkSource(1, "tall", true)
        val source = mutableStateOf<EditorialArtworkSource?>(tall)
        val progress = mutableStateOf(0f)
        val fade = mutableStateOf(0f)
        fun findTexture(view: View): EditorialTextureView? {
            if (view is EditorialTextureView) return view
            if (view is ViewGroup) for (index in 0 until view.childCount) {
                findTexture(view.getChildAt(index))?.let { return it }
            }
            return null
        }
        var composed: EditorialArtworkSource? = null
        fun render(): EditorialTextureView {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(64))
            assertEquals(source.value, composed)
            // Dispatch drawing to flush Compose child placement. Robolectric has no GPU TextureLayer.
            host.draw(Canvas())
            return checkNotNull(findTexture(host))
        }
        try {
            host.content {
                val item = source.value
                EditorialOverlay(player, item, false, artwork, 300f, null, progress, fade)
                SideEffect { composed = item }
            }
            activity.setContentView(host, ViewGroup.LayoutParams(300, 600))
            val texture = render()
            assertEquals(300, texture.width)
            assertEquals(400, texture.height)
            val surface = SurfaceTexture(0)
            texture.setSurfaceTexture(surface)
            texture.showPlayback(false)
            fade.value = 1f
            assertSame(texture, render())
            progress.value = 1f
            assertSame(texture, render())
            progress.value = 0f
            source.value = EditorialArtworkSource(2, "square", false)
            assertSame(texture, render())
            assertEquals(300, texture.height)
            source.value = null
            assertSame(texture, render())
            source.value = tall.copy(queueId = 3)
            assertSame(texture, render())
            assertEquals(400, texture.height)
            assertSame(surface, texture.surfaceTexture)
        } finally {
            player.release()
            controller.pause().stop().destroy()
        }
    }
}
