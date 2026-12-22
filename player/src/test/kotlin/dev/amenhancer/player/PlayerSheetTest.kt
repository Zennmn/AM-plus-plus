package dev.amenhancer.player

import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateObserver
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.Velocity
import dev.amenhancer.player.contract.PlayerDetail
import dev.amenhancer.player.contract.PlayerSheetStatus
import dev.amenhancer.player.contract.StandalonePlayerChromeGeometry
import dev.amenhancer.player.sheet.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

internal val geometry = StandalonePlayerChromeGeometry(
    hostBounds = Rect(10f, 20f, 410f, 820f),
    collapsedMiniBounds = Rect(22f, 690f, 398f, 742f),
    collapsedSheetTop = 660f,
    expandedSheetTop = 20f,
)

internal class TestFrameClock : MonotonicFrameClock {
    private var now = 0L
    override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R {
        yield()
        now += 16_666_667L
        return onFrame(now)
    }
}

internal suspend fun awaitSettled(state: PlayerSheetState) {
    repeat(300) {
        if (!state.transitioning) return
        yield()
    }
    error("Sheet did not settle")
}

class PlayerSheetTest {
    @Test fun moreActionsDetentsRespectTheViewport() {
        for (width in listOf(360f, 412f)) {
            val phone = IosSheetLayout.page(width, 800f, 32f, 0f, 24f, 0f, 1f)
            val anchors = phone.anchors()
            val medium = checkNotNull(anchors.medium)
            assertEquals(IosSheetPlacement.Bottom, phone.placement)
            val half = phone.frame(medium, medium)
            assertEquals(8f, half.visibleLeft, .001f)
            assertEquals(792f, half.visibleTop + half.naturalHeight * half.scale, .001f)
            assertEquals(32f, phone.frame(anchors.large, medium).visibleTop, .001f)
            assertEquals(1f, phone.frame(anchors.large, medium).scale, .001f)
        }
        val tablet = IosSheetLayout.page(1024f, 800f, 32f, 0f, 24f, 0f, 1f)
        val tabletAnchors = tablet.anchors()
        val tabletMedium = checkNotNull(tabletAnchors.medium)
        val floating = tablet.frame(tabletMedium, tabletMedium)
        assertEquals(IosSheetPlacement.Floating, tablet.placement)
        assertEquals(76f, tablet.fullTop, .001f)
        assertEquals(512f, floating.visibleLeft + tablet.naturalWidth / 2f, .001f)
        assertEquals(776f, floating.visibleTop + floating.naturalHeight, .001f)
        val landscape = IosSheetLayout.page(870f, 360f, 24f, 32f, 24f, 0f, 1f)
        assertEquals(IosSheetPlacement.FullScreen, landscape.placement)
        assertEquals(GlasmioSheetAnchors(360f, 0f), landscape.anchors())
        assertEquals(360f, landscape.frame(0f, 0f).naturalHeight, .001f)
    }

    @Test fun moreActionsHandOffToTheListAtLargeAndCanDismissAfterRelease() = runBlocking(TestFrameClock()) {
        val state = GlasmioSheetState()
        state.updateAnchors(GlasmioSheetAnchors(hidden = 800f, large = 32f, medium = 360f))
        state.show()
        assertEquals(GlasmioSheetValue.Medium, state.currentValue)
        assertEquals(-328f, state.dragBy(-500f, allowOverdrag = false), .001f)
        state.endDrag(0f)
        assertEquals(GlasmioSheetValue.Large, state.currentValue)
        state.dragBy(510f)
        state.endDrag(1650f)
        assertEquals(GlasmioSheetValue.Hidden, state.currentValue)
        assertFalse(state.isVisible)
    }

    @Test fun moreActionsKeepsAListDragAtTheTopUntilReleaseThenGivesTheNextPullToTheSheet() =
        runBlocking(TestFrameClock()) {
            val anchors = GlasmioSheetAnchors(hidden = 800f, large = 32f, medium = 360f)
            val state = GlasmioSheetState()
            state.updateAnchors(anchors)
            state.show()
            var position = 0
            val scroll = MoreSheetScrollConnection(state, this, { anchors.large }, { position }, { true })
            val user = NestedScrollSource.UserInput

            assertEquals(Offset(0f, -328f), scroll.onPreScroll(Offset(0f, -400f), user))
            assertEquals(Velocity.Zero, scroll.onPreFling(Velocity(0f, -700f)))
            repeat(120) { if (state.isAnimationRunning) yield() }
            assertEquals(GlasmioSheetValue.Large, state.currentValue)

            position = 60
            assertEquals(Offset.Zero, scroll.onPreScroll(Offset(0f, 95f), user))
            position = 0
            assertEquals(Offset.Zero, scroll.onPostScroll(Offset(0f, 60f), Offset(0f, 35f), user))
            assertEquals(Offset.Zero, scroll.onPreScroll(Offset(0f, 50f), user))
            assertEquals(Velocity.Zero, scroll.onPreFling(Velocity(0f, 1_200f)))
            assertFalse(state.isDragging)
            assertEquals(anchors.large, state.offset, .001f)

            assertEquals(Offset(0f, 120f), scroll.onPreScroll(Offset(0f, 120f), user))
            assertTrue(state.isDragging)
            assertEquals(anchors.large + 120f, state.offset, .001f)
            assertEquals(Velocity(0f, 500f), scroll.onPreFling(Velocity(0f, 500f)))
        }

