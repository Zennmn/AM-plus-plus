package dev.amenhancer.module.hook

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.IntOffset
import androidx.core.view.WindowInsetsCompat
import dev.amenhancer.module.automix.AutoMixProgressMorph.Phase
import dev.amenhancer.module.automix.AutoMixProgressMorph.Stamp
import dev.amenhancer.module.host.GlassFirstFrame
import dev.amenhancer.player.PlayerLayout
import dev.amenhancer.player.contract.LyricsAvailability
import dev.amenhancer.player.contract.PlayerArtworkState
import dev.amenhancer.player.contract.PlayerDetail
import dev.amenhancer.player.contract.PlayerInsets
import dev.amenhancer.player.contract.PlayerOverlay
import dev.amenhancer.player.contract.PlayerPageState
import dev.amenhancer.player.contract.PlayerSheetStatus
import dev.amenhancer.player.contract.StandalonePlayerChromeGeometry
import dev.amenhancer.player.contract.StandalonePlayerState
import dev.amenhancer.player.sheet.PlayerSheetState
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class StandalonePlayerSessionTest {
    @Test fun tabletGlassSkipsOnlyHiddenCleanFramesAndResumesAtTheFirstClosingFrame() {
        fun skip(progress: Float? = 1f, moving: Boolean = false, sampling: Boolean = false,
            dirty: Boolean = false, navHidden: Boolean = true, miniHidden: Boolean = true) =
            tabletGlassAtRest(progress, moving, sampling, dirty, navHidden, miniHidden)
        assertTrue(skip())
        assertFalse(skip(moving = true))
        assertFalse(skip(.999f))
        assertFalse(skip(sampling = true))
        assertFalse(skip(dirty = true))
        assertFalse(skip(navHidden = false))
        assertFalse(skip(miniHidden = false))
        assertFalse(skip(null))
        assertFalse(skip(0f))
    }

    @Test fun preDrawOnlyResyncsAnOwnedExpandedEndpointAfterNativeLayout() {
        for (endpoints in listOf(IntOffset(1460, 32), IntOffset(768, 0), IntOffset(298, 18))) {
            val syncedTop = endpoints.y
            val expanded = PlayerSheetStatus.EXPANDED
            assertFalse(playerMotionNeedsResync(expanded, syncedTop, syncedTop, endpoints, endpoints))
            assertTrue(playerMotionNeedsResync(expanded, null, syncedTop))
            assertTrue(playerMotionNeedsResync(expanded, syncedTop, syncedTop + 20))
            assertTrue(playerMotionNeedsResync(expanded, syncedTop, syncedTop, endpoints, endpoints.copy(x = endpoints.x - 10)))
            assertTrue(playerMotionNeedsResync(expanded, syncedTop, syncedTop, endpoints, endpoints.copy(y = endpoints.y + 8)))
            for (status in PlayerSheetStatus.entries - expanded) {
                assertFalse(playerMotionNeedsResync(status, syncedTop, endpoints.x, endpoints, IntOffset(1840, 20)))
            }
        }
    }

    @Test fun takeOverResetsGlassBetweenThePressedSnapshotAndTheReturnMeasurement() {
        val takeOver = File("src/main/java/dev/amenhancer/module/hook/StandalonePlayerSession.kt").readText()
            .substringAfter("private fun takeOver(").substringBefore("private fun showPlayer(")
        val pressed = takeOver.indexOf("val pressed = sheet.geometry")
        val reset = takeOver.indexOf("syncGlass(true)")
        val measure = takeOver.indexOf("updateGeometry(snapshot, returning = true)")
        assertTrue(pressed >= 0 && pressed < reset && reset < measure)
        assertTrue(measure < takeOver.indexOf("sheet.releaseMiniPress(pressed)"))
    }

    @Test fun expandedOwnerKeepsUsableAnchorsUntilTheNextValidLayout() = runBlocking {
        val host = Rect(0f, 0f, 400f, 800f)
        val initial = StandalonePlayerChromeGeometry(host, Rect(16f, 640f, 384f, 683f), 640f, 32f)
        val sheet = PlayerSheetState(this, initial, initiallyExpanded = true)
        var releases = 0
        val ownership = PlayerOwnership { releases++ }
        fun applyFrame(frame: StandalonePlayerChromeGeometry, returning: Boolean = false) =
            ownership.applyGeometry(sheet, frame, returning, qualityDetailsOpen = false) {}
        val missing = StandalonePlayerChromeGeometry(host, Rect.Zero, 640f, 32f)
        assertTrue(ownership.acquire(sheet.status) {})
        for (frame in listOf(missing, initial.copy(miniContentBounds = Rect(0f, 780f, 400f, 830f)),
                initial.copy(collapsedSheetTop = initial.expandedSheetTop))) {
            assertFalse(applyFrame(frame))
            assertTrue(ownership.owned)
            assertEquals(PlayerSheetStatus.EXPANDED, sheet.status)
            assertSame(initial, sheet.geometry)
        }
        val moved = initial.copy(collapsedSheetTop = 612f)
        assertTrue(applyFrame(moved))
        assertEquals(612f, sheet.geometry.collapsedSheetTop, 0f)
        assertEquals(0, releases)

        assertTrue(applyFrame(missing, returning = true))
        assertFalse(ownership.owned)
        assertEquals(1, releases)
        applyFrame(initial)
        assertTrue(ownership.acquire(sheet.status) {})
        assertTrue(applyFrame(missing.copy(hostBounds = Rect(0f, 0f, 800f, 400f))))
        assertEquals(PlayerSheetStatus.HIDDEN, sheet.status)
        assertFalse(ownership.owned)
        assertEquals(2, releases)
    }

    @Test fun mixUsesDeckQueueIdsAndKeepsTheOutgoingTrackAcrossPromotion() {
        val lead = PlaybackTrack(11, "same", "A", "one", false, false, "coverA", explicit = true)
        val follow = PlaybackTrack(33, "same", "B", "two", false, true, "coverB")
        val queue = PlaybackQueue(0, 3, 11, listOf(lead.copy(queueId = 22), follow), true, false, current = lead)
        val sample = AutoMixVisualSample(Stamp(7, Phase.Active, 100), leadId = 11, followId = 33)
        val pair = checkNotNull(queue.playerQueue(1).resolveMix(sample, null))
        assertEquals("B", pair.incoming?.title)
        assertEquals("two", pair.incoming?.artist)
        assertEquals(false, pair.incoming?.explicit)
        assertEquals("coverB", pair.incoming?.artwork?.artworkKey)
        val promoted = queue.copy(currentId = 33, tracks = emptyList(), current = follow).playerQueue(2)
        val handoff = sample.copy(stamp = Stamp(7, Phase.HandedOff, 150), handoffMs = 150)
        val next = checkNotNull(promoted.resolveMix(handoff, pair))
        assertSame(pair, next)
        assertEquals("A", next.outgoing?.title)
        assertEquals(true, next.outgoing?.explicit)
        assertEquals(150L, next.sample.handoffMs)
        val refreshed = queue.copy(currentId = 33, tracks = emptyList(), current = follow,
            history = listOf(lead.copy(title = "Localized A"))).playerQueue(3)
        assertEquals("Localized A", refreshed.resolveMix(handoff, next)?.outgoing?.title)
        assertNull(promoted.resolveMix(sample.copy(stamp = Stamp(7, Phase.Abort, 200)), next))
        assertNull(promoted.copy(currentQueueId = 22).resolveMix(handoff, next))
        assertNull(queue.copy(tracks = emptyList()).playerQueue(3).resolveMix(sample, null)?.incoming)
    }

    @Test fun editorialSourceWaitsForBothPromotionAndHandoffEvenWithTheSameMediaId() {
        val lead = PlayerArtworkState(11, "same", editorialArtwork = PlaybackEditorialArtwork("lead.m3u8", null))
        val follow = lead.copy(queueId = 33, editorialArtwork = PlaybackEditorialArtwork("follow.m3u8", null))
        val queue = PlaybackQueue(0, 2, 11, emptyList(), false, false).playerQueue(1)
        val promoted = queue.copy(currentQueueId = 33)
        val active = AutoMixVisualSample(Stamp(7, Phase.Active, 100), leadId = 11, followId = 33)
        val handoff = active.copy(stamp = Stamp(7, Phase.HandedOff, 150), handoffMs = 150)
        val live = StandalonePlayerState(queue = queue, artwork = lead, autoMix = queue.resolveMix(active, null))

        assertSame(lead, live.editorialPlaybackArtwork)
        val earlyQueue = live.copy(queue = promoted, artwork = follow,
            autoMix = promoted.resolveMix(active, live.autoMix, lead))
        assertTrue(earlyQueue.awaitingArtworkHandoff)
        assertSame(lead, earlyQueue.editorialPlaybackArtwork)
        val refreshed = earlyQueue.copy(autoMix = promoted.resolveMix(active, earlyQueue.autoMix, follow))
        assertSame(lead, refreshed.editorialPlaybackArtwork)
        assertSame(follow, earlyQueue.copy(autoMix = null).editorialPlaybackArtwork)
        val handedOff = earlyQueue.copy(autoMix = promoted.resolveMix(handoff, earlyQueue.autoMix, follow))
        assertFalse(handedOff.awaitingArtworkHandoff)
        assertNull(handedOff.autoMix?.leadArtwork)
        assertSame(follow, handedOff.editorialPlaybackArtwork)

        val late = follow.copy(editorialArtwork = null, pending = true)
        val promotedWithoutImage = handedOff.copy(artwork = late)
        assertSame(late, promotedWithoutImage.editorialPlaybackArtwork)
        assertNull(promotedWithoutImage.editorialPlaybackArtwork?.editorialArtwork)
        assertSame(follow, promotedWithoutImage.copy(artwork = follow).editorialPlaybackArtwork)

        val earlyMarker = live.copy(autoMix = queue.resolveMix(handoff, null, lead))
        assertSame(lead, earlyMarker.editorialPlaybackArtwork)
        assertNull(earlyMarker.copy(queue = promoted).editorialPlaybackArtwork)
        assertSame(follow, earlyMarker.copy(queue = promoted, artwork = follow).editorialPlaybackArtwork)
    }

    @Test fun handoffWaitsForThisCompositionWithOrWithoutNativeMiniRecording() {
        var recording: Int? = null
        val ownership = PlayerOwnership { recording = null }
        val shown = mutableListOf<Int?>()
        ownership.acquire(PlayerSheetStatus.COLLAPSED) {}
        val first = checkNotNull(ownership.handoff)
        assertFalse(first.allowDraw(0, true))
        ownership.onComposed(first) { shown += recording }
        assertTrue(first.allowDraw(16, true))
        ownership.clear()
        ownership.acquire(PlayerSheetStatus.COLLAPSED) { recording = 42 }
        ownership.onComposed(first) { fail("stale handoff") }
        val second = checkNotNull(ownership.handoff)
        assertFalse(second.allowDraw(32, true))
        ownership.onComposed(second) { shown += recording }
        ownership.onComposed(second) { fail("duplicate handoff") }
        assertTrue(second.allowDraw(48, true))
        assertEquals(listOf(null, 42), shown)
        ownership.clear()
        ownership.acquire(PlayerSheetStatus.EXPANDED) {}
        val cancelled = checkNotNull(ownership.handoff)
        ownership.clear()
        ownership.onComposed(cancelled) { fail("released handoff") }
        assertNull(ownership.handoff)
    }

    @Test fun expandedViewRebuildGatesFromPreparationUntilTheNewOwnerIsShown() {
        val ownership = PlayerOwnership {}
        val frame = GlassFirstFrame()
        assertFalse(frame.allowDraw(0, true))
        assertFalse(ownership.acquire(PlayerSheetStatus.HIDDEN, frame) { fail("view is unmeasured") })
        assertFalse(frame.allowDraw(16, true))
        assertTrue(ownership.acquire(PlayerSheetStatus.EXPANDED, frame) {})
        assertSame(frame, ownership.handoff)
        assertFalse(frame.allowDraw(32, true))
        ownership.clear()
        assertFalse(frame.allowDraw(48, true))
        assertTrue(ownership.acquire(PlayerSheetStatus.EXPANDED, frame) {})
        var shown = false
        ownership.onComposed(frame) {
            assertTrue(frame.pending)
            shown = true
        }
        assertTrue(shown)
        assertTrue(frame.allowDraw(64, true))
    }

    @Test fun restorationTimeoutBeforeOwnershipAllowsDrawAndKeepsThePlayerAvailable() {
        val ownership = PlayerOwnership { fail("no native lease to release") }
        val frame = GlassFirstFrame()
        val onFailure: (Throwable) -> Unit = { fail("unexpected fallback: $it") }
        var discarded = false
        val discard = { discarded = true }
        assertFalse(frame.allowDraw(100, true))
        assertFalse(ownership.allowFirstDraw(frame, 849, true, discard, onFailure))
        assertFalse(discarded)
        assertTrue(ownership.allowFirstDraw(frame, 850, true, discard, onFailure))
        assertTrue(discarded)
        assertFalse(frame.pending)
        assertFalse(ownership.owned)

        assertTrue(ownership.acquire(PlayerSheetStatus.EXPANDED) {})
        assertNotSame(frame, ownership.handoff)
    }

    @Test fun restorationTimeoutAfterOwnershipFallsBackAtTheOriginalDeadline() {
        val ownership = PlayerOwnership {}
        val frame = GlassFirstFrame()
        val discard = { fail("the native leases have already been claimed") }
        val failures = mutableListOf<Throwable>()
        assertFalse(frame.allowDraw(100, true))
        ownership.acquire(PlayerSheetStatus.EXPANDED, frame) {}
        assertFalse(ownership.allowFirstDraw(frame, 849, true, discard) { failures += it })
        assertTrue(failures.isEmpty())
        assertTrue(ownership.allowFirstDraw(frame, 850, true, discard) { failures += it })
        assertTrue(failures.single() is IllegalStateException)
        ownership.onComposed(frame) { fail("timed out handoff") }
    }

    @Test fun restoredPageKeepsDetailAndControlsForTheSamePlaybackOnly() {
        val queue = PlaybackQueue(0, 1, 11, emptyList(), false, false)
        val snapshot = PlaybackSnapshot(queue, title = "Track", artist = "", album = "", mediaId = "a",
            playing = false, buffering = false, shuffle = null, repeat = null, favorite = null, more = false,
            canToggle = true, canSeek = true, previous = false, next = false, variant = null, bitDepth = null,
            sampleRate = null, codec = null, hiResAvailable = false, artworkKey = null, generation = 0,
            bitmap = null, color = null, lyrics = PlaybackLyrics.Pending, serviceGeneration = 2)
        val page = PlayerPageState(detail = PlayerDetail.Queue, detailVisible = true,
            controlsVisible = false, overlay = PlayerOverlay.More, tabletDetailOpen = true)
        val saved = ExpandedPlayerState(1, 2, 11, "a", page)
        assertTrue(saved.canRestore(2))
        assertTrue(saved.canRestore(2, snapshot = snapshot))
        assertEquals(page.copy(lyrics = LyricsAvailability.Available, overlay = null),
            saved.restorePage(LyricsAvailability.Available))

        val nativeVideo = snapshot.copy(isVideo = true)
        assertTrue(saved.canRestore(2, snapshot = nativeVideo, supportsMusicVideo = true))
        assertFalse(saved.canRestore(2, snapshot = snapshot.copy(mediaId = "b")))
        assertFalse(saved.canRestore(2, snapshot = snapshot.copy(queue = queue.copy(currentId = 12))))
        assertFalse(saved.canRestore(3, snapshot = snapshot.copy(serviceGeneration = 3)))
        assertFalse(saved.canRestore(2, snapshot = snapshot.copy(serviceGeneration = 1)))

        val released = listOf(
            saved.canRestore(2, collapsed = true),
            saved.canRestore(2, snapshot = nativeVideo),
            saved.canRestore(2, snapshot = snapshot.copy(queue = queue.copy(currentId = null))),
            saved.canRestore(null),
        )
        released.forEach { eligible ->
            val frame = GlassFirstFrame()
            assertFalse(frame.allowDraw(0, true))
            assertFalse(eligible)
            assertTrue(frame.allowDraw(16, enabled = eligible))
        }
    }

    @Test fun standaloneNavigationTracksSheetProgressInBothDirections() = runBlocking {
        val geometry = StandalonePlayerChromeGeometry(Rect(0f, 0f, 400f, 900f),
            Rect(16f, 740f, 384f, 792f), 800f, 0f)
        val offsets = mutableListOf<Float>()
        val sheet = PlayerSheetState(this, geometry, onFrame = { p, _ ->
            offsets += standaloneNavigationExit(p, 100)
        })
        sheet.beginDrag()
        listOf(-8f, -32f, -360f, -400f, 400f, 360f, 32f, 8f).forEach(sheet::dragBy)
        assertArrayEquals(floatArrayOf(0f, 1f, 5f, 50f, 100f, 50f, 5f, 1f, 0f), offsets.toFloatArray(), .001f)
    }

    @Test fun nativeMiniRemainsOwnerUntilRequestedAndResumesAfterRelease() {
        val events = mutableListOf<String>()
        val ownership = PlayerOwnership { events += "release" }
        assertFalse(ownership.owned)
        assertFalse(ownership.acquire(PlayerSheetStatus.HIDDEN) { fail() })
        assertTrue(ownership.acquire(PlayerSheetStatus.COLLAPSED) { events += "acquire" })
        assertTrue(ownership.acquire(PlayerSheetStatus.DRAGGING) { fail() })
        ownership.clear()
        ownership.clear()
        assertFalse(ownership.owned)
        assertTrue(ownership.acquire(PlayerSheetStatus.EXPANDED) { events += "restored" })
        assertEquals(listOf("acquire", "release", "restored"), events)
    }

    @Test fun failedTakeoverReleasesOwnershipBeforeTheOriginalRequestCanProceed() {
        val events = mutableListOf<String>()
        val ownership = PlayerOwnership { events += "release" }
        val error = IllegalStateException("native coordinator failed")
        val frame = GlassFirstFrame()
        assertFalse(ownership.acquire(PlayerSheetStatus.HIDDEN) { fail() })
        assertTrue(events.isEmpty())
        assertFalse(frame.allowDraw(0, true))
        assertSame(error, runCatching {
            ownership.acquire(PlayerSheetStatus.EXPANDED, frame) { events += "takeover"; throw error }
        }.exceptionOrNull())
        assertEquals(listOf("takeover", "release"), events)
        assertFalse(ownership.owned)
        assertTrue(frame.allowDraw(16, true))
        ownership.clear()
        assertEquals(2, events.size)
    }

    @Test fun theStatusBarHidesAfterExpansionAndShowsAfterCollapse() {
        var visible = true
        var behavior = 1
        val changes = mutableListOf<String>()
        val statusBar = PlayerStatusBar({ visible }, { behavior }, { behavior = it }, { types, show ->
            assertEquals(WindowInsetsCompat.Type.statusBars(), types)
            changes += if (show) "show" else "hide"
        }, freezeInsets = { types, restore ->
            assertEquals(WindowInsetsCompat.Type.statusBars(), types)
            changes += "freeze"
            AutoCloseable {
                changes += "restore"
                restore(types)
            }
        })
        fun update(status: PlayerSheetStatus, shown: Boolean = true) =
            statusBar.update(true, PlayerLayout.Tablet, status, shown, fullScreen = false)

        update(PlayerSheetStatus.COLLAPSED)
        update(PlayerSheetStatus.SETTLING, shown = false)
        update(PlayerSheetStatus.DRAGGING)
        update(PlayerSheetStatus.SETTLING)
        assertTrue(changes.isEmpty())
        update(PlayerSheetStatus.EXPANDED)
        visible = false // The hidden insets arrive after the request.
        update(PlayerSheetStatus.DRAGGING)
        update(PlayerSheetStatus.SETTLING)
        assertEquals(listOf("freeze", "hide"), changes)
        assertEquals(2, behavior)

        update(PlayerSheetStatus.COLLAPSED)
        assertEquals(listOf("freeze", "hide", "restore", "show"), changes)
        assertEquals(1, behavior)
        assertFalse(visible) // The sheet has handed back before the window reports the show.
    }

    @Test fun immediateReopeningStillWaitsForTheExpandedEndpoint() {
        var visible = true
        var behavior = 1
        var pendingRestore: (() -> Unit)? = null
        val requests = mutableListOf<Boolean>()
        val statusBar = PlayerStatusBar({ visible }, { behavior }, { behavior = it }, { _, show -> requests += show },
            freezeInsets = { types, restore ->
                if (types != 0) pendingRestore = { restore(types) }
                val original = checkNotNull(pendingRestore)
                AutoCloseable(original)
            })
        fun frame(status: PlayerSheetStatus) = statusBar.update(true, PlayerLayout.Tablet, status, true, false)

        frame(PlayerSheetStatus.EXPANDED)
        visible = false
        frame(PlayerSheetStatus.COLLAPSED)
        frame(PlayerSheetStatus.SETTLING)
        assertEquals(listOf(false, true), requests)
        frame(PlayerSheetStatus.EXPANDED)
        statusBar.close()
        assertEquals(listOf(false, true, false, true), requests)
        assertEquals(1, behavior)
    }

    @Test fun thePlayerLeavesTheStatusBarVisibleIfTheHostInsetsCannotBeFrozen() {
        val statusBar = PlayerStatusBar({ true }, { 1 },
            { fail("behavior changed") }, { _, _ -> fail("visibility changed") }, freezeInsets = { _, _ -> null })
        statusBar.update(true, PlayerLayout.Tablet, PlayerSheetStatus.EXPANDED, true, false)
    }

    @Test fun exitingTheVisibleTabletPlayerRestoresTheOriginalStatusBarAndBehavior() {
        var visible = true
        var behavior = 1
        var releases = 0
        val statusBar = PlayerStatusBar({ visible }, { behavior }, { behavior = it }, { _, show -> visible = show },
            freezeInsets = { types, restore ->
                if (types == 0) null else AutoCloseable {
                    releases++
                    restore(types)
                }
            })
        fun update(
            enabled: Boolean = true,
            layout: PlayerLayout? = PlayerLayout.Tablet,
            status: PlayerSheetStatus = PlayerSheetStatus.EXPANDED,
            shown: Boolean = true,
            fullScreen: Boolean = false,
        ) = statusBar.update(enabled, layout, status, shown, fullScreen)

        update(enabled = false)
        assertTrue(visible)
        update()
        assertFalse(visible)
        assertEquals(2, behavior)
        update(status = PlayerSheetStatus.COLLAPSED)
        assertTrue(visible)
        assertEquals(1, behavior)
        update()
        update(layout = PlayerLayout.Portrait)
        assertTrue(visible)
        update()
        update(layout = null)
        assertTrue(visible)
        update()
        update(fullScreen = true)
        assertTrue(visible)
        update()
        update(enabled = false)
        assertTrue(visible)
        update()
        update(shown = false)
        assertTrue(visible)
        update()
        update(status = PlayerSheetStatus.HIDDEN)
        assertTrue(visible)
        update()
        statusBar.close()
        statusBar.close()
        assertTrue(visible)
        assertEquals(1, behavior)

        visible = false
        update()
        statusBar.close()
        assertFalse(visible)
        assertEquals(1, behavior)
        assertEquals(8, releases)
    }

    @Test fun phoneLandscapeHidesBothBarsIndependentlyOfTabletSettingsAndRestoresOnlyVisibleOnes() {
        val status = WindowInsetsCompat.Type.statusBars()
        val nav = WindowInsetsCompat.Type.navigationBars()
        val both = status or nav
        for (initial in listOf(both, status, nav, 0)) {
            var visible = initial
            var behavior = 1
            val bars = PlayerStatusBar({ visible and it != 0 }, { behavior }, { behavior = it }, { types, show ->
                visible = if (show) visible or types else visible and types.inv()
            })
            fun frame(layout: PlayerLayout = PlayerLayout.Narrow, state: PlayerSheetStatus = PlayerSheetStatus.EXPANDED,
                      fullScreen: Boolean = false, enabled: Boolean = false) =
                bars.update(enabled, layout, state, shown = true, fullScreen)

            frame(state = PlayerSheetStatus.SETTLING)
            assertEquals(initial, visible)
            frame()
            frame(state = PlayerSheetStatus.DRAGGING)
            assertEquals(0, visible)
            assertEquals(2, behavior)
            frame(state = PlayerSheetStatus.COLLAPSED)
            assertEquals(initial, visible)
            frame()
            frame(fullScreen = true)
            assertEquals(initial, visible)
            frame()
            frame(PlayerLayout.Tablet, enabled = true)
            assertEquals(initial and nav, visible)
            frame()
            assertEquals(0, visible)
            frame(PlayerLayout.Portrait)
            assertEquals(initial, visible)
            assertEquals(1, behavior)
        }
    }

    @Test fun failedTakeoverRestoresTheStatusBarBeforeRelinquishingTheSession() {
        val changes = mutableListOf<Boolean>()
        var visible = true
        var behavior = 1
        val statusBar = PlayerStatusBar({ visible }, { behavior }, { behavior = it }, { _, show ->
            changes += show
            visible = show
        }, freezeInsets = { types, restore -> AutoCloseable { restore(types) } })
        val ownership = PlayerOwnership { statusBar.close() }
        val failure = runCatching {
            ownership.acquire(PlayerSheetStatus.EXPANDED) {
                statusBar.update(true, PlayerLayout.Tablet, PlayerSheetStatus.EXPANDED, true, false)
                error("takeover failed")
            }
        }
        assertTrue(failure.isFailure)
        assertFalse(ownership.owned)
        assertEquals(listOf(false, true), changes)
        assertEquals(1, behavior)
    }

    @Test fun plainPhoneMiniDragHitsTheGapAndSheetEdgesOutsideTheNavMenu() {
        val mini = Rect(16f, 686f, 384f, 734f)
        val sheet = Rect(0f, 683f, 400f, 816f)
        val menu = Rect(24f, 742f, 376f, 804f)

        fun hit(x: Float, y: Float): Boolean {
            val touch = Offset(x, y)
            return miniDragHit(touch, mini, sheet) { menu.contains(touch) }
        }

        assertTrue(hit(200f, 710f)) // Mini
        assertTrue(hit(200f, 738f)) // Gap below Mini
        assertTrue(hit(0f, 683f)) // Sheet edge outside Mini
        assertTrue(hit(23f, 770f)) // Native navigation padding
        assertFalse(hit(24f, 770f)) // First pixel of the menu
        assertFalse(hit(200f, 682f)) // Scrolling page above the sheet
        assertFalse(hit(400f, 715f))
        assertFalse(hit(200f, 816f))
    }

    @Test fun glassPhoneMiniDragLeavesTheExpandedStripAndCompactControlsToNavigation() {
        val expandedMini = Rect(16f, 706f, 384f, 754f)
        val expandedSheet = Rect(0f, 703f, 400f, 824f)
        val expandedNavigation = Rect(16f, 762f, 384f, 814f)
        val gap = Offset(200f, 758f)
        val tab = Offset(200f, 780f)
        assertTrue(miniDragHit(gap, expandedMini, expandedSheet) { expandedNavigation.contains(gap) })
        assertFalse(miniDragHit(tab, expandedMini, expandedSheet) { expandedNavigation.contains(tab) })

        val compactMini = Rect(138f, 766f, 300f, 814f)
        val compactSheet = Rect(0f, 763f, 400f, 824f)
        val compactTabs = Rect(16f, 766f, 126f, 814f)
        val detachedSearch = Rect(324f, 766f, 384f, 814f)
        fun hitCompact(x: Float): Boolean {
            val touch = Offset(x, 780f)
            return miniDragHit(touch, compactMini, compactSheet) {
                compactTabs.contains(touch) || detachedSearch.contains(touch)
            }
        }
        assertTrue(hitCompact(130f))
        assertTrue(hitCompact(312f))
        assertFalse(hitCompact(112f))
        assertFalse(hitCompact(350f))
    }

    @Test fun phoneDragUsesNativeVerticalSlopForDiagonalSwipesAndPassesDownwardMotion() {
        assertNull(miniDragIntent(0f, 0f, 8, phone = true))
        assertNull(miniDragIntent(20f, -8f, 8, phone = true))
        assertNull(miniDragIntent(0f, 12f, 8, phone = true))
        assertEquals(true, miniDragIntent(20f, -9f, 8, phone = true))
    }

    @Test fun tabletDragKeepsItsMiniHitAndVerticalUpwardIntent() {
        val mini = Rect(40f, 710f, 360f, 760f)
        assertTrue(miniDragHit(Offset(200f, 740f), mini, phoneSheet = null) { true })
        assertFalse(miniDragHit(Offset(200f, 766f), mini, phoneSheet = null) { false })
        assertNull(miniDragIntent(0f, -8f, 8, phone = false))
        assertEquals(false, miniDragIntent(12f, -10f, 8, phone = false))
        assertEquals(false, miniDragIntent(2f, 10f, 8, phone = false))
        assertEquals(true, miniDragIntent(2f, -10f, 8, phone = false))
    }

    @Test fun queueOnlyLoadsWhenRowAsksAndUriPreservesSnapshotEquality() = runBlocking {
        val item = PlaybackTrack(1, "id", "song", "artist", true, false, "art")
        val queue = PlaybackQueue(0, 2, 2, listOf(item), true, false)
        assertEquals(queue, queue.copy(tracks = listOf(item.copy())))
        val requests = mutableListOf<String>()
        val ui = queue.playerQueue(2) { requests += it; null }
        assertTrue(requests.isEmpty())
        assertNull(ui.queued.single().artwork!!.load!!(128))
        assertEquals(listOf("art"), requests)
    }

    @Test fun historyUsesQueueIdsAndSharesLazyArtworkWithoutAppearingInUpcoming() = runBlocking {
        val now = PlaybackTrack(7, "same", "song", "artist", false, false)
        val previous = now.copy(queueId = 2, artworkUri = "prior", explicit = true)
        val requests = mutableListOf<String>()
        val queue = PlaybackQueue(1, 2, 7, emptyList(), true, false, listOf(previous), canMove = true,
            current = now, previous = previous)
            .playerQueue(3) { requests += it; null }
        assertTrue(queue.upNext.isEmpty())
        assertEquals(7L, queue.current?.queueId)
        assertEquals(2L, queue.history.single().queueId)
        assertEquals(false, queue.current?.explicit)
        assertEquals(2L, queue.previous?.queueId)
        assertTrue(queue.history.single().explicit)
        assertTrue(queue.canMove && queue.canPlay(queue.history.single()))
        assertFalse(queue.canRemove)
        assertTrue(requests.isEmpty())
        assertNull(queue.history.single().artwork!!.load!!(128))
        assertEquals(listOf("prior"), requests)
    }

    @Test fun queueRemovalCapabilityAndServiceIdentityAreIndependentOfReordering() {
        val song = PlaybackTrack(7, "id", "song", "artist", true, false)
        val queue = PlaybackQueue(0, 2, 1, listOf(song), true, false, canRemove = true)
        val ui = queue.playerQueue(3, serviceGeneration = 8)
        assertTrue(ui.canRemove)
        assertFalse(ui.canMove)
        assertEquals(8L, ui.serviceGeneration)
        assertEquals(7L, ui.queued.single().queueId)
    }

    @Test fun glassMountAndRenderFailuresUseOnlyTheGlassReleasePath() {
        val source = File("src/main/java/dev/amenhancer/module/hook/FragmentGlassRuntime.kt").readText()
        val mount = source.substringAfter("private fun mountGlass(").substringBefore("override fun onDestroyed")
        val glassFailure = source.substringAfter("private fun glassFailed(").substringBefore("installation = try")
        val release = source.substringAfter("private fun releaseGlass(").substringBefore("fun updateGlassMaterial(")
        assertEquals(2, Regex("glassFailed[(]identity, error[)]").findAll(mount).count())
        assertFalse(mount.contains("onFailure("))
        assertTrue(glassFailure.contains("releaseGlass(identity)"))
        assertTrue(release.contains("players[identity]?.dropGlass()"))
        assertTrue(release.contains("sessions.remove(identity)?.close()"))
        assertFalse((release + glassFailure).contains("players.remove"))
        assertTrue(source.contains("FragmentChromeFactory.install(loader, build, observer, glass = false)"))
    }

    @Test fun plainMaterialKeepsExpandedSheet() = runBlocking {
        val geometry = StandalonePlayerChromeGeometry(Rect(0f, 0f, 400f, 800f),
            Rect(16f, 640f, 384f, 683f), 640f, 0f, glassEnabled = true)
        val sheet = PlayerSheetState(this, geometry, initiallyExpanded = true)
        sheet.dropGlass()
        assertEquals(geometry.copy(glassEnabled = false), sheet.geometry)
        assertEquals(PlayerSheetStatus.EXPANDED, sheet.status)
    }

    @Test fun plainMiniUsesContentAndRespectsBothNavigationAndSafeArea() {
        val host = Rect(0f, 0f, 400f, 800f)
        val safe = PlayerInsets(bottom = 32)
        assertEquals(650f, nativePlayerMini(host, 1f, 650f, 690f, safe).bottom, 0f)
        assertEquals(682f, nativePlayerMini(host, 1f, 800f, 690f, safe).bottom, 0f)
        assertEquals(760f, nativePlayerMini(host, 1f, 800f, null, safe).bottom, 0f)
        assertEquals(660f, nativePlayerMini(host, 1f, 800f, 668f, safe).bottom, 0f)
    }

    @Test fun realCornerRadiusOnlyAppliesToFullscreenFromApi31() {
        assertEquals(52f, playerCornerRadius(31, false, false) { listOf(32, 30, 52, 48)[it] }, 0f)
        assertEquals(0f, playerCornerRadius(30, false, false) { error("legacy") }, 0f)
        assertEquals(0f, playerCornerRadius(35, true, false) { error("split") }, 0f)
        assertEquals(0f, playerCornerRadius(35, false, true) { error("pip") }, 0f)
        assertEquals(0f, playerCornerRadius(34, false, false) { 0 }, 0f)
    }

    @Test fun navigationAboveRestingLayerAndBelowMovingOrExpandedLayer() {
        assertEquals(0f, playerLayerZ(PlayerSheetStatus.COLLAPSED, 8f, 0f), 0f)
        for (status in listOf(PlayerSheetStatus.DRAGGING, PlayerSheetStatus.SETTLING, PlayerSheetStatus.EXPANDED)) {
            assertTrue(playerLayerZ(status, 4f, 9f) > 9f)
        }
    }

    @Test fun repeatedSongsKeepDistinctQueueIdsAndServiceOrderWithinSections() {
        val entries = listOf(8L, 5L, 3L, 1L).map { id ->
            PlaybackTrack(id, "same", "Track", "Artist", queued = id == 3L, continuous = id == 1L)
        }
        val queue = PlaybackQueue(33, 201, 8, entries.drop(1), canSkip = true, truncated = true,
            current = entries[0], next = entries[1]).playerQueue(2)
        assertEquals(listOf(5L), queue.upNext.map { it.queueId })
        assertEquals(5L, queue.next?.queueId)
        assertEquals(3L, queue.queued.single().queueId)
        assertEquals(1L, queue.autoplay.single().queueId)
        assertEquals(8L, queue.currentQueueId)
        assertTrue(queue.canPlay(queue.queued.single()))
        assertTrue(queue.history.isEmpty())
        assertTrue(queue.isTruncated)
    }

    @Test fun videoTransitionsCoverCollapsedReleaseRetakeAndMiniReturn() {
        // The collapsed audio session can already have a warm decoder.
        assertEquals(VideoTransition.RELEASE_TO_VIDEO, videoTransition(wasVideo = false, isVideo = true, owned = false, hostExpanded = false, hasTrack = true))
        assertEquals(VideoTransition.NONE, videoTransition(wasVideo = true, isVideo = true, owned = false, hostExpanded = false, hasTrack = true))
        // Expanded standalone player switching to MV releases while keeping native sheet expanded.
        assertEquals(VideoTransition.RELEASE_TO_VIDEO, videoTransition(wasVideo = false, isVideo = true, owned = true, hostExpanded = true, hasTrack = true))
        // Expanded native MV player switching back to audio retakes ownership expanded.
        assertEquals(VideoTransition.RETAKE_EXPANDED, videoTransition(wasVideo = true, isVideo = false, owned = false, hostExpanded = true, hasTrack = true))
        // Collapsed return to mini or empty queue never forces expansion.
        assertEquals(VideoTransition.NONE, videoTransition(wasVideo = true, isVideo = false, owned = false, hostExpanded = false, hasTrack = true))
        assertEquals(VideoTransition.NONE, videoTransition(wasVideo = true, isVideo = false, owned = false, hostExpanded = true, hasTrack = false))
    }

    @Test fun musicVideoContractKeepsTheCurrentSheetAcrossTrackChanges() {
        assertEquals(VideoTransition.NONE, videoTransition(wasVideo = false, isVideo = true, owned = true,
            hostExpanded = true, hasTrack = true, supportsMusicVideo = true))
        assertEquals(VideoTransition.NONE, videoTransition(wasVideo = false, isVideo = true, owned = false,
            hostExpanded = false, hasTrack = true, supportsMusicVideo = true))
        assertEquals(VideoTransition.NONE, videoTransition(wasVideo = true, isVideo = false, owned = true,
            hostExpanded = true, hasTrack = true, supportsMusicVideo = true))
    }

    @Test fun releaseForVideoStopsEditorialPlaybackBeforeReturningTheExpandedNativeSheet() {
        val events = mutableListOf<String>()
        val ownership = PlayerOwnership({ events += "stopEditorial" }) { events += "release" }
        // An unowned player still releases any editorial warmup without moving the sheet.
        ownership.releaseForVideo { events += "keepExpanded" }
        assertFalse(ownership.owned)
        assertEquals(listOf("stopEditorial"), events)
        events.clear()
        // Release the decoder before the native player can attach again.
        assertTrue(ownership.acquire(PlayerSheetStatus.EXPANDED) { events += "acquire" })
        ownership.releaseForVideo { events += "keepExpanded" }
        assertFalse(ownership.owned)
        assertEquals(listOf("acquire", "stopEditorial", "keepExpanded", "release"), events)
        // Switching back to audio can re-acquire cleanly at EXPANDED.
        assertTrue(ownership.acquire(PlayerSheetStatus.EXPANDED) { events += "retake" })
        ownership.clear()
        assertEquals(listOf("acquire", "stopEditorial", "keepExpanded", "release", "retake", "release"), events)
    }

    @Test fun runtimeSplitsPlayerVisibilityOnStartStopFromFocusOnResumePause() {
        val source = File("src/main/java/dev/amenhancer/module/hook/FragmentGlassRuntime.kt").readText()
        val lifecycle = source.substringAfter("val lifecycle = object : Application.ActivityLifecycleCallbacks")
            .substringBefore("override fun onActivitySaveInstanceState")
        val started = lifecycle.substringAfter("override fun onActivityStarted").substringBefore("override fun onActivityResumed")
        val paused = lifecycle.substringAfter("override fun onActivityPaused").substringBefore("override fun onActivityStopped")
        val stopped = lifecycle.substringAfter("override fun onActivityStopped")
        assertTrue(started.contains("it.visible(true)"))
        assertTrue(paused.contains("it.foreground(false)"))
        assertFalse(paused.contains("it.visible(false)"))
        assertTrue(stopped.contains("it.visible(false)"))
        val player = File("src/main/java/dev/amenhancer/module/hook/StandalonePlayerSession.kt").readText()
        val visibility = player.substringAfter("fun visible(started: Boolean)").substringBefore("fun foreground(")
        val foreground = player.substringAfter("fun foreground(active: Boolean)").substringBefore("fun disable(")
        val stop = visibility.substringAfter("} else {")
        assertTrue(stop.contains("editorialPlayer.release()"))
        assertTrue(stop.contains("statusBar.close()"))
        assertTrue(stop.contains("playback.releaseMusicVideoCard()"))
        assertTrue(foreground.contains("statusBar.close()"))
        assertTrue(foreground.contains("editorialPlayer.pause()"))
        assertFalse(foreground.contains("editorialPlayer.release()"))
        assertTrue(foreground.contains("ownMusicVideoCard(resuming = true)"))
    }
}
