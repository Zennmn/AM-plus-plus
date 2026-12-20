package dev.amenhancer.module.hook

import androidx.compose.ui.geometry.Rect
import dev.amenhancer.player.contract.PlayerInsets
import dev.amenhancer.player.contract.PlayerSheetStatus
import dev.amenhancer.player.contract.StandalonePlayerChromeGeometry
import dev.amenhancer.player.sheet.PlayerSheetState
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class StandalonePlayerSessionTest {
    @Test fun emptyQueueReleasesAndInvalidatesAnyPostedFirstDraw() {
        val events = mutableListOf<String>()
        val ownership = PlayerOwnership { events += "release" }
        lateinit var draw: () -> Unit
        fun frame() = ownership.drawn({ draw = it }, { true }) { events += "acquire" }
        frame()
        ownership.clear()
        draw()
        assertFalse(ownership.owned)
        frame()
        draw()
        ownership.clear()
        assertFalse(ownership.owned)
        assertFalse(ownership.firstDraw)
        frame()
        draw()
        assertTrue(ownership.owned)
        assertEquals(listOf("acquire", "release", "acquire"), events)
    }

    @Test fun takeoverRequiresAnInBoundsDrawThatIsStillValidWhenPosted() = runBlocking {
        val host = Rect(0f, 0f, 400f, 800f)
        val mini = Rect(16f, 640f, 384f, 683f)
        fun geometry(bounds: Rect) = StandalonePlayerChromeGeometry(host, bounds, 640f, 0f)
        val sheet = PlayerSheetState(this, geometry(Rect.Zero))
        val ownership = PlayerOwnership { fail("unexpected release") }
        var posted: (() -> Unit)? = null
        fun draw() = ownership.drawn({ posted = it }, { sheet.status != PlayerSheetStatus.HIDDEN }) {}
        draw()
        assertNull(posted)
        sheet.updateGeometry(geometry(mini.copy(left = -1f)))
        draw()
        assertNull(posted)
        sheet.updateGeometry(geometry(mini))
        draw()
        assertFalse(ownership.owned)
        sheet.updateGeometry(geometry(Rect.Zero))
        posted!!.invoke()
        assertFalse(ownership.owned)
        sheet.updateGeometry(geometry(mini))
        draw()
        posted!!.invoke()
        assertTrue(ownership.owned)
    }

    @Test fun glassMountAndRenderFailuresUseOnlyTheGlassReleasePath() {
        val source = File("src/main/java/dev/amenhancer/module/hook/FragmentGlassRuntime.kt").readText()
        val mount = source.substringAfter("private fun mountGlass(").substringBefore("override fun onDestroyed")
        val glassFailure = source.substringAfter("private fun glassFailed(").substringBefore("}, glass = glass)")
        val release = source.substringAfter("private fun releaseGlass(").substringBefore("fun updateGlassMaterial(")
        assertEquals(2, Regex("glassFailed[(]identity, error[)]").findAll(mount).count())
        assertFalse(mount.contains("onFailure("))
        assertTrue(glassFailure.contains("releaseGlass(identity)"))
        assertTrue(release.contains("players[identity]?.dropGlass()"))
        assertTrue(release.contains("sessions.remove(identity)?.close()"))
        assertFalse((release + glassFailure).contains("players.remove"))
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
        val entries = listOf(8L, 3L, 5L, 1L).map { id ->
            PlaybackTrack(id, "same", "Track", "Artist", queued = id == 3L, continuous = id == 1L)
        }
        val queue = PlaybackQueue(33, 201, 8, entries, canSkip = true, truncated = true).playerQueue(2)
        assertEquals(listOf(8L, 5L), queue.upNext.map { it.queueId })
        assertEquals(3L, queue.queued.single().queueId)
        assertEquals(1L, queue.autoplay.single().queueId)
        assertEquals(8L, queue.currentQueueId)
        assertTrue(queue.canPlay(queue.queued.single()))
        assertTrue(queue.history.isEmpty())
        assertTrue(queue.isTruncated)
    }
}