    @Test fun moreActionsMaterialUsesTheSameRoundedPhysicalOriginAndSizeAsContent() {
        for (width in listOf(393f, 1027f)) {
            val layout = IosSheetLayout.page(width, 841f, 32f, 12f, 27f, 20f, 1f)
            val medium = checkNotNull(layout.anchors().medium)
            val frame = layout.frame(medium, medium)
            val translation = 21.4f
            val naturalWidth = layout.naturalWidth.toInt()
            val bounds = frame.materialBounds(naturalWidth, translation)
            val origin = frame.contentOrigin(translation)
            assertEquals(if (width > 900f) 46 else 8, origin.x)
            assertEquals(Offset(origin.x.toFloat(), origin.y.toFloat()), bounds.topLeft)
            assertEquals(naturalWidth * frame.scale, bounds.width, .001f)
        }
    }

    @Test fun tabletDragInvalidatesDrawBoundsWithoutInvalidatingLayoutOrRootPhase() = runBlocking(TestFrameClock()) {
        val host = Rect(10f, 20f, 2010f, 1220f)
        val mini = Rect(410f, 1085f, 1610f, 1185f)
        val chrome = StandalonePlayerChromeGeometry(host, mini, 1060f, 20f,
            miniContentBounds = mini.deflate(8f), screenCornerRadiusPx = 25f)
        val sheet = PlayerSheetState(this, chrome)
        sheet.beginDrag()
        Snapshot.sendApplyNotifications()

        var layoutInvalidations = 0
        var phaseInvalidations = 0
        var drawInvalidations = 0
        val observer = SnapshotStateObserver { it() }
        observer.start()
        try {
            observer.observeReads("layout", { layoutInvalidations++ }) {
                assertEquals(Rect(Offset.Zero, host.size), sheet.shellLayoutBounds(host, fixed = true))
                assertEquals(Rect(Offset.Zero, Size(1184f, 84f)), sheet.miniLayoutBounds(fixed = true))
            }
            observer.observeReads("root", { phaseInvalidations++ }) {
                assertEquals(PlayerSheetStatus.DRAGGING, sheet.status)
                assertTrue(sheet.transitioning)
            }
            val start = sheet.shellDrawBounds(host)
            observer.observeReads("draw", { drawInvalidations++ }) { sheet.shellDrawBounds(host) }
            listOf(-110f, -240f, 107f, -400f, 250f).forEach {
                sheet.dragBy(it)
                Snapshot.sendApplyNotifications()
            }
            val bounds = sheet.shellDrawBounds(host)
            assertNotEquals(start, bounds)
            val outline = PlayerShellOutline(bounds, sheet.shellCornerRadiusPx())
                .createOutline(host.size, LayoutDirection.Ltr, Density(2f)) as Outline.Rounded
            assertEquals(bounds, outline.bounds)
            assertEquals(0, layoutInvalidations)
            assertEquals(0, phaseInvalidations)
            assertTrue(drawInvalidations > 0)
        } finally {
            observer.stop()
            observer.clear()
        }
    }

