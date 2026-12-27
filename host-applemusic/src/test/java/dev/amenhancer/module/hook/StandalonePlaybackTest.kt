package dev.amenhancer.module.hook

import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import android.os.Bundle
import android.view.View
import android.widget.FrameLayout
import dev.amenhancer.host.applemusic.AppleMusicHostProfile
import dev.amenhancer.host.applemusic.AppleMusicHostProfiles
import dev.amenhancer.module.CurrentSongDetails
import dev.amenhancer.module.automix.AutoMixProgressMorph.Phase
import dev.amenhancer.module.automix.AutoMixProgressMorph.Stamp
import dev.amenhancer.module.hook.PlaybackTitleDestination.*
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.Alias
import io.github.proify.lyricon.amprovider.xposed.PlaybackManager
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlinx.coroutines.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class StandaloneLyricsClockTest {
    private class Route(var connected: Boolean) {
        fun getSharePlayConnected() = connected
        var removed: Long? = null
        fun removeQueueItemWithId(id: Long) { removed = id }
    }

    @Test fun optionalRemovalRequiresAResolvedLocalRouteOutsideSharePlay() {
        val names = JSONObject(AppleMusicHostProfiles.all.first().document.getJSONObject("standalonePlayer").toString())
        val methods = names.getJSONObject("queueRemoval").getJSONObject("methods")
        for (name in listOf("removeQueueItemWithId", "getSharePlayConnected")) {
            methods.getJSONObject(name).put("owner", Route::class.java.name)
        }
        val loader = Route::class.java.classLoader!!
        val contract = checkNotNull(resolveQueueRemoval(loader, names) { throw it })
        val route = Route(false)
        val extras = Bundle()
        assertTrue(contract.allowsRemoval(extras, route))
        contract.method("removeQueueItemWithId").invoke(route, Long.MAX_VALUE)
        assertEquals(Long.MAX_VALUE, route.removed)
        route.connected = true
        assertFalse(contract.allowsRemoval(extras, route))
        route.connected = false
        assertFalse(contract.allowsRemoval(null, route))
        assertFalse(contract.allowsRemoval(extras, null))
        extras.putBoolean("com.apple.android.music.IS_REMOTE_PLAYBACK", true)
        assertFalse(contract.allowsRemoval(extras, route))
        methods.getJSONObject("removeQueueItemWithId").put("name", "missing")
        val unresolved = resolveQueueRemoval(loader, names) {}
        assertNull(unresolved)
        assertFalse(unresolved.allowsRemoval(Bundle(), route))
    }

    private class Browser {
        var extras = Bundle()
        var matchesTrack = true
        var routeReads = 0
        fun routeExtras(): Bundle { routeReads++; return extras }
    }

    private class Supplier(var positionUs: Long) {
        var fail = false
        var reads = 0
        fun position(): Any { reads++; check(!fail); return positionUs }

        companion object { @JvmField var current: Supplier? = null }
    }

    private fun clock(handoffPositionMs: (Long) -> Long? = { null }): StandaloneLyricsClock {
        fun method(owner: Class<*>, name: String, returns: Class<*>) = JSONObject()
            .put("owner", owner.name).put("name", name).put("returns", returns.name)
            .put("parameters", JSONArray()).put("static", false)
        val document = JSONObject(AppleMusicHostProfiles.all.first { it.versionCode == 1614L }.document.toString())
        val supplier = Supplier::class.java
        val section = JSONObject().put("contractVersion", 1)
            .put("methods", JSONObject()
                .put("routeExtras", method(Browser::class.java, "routeExtras", Bundle::class.java))
                .put("positionUs", method(supplier, "position", Any::class.java)))
            .put("fields", JSONObject().put("positionSupplier", JSONObject()
                .put("owner", supplier.name).put("name", "current").put("type", supplier.name).put("static", true)))
        document.put("lyricsComponentLocalClock", section)
        val loader = checkNotNull(javaClass.classLoader)
        return StandaloneLyricsClock(checkNotNull(AppleMusicLyricsLocalClock.resolve(AppleMusicHostProfile(document), loader)),
            handoffPositionMs)
    }

    private fun StandaloneLyricsClock.refresh(browser: Browser) {
        observeBrowser(browser)
        validate { owner, id -> owner === browser && id == 1L && browser.matchesTrack }
    }

    @Test fun aNewSupplierOrRouteMustValidateAgainstTheCurrentBrowser() {
        val clock = clock()
        val browser = Browser()
        Supplier.current = Supplier(10_500_999)
        clock.sync(browser, 1L, browser.extras, 0) { 10_000 }
        assertEquals(10_500L, clock.positionMs())
        Supplier.current = Supplier(14_000_000)
        clock.refresh(browser)
        assertNull(clock.positionMs())
        clock.sync(browser, 1L, browser.extras, 100) { 13_499 }
        assertNull(clock.positionMs())
        clock.sync(browser, 1L, browser.extras, 200) { 13_500 }
        assertEquals(14_000L, clock.positionMs())

        browser.extras.putBoolean("com.apple.android.music.IS_REMOTE_PLAYBACK", true)
        clock.refresh(browser)
        assertNull(clock.positionMs())
        clock.sync(browser, 1L, browser.extras, 300) { error("Remote playback uses the browser directly") }
        browser.extras = Bundle()
        assertNull(clock.positionMs())
        clock.sync(browser, 1L, browser.extras, 400) { 14_000 }
        assertEquals(14_000L, clock.positionMs())
        browser.matchesTrack = false
        clock.refresh(browser)
        assertNull(clock.positionMs())
        browser.matchesTrack = true
        assertNull(clock.positionMs())
        clock.reset()
        clock.sync(browser, 1L, browser.extras, 500) { 0 }
        assertNull(clock.positionMs())
    }

    @Test fun framesSampleOnlyTheValidatedSupplierAndDropItOnFailureOrBrowserChange() {
        val clock = clock()
        val browser = Browser()
        val supplier = Supplier(0).also { Supplier.current = it }
        fun sync() = clock.sync(browser, 1L, browser.extras, 0) { 0 }
        sync()
        repeat(30) {
            supplier.positionUs = it * 8_333L
            assertEquals(it * 8_333L / 1000, clock.positionMs())
        }
        assertEquals(0, browser.routeReads)
        clock.refresh(browser)
        assertEquals(1, browser.routeReads)
        supplier.positionUs = -1
        assertNull(clock.positionMs())
        supplier.positionUs = 0
        assertNull(clock.positionMs())
        sync()
        supplier.fail = true
        assertNull(clock.positionMs())
        supplier.fail = false
        assertNull(clock.positionMs())
        sync()
        clock.refresh(Browser())
        assertNull(clock.positionMs())
        sync()
        clock.sync(browser, 2L, browser.extras, 10) { 2_000 }
        assertNull(clock.positionMs())
    }

    @Test fun rapidPauseAndResumeKeepFrameReadsAndEarlyRefreshesOffTheAudioTrack() {
        val browser = Browser()
        val clock = clock()
        val supplier = Supplier(4_000_000L).also { Supplier.current = it }
        clock.sync(browser, 1L, browser.extras, 0) { 4_000 }
        assertEquals(4_000L, clock.positionMs())
        val initial = supplier.reads
        for (tap in listOf(10L, 85L, 150L, 220L)) {
            clock.playbackChanging(tap)
            repeat(8) { frame ->
                clock.sync(browser, 1L, browser.extras, tap + frame * 8) { error("Early clock verification") }
                assertNull(clock.positionMs())
            }
        }
        assertEquals(initial, supplier.reads)
        val confirm = 220L + PlaybackConfirmDelayMs
        clock.sync(browser, 1L, browser.extras, confirm) { 7_000 }
        assertNull(clock.positionMs()) // Never reuse the pre-pause verification after a discontinuity.
        supplier.positionUs = 7_120_000
        clock.sync(browser, 1L, browser.extras, confirm + 1) { 7_100 }
        assertEquals(7_120L, clock.positionMs())
    }

    @Test fun autoMixHandoffBlocksTheLeadUntilTheFollowDeckIsVerified() {
        val browser = Browser()
        val clock = clock()
        val supplier = Supplier(4_000_000L).also { Supplier.current = it }
        clock.sync(browser, 1L, browser.extras, 0) { 4_000 }
        assertEquals(4_000L, clock.positionMs())
        assertTrue(clock.handoff(1L))
        assertNull(clock.positionMs())
        clock.sync(browser, 1L, browser.extras, 10) { error("Lead has already handed off") }
        assertNull(clock.positionMs())
        clock.sync(browser, 2L, browser.extras, 20) { 200 }
        assertNull(clock.positionMs())
        supplier.positionUs = 210_000
        clock.sync(browser, 2L, browser.extras, 30) { 210 }
        assertFalse(clock.handoff(1L))
        assertTrue(clock.handoff(null))
        assertEquals(210L, clock.positionMs())
        clock.observeBrowser(null)
        assertNull(clock.positionMs())
    }

    @Test fun stretchedFollowRequiresTheMatchingPeriodAndStillHonorsPendingSeek() {
        val browser = Browser()
        val clock = clock { if (it == 2L) 12_000L else null }
        Supplier.current = Supplier(12_010_000)
        clock.handoff(1L)
        clock.sync(browser, 3L, browser.extras, 0) { 10_000 }
        assertNull(clock.positionMs())
        clock.sync(browser, 2L, browser.extras, 0) { 10_000 }
        clock.handoff(null)
        assertEquals(12_010L, clock.positionMs())
        clock.invalidateSupplier()
        clock.sync(browser, 2L, browser.extras, 10) { 10_000 }
        assertEquals(12_010L, clock.positionMs())
        clock.seekTo(20_000L, 12_010L, 20)
        clock.sync(browser, 2L, browser.extras, 30) { 10_000 }
        assertNull(clock.positionMs())
    }

    @Test fun seekWaitsForBothClocksEvenWhenTheOldPositionIsWithinTheSkewLimit() {
        val clock = clock()
        val browser = Browser()
        val supplier = Supplier(10_000_000).also { Supplier.current = it }
        clock.sync(browser, 1L, browser.extras, 0) { 10_000 }
        clock.seekTo(10_200, 10_000, 100)
        assertNull(clock.positionMs())
        clock.sync(browser, 1L, browser.extras, 200) { 10_000 }
        assertNull(clock.positionMs())
        clock.sync(browser, 1L, browser.extras, 300) { 10_200 }
        assertNull(clock.positionMs())
        supplier.positionUs = 10_200_000
        clock.sync(browser, 1L, browser.extras, 400) { 10_200 }
        assertEquals(10_200L, clock.positionMs())

        clock.seekTo(20_000, 10_200, 500)
        clock.sync(browser, 1L, browser.extras, 2_999) { 10_200 }
        assertNull(clock.positionMs())
        clock.sync(browser, 1L, browser.extras, 3_000) { 10_200 }
        assertEquals(10_200L, clock.positionMs())
    }

    @Test fun restartRejectsStaleClocksThenHandsBackToTheAdvancingSupplier() {
        val browser = Browser()
        val clock = clock()
        val supplier = Supplier(30_000_000).also { Supplier.current = it }
        clock.sync(browser, 7, browser.extras, 0) { 30_000 }
        assertTrue(previousRestarts(clock.positionMs()!!, true, true))
        val restart = PendingLyricSeek(0, 30_000, 100)
        clock.seekTo(0, restart.originMs, restart.requestedAt)
        clock.sync(browser, 7, browser.extras, 200) { 30_000 }
        assertNull(clock.positionMs())
        assertFalse(previousRestarts(restart.restartPosition(30_000, 200), true, true))
        supplier.positionUs = 180_000
        clock.sync(browser, 7, browser.extras, 280) { 180 }
        assertEquals(180L, clock.positionMs())
        supplier.positionUs = 940_000
        assertEquals(940L, clock.positionMs())
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class StandaloneMiniRestoreTest {
    @Test fun equalPeekStillRecomputesTheCollapsedTopAndMovesTheSheet() {
        val sheet = View(Robolectric.buildActivity(Activity::class.java).setup().get())
        sheet.layout(0, 720, 480, 1720)
        applyCollapsedPeek(sheet, 1000, 120, 120, { error("Peek already matches") }) { 880 }
        assertEquals(880, sheet.top)
        var peek = 120
        applyCollapsedPeek(sheet, 1000, peek, 240, { peek = it }) { 1000 - peek }
        assertEquals(760, sheet.top)
        applyCollapsedPeek(sheet, 1000, peek, peek, { error("Unexpected write") }) { -1 }
        assertTrue(sheet.isLayoutRequested)
        assertEquals(760, sheet.top)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class StandaloneAudioQualitySettingsTest {
    class HostActivity : Activity() {
        var destination = 0

        companion object {
            @JvmStatic fun open(context: Context, destination: Int) {
                (context as HostActivity).destination = destination
            }
        }
    }

    private fun contract(method: String = "open", destination: String = "android:id/content") = JSONObject().apply {
        put("activity", HostActivity::class.java.name)
        put("resources", JSONObject().put("destination", destination))
        put("methods", JSONObject().put("open", JSONObject().apply {
            put("owner", HostActivity::class.java.name)
            put("name", method)
            put("parameters", JSONArray(listOf("android.content.Context", "int")))
            put("returns", "void")
            put("static", true)
        }))
    }

    @Test fun opensTheResolvedDestinationWithTheHostActivity() {
        val activity = Robolectric.buildActivity(HostActivity::class.java).setup().get()
        val open = checkNotNull(resolveAudioQualitySettings(activity.classLoader, contract(), activity))

        assertEquals(0, activity.destination)
        open()
        assertEquals(android.R.id.content, activity.destination)
    }

    @Test fun unavailableContractMethodResourceOrActivityDisablesTheAction() {
        val host = Robolectric.buildActivity(HostActivity::class.java).setup().get()
        val otherActivity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val loader = host.classLoader

        assertNull(resolveAudioQualitySettings(loader, null, host))
        assertNull(resolveAudioQualitySettings(loader, contract(method = "missing"), host))
        assertNull(resolveAudioQualitySettings(loader, contract(destination = "missing_settings"), host))
        assertNull(resolveAudioQualitySettings(loader, contract(), otherActivity))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class StandaloneTitleNavigationTest {
    private data class Item(val queueId: Long)
    private data class Container(val candidates: Int)

    private class Actions(private val collapse: () -> Unit, private val navigate: () -> Unit) {
        @JvmField var pendingAction: Runnable? = null
        var arguments: List<Any?>? = null
        var sheets = 0

        fun open(item: Item, container: Container, artistId: String?, context: Context, anchor: View) {
            arguments = listOf(item, container, artistId, context, anchor)
            when (container.candidates) {
                1 -> {
                    pendingAction = Runnable(navigate)
                    collapse()
                }
                2 -> sheets++
            }
        }
    }

    private fun navigation(): StandaloneTitleNavigation {
        val owner = Actions::class.java.name
        val method = JSONObject().put("owner", owner).put("name", "open").put("returns", "void")
            .put("parameters", JSONArray(listOf(Item::class.java.name, Container::class.java.name,
                String::class.java.name, Context::class.java.name, View::class.java.name))).put("static", false)
        val field = JSONObject().put("owner", owner).put("name", "pendingAction").put("type", Runnable::class.java.name)
        val section = JSONObject().put("methods", JSONObject().put("open", method))
            .put("fields", JSONObject().put("pendingAction", field))
        return StandaloneTitleNavigation(checkNotNull(javaClass.classLoader), section,
            Item::class.java.getDeclaredMethod("getQueueId").apply { isAccessible = true })
    }

    @Test fun checksQueueIdentityAndLetsTheHostDecideWhichCandidatesToShow() {
        val navigation = navigation()
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val anchor = View(activity)
        val item = Item(7)
        val source = Container(2)
        val actions = Actions({ fail("no collapse expected") }, { fail("no immediate navigation expected") })
        assertFalse(navigation.canOpen(7, actions, item, null))
        assertNull(navigation.menu(actions, item, source, "26", anchor) { fail("no direct profile") })
        navigation.open(8, actions, item, source, "26", activity, anchor)
        assertNull(actions.arguments)

        navigation.open(7, actions, item, Container(0), null, activity, anchor)
        assertEquals(0, actions.sheets)
        navigation.open(7, actions, item, source, "26", activity, anchor)
        assertEquals(listOf(item, source, "26", activity, anchor), actions.arguments)
        assertEquals(1, actions.sheets)
        assertNull(navigation.takePending(actions))
    }

    @Test fun aSingleCandidateSurvivesNativeWritebackAndRunsAfterOwnershipEnds() {
        val navigation = navigation()
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        var top = 100
        val events = mutableListOf<String>()
        var transferred: Runnable? = null
        lateinit var actions: Actions
        val motion = PlayerMotionSync({ if (it == 4) 700 else 100 }, { top }, { top += it }, {}, { state ->
            if (state == 4) {
                assertEquals(700, top)
                events += "native collapsed"
                actions.pendingAction?.run()
                actions.pendingAction = null
            }
        })
        actions = Actions({
            motion.request(4) { expanded ->
                assertFalse(expanded)
                transferred = navigation.takePending(actions)?.let { titleNavigationAfterCollapse({ true }, it) }
                motion.sync(.5f, 2)
            }
        }, { events += "navigated" })

        navigation.open(7, actions, Item(7), Container(1), null, activity, View(activity))
        assertTrue(events.isEmpty())
        assertNull(navigation.takePending(actions))
        motion.sync(0f, 4)
        events += "ownership released"
        checkNotNull(transferred).run()
        assertEquals(listOf("native collapsed", "ownership released", "navigated"), events)
    }

    @Test fun pendingRouteChecksTheTrackAndHostViewAfterCollapse() {
        var queueId = 7L
        var attached = true
        var executions = 0
        fun route() = titleNavigationAfterCollapse({ queueId == 7L && attached }, Runnable { executions++ })

        val trackChanged = route()
        queueId = 8L
        trackChanged.run()
        assertEquals(0, executions)

        queueId = 7L
        val hostDetached = route()
        attached = false
        hostDetached.run()
        assertEquals(0, executions)

        attached = true
        route().run()
        assertEquals(1, executions)
    }
}

class StandalonePlaybackTest {
    @Test fun onlyThePhoneMainActivityPortraitLockFollowsUserRotation() {
        val phone = ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_USER, playerOrientation("Main", "Main", phone))
        assertEquals(phone, playerOrientation("Main", "FullScreenVideo", phone))
        for (request in listOf(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, ActivityInfo.SCREEN_ORIENTATION_LOCKED,
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)) {
            assertEquals(request, playerOrientation("Main", "Main", request))
        }
    }

    @Test fun previousUsesStrictThresholdAndASecondTapIgnoresStaleBrowserTime() {
        assertTrue(previousRestarts(3_001, canSkip = true, canSeek = true))
        assertFalse(previousRestarts(3_000, canSkip = true, canSeek = true))
        assertTrue(previousRestarts(0, canSkip = false, canSeek = true))
        assertFalse(previousRestarts(30_000, canSkip = false, canSeek = false))
        val pending = PendingLyricSeek(0, 30_000, 100)
        assertTrue(previousRestarts(pending.originMs, true, true))
        assertEquals(0L, pending.restartPosition(30_000, 100))
        assertEquals(400L, pending.restartPosition(30_400, 500))
        assertFalse(previousRestarts(pending.restartPosition(30_400, 500), true, true))
        assertEquals(489L, pending.restartPosition(489, 600))
        assertEquals(3_100L, pending.restartPosition(3_100, 3_200))
    }

    @Test fun pausedTransportPlaysAfterSkippingAndSupersedesAPendingPause() {
        fun commands(previous: Boolean, resume: Boolean, allowed: Boolean = true): List<String> = buildList {
            skipAndResume(previous, resume, allowed) { add(it) }
        }
        assertEquals(listOf("skipToPreviousItem", "play"), commands(true, true))
        assertEquals(listOf("skipToNextItem", "play"), commands(false, true))
        assertEquals(listOf("skipToNextItem"), commands(false, false))
        assertTrue(commands(true, true, false).isEmpty())
        val toggle = PendingPlaybackToggle()
        toggle.submit(true, false, 100, null) {}
        assertTrue(toggle.pausing)
        toggle.expect(true, 150, null)
        assertFalse(toggle.pausing)
        assertTrue(toggle.resolve(false, false, 500))
        assertTrue(toggle.resolve(true, false, 600))
        assertFalse(toggle.awaitingConfirmation(610))
    }

    @Test fun removalChecksTheQueueInstanceAndProtectsMixPartnersAndTheIncomingClock() {
        val song = PlaybackTrack(11, "same", "song", "artist", false, false)
        val queue = PlaybackQueue(1, 5, 11, listOf(song.copy(queueId = 12, queued = true), song.copy(queueId = 13),
            song.copy(queueId = 14, continuous = true)), true, false, listOf(song.copy(queueId = 10)), canRemove = true)
        assertFalse(queue.canRemoveUpcoming(10, null))
        assertFalse(queue.canRemoveUpcoming(11, null))
        for (id in 12L..14L) assertTrue(queue.canRemoveUpcoming(id, null))
        assertFalse(queue.copy(canRemove = false).canRemoveUpcoming(12, null))
        val mix = AutoMixVisualSample(Stamp(1, Phase.Active, 0), leadId = 11, followId = 12,
            progress = .6f, durationMs = 6_000)
        assertFalse(queue.canRemoveUpcoming(12, mix))
        assertFalse(queue.canRemoveUpcoming(12, mix.copy(leadId = 12, followId = 11)))
        assertTrue(queue.canRemoveUpcoming(13, mix))
        assertTrue(mix.blocksRestart(11))
        assertTrue(mix.blocksRestart(12))
        assertFalse(mix.copy(progress = .3f).blocksRestart(11))
    }

    @Test fun missingOrBrokenRemovalDoesNotJoinTheMainPlayerInventory() {
        val loader = javaClass.classLoader!!
        val player = JSONObject()
        assertNull(resolveQueueRemoval(loader, player) { fail(it.message) })
        val methods = JSONObject()
        player.put("queueRemoval", JSONObject().put("methods", methods))
        var failed = false
        assertNull(resolveQueueRemoval(loader, player) { failed = true })
        assertTrue(failed)
        assertFalse("removeQueueItemWithId" in StandalonePlayback.inventory.methods)
        assertTrue(StandalonePlayback.inventory.methods.containsAll(listOf("play", "moveQueueItemWithId")))
    }

    @Test fun titleDestinationsFollowNativeIdsAndSourceContainerType() {
        assertEquals(emptyList<PlaybackTitleDestination>(), titleNavigationDestinations(1, "0", "0", false, null))
        assertEquals(listOf(Album), titleNavigationDestinations(1, null, "25", false, null))
        assertEquals(listOf(Artist, Album), titleNavigationDestinations(1, "12", "25", false, null))
        assertEquals(listOf(Artist, Album, Playlist), titleNavigationDestinations(1, "12", "25", true, "pl.1"))
        assertEquals(listOf(Playlist), titleNavigationDestinations(1, null, null, true, null))
    }

    @Test fun titleDestinationsRespectTheMusicVideoEarlyExitAndSpecialTypeFallback() {
        assertEquals(emptyList<PlaybackTitleDestination>(), titleNavigationDestinations(2, null, null, true, null))
        assertEquals(listOf(Playlist), titleNavigationDestinations(2, null, null, true, "pl.1"))
        assertNull(titleNavigationDestinations(30, "12", "25", true, "pl.1"))
        assertNull(titleNavigationDestinations(27, "12", "25", false, null))
    }

    @Test fun editorialMetadataMatchesTheSessionQueueAndAvailableCatalogIds() {
        assertTrue(matchesEditorialPublication(2, 2, 4, 4, "33", "33"))
        assertTrue(matchesEditorialPublication(2, 2, 4, 4, null, "33"))
        assertTrue(matchesEditorialPublication(2, 2, 4, 4, "33", null))
        assertFalse(matchesEditorialPublication(2, 1, 4, 4, "33", "33"))
        assertFalse(matchesEditorialPublication(2, 2, 4, 5, "33", "33"))
        assertFalse(matchesEditorialPublication(2, 2, 4, 4, "33", "34"))
    }

    @Test fun playbackItemsPublishEvenWithoutALyricsIdentity() {
        val cache = CurrentSongIdentityCache()
        val seen = mutableListOf<Any?>()
        val subscription = cache.observePlaybackItem { seen += it }
        cache.publish("first", null)
        cache.publish("refilled", null)
        subscription.close()
        cache.publish("closed", null)
        assertEquals(listOf("first", "refilled"), seen)
        assertNull(cache.current())
    }

    private enum class Pane { SONG, LYRICS }

    @Test fun nativeLyricsSelectionIsOnlyConsumedByAnAcceptingSession() {
        val type = ModernMethodHook.MethodHookParam::class.java
        val constructor = type.getDeclaredConstructor(java.lang.reflect.Executable::class.java, Any::class.java,
            Array<Any?>::class.java).apply { isAccessible = true }
        val original = Any::class.java.getMethod("toString")
        val returnsEarly = type.getDeclaredField("returnEarly").apply { isAccessible = true }
        val lyrics = constructor.newInstance(original, this, arrayOf<Any?>(Pane.LYRICS, null))
        lyrics.interceptStandaloneLyrics { false }
        assertFalse(returnsEarly.getBoolean(lyrics))
        lyrics.interceptStandaloneLyrics { true }
        assertTrue(returnsEarly.getBoolean(lyrics))
        val song = constructor.newInstance(original, this, arrayOf<Any?>(Pane.SONG, null))
        song.interceptStandaloneLyrics { error("SONG must use the original method") }
        assertFalse(returnsEarly.getBoolean(song))
    }

    @Test fun removesOnlyTheRetiredRightPaneChildrenFromRestoredState() {
        data class Child(val tag: String, val id: Int)
        val stock = Child("LYRICS", 0x7f0a0001)
        val restored = mutableListOf(stock, Child("old-queue", 0x00a71606), Child("old-lyrics", 0x00a71606))
        var commits = 0
        fun recover() = RetiredFragmentPane.removeChildren(restored.toList() + null, Child::id) {
            commits++
            restored.removeAll(it.toSet())
        }
        recover()
        assertEquals(listOf(stock), restored)
        recover()
        assertEquals(1, commits)
    }

    private interface MediaItem { fun isExplicitContent(): Boolean }

    @Test fun explicitReaderCallsTheMediaItemImplementationAndAllowsAnAbsentContract() {
        val method = MediaItem::class.java.getDeclaredMethod("isExplicitContent").apply { isAccessible = true }
        val explicit = object : MediaItem { override fun isExplicitContent() = true }
        val clean = object : MediaItem { override fun isExplicitContent() = false }

        assertTrue(isExplicitContent(method, explicit))
        assertFalse(isExplicitContent(method, clean))
        assertFalse(isExplicitContent(null, explicit))
    }

    @Test fun catalogAliasesOverlayEachFieldAcrossTheCurrentQueueAndHistory() {
        val lead = PlaybackTrack(7, null, "Current fallback", "Current artist", false, false, explicit = true)
        val queued = PlaybackTrack(8, "22", "Upcoming", "Upcoming artist", true, false, catalogId = "22")
        val history = PlaybackTrack(6, "33", "History", "History artist", false, false, explicit = true, catalogId = "33")
        val queue = PlaybackQueue(1, 3, 7, listOf(queued), true, false, listOf(history),
            current = lead, previous = history, next = queued)
        val librarySong = TargetCurrentSong(Any(), CurrentSongDetails(11L), -17L)
        assertNull(lead.catalogMetadataId(-18, librarySong))
        assertNull(lead.catalogMetadataId(0, librarySong))
        assertEquals("22", queued.catalogMetadataId(-17, librarySong))
        assertNull(queued.copy(catalogId = null).catalogMetadataId(0, null))

        val aliases = mapOf("11" to Alias("Corrected current", "", "en", "Corrected album"),
            "22" to Alias(" ", "Corrected artist", "en"), "33" to Alias("Corrected history", "", "en"))
        val currentAlias = aliases[lead.catalogMetadataId(-17, librarySong)]
        val current = lead.withAlias(currentAlias)
        assertEquals("Corrected album", currentAlias.albumOr("Original album"))
        assertEquals("Original album", aliases["22"].albumOr("Original album"))
        assertEquals("Original album", null.albumOr("Original album"))
        val projected = queue.withAliases(current, aliases)

        assertEquals(lead.copy(title = "Corrected current"), projected.current)
        assertEquals(queued.copy(artist = "Corrected artist"), projected.tracks.single())
        assertEquals(listOf(history.copy(title = "Corrected history")), projected.history)
        assertEquals(projected.history.single(), projected.previous)
        assertEquals(projected.tracks.single(), projected.next)
        assertEquals(7L, projected.currentId)
    }

    @Test fun upcomingSliceDropsTheOldPrefixAndTheCurrentEntryButKeepsRepeatedSongs() {
        val old = PlaybackTrack(6, "same", "Song", "Artist", false, false)
        val now = old.copy(queueId = 7)
        val next = now.copy(queueId = 8)
        val queued = now.copy(queueId = 9, queued = true)
        val slice = listOf(old, now, next, now, next, queued)

        assertEquals(listOf(next, queued), slice.upcomingAfter(now.queueId))
        assertEquals(listOf(queued), slice.upcomingAfter(next.queueId))
        assertEquals(listOf(next, queued), listOf(next, queued).upcomingAfter(now.queueId))
    }

    @Test fun adjacentLookupFollowsHostIndicesAndRejectsTheCurrentQueueIdAndNonRepeatingWrap() {
        val ids = listOf(7L, 9L, 7L, 16L)
        fun item(current: Int, candidate: Int, forward: Boolean, repeatAll: Boolean = false) =
            adjacentQueueItem(current, candidate, ids.size, repeatAll, forward, ids[current], ids::getOrNull) { it }

        assertEquals(9L, item(0, 1, true))
        assertEquals(9L, item(3, 1, false))
        assertNull(item(0, -1, false))
        assertNull(item(0, 2, true)) // A duplicate of the very same queue entry.
        assertNull(item(0, 0, true, repeatAll = true))
        assertNull(item(0, 3, false))
        assertNull(item(3, 0, true))
        assertEquals(16L, item(0, 3, false, repeatAll = true))
        assertEquals(7L, item(3, 0, true, repeatAll = true))
    }

    @Test fun catalogResolutionRefreshesHeldRowsAndUnsubscribesWithPostedWork() {
        val pending = ArrayDeque<() -> Unit>()
        val refreshes = PlaybackRefresh()
        var requests = 0
        var held = setOf("current", "upcoming", "history")
        val subscription = PlaybackManager.observeCatalogMetadata(
            post = { pending.addLast(it) },
            matches = { it in held },
            refresh = { if (refreshes.request()) requests++ },
        )
        try {
            PlaybackManager.onCatalogMetadataResolved("other")
            pending.removeFirst().invoke()
            assertEquals(0, requests)
            for (id in held) PlaybackManager.onCatalogMetadataResolved(id)
            while (pending.isNotEmpty()) pending.removeFirst().invoke()
            assertEquals(1, requests)
            assertTrue(refreshes.finish())

            PlaybackManager.onCatalogMetadataResolved("upcoming")
            held = setOf("current", "history")
            pending.removeFirst().invoke()
            assertEquals(1, requests)
            PlaybackManager.onCatalogMetadataResolved("history")
            subscription.close()
            pending.removeFirst().invoke()
            assertEquals(1, requests)
            PlaybackManager.onCatalogMetadataResolved("current")
            assertTrue(pending.isEmpty())
        } finally {
            subscription.close()
        }
    }

    @Test fun metadataDuringPendingReadSchedulesExactlyOneImmediateRefresh() {
        val reads = PlaybackRefresh()
        val cache = CurrentSongIdentityCache()
        var requests = 0
        fun refresh() { if (reads.request()) requests++ }
        cache.addListener { refresh() }
        refresh()
        val song = Any()
        repeat(3) { cache.publish(song, null, -17L) }
        assertNull(cache.current())
        assertSame(song, cache.libraryItemWithoutAdamId(-17L))
        assertNull(cache.libraryItemWithoutAdamId(-18L))
        assertNull(cache.libraryItemWithoutAdamId(0L))
        assertEquals(1, requests)
        if (reads.finish()) refresh()
        assertEquals(2, requests)
        assertFalse(reads.finish())
        cache.publish(null, null)
        assertNull(cache.libraryItemWithoutAdamId(-17L))
        assertEquals(3, requests)
    }

    @Test fun repeatedQueueReadsWaitForBrowserMetadataByElapsedTime() {
        val reads = PlaybackRefresh()
        val toggle = PendingPlaybackToggle()
        fun retry(now: Long) = reads.retryDelayMs(now, connected = true, hasCurrent = true,
            queueEmpty = false, awaitingToggle = toggle.awaitingConfirmation(now))

        assertTrue(reads.request())
        assertFalse(reads.request())
        assertTrue(reads.finish())
        assertEquals(120L, retry(0))
        assertTrue(reads.request())
        assertFalse(reads.finish())
        assertEquals(120L, retry(3))
        assertEquals(1L, retry(1_199))
        assertNull(retry(1_200))

        reads.resetGrace()
        assertFalse(reads.waiting)
        assertEquals(120L, retry(1_210))
        toggle.submit(actual = false, buffering = false, nowMs = 1_310, snapshot = null) {}
        assertEquals(120L, retry(2_410))
        assertNull(retry(2_510))
    }

    @Test fun emptyQueueOnlyKeepsAnExistingConnectedTrackForSixHundredMillis() {
        val reads = PlaybackRefresh()
        fun retry(now: Long, connected: Boolean = true, hasCurrent: Boolean = true) =
            reads.retryDelayMs(now, connected, hasCurrent, queueEmpty = true, awaitingToggle = false)

        assertNull(retry(0, hasCurrent = false))
        assertFalse(reads.waiting)
        assertEquals(120L, retry(100))
        assertNull(retry(101, connected = false))
        reads.resetGrace()
        assertEquals(120L, retry(800))
        assertEquals(1L, retry(1_399))
        assertNull(retry(1_400))
    }

    @Test fun autoplayOnlyTogglesSupportedModes() {
        assertEquals(false, continuousPlaybackEnabled(1, true))
        assertEquals(true, continuousPlaybackEnabled(2, true))
        for (state in listOf(0, 3, 4)) assertNull(continuousPlaybackEnabled(state, true))
        assertNull(continuousPlaybackEnabled(2, false))
    }

    @Test fun videoDetectionMatchesMediaItemTypeAndSparesMotionArtworkAudio() {
        for (videoType in listOf(2, 3, 4, 6, 7)) {
            assertTrue("type=$videoType", isVideoMediaType(videoType))
            assertTrue("type=$videoType", isVideoMediaItem(videoType, false))
        }
        // UNKNOWN(0), SONG(1, including editorial/motion artwork songs), UPLOADED_AUDIO(5), LIVE_RADIO(8), RADIO_EPISODE(9)
        for (audioType in listOf(0, 1, 5, 8, 9)) {
            assertFalse("type=$audioType", isVideoMediaType(audioType))
            assertFalse("type=$audioType", isVideoMediaItem(audioType, false))
        }
        // RadioMediaItem can report video stations through isMediaKindVideo() even when type is 0/8/9.
        assertTrue(isVideoMediaItem(0, true))
        assertTrue(isVideoMediaItem(8, true))
    }

    @Test fun onlyExactReleaseEndpointsHaveTheCompletePlayerContract() {
        data class Spec(
            val versionName: String,
            val openSettings: String,
            val decoder: String,
            val loadMethod: String,
            val loadReturn: String,
            val navigationOwner: String,
            val openTitle: String,
            val pendingAction: String,
            val prefs: String,
            val store: String,
            val key: String,
            val layout: String,
            val canFavorite: String,
            val dragHelper: String,
            val settleHelper: String,
            val progressOwner: String,
            val modelOwner: String,
            val modelParams: Pair<String, String>,
            val dolbyAudio: Boolean,
            val favorite: String,
            val more: String,
            val reflectionFactory: Triple<String, String, String>? = null,
        )
        val expected = mapOf(
            1614L to Spec("7.0.0", "M9.p", "F3.k", "b", "ag.q", "com.apple.android.music.player.b1", "G0", "Z",
                "ja.i0", "ja.E0", "O2.e\$a", "com.apple.android.music.player.L", "F9.m", "o0", "c0", "i",
                "u3.d", "java.lang.String" to "wi.d", false, "A0", "B0"),
            1622L to Spec("7.0.1", "M9.p", "F3.j", "b", "Zf.q", "com.apple.android.music.player.e1", "G0", "a0",
                "ja.i0", "ja.E0", "O2.e\$a", "com.apple.android.music.player.O", "F9.o", "p0", "d0", "i",
                "u3.d", "java.lang.String" to "vi.d", false, "A0", "B0"),
            1624L to Spec("7.0.2", "M9.p", "F3.j", "b", "Zf.q", "com.apple.android.music.player.e1", "G0", "Z",
                "ja.i0", "ja.E0", "O2.e\$a", "com.apple.android.music.player.O", "F9.o", "o0", "c0", "i",
                "u3.d", "java.lang.String" to "vi.d", false, "A0", "B0"),
            1626L to Spec("7.0.3", "M9.p", "F3.j", "b", "Zf.q", "com.apple.android.music.player.e1", "G0", "Z",
                "ja.i0", "ja.E0", "O2.e\$a", "com.apple.android.music.player.O", "F9.o", "o0", "c0", "i",
                "u3.d", "java.lang.String" to "vi.d", false, "A0", "B0"),
            1629L to Spec("7.1.0-beta", "vge", "pd5", "a", "pyb", "qxf", "F0", "W",
                "h7c", "akg", "rjg\$a", "s6c", "d9d", "l0", "Z", "k",
                "pmm", "vea" to "java.lang.String", true, "z0", "A0", Triple("mhh", "a", "nhh")),
            1631L to Spec("7.1.0-beta", "she", "ne5", "a", "nzb", "yyf", "F0", "W",
                "k8c", "ilg", "wkg\$a", "v7c", "uad", "l0", "Z", "k",
                "bom", "vfa" to "java.lang.String", true, "z0", "A0", Triple("fjh", "a", "gjh")),
            1635L to Spec("7.1.0", "wge", "ke5", "a", "qyb", "hyf", "F0", "T",
                "o7c", "okg", "dkg\$a", "z6c", "gad", "i0", "W", "k",
                "mom", "zfa" to "java.lang.String", true, "z0", "A0", Triple("pih", "a", "qih")),
        )
        for (profile in AppleMusicHostProfiles.all) {
            val build = TargetBuild(profile.packageName, profile.versionName, profile.versionCode)
            val spec = expected[build.versionCode]?.takeIf { it.versionName == build.versionName }
            val enabled = spec != null
            assertEquals(build.displayName, enabled, FragmentChromeFactory.supportsPlayer(build))
            assertEquals(enabled, profile.capability("standalonePlayer"))
            if (spec == null) continue
            assertFalse(FragmentChromeFactory.supportsPlayer(build.copy(versionName = "7.0.0-beta")))
            assertFalse(FragmentChromeFactory.supportsPlayer(build.copy(versionName = "${build.versionName}-spoofed")))
            val player = profile.document.getJSONObject("standalonePlayer")
            val methods = player.getJSONObject("methods")
            val fields = player.getJSONObject("fields")
            assertEquals(StandalonePlayback.inventory.methods, methods.keys().asSequence().toSet() - "initialize")
            assertEquals(StandalonePlayback.inventory.fields, fields.keys().asSequence().toSet())
            val audioQuality = player.getJSONObject("audioQualitySettings")
            assertEquals("com.apple.android.music.common.MainActivity", audioQuality.getString("activity"))
            assertEquals("settings_audio_quality", audioQuality.getJSONObject("resources").getString("destination"))
            val openSettings = audioQuality.getJSONObject("methods").getJSONObject("open")
            assertEquals(spec.openSettings, openSettings.getString("owner"))
            assertEquals("a", openSettings.getString("name"))
            val parameters = openSettings.getJSONArray("parameters")
            assertEquals(listOf("android.content.Context", "int"), (0 until parameters.length()).map(parameters::getString))
            assertEquals("void", openSettings.getString("returns"))
            assertTrue(openSettings.getBoolean("static"))
            val constructors = player.getJSONObject("constructors")
            assertEquals(StandalonePlayback.inventory.constructors, constructors.keys().asSequence().toSet())
            val decoder = spec.decoder
            assertFalse(fields.has("imageLoader"))
            assertEquals(decoder + "\$a", constructors.getJSONObject("artworkBuilder").getString("owner"))
            assertEquals(decoder, constructors.getJSONObject("artworkDecoder").getString("owner"))
            assertEquals(decoder + "\$a", fields.getJSONObject("artworkLimit").getString("owner"))
            assertEquals("b", fields.getJSONObject("artworkLimit").getString("name"))
            fun signature(role: String, owner: String, name: String, params: String, result: String, static: Boolean) {
                val method = methods.getJSONObject(role)
                assertEquals(owner, method.getString("owner"))
                assertEquals(name, method.getString("name"))
                val arguments = method.getJSONArray("parameters")
                assertEquals(params, (0 until arguments.length()).joinToString(",") { arguments.getString(it) })
                assertEquals(result, method.getString("returns"))
                assertEquals(static, method.getBoolean("static"))
            }
            val music = "com.apple.android.music"
            val explicit = player.getJSONObject("explicitContent").getJSONObject("methods").getJSONObject("isExplicitContent")
            assertEquals("$music.playback.model.PlayerMediaItem", explicit.getString("owner"))
            assertEquals("isExplicitContent", explicit.getString("name"))
            assertEquals(0, explicit.getJSONArray("parameters").length())
            assertEquals("boolean", explicit.getString("returns"))
            assertFalse(explicit.getBoolean("static"))
            assertTrue(explicit.getBoolean("invocationOnly"))
            val navigation = player.getJSONObject("titleNavigation")
            val openTitle = navigation.getJSONObject("methods").getJSONObject("open")
            val pending = navigation.getJSONObject("fields").getJSONObject("pendingAction")
            assertEquals(spec.navigationOwner, openTitle.getString("owner"))
            assertEquals(spec.openTitle, openTitle.getString("name"))
            assertEquals("void", openTitle.getString("returns"))
            assertFalse(openTitle.getBoolean("static"))
            val titleParameters = openTitle.getJSONArray("parameters")
            assertEquals(listOf("$music.model.PlaybackItem", "$music.model.CollectionItemView", "java.lang.String",
                "android.content.Context", "android.view.View"), (0 until titleParameters.length()).map(titleParameters::getString))
            assertEquals(spec.navigationOwner, pending.getString("owner"))
            assertEquals(spec.pendingAction, pending.getString("name"))
            assertEquals("java.lang.Runnable", pending.getString("type"))
            val controller = "$music.playback.controller.MediaPlayerController"
            val removal = player.getJSONObject("queueRemoval").getJSONObject("methods")
            val remove = removal.getJSONObject("removeQueueItemWithId")
            assertEquals(controller, remove.getString("owner"))
            assertEquals("removeQueueItemWithId", remove.getString("name"))
            assertEquals(listOf("long"), remove.getJSONArray("parameters").let { args ->
                (0 until args.length()).map(args::getString)
            })
            assertEquals("void", remove.getString("returns"))
            assertFalse(remove.getBoolean("static"))
            assertTrue(remove.getBoolean("invocationOnly"))
            assertEquals("$music.viewmodel.PlayerActivityViewModel", removal.getJSONObject("getSharePlayConnected").getString("owner"))
            signature("getAllQueueItems", controller, "getAllQueueItems", "", "java.util.List", false)
            signature("canEditPlaybackQueue", controller, "canEditPlaybackQueue", "", "boolean", false)
            signature("moveQueueItemWithId", controller, "moveQueueItemWithId", "long,long,int", "void", false)
            signature("canSetContinuousPlaybackMode", controller, "canSetContinuousPlaybackMode", "", "boolean", false)
            signature("getContinuousPlaybackState", controller, "getContinuousPlaybackState", "", "int", false)
            signature("setContinuousPlaybackState", controller, "setContinuousPlaybackState", "boolean", "void", false)
            signature("lyricPreferences", spec.prefs, "h", "", spec.store, true)
            signature("readLyricPreference", spec.store, "d", "${spec.key},java.lang.Object", "java.lang.Object", false)
            val default = fields.getJSONObject("lyricDisplayDefault")
            assertEquals(spec.layout, default.getString("owner"))
            assertEquals(spec.layout, default.getString("type"))
            assertEquals("LYRICS", default.getString("name"))
            assertTrue(default.getBoolean("static"))
            for ((role, name) in listOf("translationKey" to "l", "pronunciationKey" to "k", "lyricDisplayKey" to "i")) {
                val field = fields.getJSONObject(role)
                assertEquals(spec.prefs, field.getString("owner"))
                assertEquals(spec.key, field.getString("type"))
                assertEquals(name, field.getString("name"))
                assertTrue(field.getBoolean("static"))
            }
            signature("load", decoder, spec.loadMethod, "android.net.Uri", spec.loadReturn, false)
            signature("libraryArtwork", "$music.provider.ArtworkContentProvider", "a", "int,long,long,java.lang.String", "java.lang.String", true)
            signature("canFavorite", spec.canFavorite, "s", "$music.model.BaseContentItem", "boolean", true)
            signature("setLikeState", "$music.model.BasePlaybackItem", "setLikeState", "int", "void", false)
            signature("getMediaType", "$music.playback.model.PlayerMediaItem", "getType", "", "int", false)
            signature("isMediaKindVideo", "$music.playback.model.PlayerMediaItem", "isMediaKindVideo", "", "boolean", false)
            signature("hasVideo", "$music.model.PlaybackItem", "hasVideo", "", "boolean", false)
            for (role in listOf("getMediaType", "isMediaKindVideo", "hasVideo")) {
                assertTrue(role, methods.getJSONObject(role).getBoolean("invocationOnly"))
            }
            signature("artworkView", "$music.player.NowPlayingContentView", "getArtworkView", "", "$music.player.PlayerTransitionImageView", false)
            val behavior = "com.google.android.material.bottomsheet.BottomSheetBehavior"
            for ((role, name) in mapOf("motionStateToTop" to "G", "requestState" to "M",
                "motionSyncProgress" to "B", "motionSyncState" to "N", "settleSheet" to "P",
                "touchIntercept" to "l", "touchEvent" to "w", "nestedStart" to "u",
                "nestedPreScroll" to "p", "nestedStop" to "v")) {
                assertEquals(behavior, methods.getJSONObject(role).getString("owner"))
                assertEquals(name, methods.getJSONObject(role).getString("name"))
            }
            assertEquals("[I", methods.getJSONObject("nestedPreScroll").getJSONArray("parameters").getString(5))
            assertEquals(spec.dragHelper, fields.getJSONObject("dragHelper").getString("name"))
            assertEquals(spec.settleHelper, fields.getJSONObject("settleHelper").getString("name"))
            val chrome = profile.document.getJSONObject("fragmentChrome").getJSONObject("members")
            val visual = chrome.getJSONObject("methods").getJSONObject("progress")
            assertEquals("d", visual.getString("name"))
            assertEquals(spec.progressOwner, visual.getString("owner").substringAfterLast('$'))
            val lyrics = player.getJSONObject("lyrics")
            val model = lyrics.getJSONObject("methods").getJSONObject("model")
            assertEquals(spec.modelOwner, model.getString("owner"))
            val arguments = model.getJSONArray("parameters")
            assertEquals(spec.modelParams.first, arguments.getString(0))
            assertEquals(spec.modelParams.second, arguments.getString(1))
            val rf = spec.reflectionFactory
            if (rf == null) {
                assertFalse(lyrics.optJSONObject("fields")?.has("reflectionFactory") == true)
            } else {
                val rfField = lyrics.getJSONObject("fields").getJSONObject("reflectionFactory")
                assertEquals(rf.first, rfField.getString("owner"))
                assertEquals(rf.second, rfField.getString("name"))
                assertEquals(rf.third, rfField.getString("type"))
                assertTrue(rfField.getBoolean("static"))
            }
            assertEquals("androidx.lifecycle.ViewModelProvider.DefaultKey:com.apple.android.music.player.viewmodel.PlayerLyricsViewModel",
                lyrics.getString("defaultKey"))
            assertEquals(spec.dolbyAudio, player.getBoolean("dolbyAudio"))
            assertEquals(spec.favorite, methods.getJSONObject("favorite").getString("name"))
            assertEquals(spec.more, methods.getJSONObject("more").getString("name"))
            assertEquals(fields.getJSONObject("actions").getString("type"), methods.getJSONObject("more").getString("owner"))
            assertEquals(fields.getJSONObject("backOwner").getString("owner"), methods.getJSONObject("back").getString("owner"))
            assertEquals("long", methods.getJSONObject("skipToQueueItemWithId").getJSONArray("parameters").getString(0))
            assertTrue(profile.document.getJSONObject("fragmentChrome").getJSONObject("phone")
                .getJSONObject("presentation").getBoolean("hideCollapsedPlayerBackground"))
        }
    }

    @Test fun motionMovesBeforeProgressAndStateAndDoesNotEchoTargets() {
        val events = mutableListOf<String>()
        val requests = mutableListOf<Boolean>()
        var top = 820
        var collapsed = 820
        lateinit var sync: PlayerMotionSync
        sync = PlayerMotionSync({ if (it == 4) collapsed else 20 }, { top },
            { top += it; events += "move $top" },
            { actual ->
                assertEquals(top, actual)
                events += "B $actual"
                sync.request(4, requests::add)
            }, { events += "N $it"; sync.request(3, requests::add) })
        sync.sync(0f, 1)
        sync.sync(.5f, 1)
        sync.sync(.5f, 2)
        sync.sync(1f, 3)
        sync.sync(1f, 3)
        assertEquals(listOf("N 1", "N 2", "move 20", "B 20", "N 3"), events)
        assertTrue(requests.isEmpty())
        for (code in 1..5) sync.request(code, requests::add)
        assertEquals(listOf(true, false), requests)
        events.clear()
        collapsed = 760
        sync.sync(.5f, 2)
        sync.sync(0f, 4)
        top = 770 // Coordinator layout pass moved the managed sheet.
        sync.sync(0f, 4)
        assertEquals(listOf("N 2", "move 760", "B 760", "N 4", "move 760", "B 760"), events)
        assertFalse(sync.writeback)
    }

    @Test fun ownedSheetWritesOnlyStateWhileMovingAndReconcilesBothAnchorsAfterLayout() {
        val events = mutableListOf<String>()
        var collapsed = 1400
        var expanded = 20
        var top = collapsed
        var reads = 0
        val sync = PlayerMotionSync(
            readTop = { reads++; if (it == 4) collapsed else expanded },
            readSheetTop = { top },
            offsetSheet = { top += it; events += "move $top" },
            notifyProgress = { events += "B $it" },
            notifyState = { events += "N $it" },
        )

        sync.sync(0f, 4)
        events.clear()
        reads = 0
        // Crossing either progress endpoint early and reversing still leaves the sheet in place.
        for (progress in listOf(0f, .25f, .8f, .37f, .98f)) sync.sync(progress, 1)
        sync.sync(1f, 2)
        sync.sync(1f, 2)
        assertEquals(listOf("N 1", "N 2"), events)
        assertEquals(0, reads)
        assertEquals(collapsed, top)

        // A layout during settle provides new anchors. The settled state pins its exact anchor.
        collapsed = 970
        expanded = 36
        sync.sync(.999f, 3)
        assertEquals(listOf("move 36", "B 36", "N 3"), events.takeLast(3))
        top = 66
        sync.sync(1f, 3)
        assertEquals(listOf("move 36", "B 36"), events.takeLast(2))

        // Cancel a predictive back to the expanded anchor, then complete one to the Mini.
        events.clear()
        sync.sync(.35f, 1)
        sync.sync(1f, 2)
        sync.sync(1f, 3)
        assertEquals(listOf("N 1", "N 2", "B 36", "N 3"), events)
        events.clear()
        sync.sync(.5f, 1)
        sync.sync(0f, 2)
        assertEquals(36, top)
        sync.sync(.001f, 4)
        assertEquals(listOf("N 1", "N 2", "move 970", "B 970", "N 4"), events)
        assertFalse(sync.writeback)
    }

    @Test fun interruptedPhoneMotionRestoresFromIndependentProgressAndCanReturnExpandedForVideo() {
        var top = 800
        var hostState = 4
        val sync = PlayerMotionSync({ if (it == 4) 800 else 0 }, { top }, { top += it }, {}, { hostState = it })
        sync.sync(.8f, 1)
        assertEquals(800, top)
        assertTrue(sync.restoreExpanded())
        sync.sync(.5f, 1)
        assertFalse(sync.restoreExpanded())
        sync.sync(.2f, 2)
        sync.sync(1f, 3) // Video handoff explicitly keeps the host expanded.
        assertEquals(0, top)
        assertEquals(3, hostState)
        assertTrue(sync.restoreExpanded())
        sync.sync(.1f, 1)
        assertEquals(0, top)
        assertFalse(sync.restoreExpanded())
        sync.reset()
        assertTrue(sync.restoreExpanded())
    }

    @Test fun motionFailureRestoresWritebackAndAllowsNewOwnership() {
        val events = mutableListOf<Int>()
        val sync = PlayerMotionSync({ if (it == 4) 80 else 0 }, { 80 }, {},
            { if (events.isEmpty()) error("reader disconnected") }, events::add)
        assertThrows(IllegalStateException::class.java) { sync.sync(0f, 4) }
        assertFalse(sync.writeback)
        sync.reset()
        events += 1
        assertTrue(sync.sync(0f, 4))
        assertEquals(listOf(1, 4), events)
    }

    @Test fun predictiveCallbacksAreScopedAndCommitOnce() {
        val events = mutableListOf<String>()
        val controller = PlayerPredictiveBackControl({ object : FragmentPlayerPredictiveBack {
            override fun start(): Boolean { events += "start"; return true }
            override fun update(progress: Float) { events += "progress $progress" }
            override fun cancel() { events += "cancel" }
            override fun commit() { events += "commit" }
        } }, { throw it })
        assertFalse(controller.commit())
        controller.start()
        controller.update(.25f)
        controller.cancel()
        assertFalse(controller.commit())
        controller.start()
        controller.update(.5f)
        assertTrue(controller.commit())
        assertFalse(controller.commit())
        assertEquals(listOf("start", "progress 0.25", "cancel", "start", "progress 0.5", "commit"), events)
    }

    @Test fun largerRequestSupersedesPreviewAndDetachesWithoutCancellingSharedWork() = runBlocking {
        val request = ArtworkRequest<Int> { it }
        val shared = CompletableDeferred<Int>()
        var changed = 0
        fun load(size: Int, fetch: suspend () -> Int?) = request.load(this, size, fetch, { changed++ }, { throw it }) { 0L }
        load(144) { shared.await() }
        yield()
        assertTrue(request.pending)
        request.offer(64)
        assertFalse(request.pending)
        load(144) { error("duplicate") }
        load(1080) { 1080 }
        yield()
        assertFalse(shared.isCancelled)
        shared.complete(144)
        request.offer(128)
        assertEquals(1080, request.cover)
        assertEquals(1, changed)
        load(1440) { 1440 }
        request.detach()
        yield()
        assertEquals(1080, request.cover)
    }

    @Test fun staticHdWinsOverNativeSquareInEitherOrderAndStopsRefetches() = runBlocking {
        val hd = 754 to 1080
        val square = 1080 to 1080
        assertEquals(754, artworkEdge(754, 1080, isVideo = true))
        assertEquals(1080, artworkEdge(754, 1080))
        assertEquals(1080, artworkEdge(1080, 754))
        assertEquals(1080, artworkEdge(1080, 75))
        assertEquals(2, artworkEdge(2, 1080))
        val request = ArtworkRequest<Pair<Int, Int>> { artworkEdge(it.first, it.second) }
        request.offerPreview(square)
        assertEquals(square, request.cover)
        var loads = 0
        suspend fun load(now: Long) {
            request.load(this, 1080, { loads++; hd }, {}, { throw it }) { now }
            yield()
        }
        load(0)
        request.offerPreview(square)
        load(65_000)
        assertEquals(hd, request.cover)
        assertEquals(1, loads)
        val cached = ArtworkRequest<Pair<Int, Int>> { artworkEdge(it.first, it.second) }
        cached.offerCached(hd, 1080) { 0 }
        cached.offerPreview(square)
        assertEquals(hd, cached.cover)
    }

    @Test fun loaderBackoffAllowsRetryAndHigherResolution() = runBlocking {
        val request = ArtworkRequest<Int> { it }
        var count = 0
        suspend fun load(now: Long, size: Int, result: Int) {
            request.load(this, size, { count++; result }, {}, { throw it }) { now }
            yield()
        }
        load(0, 144, 2)
        load(500, 144, 144)
        assertNull(request.cover)
        load(5000, 144, 144)
        load(5001, 1200, 1200)
        load(5002, 1200, 60)
        assertEquals(3, count)
        assertEquals(1200, request.cover)
        assertEquals("https://a/1200x1200bb-85.jpg?s=60x60", sizedArtwork("https://a/600x600bb-85.jpg?s=60x60", 1200))
        assertEquals("https://a/144x144bb.jpg", sizedArtwork("https://a/{w}x{h}{c}.jpg", 144))
        assertEquals("content://a/library/1/2", sizedArtwork("content://a/library/1/2", 144))
    }

    @Test fun queueSharesBySizeEvictsByBytesAndBacksOff() = runBlocking {
        var now = 0L
        val cache = QueueArtworkCache<Int>(this, { it }, limit = 8, clock = { now })
        var calls = 0
        suspend fun load(uri: String, pixels: Int = 144, size: Int? = 4) = cache.load(uri, pixels) {
            calls++; yield(); size
        }
        List(8) { async { load("a") } }.awaitAll()
        assertEquals(1, calls)
        load("a", 128)
        load("a")
        load("b")
        load("a", 128)
        assertEquals(4, calls)
        assertNull(load("bad", size = null))
        assertNull(load("bad"))
        now = 5000
        assertEquals(4, load("bad"))
        assertEquals(6, calls)
        cache.close()
        assertNull(load("bad"))
    }

    @Test fun fastScrollSkipsRowsThatLeftBeforeDecode() = runBlocking {
        val cache = QueueArtworkCache<Int>(this, { it }, clock = { 0L })
        val gate = CompletableDeferred<Int>()
        val busy = List(3) { async { cache.load("$it", 144) { gate.await() } } }
        yield(); yield()
        var started = false
        val gone = launch { cache.load("gone", 144) { started = true; 4 } }
        yield(); yield()
        gone.cancelAndJoin()
        gate.complete(4)
        busy.awaitAll()
        yield()
        assertFalse(started)
        assertEquals(2, cache.load("gone", 144) { 2 })
        cache.close()
    }

    @Test fun queueLimitsConcurrencyAndReleasesWaiters() = runBlocking {
        val cache = QueueArtworkCache<Int>(this, { it }, clock = { 0L })
        val gate = CompletableDeferred<Int>()
        var started = 0
        val jobs = List(12) { async { cache.load("$it", 144) { started++; gate.await() } } }
        yield(); yield()
        assertEquals(3, started)
        cache.close()
        jobs.joinAll()
        assertTrue(jobs.all { it.isCancelled })
        assertFalse(gate.isCancelled)
    }

    @Test fun queuePreloadWarmsInOrderWithoutEvictingTopEntries() = runBlocking {
        val cache = QueueArtworkCache<Int>(this, { it }, limit = 12, clock = { 0L })
        val order = mutableListOf<String>()
        cache.preload(listOf("a", "b", "c", "d", "e"), 144) { uri ->
            order += uri
            yield()
            4
        }
        repeat(10) { yield() }
        assertEquals(listOf("a", "b", "c"), order)
        assertEquals(4, cache.peek("a", 144))
        assertEquals(4, cache.peek("b", 144))
        assertEquals(4, cache.peek("c", 144))
        assertNull(cache.peek("d", 144))
    }

    @Test fun diskCachePersistsHttpRecoversCorruptAndEvictsLru() {
        val dir = java.nio.file.Files.createTempDirectory("am-artwork-disk-test").toFile()
        try {
            var now = 1_000L
            val cache = ArtworkDiskCache<ByteArray>(
                dir = dir,
                limit = 20L,
                read = { file -> file.readBytes().takeIf { it.size >= 4 && it[0] == 0x57.toByte() } },
                write = { data, out, _ -> out.write(data); true },
                clock = { now },
            )
            val validA = byteArrayOf(0x57, 1, 2, 3, 4, 5, 6, 7) // 8 bytes
            val validB = byteArrayOf(0x57, 2, 2, 3, 4, 5, 6, 7) // 8 bytes
            val validC = byteArrayOf(0x57, 3, 2, 3, 4, 5, 6, 7) // 8 bytes

            cache.put("content://com.apple.android.music.provider.ArtworkProvider/library/1/2", 144, validA)
            assertEquals(0, dir.listFiles()?.size ?: 0)

            cache.put("https://example.com/a/144x144bb.jpg", 144, validA)
            now += 100_000L
            cache.put("https://example.com/b/144x144bb.jpg", 144, validB)
            now += 100_000L
            // Touch A so B becomes the oldest entry before inserting C (24 > 20 -> evicts B).
            assertTrue(validA.contentEquals(cache.get("https://example.com/a/144x144bb.jpg", 144)))
            now += 100_000L
            cache.put("https://example.com/c/144x144bb.jpg", 144, validC)

            assertNotNull(cache.get("https://example.com/a/144x144bb.jpg", 144))
            assertNull(cache.get("https://example.com/b/144x144bb.jpg", 144))
            assertNotNull(cache.get("https://example.com/c/144x144bb.jpg", 144))

            // Corrupt remaining cached files and verify get() deletes and returns null.
            dir.listFiles()?.forEach { it.writeBytes(byteArrayOf(0, 0)) }
            assertNull(cache.get("https://example.com/a/144x144bb.jpg", 144))
            assertTrue((dir.listFiles()?.size ?: 0) < 2)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun rejectsUnsafeArtworkColors() {
        assertNull(safeArtworkColor(-1))
        assertNull(safeArtworkColor(0))
        assertNull(safeArtworkColor(0xffffdd00.toInt()))
        assertEquals(0xff606060.toInt(), safeArtworkColor(0xff606060.toInt()))
    }

    @Test fun directLyricsMissWaitsForBothChannels() {
        val empty = LyricsDocumentSelection(null, waitingForSource = false)
        assertSame(PlaybackLyrics.Pending, empty.emptyState(false))
        assertSame(PlaybackLyrics.Pending, empty.copy(waitingForSource = true).emptyState(true))
        assertSame(PlaybackLyrics.Missing, empty.emptyState(true))
    }

    @Test fun variantsAndUpcomingWindowUseTheirOwnNumbering() {
        assertEquals(PlaybackVariant.LOSSLESS, playbackVariant(2, false))
        assertEquals(PlaybackVariant.HI_RES, playbackVariant(3, false))
        assertEquals(PlaybackVariant.ATMOS, playbackVariant(4, true))
        assertNull(playbackVariant(5, false))
        assertEquals(PlaybackVariant.DOLBY_AUDIO, playbackVariant(5, true))
        assertNull(playbackVariant(1, true))
        assertFalse(truncatedQueue(42, 143, 100))
        assertTrue(truncatedQueue(42, 144, 100))
        assertTrue(truncatedQueue(-1, -1, 100))
    }

    @Test fun fullArtworkPrefetchReusesCanonicalUrlInFlightAndLru() = runBlocking {
        var now = 0L
        val prefetch = FullArtworkPrefetch<Int>(this, { it }, maxEntries = 3, clock = { now })
        val queueUrl = "https://is1-ssl.mzstatic.com/image/thumb/a/144x144bb.jpg"
        val fullUrl = "https://is1-ssl.mzstatic.com/image/thumb/a/1080x1080bb.jpg"
        val gate = CompletableDeferred<Int>()
        var calls = 0

        prefetch.prefetch(queueUrl, 1080, { calls++; gate.await() }) { fail("unexpected failure") }
        yield()
        val inFlight = prefetch.takeInFlight(fullUrl, 1080)
        assertNotNull(inFlight)
        assertNull(prefetch.takeInFlight(fullUrl, 1080))
        gate.complete(1080)
        assertEquals(1080, inFlight!!.await())
        assertEquals(1080, prefetch.peek(fullUrl, 1080))
        assertEquals(1, calls)

        // Already cached canonical URL must not re-fetch.
        prefetch.prefetch(queueUrl, 1080, { calls++; 1080 }) { fail("unexpected failure") }
        yield()
        assertEquals(1, calls)

        // Bounded 3-entry LRU retains prev/current/next and evicts oldest.
        prefetch.remember("https://example.com/b/144x144bb.jpg", 1080, 1080)
        prefetch.remember("https://example.com/c/144x144bb.jpg", 1080, 1080)
        prefetch.remember("https://example.com/d/144x144bb.jpg", 1080, 1080)
        assertNull(prefetch.peek(fullUrl, 1080))
        assertEquals(1080, prefetch.peek("https://example.com/d/1080x1080bb.jpg", 1080))

        // Failure backoff suppresses immediate retries until 5s elapse.
        var failCalls = 0
        prefetch.prefetch("https://example.com/bad/144x144bb.jpg", 1080, { failCalls++; null }) {}
        yield()
        prefetch.prefetch("https://example.com/bad/144x144bb.jpg", 1080, { failCalls++; 1080 }) {}
        yield()
        assertEquals(1, failCalls)
        now = 5_000L
        prefetch.prefetch("https://example.com/bad/144x144bb.jpg", 1080, { failCalls++; 1080 }) {}
        yield()
        assertEquals(2, failCalls)
        assertEquals(1080, prefetch.peek("https://example.com/bad/1080x1080bb.jpg", 1080))

        prefetch.close()
        assertNull(prefetch.peek("https://example.com/bad/1080x1080bb.jpg", 1080))
    }

    @Test fun offerCachedSkipsRedundantFetchAndClearsLoadingBeforeChanged() = runBlocking {
        var now = 0L
        val cached = ArtworkRequest<Int> { it }
        cached.offerCached(600, 1024) { now }
        assertEquals(600, cached.cover)
        assertFalse(cached.pending)
        var calls = 0
        cached.load(this, 1024, { calls++; 1024 }, {}, {}, { now })
        yield()
        assertEquals(0, calls)

        val fresh = ArtworkRequest<Int> { it }
        var loadingDuringCallback: Boolean? = null
        fresh.load(this, 1024, { 1024 }, { loadingDuringCallback = fresh.loading }, {}, { now })
        yield()
        assertEquals(false, loadingDuringCallback)
        assertEquals(1024, fresh.cover)
    }

    @Test fun togglePublishesFromLastSnapshotAndKeepsPauseThroughBuffering() {
        val toggle = PendingPlaybackToggle()
        val snapshot = PlaybackSnapshot(
            queue = PlaybackQueue(0, 1, 42L, emptyList(), false, false),
            title = "Song", artist = "Artist", album = "Album", mediaId = "7",
            playing = false, buffering = true, shuffle = null, repeat = null, favorite = null,
            more = false, canToggle = true, canSeek = true, previous = false, next = false,
            variant = null, bitDepth = null, sampleRate = null, codec = null, hiResAvailable = false,
            artworkKey = "cover", generation = 6, bitmap = null, color = null, lyrics = PlaybackLyrics.Pending,
        )
        val commands = mutableListOf<Boolean>()
        val pause = toggle.submit(actual = true, buffering = true, nowMs = 100L, snapshot) { commands += it }
        assertEquals(snapshot.copy(playing = false, buffering = false), pause)
        assertFalse(toggle.resolve(actual = false, buffering = true, nowMs = 220L))
        assertFalse(toggle.resolve(actual = true, buffering = true, nowMs = 720L))
        assertTrue(toggle.pausing)
        assertTrue(toggle.awaitingConfirmation(720L))

        val play = toggle.submit(actual = true, buffering = true, nowMs = 750L, snapshot) { commands += it }
        assertEquals(listOf(false, true), commands)
        assertEquals(snapshot.copy(playing = true, buffering = false), play)
        assertFalse(toggle.resolve(actual = false, buffering = true, nowMs = 870L))
        assertFalse(toggle.awaitingConfirmation(870L))
    }

    @Test fun toggleDispatchesWithoutASnapshotAndFallsBackWhenTheHostNeverConfirms() {
        val toggle = PendingPlaybackToggle()
        val commands = mutableListOf<Boolean>()
        assertNull(toggle.submit(actual = true, buffering = false, nowMs = 100L, snapshot = null) { commands += it })
        assertEquals(listOf(false), commands)
        assertFalse(toggle.resolve(actual = true, buffering = false, nowMs = 1_299L))
        assertTrue(toggle.resolve(actual = true, buffering = false, nowMs = 1_300L))

        toggle.submit(actual = true, buffering = false, nowMs = 1_400L, snapshot = null) { commands += it }
        assertFalse(toggle.resolve(actual = false, buffering = false, nowMs = 1_520L))
        assertFalse(toggle.awaitingConfirmation(1_520L))
    }
}
