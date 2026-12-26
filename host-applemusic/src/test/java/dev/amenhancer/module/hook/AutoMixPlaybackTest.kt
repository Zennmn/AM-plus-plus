package dev.amenhancer.module.hook

import android.os.Handler
import android.os.Looper
import dev.amautomix.automix.bridge.AppleAudioAnalysis
import dev.amautomix.automix.bridge.AppleFlexEvent
import dev.amautomix.automix.bridge.AutoMixRateLane
import dev.amautomix.automix.bridge.AutoMixRateStep
import dev.amautomix.automix.bridge.CupertinoAutoMixBridge
import dev.amautomix.automix.bridge.CupertinoTrack
import dev.amautomix.automix.catalog.StyleCatalog
import dev.amautomix.automix.planner.GenreTree
import dev.amautomix.automix.planner.PlannerCore
import dev.amenhancer.module.hook.AutoMixPlayback.*
import java.lang.reflect.Modifier
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class AutoMixPlaybackTest {
    private class Host(@JvmField val periodUid: Long = 0) {
        companion object {
            @JvmField val phaseIdle = Any()
            @JvmField val phaseOut = Any()
            @JvmField val phaseIn = Any()
            @JvmField val phaseComplete = Any()
        }

        @JvmField val periodInfo = this
        @JvmField val periodId = this
        @JvmField val engineInfo = this
        @JvmField val timeline = this
        var removed: Long? = null
        fun periodIndex(uid: Long) = if (uid == removed) -1 else 0
        @JvmField var phase = phaseIdle
        @JvmField var enginePlaying = true
        @JvmField var engineStarted = true
        @JvmField var engineMetadata = true
        @JvmField var renderers = emptyArray<Host>()
        var current: Host? = null
        var next: Host? = null
        var reader: Host? = null
        var gain = 1f
        var state = 2
        var invalidations = 0
        var resets = 0
        var release: () -> Unit = { error("Unexpected release") }

        fun playing() = current
        fun reading() = reader
        fun holderNext() = next
        fun holderIndex() = 0
        fun periodTime(time: Long) = time
        fun currentItem() = current
        fun queueId() = periodUid
        fun nextItemIndex() = 1
        fun itemAtIndex(index: Int) = next.takeIf { index == 1 }
        fun resetCaching() { resets++ }
        fun invalidateNext() { invalidations++ }
        fun rendererState() = state
        fun rendererMessage(code: Int, value: Float) { check(code == 2); gain = value }
        fun forceReleaseTail(force: Boolean) { check(force); release() }
        fun resetFade() { resets++ }
    }

    private val a = Host(1)
    private val b = Host(2)
    private val c = Host(3)
    private val id = PairId(1, 2)
    private val host = Host().apply { current = a; reader = a; next = b }
    private val player = Player(host, host).apply { engine = host; queue = host }
    private val playback by lazy {
        val type = Host::class.java
        val methods = type.declaredMethods.filterNot { it.isSynthetic || Modifier.isStatic(it.modifiers) }.associate {
            it.name to mapOf("owner" to type.name, "name" to it.name, "static" to false,
                "returns" to it.returnType.name, "parameters" to it.parameterTypes.map { p -> p.name })
        }
        val fields = type.declaredFields.filterNot { it.isSynthetic }.associate {
            it.name to mapOf("owner" to type.name, "name" to it.name, "type" to it.type.name,
                "static" to Modifier.isStatic(it.modifiers))
        }
        val members = FragmentProfileMembers(type.classLoader!!, JSONObject(mapOf("fields" to fields,
            "methods" to methods)), "testAutoMix", FragmentMemberRequirements())
        AutoMixPlayback(members, HookRegistrationScope(), AutoMixVisualSamples {}, true, PlannerCore.CORE27, null, StyleCatalog.EMPTY,
            AppleMusicAutoMixAnalysisClient(AppleMusicDeveloperTokenProvider(), AppleMusicStorefrontProvider()))
    }

    private fun mix(): Mix {
        fun deck(renderer: Host) = Deck(renderer, renderer, AutoMixDeckAudioProcessorTest().createProcessor().first)
        val track = CupertinoTrack(null, emptySet(), 60_000)
        val decision = checkNotNull(CupertinoAutoMixBridge.fallbackPlan(track, track, StyleCatalog.EMPTY))
        return Mix(id, decision, false, a, b, deck(a), deck(b), 58.0, 0.0, 0, 1, 60.0, 60.0, 0, 0, false)
    }

    @Test fun catalogPolicyControlsPlanningAndBothEmergencyPaths() {
        fun song(genre: Int) = AutoMixCatalogSong(200_000, true, GenreTree.build(listOf(34, genre), mapOf(genre to 34)))
        val left = Track(1, a, "1", 199_900).input(song(17), 199_800)
        val right = Track(2, b, "2", 200_000).input(song(17), null)
        val catalog = StyleCatalog.EMPTY
        assertEquals(200_000L, left.durationMs)
        assertEquals(199_800L, left.observedAssetDurationMs)
        val selected = PlanningInputs(left, right, PlannerCore.CORE27)
        val offline = selected.copy(incoming = right.copy(genreTree = null))
        for (pair in listOf(selected, offline)) {
            assertEquals(PlannerCore.CORE27, pair.plan(catalog, 0)!!.core)
            assertTrue(pair.plan(catalog, 0)!!.fallback)
        }
        val denied = offline.copy(outgoing = left.copy(genreTree = song(5).genreTree))
        val optOut = offline.copy(incoming = offline.incoming.copy(supportsSmartTransitions = false))
        assertNull(denied.plan(catalog, 0))
        assertNull(optOut.plan(catalog, 0))
        for (pair in listOf(denied, optOut, selected, offline)) {
            assertNull(pair.plan(catalog, 189_301))
            assertNull(pair.emergency(catalog, 198_500))
        }
    }

    private fun candidate(core: PlannerCore) = Candidate(id, Track(1, a, "101", 60_000), Track(2, b, "102", 60_000), core)

    @Test fun onlyCore27FetchesCatalogAndLegacyEmergencyStaysOnCore26() {
        val requested = mutableListOf<String>()
        fun prepare(core: PlannerCore) = candidate(core).prepareInputs(60_000, null, { it.run() }) { id ->
            requested.add(id)
            AutoMixCatalogSong(60_100, false, null)
        }.join()

        val legacy = prepare(PlannerCore.CORE26)
        assertTrue(requested.isEmpty())
        assertEquals(PlannerCore.CORE26, legacy.plan(StyleCatalog.EMPTY, 0)!!.core)
        assertEquals(PlannerCore.CORE26, legacy.emergency(StyleCatalog.EMPTY, 59_000)!!.core)
        val modern = prepare(PlannerCore.CORE27)
        assertEquals(listOf("101", "102"), requested)
        assertNull(modern.plan(StyleCatalog.EMPTY, 0))
        assertNull(modern.emergency(StyleCatalog.EMPTY, 59_000))
    }

    @Test fun switchingCoreRetiresArmedCandidatesButLeavesTheActiveMixAlone() {
        val looper = Looper.getMainLooper()
        val attached = playback.registerPlayer(host, host).apply {
            engine = host
            queue = host
            handler = Handler(looper)
            nextRefresh = Long.MAX_VALUE
        }
        a.next = b
        val running = mix()
        val lead = running.a
        lead.proc.armed = true
        attached.candidate = candidate(PlannerCore.CORE27).apply {
            positioned = true
            armedLead = lead
            analysisRunning = true
        }
        playback.configure(true, PlannerCore.CORE26)
        shadowOf(looper).idle()
        assertNull(attached.candidate)
        assertFalse(lead.proc.armed)
        assertEquals(1, host.invalidations)
        assertEquals(0L, attached.nextRefresh)

        // Before handoff the candidate can still own the positioned B used by this mix.
        val inUse = candidate(PlannerCore.CORE26).apply { positioned = true }
        attached.candidate = inUse
        attached.mix = running
        lead.proc.armed = true
        playback.configure(true, PlannerCore.CORE27)
        shadowOf(looper).idle()
        assertSame(running, attached.mix)
        assertSame(inUse, attached.candidate)
        assertTrue(lead.proc.armed)
        assertEquals(1, host.invalidations)
        assertEquals(1, host.resets)
    }

    @Test fun partialHipHopStartsBOnlyAtItsEntranceAndHandsOffHalfwayThroughOverlap() {
        val tree = GenreTree.build(listOf(34, 18), mapOf(18 to 34))
        fun track(bars: Int, sections: Set<Int>): CupertinoTrack {
            val events = (0..bars * 4).map { i ->
                AppleFlexEvent(i * 0.5, when {
                    i % 4 != 0 -> 0
                    i / 4 in sections -> 3
                    else -> 1
                })
            }
            return CupertinoTrack(AppleAudioAnalysis(120.0, flexEvents = events, key = "D minor", vocalMapKnown = true),
                durationMs = 200_000, genreTree = tree)
        }
        val inputs = PlanningInputs(track(96, setOf(0, 8, 80, 96)), track(40, setOf(3)), PlannerCore.CORE27)
        val decision = inputs.plan(StyleCatalog.loadFromClasspath(), 171500)!!
        val plan = decision.plan
        assertEquals(18, decision.styleId)
        assertEquals(184000L, plan.outgoingStartMs)
        assertEquals(186.0, playback.preRollWindow(plan).triggerOutgoingSec, 1e-6)
        val decks = mix()
        val mix = Mix(id, decision, false, a, b, decks.a, decks.b, 184.0, 0.0, 0, 1, 200.0, 200.0, 0, 0, false)
        assertEquals(6.0, mix.durationSec, 1e-6)
        assertEquals(0.0, mix.progressAt(186.0, 0.0), 1e-6)
        assertEquals(0.5, mix.progressAt(189.0, 3.0), 1e-6)
        assertEquals(1.0, mix.progressAt(192.0, 6.0), 1e-6)

        val ramp = plan.copy(
            incomingStartMs = 5000, incomingStartRate = 0.8f,
            outgoingRateLane = AutoMixRateLane(184.0, 194.0, 1.25, 1.25,
                listOf(AutoMixRateStep(184.0, 194.0, 1.25f, 0.0, 8.0))),
        )
        val window = playback.preRollWindow(ramp)
        assertEquals(5.0 - window.songSec, window.effectiveIncomingStartSec, 1e-8)
        assertEquals(186.5 - window.songSec / 0.8 * 1.25, window.triggerOutgoingSec, 1e-7)
    }

    @Test fun closingWithNativeFadeOffKeepsMixUntilHostDisablesTheLead() {
        val mix = mix().apply { handedOff = true }
        player.mix = mix
        host.current = b
        host.phase = Host.phaseIn
        var attempts = 0
        host.release = {
            assertSame(mix, player.mix)
            assertEquals(0f, a.gain)
            assertEquals(1f, b.gain)
            assertTrue(host.engineMetadata)
            if (++attempts == 2) {
                a.state = 0
                host.resetFade()
                playback.resetDsp(player)
            }
        }
        playback.abort(player, "disabled")
        assertEquals(0, host.resets)
        assertSame(mix, player.mix)
        assertSame(Host.phaseComplete, host.phase)
        assertEquals(0f, a.gain)
        playback.abort(player, "disabled")
        assertNull(player.mix)
        assertEquals(1, host.resets)
    }

    @Test fun reorderInvalidatesOnlyTheOldUnreadFollow() {
        fun cancel(follow: Host, reading: Host) {
            a.next = follow
            host.reader = reading
            val candidate = candidate(PlannerCore.CORE27)
            candidate.positioned = true
            player.candidate = candidate
            playback.cancelCandidate(player, candidate)
            assertNull(player.candidate)
        }
        host.next = null
        assertFalse(playback.nextChanged(player, id))
        host.removed = 2
        assertTrue(playback.nextChanged(player, id))
        host.removed = null
        host.next = c
        assertTrue(playback.nextChanged(player, id))
        cancel(c, a)
        cancel(b, b)
        assertEquals(0, host.resets)
        assertEquals(0, host.invalidations)
        cancel(b, a)
        assertEquals(1, host.resets)
        assertEquals(1, host.invalidations)
        host.current = b
        assertFalse(playback.nextChanged(player, id))
    }

    @Test fun refreshedTimelineWithDisabledIncomingDoesNotSeekAgain() {
        player.mix = mix()
        a.next = c
        b.state = 0
        playback.abort(player, "queueChanged", blockPair = false)
        assertNull(player.mix)
        assertEquals(0, host.invalidations)
        assertEquals(1, host.resets)
        assertFalse(host.engineStarted)
        assertFalse(host.engineMetadata)
    }

    @Test fun newlyPlayingHolderCanReuseTheOldRendererWithoutBeingMutedOrRewound() {
        player.mix = mix().apply { handedOff = true }
        host.current = c
        host.renderers = arrayOf(a, b)
        b.state = 0
        playback.abort(player, "queueChanged", blockPair = false)
        assertNull(player.mix)
        assertEquals(1f, a.gain)
        assertEquals(1, host.resets)
    }

    @Test fun slowingDeckCanOutlastTheSongSpanButFrozenProgressStillAborts() {
        val mix = mix()
        for (step in 1..8) assertNull(mix.advance(step / 10.0, false, step * 500L))
        assertTrue(4000 > mix.plan.durationMs + 1500)
        assertEquals("clockStalled", mix.advance(.8, false, 4901))
    }
}