    @Test fun phoneShellKeepsItsLayoutAndUsesPageScaleInBothOrientations() = runBlocking(TestFrameClock()) {
        for (host in listOf(Rect(0f, 0f, 390f, 844f), Rect(0f, 0f, 844f, 390f))) {
            val mini = Rect(96f, host.bottom - 76f, host.right - 16f, host.bottom - 33f)
            val content = mini.deflate(2f)
            val chrome = StandalonePlayerChromeGeometry(host, mini, host.bottom - 108f, 0f,
                miniContentBounds = content, screenCornerRadiusPx = 28f,
                collapseHorizontal = 1f, collapseVertical = 1f, collapseContent = 1f)
            val sheet = PlayerSheetState(this, chrome)
            sheet.beginDrag()
            Snapshot.sendApplyNotifications()

            var layoutInvalidations = 0
            val observer = SnapshotStateObserver { it() }
            observer.start()
            try {
                observer.observeReads("layout", { layoutInvalidations++ }) {
                    assertEquals(Rect(Offset.Zero, host.size), sheet.shellLayoutBounds(host, fixed = true))
                    assertEquals(Rect(Offset.Zero, content.size), sheet.miniLayoutBounds(fixed = true))
                }
                for (delta in listOf(-46f, -96f, 20f, -12f)) {
                    sheet.dragBy(delta)
                    Snapshot.sendApplyNotifications()
                    val shell = sheet.frame.bounds
                    val page = playerFullContentRect(shell, host)
                    val expectedScale = if (host.height > host.width) shell.width / host.width else 1f
                    assertEquals(shell.topLeft, page.topLeft)
                    assertEquals(expectedScale, page.width / host.width, .00001f)
                    assertEquals(expectedScale, page.height / host.height, .00001f)
                    val drawBounds = sheet.shellDrawBounds(host)
                    val outline = PlayerShellOutline(drawBounds, sheet.shellCornerRadiusPx())
                        .createOutline(host.size, LayoutDirection.Ltr, Density(1f)) as Outline.Rounded
                    assertEquals(drawBounds, outline.bounds)
                }
                assertEquals(0, layoutInvalidations)
            } finally {
                observer.stop()
                observer.clear()
            }
        }
    }

    @Test fun phoneMiniKeepsThePressedFrameAndLandsInTheNewFoldedSlot() = runBlocking(TestFrameClock()) {
        val host = Rect(0f, 0f, 390f, 844f)
        val slot = Rect(62f, 735f, 374f, 778f)
        val artwork = ArtworkFrame(Rect(67f, 741f, 98f, 772f), 5f)
        val chrome = StandalonePlayerChromeGeometry(host, slot, 718f, 0f,
            miniContentBounds = slot.deflate(2f), nativeArtwork = artwork,
            collapseHorizontal = .5f, collapseVertical = .5f, collapseContent = .5f)
        val sheet = PlayerSheetState(this, chrome)
        val pressed = chrome.copy(miniMaterialBounds = slot.inflate(2f).translate(2f, -1f),
            miniContentBounds = slot.translate(2f, -1f),
            nativeArtwork = artwork.copy(bounds = artwork.bounds.translate(2f, -1f)))
        sheet.releaseMiniPress(pressed)
        sheet.beginDrag()
        assertEquals(pressed.miniMaterialBounds, sheet.frame.bounds)
        assertEquals(pressed.miniContentBounds, sheet.miniContent)
        assertEquals(pressed.nativeArtwork, sheet.miniArtwork)
        assertEquals(43f, sheet.materialReferenceSize.height, 0f)
        assertEquals(pressed.miniContentBounds.topLeft - pressed.miniMaterialBounds.topLeft,
            sheet.miniDrawBounds().topLeft)

        sheet.dragBy(-70f)
        val before = sheet.frame.bounds
        val folded = Rect(104f, 768f, 374f, 811f)
        val foldedArtwork = artwork.copy(bounds = artwork.bounds.translate(42f, 33f))
        val updated = chrome.copy(collapsedMiniBounds = folded, miniMaterialBounds = folded,
            miniContentBounds = folded.deflate(2f), miniTouchBounds = folded, nativeArtwork = foldedArtwork,
            collapseHorizontal = 1f, collapseVertical = 1f, collapseContent = 1f)
        sheet.updateGeometry(updated)
        assertEquals(before, sheet.frame.bounds)
        assertEquals(folded.size, sheet.materialReferenceSize)

        sheet.endDrag(900f)
        awaitSettled(sheet)
        assertEquals(PlayerSheetStatus.COLLAPSED, sheet.status)
        assertEquals(folded, sheet.frame.bounds)
        assertEquals(updated.miniContentBounds, sheet.miniContent)
        assertEquals(foldedArtwork, sheet.miniArtwork)

        sheet.reset(true)
        sheet.beginDrag()
        sheet.dragBy(320f)
        sheet.endDrag(900f)
        repeat(3) { yield() }
        val releasing = sheet.frame
        assertEquals(PlayerSheetStatus.SETTLING, sheet.status)
        sheet.updateGeometry(chrome)
        assertEquals(releasing, sheet.frame)
        assertEquals(updated.miniContentBounds, sheet.miniContent)
        assertEquals(foldedArtwork, sheet.miniArtwork)
        awaitSettled(sheet)
        assertEquals(PlayerSheetStatus.COLLAPSED, sheet.status)
        assertEquals(slot, sheet.frame.bounds)
        assertEquals(artwork, sheet.miniArtwork)
    }

