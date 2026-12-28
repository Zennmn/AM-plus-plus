package dev.amenhancer.module.hook

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import dev.amautomix.automix.bridge.AppleAudioAnalysis
import dev.amautomix.automix.bridge.AppleFlexEvent
import dev.amautomix.automix.bridge.AutoMixLaneFilter
import dev.amautomix.automix.bridge.AutoMixRateLane
import dev.amautomix.automix.bridge.AutoMixRateStep
import dev.amautomix.automix.bridge.AutoMixStyleFilters
import dev.amautomix.automix.bridge.AutoMixStyleGains
import dev.amautomix.automix.bridge.CupertinoAutoMixBridge
import dev.amautomix.automix.bridge.CupertinoAutoMixSource
import dev.amautomix.automix.bridge.CupertinoTrack
import dev.amautomix.automix.catalog.Curve
import dev.amautomix.automix.catalog.StyleCatalog
import dev.amautomix.automix.dsp.AutoMixPcmEncoding
import dev.amautomix.automix.planner.GenreTree
import dev.amautomix.automix.planner.PlannerCore
import dev.amautomix.automix.render.DualLaneMixPoint
import dev.amautomix.automix.scheduler.ResolvedRamp
import dev.amenhancer.module.hook.AutoMixPlayback.*
import java.lang.reflect.Modifier
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class AutoMixPlaybackTest {
    private class Host(@JvmField val periodUid: Long = 0, var catalogId: String? = "${100 + periodUid}") {
        companion object {
            @JvmField val phaseIdle = Any()
            @JvmField val phaseOut = Any()
            @JvmField val phaseIn = Any()
            @JvmField val phaseComplete = Any()
            @JvmField val supportsFade = true
            @JvmStatic fun sequential(a: Host, b: Host) = a === b
        }

        @JvmField val periodInfo = this
        @JvmField val periodId = this
        @JvmField val engineInfo = this
        @JvmField val timeline = this
        @JvmField val nativeSink = this
        @JvmField val selections = this
        @JvmField val mime = "audio/mp4a-latm"
        @JvmField val tunneling = false
        @JvmField var sinkConfiguration: Host? = null
        @JvmField val pendingConfiguration: Host? = null
        @JvmField val inputPcm = true
        @JvmField val processingEnabled = true
        @JvmField val outputEncoding = AutoMixPcmEncoding.PCM_FLOAT
        @JvmField val audioTrack = Any()
        @JvmField val windowIndex = 0
        @JvmField val windowSeekable = true
        @JvmField val windowDynamic = false
        @JvmField val windowLive = false
        @JvmField val firstPeriod = 0
        @JvmField val lastPeriod = 0
        @JvmField val engineRepeat = 0
        @JvmField val periodDuration = 200_000_000L
        @JvmField var enginePosition = 0L
        @JvmField var startPosition = 0L
        @JvmField var prepared = true
        var removed: Long? = null
        fun periodIndex(uid: Long) = if (uid == removed) -1 else 0
        @JvmField var phase = phaseIdle
        @JvmField var enginePlaying = true
        @JvmField var engineStarted = true
        @JvmField var engineMetadata = true
        @JvmField var renderers = emptyArray<Host>()
        var current: Host? = null
        var next: Host? = null
        var media: Host = this
        var reader: Host? = null
        var gain = 1f
        var positionUs = 0L
        var state = 2
        var rendererIndex = 0
        var invalidations = 0
        var resets = 0
        var release: () -> Unit = { error("Unexpected release") }

        fun playing() = current
        fun reading() = reader
        fun holderNext() = next
        fun holderIndex() = rendererIndex
        fun periodTime(time: Long) = time
        fun currentItem() = current
        fun queueId() = periodUid
        fun queueItem() = media
        fun itemType() = 1
        fun itemDuration() = periodDuration / 1_000
        fun itemId() = catalogId
        fun analysis(@Suppress("UNUSED_PARAMETER") item: Host): Host? = null
        fun nextItemIndex() = 1
        fun itemAtIndex(index: Int) = next.takeIf { index == 1 }
        fun getPeriod(index: Int, period: Host) = period.also { check(index == 0) }
        fun getWindow(index: Int, window: Host) = window.also { check(index == 0) }
        fun trackSelection() = this
        fun availableTrack(index: Int) = takeIf { index in 0..1 }
        fun selectedFormat() = this
        fun resetCaching() { resets++ }
        fun invalidateNext() { invalidations++ }
        fun rendererState() = state
        fun rendererPosition() = positionUs
        fun rendererReady() = true
        fun rendererEnded() = false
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
    private val worker = Executors.newSingleThreadExecutor()
    private var analysisClient = AppleMusicAutoMixAnalysisClient(AppleMusicDeveloperTokenProvider(), AppleMusicStorefrontProvider())
    private var styleCatalog = StyleCatalog.EMPTY
    private val playback by lazy {
        val type = Host::class.java
        val methods = type.declaredMethods.filter { !it.isSynthetic && (!Modifier.isStatic(it.modifiers) || it.name == "sequential") }.associate {
            it.name to mapOf("owner" to type.name, "name" to it.name, "static" to Modifier.isStatic(it.modifiers),
                "returns" to it.returnType.name, "parameters" to it.parameterTypes.map { p -> p.name })
        }
        val fields = type.declaredFields.filterNot { it.isSynthetic }.associate {
            it.name to mapOf("owner" to type.name, "name" to it.name, "type" to it.type.name,
                "static" to Modifier.isStatic(it.modifiers))
        }
        val holderConstructor = mapOf("owner" to type.name, "parameters" to emptyList<String>())
        val members = FragmentProfileMembers(type.classLoader!!, JSONObject(mapOf("fields" to fields,
            "methods" to methods, "constructors" to mapOf("period" to holderConstructor, "window" to holderConstructor))),
            "testAutoMix", FragmentMemberRequirements())
        AutoMixPlayback(members, HookRegistrationScope(), AutoMixVisualSamples {}, true, PlannerCore.CORE27, null,
            styleCatalog, analysisClient, worker)
    }

    @After fun stopWorker() { worker.shutdownNow() }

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
            AutoMixLookup.Resolved(AutoMixCatalogSong(60_100, false, null))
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

    @Test fun pendingCatalogUpgradesFallbackAfterBackoffAndRearmsUsingCurrentHolders() {
        var catalogAttempts = 0
        prepareAnalysis { url ->
            if ("?ids=102&" in url && ++catalogAttempts == 1) AmpApiHttpResponse(503, null) else validAnalysisResponse(url)
        }
        refreshAt(171_500)
        completeAnalysis()
        val candidate = player.candidate!!
        val fallback = candidate.decision!!
        assertEquals(CupertinoAutoMixSource.FallbackCrossfade, fallback.source)
        assertFalse(candidate.declined)
        assertEquals(SystemClock.elapsedRealtime() + 100, candidate.nextReadMs)

        val newLead = Host(1).apply { media = Host(1) }
        val newFollow = Host(2).apply { media = Host(2) }
        newLead.next = newFollow
        host.current = newLead
        host.next = newFollow
        host.reader = newLead
        refreshAt(171_500)
        assertSame(candidate, player.candidate)
        assertSame(fallback, candidate.decision)
        assertSame(newLead.media, candidate.lead.item)
        assertSame(newFollow.media, candidate.follow.item)
        assertFalse(candidate.analysisRunning)
        assertEquals(1, catalogAttempts)

        val oldArm = Deck(a, a, processor(a))
        oldArm.proc.armed = true
        candidate.armedLead = oldArm
        candidate.armedDecision = fallback
        advanceBackoff()
        refreshAt(171_500)
        completeAnalysis()
        val decision = candidate.decision!!
        assertEquals(2, catalogAttempts)
        assertEquals(CupertinoAutoMixSource.BeatMatched, decision.source)
        assertEquals(18, decision.styleId)
        assertEquals(Long.MAX_VALUE, candidate.nextReadMs)
        assertFalse(oldArm.proc.armed)
        assertNull(candidate.armedDecision)
        newFollow.startPosition = (playback.preRollWindow(decision.plan).effectiveIncomingStartSec * 1_000_000).toLong()
        refreshAt(decision.plan.outgoingStartMs - 1_000)
        assertSame(decision, candidate.armedDecision)
        assertTrue(processor(a).armed)

        val reboundLead = Host(1).apply { rendererIndex = 1; next = newFollow }
        host.current = reboundLead
        host.reader = reboundLead
        a.state = 0
        b.state = 2
        refreshAt(decision.plan.outgoingStartMs - 1_000)
        assertSame(candidate, player.candidate)
        assertSame(decision, candidate.armedDecision)
        assertFalse(processor(a).armed)
        assertTrue(processor(b).armed)
    }

    @Test fun pendingAudioRetriesWithoutAnotherCatalogRequest() {
        var catalogRequests = 0
        var failedTrackRequests = 0
        prepareAnalysis { url ->
            if ("?ids=" in url) catalogRequests++
            if ("/songs/101/audio-analysis?" in url && ++failedTrackRequests == 1) null else validAnalysisResponse(url)
        }
        refreshAt(171_500)
        completeAnalysis()
        val candidate = player.candidate!!
        assertTrue(candidate.decision!!.fallback)
        assertFalse(candidate.declined)

        advanceBackoff()
        refreshAt(171_500)
        completeAnalysis()
        assertEquals(2, failedTrackRequests)
        assertEquals(2, catalogRequests)
        assertEquals(CupertinoAutoMixSource.BeatMatched, candidate.decision!!.source)
        assertEquals(Long.MAX_VALUE, candidate.nextReadMs)
    }

    @Test fun missingGenreSettlesFallbackWithTheOtherTrackStillPending() {
        var catalogRequests = 0
        prepareAnalysis { url ->
            if ("?ids=" in url) catalogRequests++
            when {
                "?ids=101&" in url -> AmpApiHttpResponse(503, null)
                "?ids=102&" in url -> catalogResponse("102", genre = null)
                else -> validAnalysisResponse(url)
            }
        }
        refreshAt(171_500)
        completeAnalysis()
        val candidate = player.candidate!!
        assertTrue(candidate.decision!!.fallback)
        assertFalse(candidate.declined)
        assertEquals(Long.MAX_VALUE, candidate.nextReadMs)
        advanceBackoff()
        refreshAt(172_500)
        assertFalse(candidate.analysisRunning)
        assertEquals(2, catalogRequests)
    }

    @Test fun explicitCatalogVetoDeclinesWithTheOtherTrackStillPending() {
        prepareAnalysis { url ->
            when {
                "?ids=101&" in url -> AmpApiHttpResponse(503, null)
                "?ids=102&" in url -> catalogResponse("102", genre = null, smart = false)
                else -> validAnalysisResponse(url)
            }
        }
        refreshAt(171_500)
        completeAnalysis()
        val candidate = player.candidate!!
        assertNull(candidate.decision)
        assertTrue(candidate.declined)
        assertEquals(Long.MAX_VALUE, candidate.nextReadMs)
    }

    @Test fun pendingWithoutAPlanStopsReadingAtTheCore27PlanningDeadline() {
        var catalogAttempts = 0
        prepareAnalysis { url ->
            if ("?ids=102&" in url) {
                catalogAttempts++
                AmpApiHttpResponse(503, null)
            } else validAnalysisResponse(url)
        }
        refreshAt(189_499)
        completeAnalysis()
        val candidate = player.candidate!!
        assertNull(candidate.decision)
        assertFalse(candidate.declined)
        assertTrue(candidate.nextReadMs < Long.MAX_VALUE)
        advanceBackoff()
        refreshAt(189_501)
        assertTrue(candidate.declined)
        assertEquals(Long.MAX_VALUE, candidate.nextReadMs)
        assertEquals(1, catalogAttempts)
    }

    @Test fun pendingReadRetainsTheFallbackAlreadyScheduledEarlierInTheSong() {
        var catalogAttempts = 0
        prepareAnalysis { url ->
            if ("?ids=102&" in url) {
                catalogAttempts++
                AmpApiHttpResponse(503, null)
            } else validAnalysisResponse(url)
        }
        refreshAt(171_500)
        completeAnalysis()
        val candidate = player.candidate!!
        val fallback = candidate.decision!!
        assertTrue(fallback.fallback)

        advanceBackoff()
        refreshAt(189_499)
        completeAnalysis()
        assertEquals(2, catalogAttempts)
        assertSame(fallback, candidate.decision)
        assertFalse(candidate.declined)
        advanceBackoff()
        refreshAt(189_501)
        assertSame(fallback, candidate.decision)
        assertEquals(Long.MAX_VALUE, candidate.nextReadMs)
        assertEquals(2, catalogAttempts)
    }

    @Test fun lateResultRetiresAnArmedPairWhenTheNextOccurrenceHasTheSameCatalogId() {
        prepareAnalysis(::validAnalysisResponse)
        refreshAt(171_500)
        completeAnalysis(deliver = false)
        val old = player.candidate!!
        old.armedLead = Deck(a, a, processor(a).apply { armed = true })
        val replacement = Host(3, catalogId = "102")
        host.next = replacement
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(old.decision)
        assertNull(player.candidate)
        assertFalse(processor(a).armed)
        assertEquals(1, host.invalidations)

        a.next = replacement
        refreshAt(171_500)
        completeAnalysis()
        val current = player.candidate!!
        assertEquals(PairId(1, 3), current.id)
        assertEquals(old.follow.catalog, current.follow.catalog)
        assertEquals(CupertinoAutoMixSource.BeatMatched, current.decision!!.source)
    }

    private fun prepareAnalysis(respond: (String) -> AmpApiHttpResponse?) {
        val epoch = 1_700_000_000_000L
        val token = AppleMusicDeveloperTokenProviderTest.fakeJwt("TEAM", epoch / 1000 + 86_400)
        analysisClient = AppleMusicAutoMixAnalysisClient(
            tokenProvider = AppleMusicDeveloperTokenProvider(
                httpGet = { _, _ -> """var t="$token";""" }, clockMs = { epoch }, logger = {},
            ),
            storefrontProvider = AppleMusicStorefrontProvider(observedStorefront = { "us" }, logger = {}),
            httpClient = { url, _ -> respond(url) }, clockMs = SystemClock::elapsedRealtime, missBackoffMs = 100, logger = {},
        )
        styleCatalog = StyleCatalog.loadFromClasspath()
        player.handler = Handler(Looper.getMainLooper())
        a.next = b
        b.state = 0
        host.renderers = arrayOf(a, b)
        for (renderer in host.renderers) processors()[renderer] = AutoMixDeckAudioProcessorTest().createProcessor().first
    }

    private fun refreshAt(positionMs: Long) {
        host.enginePosition = positionMs * 1_000
        AutoMixPlayback::class.java.getDeclaredMethod("refreshCandidate", Player::class.java, Long::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(playback, player, SystemClock.elapsedRealtime())
    }

    @Suppress("UNCHECKED_CAST")
    private fun processors() = AutoMixPlayback::class.java.getDeclaredField("processors").apply { isAccessible = true }
        .get(playback) as ConcurrentHashMap<Any, AutoMixDeckAudioProcessor>

    private fun processor(renderer: Host) = processors().getValue(renderer)

    private fun completeAnalysis(deliver: Boolean = true) {
        // Wait for the two fetches and then for the planner they enqueue.
        repeat(2) { worker.submit {}.get(5, TimeUnit.SECONDS) }
        if (deliver) shadowOf(Looper.getMainLooper()).idle()
    }

    private fun advanceBackoff() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))

    private fun catalogResponse(id: String, genre: Int? = 18, smart: Boolean = true): AmpApiHttpResponse {
        val genres = if (genre == null) "" else """{"id":"34","type":"genres"},
            {"id":"$genre","type":"genres","attributes":{"parentId":"34"}}"""
        return AmpApiHttpResponse(200, """{"data":[{"id":"$id","type":"songs",
            "attributes":{"durationInMillis":200000,"supportsSmartTransitions":$smart},
            "relationships":{"raw-genres":{"data":[$genres]}}}]}""")
    }

    private fun validAnalysisResponse(url: String): AmpApiHttpResponse {
        if ("?ids=" in url) return catalogResponse(url.substringAfter("?ids=").substringBefore('&'))
        if ("/audio-analysis?" in url) return AmpApiHttpResponse(200, """{"data":[{"attributes":{
            "beats":{"beatsInMilliseconds":[0,500]},"bpm":{"main":120},
            "key":{"main":{"tonic":"D","mode":"minor"}},"vocalActivity":[]}}]}""")
        val lead = "/songs/101/" in url
        val bars = if (lead) 96 else 40
        val sections = if (lead) setOf(0, 8, 80, 96) else setOf(3)
        val times = (0..bars * 4).joinToString { (it * 0.5).toString() }
        val scores = (0..bars * 4).joinToString {
            when {
                it % 4 != 0 -> "200"
                it / 4 in sections -> "800"
                else -> "400"
            }
        }
        return AmpApiHttpResponse(200, """{"data":[{"type":"flexml-analysis","attributes":{"videoEvents":{
            "timeInSeconds":[$times],"score":[$scores]}}}]}""")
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
        val follow = mix.b.proc
        val chain = follow.proxy as AutoMixDeckAudioProcessorTest.Processor
        chain.configure(AutoMixDeckAudioProcessorTest.Format(48_000, 2, AutoMixPcmEncoding.PCM_FLOAT))
        chain.flush()
        follow.arm(AutoMixDeckAudioProcessorTest().incomingPitchTailDecision(), outgoing = false)
        follow.anchorIfNeeded(0, 0)
        repeat(16) { queueStereo(chain, 1024) }
        assertTrue(follow.isTimePitchEngaged)
        assertNotNull(follow.effectState.pitchRateLane)
        player.mix = mix
        host.current = b
        host.phase = Host.phaseIn
        var attempts = 0
        host.release = {
            assertSame(mix, player.mix)
            assertEquals(0f, a.gain)
            assertEquals(1f, b.gain)
            assertNull(follow.effectState.pitchRateLane)
            assertFalse(follow.hasIncomingPitchTail)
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

    @Test fun hostGainsFollowEachDecksActualDspAndKeepPrerollSilent() {
        val envelope = AutoMixPlayback::class.java.getDeclaredMethod(
            "applyEnvelope", Mix::class.java, Double::class.javaPrimitiveType, Double::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        val fixture = AutoMixDeckAudioProcessorTest()
        val format = AutoMixDeckAudioProcessorTest.Format(48_000, 2, AutoMixPcmEncoding.PCM_FLOAT)
        val outgoingRamps = listOf(ResolvedRamp("RECEIVE_MIXER", "out_gain", 58.0, 60.0, 1.0, 0.0, Curve.LINEAR))
        val incomingRamps = listOf(ResolvedRamp("RECEIVE_MIXER", "out_gain", 0.0, 2.0, 0.0, 1.0, Curve.LINEAR))
        val filters = AutoMixStyleFilters(2.0, AutoMixLaneFilter(), AutoMixLaneFilter(), outgoingRamps, incomingRamps)
        for (core in PlannerCore.entries) {
            val (lead, leadChain) = fixture.createProcessor()
            val (follow, followChain) = fixture.createProcessor()
            val base = fixture.incomingPitchTailDecision()
            val decision = base.copy(core = core, plan = base.plan.copy(
                outgoingStartMs = 58_000, durationMs = 2_000, styleFilters = filters,
                outgoingRateLane = null, incomingRateLane = null, incomingStartRate = 1f,
                styleGains = AutoMixStyleGains(listOf(DualLaneMixPoint(0.0, 0.7, 0.1), DualLaneMixPoint(2.0, 0.1, 0.5)),
                    usesOutgoing = true, usesIncoming = true),
            ))
            lead.arm(decision, outgoing = true)
            follow.arm(decision, outgoing = false)
            if (core == PlannerCore.CORE26) {
                lead.filterState.armSchedule(filters, filters.outgoing, outgoingRamps, 58_000, 60_000, true, true)
                follow.filterState.armSchedule(filters, filters.incoming, incomingRamps, 0, 2_000, true, true)
            }
            val mix = Mix(id, decision, false, a, b, Deck(a, a, lead), Deck(b, b, follow),
                58.0, 0.0, 0, 1, 60.0, 60.0, 0, 0, false).apply { progress = 0.5 }
            fun checkGains(outgoing: Float, incoming: Float) {
                envelope.invoke(playback, mix, 59.0, 1.0)
                assertEquals("$core A", outgoing, a.gain, 1e-6f)
                assertEquals("$core B", incoming, b.gain, 1e-6f)
            }

            checkGains(0.4f, 0.3f)
            leadChain.configure(format)
            leadChain.flush()
            lead.anchorIfNeeded(10_000_000, 59_000_000)
            queueStereo(leadChain, 128)
            checkGains(1f, 0.3f)
            followChain.configure(format)
            followChain.flush()
            follow.anchorIfNeeded(10_000_000, 1_000_000)
            checkGains(1f, 0.3f)
            mix.inPreRoll = true
            checkGains(1f, 0f)
            queueStereo(followChain, 128)
            checkGains(1f, 0f)
            mix.inPreRoll = false
            checkGains(1f, 1f)
            followChain.flush()
            checkGains(1f, 0.3f)
        }
    }

    @Test fun normalHandoffKeepsIncomingPitchThroughFadeResetAndDisableClearsIt() {
        val fixture = AutoMixDeckAudioProcessorTest()
        val (lead, leadChain) = fixture.createProcessor()
        val (follow, followChain) = fixture.createProcessor()
        val base = fixture.incomingPitchTailDecision()
        val decision = base.copy(plan = base.plan.copy(outgoingStartMs = 58_000, durationMs = 400))
        val format = AutoMixDeckAudioProcessorTest.Format(48_000, 2, AutoMixPcmEncoding.PCM_FLOAT)
        for (chain in listOf(leadChain, followChain)) {
            chain.configure(format)
            chain.flush()
        }
        a.sinkConfiguration = a
        b.sinkConfiguration = b
        lead.arm(decision, outgoing = true)
        follow.arm(decision, outgoing = false)
        follow.anchorIfNeeded(0, 0)
        repeat(20) { queueStereo(followChain, 1024) }
        assertTrue(follow.isTimePitchEngaged)
        val now = SystemClock.elapsedRealtime()
        val mix = Mix(id, decision, false, a, b, Deck(a, a, lead), Deck(b, b, follow),
            58.0, 0.0, now, 1, 60.0, 60.0, 0, 0, false).apply { handedOff = true; lastTick = now - 20 }
        player.mix = mix
        player.handedOffPeriodId = b.periodId
        host.current = b
        host.phase = Host.phaseIn
        a.positionUs = 58_400_000
        b.positionUs = 400_000

        AutoMixPlayback::class.java.getDeclaredMethod("tick", Player::class.java, Mix::class.java)
            .apply { isAccessible = true }.invoke(playback, player, mix)
        assertSame(Host.phaseComplete, host.phase)
        assertEquals(0f, a.gain)
        assertEquals(1f, b.gain)
        assertFalse(follow.postPitch)
        assertTrue(follow.hasIncomingPitchTail)
        assertSame(decision.plan.incomingRateLane, follow.effectState.pitchRateLane)

        a.state = 0
        playback.resetDsp(player)
        assertNull(player.mix)
        assertSame(b.periodId, player.handedOffPeriodId)
        assertTrue(follow.hasIncomingPitchTail)
        assertSame(follow, player.releasedPitchTail?.processor)

        playback.abort(player, "disabled", blockPair = false)
        assertNull(player.releasedPitchTail)
        assertFalse(follow.hasIncomingPitchTail)
        assertNull(follow.effectState.pitchRateLane)
        assertEquals(1f, follow.effectState.pitchFallbackRate, 0f)
    }

    private fun queueStereo(processor: AutoMixDeckAudioProcessorTest.Processor, frames: Int) {
        val pcm = ByteBuffer.allocateDirect(frames * 8).order(ByteOrder.nativeOrder())
        repeat(frames * 2) { pcm.putFloat(0.5f) }
        pcm.flip()
        processor.queueInput(pcm)
        processor.getOutput()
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