    @Test fun reversedFlingKeepsNavigationProgressContinuousUntilRest() = runBlocking(TestFrameClock()) {
        val progress = mutableListOf<Float>()
        val sheet = PlayerSheetState(this, geometry, onFrame = { p, _ -> progress += p })
        sheet.beginDrag()
        sheet.dragBy(-64f)
        sheet.endDrag(-1200f)
        repeat(6) { yield() }
        val interrupted = sheet.p
        assertTrue(interrupted in 0.1f..0.99f)
        sheet.beginDrag()
        assertEquals(interrupted, progress.last(), 0f)
        sheet.dragBy(16f)
        sheet.endDrag(1200f)
        awaitSettled(sheet)
        assertEquals(0f, progress.last(), 0f)
        assertTrue(progress[progress.lastIndex - 1] < .001f)
    }

    @Test fun materialReferenceCoversZeroSmallDragReversalAndRelease() = runBlocking(TestFrameClock()) {
        val sheet = PlayerSheetState(this, geometry)
        assertEquals(geometry.miniMaterialBounds.size, sheet.materialReferenceSize)
        sheet.beginDrag()
        for (delta in listOf(0f, -1f, -62f, -1f, -1f, -300f, 364f, 1f)) {
            sheet.dragBy(delta)
            assertEquals(geometry.miniMaterialBounds.size, sheet.materialReferenceSize)
        }
        sheet.endDrag(0f, cancelled = true)
        assertEquals(geometry.miniMaterialBounds.size, sheet.materialReferenceSize)
        awaitSettled(sheet)
        assertEquals(geometry.miniMaterialBounds.size, sheet.materialReferenceSize)
    }

    @Test fun tabletMorphUsesTheLiveBackingAndHoldsContentMotionUntilSettled() = runBlocking(TestFrameClock()) {
        val chrome = StandalonePlayerChromeGeometry(
            hostBounds = Rect(0f, 0f, 2560f, 1600f),
            collapsedMiniBounds = Rect(680f, 1436f, 1880f, 1564f),
            collapsedSheetTop = 1440f,
            expandedSheetTop = 0f,
            collapseHorizontal = .5f,
        )
        val sheet = PlayerSheetState(this, chrome)
        assertFalse(sheet.transitioning)
        assertEquals(IntSize(2560, 128), sheet.materialMinLayerSize())

        sheet.beginDrag()
        sheet.dragBy(-10f)
        assertTrue(sheet.transitioning)
        assertEquals(IntSize.Zero, sheet.materialMinLayerSize())
        assertTrue(sheet.needsGlass)
        sheet.dragBy(-1420f)
        assertEquals(1f, playerBackgroundAlpha(sheet.morphProgress), 0f)
        assertFalse(sheet.needsGlass)
        assertTrue(sheet.transitioning)

        sheet.endDrag(-200f)
        assertTrue(sheet.transitioning)
        awaitSettled(sheet)
        assertEquals(PlayerSheetStatus.EXPANDED, sheet.status)
        assertFalse(sheet.transitioning)

        sheet.startPredictiveBack()
        sheet.updatePredictiveBack(.5f)
        assertTrue(sheet.transitioning)
        assertFalse(sheet.needsGlass) // The rigid page is still opaque under the finger.
        sheet.cancelPredictiveBack()
        awaitSettled(sheet)
        assertFalse(sheet.transitioning)

        sheet.collapse()
        assertTrue(sheet.transitioning)
        awaitSettled(sheet)
        assertTrue(sheet.needsGlass)
        assertFalse(sheet.transitioning)
    }

    @Test fun rigidReleaseAtZeroPrewarmsBeforeTheShellNeedsGlass() = runBlocking(TestFrameClock()) {
        val frames = mutableListOf<Triple<PlayerSheetStatus, Boolean, Boolean>>()
        lateinit var sheet: PlayerSheetState
        sheet = PlayerSheetState(this, geometry, initiallyExpanded = true, onFrame = { p, status ->
            if (status == PlayerSheetStatus.SETTLING) assertEquals(0f, p, 0f)
            frames += Triple(status, sheet.needsGlass, sheet.needsGlassCapture)
        })
        sheet.beginDrag()
        sheet.dragBy(geometry.collapsedSheetTop - geometry.expandedSheetTop)
        assertEquals(0f, sheet.p, 0f)
        assertEquals(Triple(PlayerSheetStatus.DRAGGING, false, false), frames.last())
        val rigidBounds = sheet.frame.bounds
        frames.clear()

        sheet.endDrag(0f)
        assertEquals(Triple(PlayerSheetStatus.SETTLING, false, true), frames.first())
        assertEquals(rigidBounds, sheet.frame.bounds)
        awaitSettled(sheet)

        assertTrue(Triple(PlayerSheetStatus.SETTLING, true, true) in frames)
        assertTrue(frames.all { it.third })
        assertEquals(Triple(PlayerSheetStatus.COLLAPSED, true, true), frames.last())
    }

    @Test fun tabletLyricsPrepareBeforeOpeningAndKeepTheirLayerUntilTheSheetSettles() = runBlocking(TestFrameClock()) {
        val sheet = PlayerSheetState(this, StandalonePlayerChromeGeometry(
            hostBounds = Rect(0f, 0f, 2560f, 1600f),
            collapsedMiniBounds = Rect(680f, 1436f, 1880f, 1564f),
            collapsedSheetTop = 1440f,
            expandedSheetTop = 0f,
        ))
        fun stage() = checkNotNull(tabletLyricsStage(PlayerLayout.Tablet, sheet.status))
        assertTrue(keepTabletLyricsPrepared(PlayerLayout.Tablet, PlayerDetail.Lyrics))
        assertFalse(keepTabletLyricsPrepared(PlayerLayout.Tablet, PlayerDetail.Queue))
        assertFalse(keepTabletLyricsPrepared(PlayerLayout.Tablet, null))
        assertEquals(TabletLyricsStage.Prepare, stage())
        assertTrue(stage().canInstall && stage().retained)
        assertFalse(playerFullContentActive(sheet.morphProgress))

        sheet.expand()
        assertEquals(0f, sheet.morphProgress, 0f)
        assertEquals(TabletLyricsStage.Transition, stage())
        assertFalse(stage().canInstall)
        repeat(8) { yield() }
        assertTrue(playerFullContentActive(sheet.morphProgress))
        val content = playerFullContentRect(sheet.frame.bounds, sheet.geometry.hostBounds)
        assertEquals(sheet.geometry.hostBounds.size, content.size)
        assertTrue(stage().retained)
        awaitSettled(sheet)
        assertEquals(TabletLyricsStage.Live, stage())
        assertTrue(stage().canInstall && !stage().retained)

        sheet.startPredictiveBack()
        sheet.updatePredictiveBack(.3f)
        assertEquals(TabletLyricsStage.Transition, stage())
        sheet.cancelPredictiveBack()
        awaitSettled(sheet)
        assertEquals(TabletLyricsStage.Live, stage())
        sheet.collapse()
        awaitSettled(sheet)
        assertEquals(TabletLyricsStage.Prepare, stage())

        for (layout in listOf(PlayerLayout.Portrait, PlayerLayout.Narrow)) {
            assertFalse(keepTabletLyricsPrepared(layout, PlayerDetail.Lyrics))
            for (status in PlayerSheetStatus.entries) assertNull(tabletLyricsStage(layout, status))
        }
    }

    @Test fun tabletLyricsHandoffReusesThePreparedLayerAndSyncsBeforeResumingLiveInk() {
        val calls = mutableListOf<String>()
        var retained = false
        var mediaPosition = 4_000L
        var inkPosition = 0L
        fun enter(stage: TabletLyricsStage) {
            stage.enter(
                apply = {
                    if (retained != stage.retained) {
                        calls += if (stage.retained) "freeze" else "resume"
                        retained = stage.retained
                    }
                },
                syncPosition = {
                    assertTrue(retained)
                    calls += "sync"
                    inkPosition = mediaPosition
                },
            )
        }
        enter(TabletLyricsStage.Prepare)
        assertEquals(listOf("freeze", "sync"), calls)
        assertEquals(4_000L, inkPosition)

        mediaPosition = 4_300L
        calls.clear()
        enter(TabletLyricsStage.Transition)
        assertTrue(calls.isEmpty())
        assertTrue(retained)
        assertEquals(4_000L, inkPosition)

        enter(TabletLyricsStage.Live)
        assertEquals(listOf("sync", "resume"), calls)
        assertEquals(4_300L, inkPosition)
        assertFalse(retained)

        calls.clear()
        enter(TabletLyricsStage.Transition)
        assertEquals(listOf("freeze"), calls)
        enter(TabletLyricsStage.Prepare)
        assertEquals(listOf("freeze", "sync"), calls)
    }

    @Test fun handoffStartsAtPressedPixelsAndReturnsToTheUnpressedSlot() = runBlocking(TestFrameClock()) {
        val rest = geometry.copy(nativeArtwork = ArtworkFrame(Rect(40f, 700f, 72f, 732f), 6f))
        val pressed = rest.copy(miniMaterialBounds = Rect(13f, 686f, 407f, 742f),
            miniContentBounds = Rect(16f, 688f, 404f, 742f),
            nativeArtwork = ArtworkFrame(Rect(32f, 697f, 66f, 731f), 6.5f))
        val sheet = PlayerSheetState(this, rest)
        sheet.releaseMiniPress(pressed)
        sheet.beginDrag()
        assertEquals(pressed.miniMaterialBounds, sheet.frame.bounds)
        assertEquals(pressed.miniContentBounds, sheet.miniContent)
        assertEquals(pressed.nativeArtwork, sheet.miniArtwork)
        assertEquals(28f, sheet.shellCornerRadiusPx(), 0f)
        sheet.dragBy(-1f)
        assertTrue(pressed.miniMaterialBounds.top - sheet.frame.bounds.top in 0f..2f)
        sheet.endDrag(80f, cancelled = true)
        awaitSettled(sheet)
        assertEquals(rest.miniMaterialBounds, sheet.frame.bounds)
        assertEquals(rest.miniContentBounds, sheet.miniContent)
        assertEquals(rest.nativeArtwork, sheet.miniArtwork)
    }

    @Test fun motionPublishesDragSettleAndOnlyOneRestingFrameAfterRelease() = runBlocking(TestFrameClock()) {
        val frames = mutableListOf<Pair<Float, PlayerSheetStatus>>()
        val state = PlayerSheetState(this, geometry, initiallyExpanded = true,
            onFrame = { p, status -> frames += p to status })
        state.beginDrag()
        state.dragBy(320f)
        state.endDrag(1200f)
        assertEquals(1f to PlayerSheetStatus.DRAGGING, frames.first())
        assertEquals(.5f to PlayerSheetStatus.DRAGGING, frames[1])
        assertEquals(.5f to PlayerSheetStatus.SETTLING, frames[2])
        awaitSettled(state)
        assertTrue(frames.any { it.first > 0 && it.first < .5f && it.second == PlayerSheetStatus.SETTLING })
        assertEquals(0f to PlayerSheetStatus.COLLAPSED, frames.last())
        assertEquals(1, frames.count { it.second == PlayerSheetStatus.COLLAPSED })
        state.expand()
        repeat(5) { yield() }
        state.collapse()
        awaitSettled(state)
        assertFalse(frames.any { it.second == PlayerSheetStatus.EXPANDED })
        assertEquals(0f to PlayerSheetStatus.COLLAPSED, frames.last())
    }

    @Test fun keepsTheSharedCoverOnTheMiniUntilItsNativeLayoutIsReady() = runBlocking(TestFrameClock()) {
        for (drag in listOf(false, true)) {
            val miniArtwork = ArtworkFrame(Rect(28f, 698f, 64f, 734f), 5f)
            val chrome = geometry.copy(nativeArtwork = miniArtwork)
            val ready = CompletableDeferred<Unit>()
            val waiting = CompletableDeferred<Unit>()
            val frames = mutableListOf<PlayerSheetStatus>()
            val sheet = PlayerSheetState(this, chrome, initiallyExpanded = true,
                onFrame = { _, status -> frames += status },
                awaitCollapsedHandoff = { waiting.complete(Unit); ready.await() })
            val artwork = SheetArtwork(sheet)

            if (drag) {
                sheet.beginDrag()
                sheet.dragBy(280f)
                sheet.endDrag(1200f)
            } else sheet.collapse()
            withTimeout(1000L) { waiting.await() }

            assertEquals(0f, sheet.p, 0f)
            assertEquals(0f, sheet.morphProgress, 0f)
            assertEquals(PlayerSheetStatus.SETTLING, sheet.status)
            assertEquals(chrome.miniMaterialBounds, sheet.frame.bounds)
            assertTrue(artwork.sharing)
            assertEquals(miniArtwork, artwork.startFrame)
            assertFalse(frames.contains(PlayerSheetStatus.COLLAPSED))

            ready.complete(Unit)
            awaitSettled(sheet)
            assertEquals(PlayerSheetStatus.COLLAPSED, frames.last())
            assertEquals(1, frames.count { it == PlayerSheetStatus.COLLAPSED })
        }
    }

    @Test fun expandedGeometryTracksTheLatestSlotAndSheetTravelIndependently() = runBlocking(TestFrameClock()) {
        val state = PlayerSheetState(this, geometry, initiallyExpanded = true)
        val slot = Rect(89f, 740f, 380f, 796f)
        state.updateGeometry(StandalonePlayerChromeGeometry(geometry.hostBounds, slot, 732f, 24f))
        assertEquals(24f, state.sheetTopPx, 0f)
        state.collapse()
        awaitSettled(state)
        assertEquals(732f, state.sheetTopPx, 0f)
        assertEquals(slot, state.frame.bounds)
    }

    @Test fun closingDragKeepsFullSizeAndReleasesAtFinger() = runBlocking(TestFrameClock()) {
        val state = PlayerSheetState(this, geometry, initiallyExpanded = true)
        state.beginDrag()
        state.dragBy(320f)
        assertEquals(.5f, state.p, 0f)
        assertEquals(340f, state.sheetTopPx, 0f)
        assertEquals(1f, state.morphProgress, 0f)
        val start = state.frame
        assertEquals(geometry.hostBounds.size, start.bounds.size)
        assertEquals(state.sheetTopPx, start.bounds.top, 0f)
        state.endDrag(1400f)
        assertEquals(start, state.frame)
        assertEquals(PlayerSheetStatus.SETTLING, state.status)
        awaitSettled(state)
        assertEquals(PlayerSheetStatus.COLLAPSED, state.status)
        assertEquals(geometry.miniMaterialBounds, state.frame.bounds)
        assertEquals(660f, state.sheetTopPx, 0f)
    }

    @Test fun releaseTopIsIndependentOfSizeAndMayOvershoot() {
        val start = playerClosingDragFrame(geometry.hostBounds, .5f, 640f)
        val target = geometry.miniMaterialBounds
        val release = playerReleaseFrame(start, target, false, .25f, target.top + 2f)
        assertEquals(.25f, release.morphProgress, 0f)
        assertEquals(692f, release.bounds.top, 0f)
        assertEquals(239f, release.bounds.height, 0f)
        val returning = playerReleaseFrame(start, geometry.hostBounds, true, .3f, 130f)
        assertEquals(1f, returning.morphProgress, 0f)
        assertEquals(start.bounds.size, returning.bounds.size)
    }

    @Test fun reversalAndPredictiveCancelRestoreTheOpenSheet() = runBlocking(TestFrameClock()) {
        val state = PlayerSheetState(this, geometry)
        state.beginDrag()
        state.dragBy(-320f)
        assertEquals(.5f, state.morphProgress, 0f)
        state.endDrag(-600f)
        awaitSettled(state)
        state.startPredictiveBack()
        state.updatePredictiveBack(.75f)
        assertEquals(.25f, state.p, 0f)
        assertEquals(1f, state.morphProgress, 0f)
        state.cancelPredictiveBack()
        awaitSettled(state)
        assertEquals(PlayerSheetStatus.EXPANDED, state.status)
        state.startPredictiveBack()
        state.updatePredictiveBack(.4f)
        state.commitPredictiveBack()
        yield()
        val interrupted = state.frame
        state.expand()
        assertEquals(interrupted, state.frame)
        awaitSettled(state)
        assertEquals(geometry.hostBounds, state.frame.bounds)
    }

    @Test fun unusableAnchorsAndMissingTouchRegionHideTheMini() = runBlocking {
        val state = PlayerSheetState(this, geometry.copy(collapsedSheetTop = 20f))
        assertEquals(PlayerSheetStatus.HIDDEN, state.status)
        state.updateGeometry(geometry.copy(miniTouchBounds = Rect.Zero))
        assertEquals(PlayerSheetStatus.HIDDEN, state.status)
        state.updateGeometry(geometry.copy(miniVisible = false))
        assertEquals(PlayerSheetStatus.HIDDEN, state.status)
        state.updateGeometry(geometry)
        assertEquals(PlayerSheetStatus.COLLAPSED, state.status)
    }

    @Test fun layoutChangeRetargetsReleaseWithoutEndingAtThePositionEndpoint() = runBlocking(TestFrameClock()) {
        val state = PlayerSheetState(this, geometry, initiallyExpanded = true)
        state.beginDrag()
        state.dragBy(640f)
        state.endDrag(0f)
        assertEquals(0f, state.p, 0f)
        assertEquals(1f, state.morphProgress, 0f)
        repeat(5) { yield() }
        assertEquals(PlayerSheetStatus.SETTLING, state.status)
        val before = state.frame
        val resized = geometry.copy(
            collapsedSheetTop = 620f,
            miniMaterialBounds = Rect(36f, 650f, 384f, 702f),
        )
        state.updateGeometry(resized)
        assertEquals(before, state.frame)
        awaitSettled(state)
        assertEquals(620f, state.sheetTopPx, 0f)
        assertEquals(resized.miniMaterialBounds, state.frame.bounds)
    }

    @Test fun predictiveBackKeepsItsRigidFrameOnRotationAndCancelsToTheNewAnchor() = runBlocking(TestFrameClock()) {
        val state = PlayerSheetState(this, geometry, initiallyExpanded = true)
        state.startPredictiveBack()
        state.updatePredictiveBack(.4f)
        val rotated = geometry.copy(
            hostBounds = Rect(0f, 0f, 800f, 400f),
            collapsedMiniBounds = Rect(190f, 330f, 610f, 385f),
            miniContentBounds = Rect(200f, 335f, 600f, 380f),
            miniMaterialBounds = Rect(190f, 330f, 610f, 385f),
            miniTouchBounds = Rect(190f, 330f, 610f, 385f),
            collapsedSheetTop = 320f,
            expandedSheetTop = 10f,
        )
        state.updateGeometry(rotated)
        val expected = playerClosingDragFrame(rotated.hostBounds, state.p, 310f)
        assertEquals(expected, state.frame)
        state.cancelPredictiveBack()
        awaitSettled(state)
        assertEquals(PlayerSheetStatus.EXPANDED, state.status)
        assertEquals(rotated.expandedSheetTop, state.sheetTopPx, 0f)
        assertEquals(rotated.hostBounds, state.frame.bounds)
    }

    @Test fun flingUsesExpansionAxisAndResolvesZeroVelocityByLastMovement() {
        assertEquals(-2f, playerFlingVelocity(1280f, 640f), 0f)
        assertTrue(playerDragOpens(-1f, 8f, false))
        assertFalse(playerDragOpens(1f, -8f, true))
        assertTrue(playerDragOpens(0f, -2f, false))
        assertFalse(playerDragOpens(0f, 2f, true))
        assertTrue(playerDragOpens(0f, 0f, true))
    }

    @Test fun handoffWindowsUseMorphProgress() {
        assertEquals(0f, playerContentAlpha(.3f), 0f)
        assertEquals(1f, playerContentAlpha(.9f), 0f)
        assertEquals(0f, playerMiniContentAlpha(.8f), 0f)
        assertTrue(playerBackgroundAlpha(.9f) < 1f)
        assertEquals(1f, playerBackgroundAlpha(.99f), 0f)
    }

    @Test fun horizontalVelocityWinsOverDistanceAtThreshold() {
        assertEquals(0, miniPlayerSwipeDirection(49f, 100, 499f))
        assertEquals(-1, miniPlayerSwipeDirection(50f, 100, 0f))
        assertEquals(1, miniPlayerSwipeDirection(70f, 100, -500f))
        assertEquals(-1, miniPlayerSwipeDirection(-5f, 100, 500f))
        assertEquals(0, miniPlayerSwipeDirection(5f, 0, 700f))
    }

    @Test fun tabletExpandCollapseAndReleaseSettlePromptlyWithoutAbruptCutoff() = runBlocking(TestFrameClock()) {
        val travel = 1440f
        val chrome = StandalonePlayerChromeGeometry(
            hostBounds = Rect(0f, 0f, 2560f, 1600f),
            collapsedMiniBounds = Rect(680f, 1436f, 1880f, 1564f),
            collapsedSheetTop = travel,
            expandedSheetTop = 0f,
        )
        val samples = mutableListOf<Float>()
        val sheet = PlayerSheetState(this, chrome, onFrame = { p, _ -> samples += p })

        sheet.expand()
        awaitSettled(sheet)
        assertEquals(PlayerSheetStatus.EXPANDED, sheet.status)
        val expandFrames = samples.size
        val expandLastGapPx = (1f - samples[samples.lastIndex - 1]) * travel
        assertTrue("expand took $expandFrames frames (lastGap=${expandLastGapPx}px)", expandFrames in 25..42)
        assertTrue("expand lastGap=${expandLastGapPx}px", expandLastGapPx <= 1.5f)

        samples.clear()
        sheet.collapse()
        awaitSettled(sheet)
        assertEquals(PlayerSheetStatus.COLLAPSED, sheet.status)
        val collapseFrames = samples.size
        val collapseLastGapPx = samples[samples.lastIndex - 1] * travel
        assertTrue("collapse took $collapseFrames frames (lastGap=${collapseLastGapPx}px)", collapseFrames in 25..42)
        assertTrue("collapse lastGap=${collapseLastGapPx}px", collapseLastGapPx <= 1.5f)

        samples.clear()
        sheet.reset(true)
        sheet.beginDrag()
        sheet.dragBy(480f)
        sheet.endDrag(1200f)
        awaitSettled(sheet)
        assertEquals(PlayerSheetStatus.COLLAPSED, sheet.status)
        assertTrue("release took ${samples.size} frames", samples.size <= 46)
    }
}
