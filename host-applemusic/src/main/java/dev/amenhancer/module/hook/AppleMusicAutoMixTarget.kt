package dev.amenhancer.module.hook

import android.app.Application
import android.graphics.Color
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import dev.amautomix.automix.bridge.AppleAudioAnalysis
import dev.amautomix.automix.bridge.CupertinoAutoMixBridge
import dev.amautomix.automix.bridge.CupertinoAutoMixDecision
import dev.amautomix.automix.bridge.CupertinoAutoMixSource
import dev.amautomix.automix.bridge.CupertinoTrack
import dev.amautomix.automix.bridge.SmartAutoMixPlan
import dev.amautomix.automix.bridge.autoMixEffectAt
import dev.amautomix.automix.bridge.autoMixFilterAt
import dev.amautomix.automix.bridge.autoMixLaneProgress
import dev.amautomix.automix.bridge.autoMixRateLaneTransitionSec
import dev.amautomix.automix.bridge.autoMixStyleGainsAt
import dev.amautomix.automix.bridge.autoMixTempoRate
import dev.amautomix.automix.bridge.equalPowerGains
import dev.amautomix.automix.catalog.StyleCatalog
import dev.amautomix.automix.dsp.AutoMixEffectState
import dev.amautomix.automix.dsp.AutoMixPcmEncoding
import dev.amautomix.automix.planner.PlannerCore
import dev.amenhancer.host.applemusic.AppleMusicHostProfile
import dev.amenhancer.host.applemusic.AppleMusicHostProfiles
import dev.amenhancer.module.automix.AutoMixProgressMorph.Phase
import dev.amenhancer.module.automix.AutoMixProgressMorph.Stamp
import dev.amenhancer.module.model.AutoMixAlgorithm
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToLong

private val AutoMixAlgorithm.plannerCore: PlannerCore
    get() = when (this) {
        AutoMixAlgorithm.CORE27 -> PlannerCore.CORE27
        AutoMixAlgorithm.CORE26 -> PlannerCore.CORE26
    }

internal class AppleMusicAutoMixTarget(
    private val application: Application,
    private val profile: AppleMusicHostProfile,
    private val loader: ClassLoader,
    private var initialEnabled: Boolean,
    private var initialAlgorithm: AutoMixAlgorithm,
) : AutoMixTarget {
    private var session: AutoMixPlayback? = null
    fun observeVisual(coordinator: View, listener: ((AutoMixVisualSample) -> Unit)?) {
        session?.visual?.observe(coordinator, listener)
    }

    val installed get() = session != null
    val currentVisual get() = session?.visual?.latest

    fun handoffPositionMs(queueId: Long) = session?.handoffPositionMs(queueId)

    override fun install(): TargetCapabilityInstall {
        val contract = AppleMusicHostProfiles.autoMixMembers(profile)
            ?: return TargetCapabilityInstall.Unsupported("AutoMix has no exact host contract")
        val catalogText = AppleMusicHostProfiles.readPackagedResource(StyleCatalog.DEFAULT_RESOURCE_PATH)
            ?: return TargetCapabilityInstall.Degraded("AutoMix stylesheet resource unavailable")
        val scope = HookRegistrationScope()
        return runCatching {
            val catalog = StyleCatalog.parse(catalogText)
            val analysisClient = AppleMusicAutoMixAnalysisClient(
                tokenProvider = AppleMusicDeveloperTokenProvider.forContext(application),
                storefrontProvider = AppleMusicStorefrontProvider(profile, loader),
            )
            val standalone = profile.document.optJSONObject("standalonePlayer")?.takeIf { it.has("musicVideo") }
            val members = FragmentProfileMembers(loader, contract, "autoMix", FragmentMemberRequirements())
            val main = Handler(Looper.getMainLooper())
            val visual = AutoMixVisualSamples { main.post(it) }
            val videoKind = standalone?.let { members.method("isMediaKindVideo") }
            val playback = AutoMixPlayback(
                members, scope, visual, initialEnabled, initialAlgorithm.plannerCore, videoKind, catalog, analysisClient,
            )
            playback.install()
            scope.activate()
            session = playback
            TargetCapabilityInstall.Active("AutoMix installed for ${profile.id}")
        }.getOrElse {
            scope.close()
            TargetCapabilityInstall.Degraded("AutoMix installation failed: ${it.message}")
        }
    }

    override fun configure(enabled: Boolean, algorithm: AutoMixAlgorithm) {
        initialEnabled = enabled
        initialAlgorithm = algorithm
        session?.configure(enabled, algorithm.plannerCore)
    }
}

/** Analysis runs on a background worker. Plans and playback hooks run on Exo's looper. */
internal class AutoMixPlayback(
    private val members: FragmentProfileMembers,
    private val scope: HookRegistrationScope,
    val visual: AutoMixVisualSamples,
    @Volatile private var enabled: Boolean,
    @Volatile private var core: PlannerCore,
    private val videoKind: Method?,
    private val catalog: StyleCatalog,
    private val analysisClient: AppleMusicAutoMixAnalysisClient,
    private val worker: ExecutorService = ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS, ArrayBlockingQueue(4), { work ->
        Thread(work, "AM++ AutoMix analysis").apply { isDaemon = true }
    }).apply { allowCoreThreadTimeOut(true) },
) {
    data class Track(val uid: Long, val item: Any, val catalog: String?, val durationMs: Long) {
        val durationSec: Double get() = durationMs / 1_000.0

        fun input(song: AutoMixCatalogSong?, observedMs: Long?) = CupertinoTrack(
            apple = null,
            durationMs = song?.durationMs ?: durationMs,
            observedAssetDurationMs = observedMs ?: durationMs,
            genreTree = song?.genreTree,
            supportsSmartTransitions = song?.supportsSmartTransitions,
        )
    }

    data class PlanningInputs(
        val outgoing: CupertinoTrack,
        val incoming: CupertinoTrack,
        val core: PlannerCore,
        val catalogPending: Boolean = false,
        val catalogMissing: Boolean = false,
    ) {
        val catalogVeto: Boolean get() = outgoing.supportsSmartTransitions == false ||
            incoming.supportsSmartTransitions == false || outgoing.genreTree?.allowed == false ||
            incoming.genreTree?.allowed == false

        fun plan(catalog: StyleCatalog, positionMs: Long, logger: ((String) -> Unit)? = null) =
            CupertinoAutoMixBridge.planWithFallback(
                outgoing, incoming, catalog, core = core, currentOutgoingPositionMs = positionMs, logger = logger,
                maxTempoStretchRatio = MAX_TEMPO_STRETCH_RATIO,
            )

        // Core 27's own fallback was evaluated by planWithFallback, including its safety margin.
        fun emergency(catalog: StyleCatalog, positionMs: Long) = if (core == PlannerCore.CORE27) null else
            CupertinoAutoMixBridge.fallbackPlan(
                outgoing, incoming, catalog, core = core, currentOutgoingPositionMs = positionMs, allowLateStart = true,
            )
    }

    data class PairId(val lead: Long, val follow: Long)
    data class PreRollWindow(
        val songSec: Double,
        val effectiveIncomingStartSec: Double,
        val triggerOutgoingSec: Double,
    )

    class Candidate(val id: PairId, var lead: Track, var follow: Track, val core: PlannerCore) {
        var decision: CupertinoAutoMixDecision? = null
        var analysisRunning = false
        var declined = false
        @Volatile var positionMs = 0L
        var nextReadMs = 0L
        var inputs: PlanningInputs? = null
        var reselected = false
        var repositioned = false
        var positioned = false
        var alternateSelected = false
        var armedLead: Deck? = null
        var armedDecision: CupertinoAutoMixDecision? = null

        fun prepareInputs(
            leadMs: Long?, followMs: Long?, executor: Executor, fetchCatalog: (String) -> AutoMixLookup<AutoMixCatalogSong>,
        ): CompletableFuture<PlanningInputs> {
            val a = lead
            val b = follow

            if (core == PlannerCore.CORE26) {
                // Duration-only emergency fades can start while audio analysis is still running.
                val legacy = PlanningInputs(a.input(null, leadMs), b.input(null, followMs), core)
                inputs = legacy
                return CompletableFuture.completedFuture(legacy)
            }
            return CompletableFuture.supplyAsync({
                val outgoing = a.catalog?.let(fetchCatalog) ?: AutoMixLookup.Missing()
                val incoming = b.catalog?.let(fetchCatalog) ?: AutoMixLookup.Missing()
                PlanningInputs(
                    a.input(outgoing.value, leadMs), b.input(incoming.value, followMs), core,
                    catalogPending = outgoing is AutoMixLookup.Pending || incoming is AutoMixLookup.Pending,
                    catalogMissing = outgoing is AutoMixLookup.Missing || incoming is AutoMixLookup.Missing,
                )
            }, executor)
        }
    }

    private data class CandidatePlan(
        val inputs: PlanningInputs,
        val decision: CupertinoAutoMixDecision?,
        val waitingForInputs: Boolean,
    )

    class Deck(val renderer: Any, val sink: Any, val proc: AutoMixDeckAudioProcessor)
    private class SinkBinding(
        val player: Player,
        val renderer: Any,
        val rendererIndex: Int,
        val proc: AutoMixDeckAudioProcessor,
    )

    class Mix(
        val id: PairId,
        val decision: CupertinoAutoMixDecision,
        val late: Boolean,
        val lead: Any,
        val follow: Any,
        val a: Deck,
        val b: Deck,
        val leadStartSec: Double,
        val followStartSec: Double,
        var startedMs: Long,
        val serial: Long,
        val leadDuration: Double,
        val followDuration: Double,
        val leadColor: Int,
        val followColor: Int,
        var inPreRoll: Boolean,
    ) {
        val plan: SmartAutoMixPlan get() = decision.plan
        // The host fade and metadata handoff span only the interval where both decks play.
        val durationSec = (plan.durationMs / 1_000.0 - plan.incomingDelaySec).coerceAtLeast(0.3)
        val entranceSec = plan.incomingTriggerSongSec
        val outgoingSpanMs: Long get() = (if (plan.outgoingSpanMs > 0L) plan.outgoingSpanMs else plan.durationMs).coerceAtLeast(300L)
        val incomingSpanMs: Long get() = (if (plan.incomingSpanMs > 0L) plan.incomingSpanMs else plan.durationMs).coerceAtLeast(300L)
        val leadStartMs: Long get() = (leadStartSec * 1_000.0).roundToLong()
        val followStartMs: Long get() = (followStartSec * 1_000.0).roundToLong()

        var started = false
        var progress = 0.0
        var lastTick = 0L
        var lastAdvance = startedMs
        var handedOff = false
        var completedNormally = false
        var tailDraining = false
        var tailDeadlineMs = 0L
        var paused = false
        var pausedAtMs = 0L
        var refreshVisual = false
        var lastVisual: AutoMixVisualSample? = null
        var playoutAligned = false

        fun progressAt(aPosSec: Double, bPosSec: Double): Double {
            val outTime = autoMixRateLaneTransitionSec(plan.outgoingRateLane, aPosSec)
            val inTime = autoMixRateLaneTransitionSec(plan.incomingRateLane, bPosSec)
            return if (outTime != null && inTime != null) {
                (min(outTime, inTime) - plan.incomingDelaySec) / durationSec
            } else {
                min((aPosSec - leadStartSec) / (outgoingSpanMs / 1_000.0),
                    (bPosSec - followStartSec) / (incomingSpanMs / 1_000.0))
            }.coerceIn(0.0, 1.0)
        }

        fun advance(rawProgress: Double, endOfLead: Boolean, now: Long): String? {
            if (rawProgress > progress + 0.0001) {
                progress = rawProgress
                lastAdvance = now
            }
            if (endOfLead && progress < 0.9) return "leadEnded"
            if (endOfLead && progress < 1.0) {
                progress = 1.0
                lastAdvance = now
            }
            // CORE26 duration is song time. A slowing deck can exceed it without stalling.
            return if (now - lastAdvance > 900L) "clockStalled" else null
        }

        fun pause(now: Long): Boolean {
            if (paused) return false
            paused = true
            pausedAtMs = now
            return true
        }

        fun resume(now: Long): Long {
            if (!paused) return 0L
            val pausedDeltaMs = (now - pausedAtMs).coerceAtLeast(0L)
            paused = false
            pausedAtMs = 0L
            startedMs += pausedDeltaMs
            lastAdvance += pausedDeltaMs
            lastTick = 0L
            if (tailDeadlineMs > 0L) tailDeadlineMs += pausedDeltaMs
            refreshVisual = true
            return pausedDeltaMs
        }
    }

    data class ReleasedPitchTail(val followUid: Long, val processor: AutoMixDeckAudioProcessor)

    class Player(val host: Any, val control: Any) {
        @Volatile var candidate: Candidate? = null
        @Volatile var handler: Handler? = null
        @Volatile var mix: Mix? = null
        @Volatile var handedOffPeriodId: Any? = null
        var engine: Any? = null
        var queue: Any? = null
        var blocked: PairId? = null
        var releasedPitchTail: ReleasedPitchTail? = null
        var nextRefresh = 0L
        val events = LinkedHashMap<PairId, MutableSet<String>>()
    }

    private val players = ConcurrentHashMap<Any, Player>()
    private val queues = ConcurrentHashMap<Any, Player>()
    private val processors = ConcurrentHashMap<Any, AutoMixDeckAudioProcessor>()
    private val sinkBindings = ConcurrentHashMap<Any, SinkBinding>()

    private val idle = read("phaseIdle", null)
    private val fadeOut = read("phaseOut", null)
    private val fadeIn = read("phaseIn", null)
    private val completed = read("phaseComplete", null)

    // Cached reflection handles for hot audio/clock hooks (zero per-buffer lookup allocation).
    private val periodTimeMethod = members.method("periodTime")
    private val playingMethod = members.method("playing")
    private val readingMethod = members.method("reading")
    private val holderIndexMethod = members.method("holderIndex")
    private val holderNextMethod = members.method("holderNext")

    // Only used to verify a local lyric supplier when the browser extrapolates at a different rate.
    fun handoffPositionMs(queueId: Long): Long? {
        for (player in players.values) {
            val id = player.handedOffPeriodId ?: continue
            if (read("periodUid", id) != queueId) continue
            val info = read("engineInfo", player.engine)
            if (read("playbackPeriodId", info) == id) {
                return (read("playbackPosition", info) as Long).takeIf { it >= 0L }?.div(1_000L)
            }
        }
        return null
    }

    fun install() {
        scope.onClose { worker.shutdownNow() }
        scope.onClose(visual::clear)
        after("createFadeControl") { p ->
            val control = p.result ?: return@after
            val player = registerPlayer(p.args[0]!!, control)
            val renderers = p.args[2] as Array<*>
            for ((index, renderer) in renderers.withIndex()) {
                if (renderer == null) continue
                val proc = processors[renderer] ?: continue
                val sink = read("nativeSink", renderer) ?: continue
                sinkBindings[sink] = SinkBinding(player, renderer, index, proc)
            }
        }
        after("processors") { p ->
            val proc = AutoMixDeckAudioProcessor(members)
            processors[p.thisObject!!] = proc
            p.result = appendProcessor(p.result as Array<*>, proc.proxy)
        }
        hook(members.constructor("renderer"), false) { p ->
            val renderer = p.thisObject!!
            val proc = processors[renderer] ?: return@hook
            val sink = read("nativeSink", renderer)!!
            val floatProcessors = read("floatProcessors", sink) as Array<*>
            write("floatProcessors", sink, appendProcessor(floatProcessors, proc.proxy))
        }
        before("sinkHandleBuffer") { p ->
            val sink = p.thisObject ?: return@before
            val binding = sinkBindings[sink] ?: return@before
            if (binding.proc.isAnchoredAndEntered) return@before
            val presUs = p.args[1] as? Long ?: return@before
            if (AutoMixDeckAudioProcessor.isUnset(presUs)) return@before
            val holder = holderForBinding(binding) ?: return@before
            val contentUs = periodTimeMethod.invoke(holder, presUs) as Long
            binding.proc.anchorIfNeeded(presUs, contentUs)
        }
        after("rendererPosition") { p ->
            val proc = processors[p.thisObject] ?: return@after
            if (!proc.hasClockCorrection) return@after
            val raw = p.result as? Long ?: return@after
            p.result = proc.correctRendererPositionUs(raw)
        }
        after("windowChange") { p ->
            val control = read("fadeControl", p.thisObject) ?: return@after
            val player = players[control] ?: return@after
            player.handler?.post { player.nextRefresh = 0 }
        }
        before("work") { p -> onWork(p.thisObject!!) }
        after("sourceInfoRefreshed") { p ->
            // Exo has finished walking the holders, including any reading-period re-seek.
            val engine = p.thisObject!!
            val player = enginePlayer(engine) ?: return@after
            player.nextRefresh = 0
            if (enabled && player.engine === engine) onWork(engine)
        }
        after("following") { p -> preposition(p) }
        after("isEnabled") { p ->
            if (p.result == false && read("supportsFade", null) == true) {
                val player = players[p.thisObject] ?: return@after
                if (player.mix != null || (enabled && player.candidate?.declined == false)) p.result = true
            }
        }
        after("canFade") { p ->
            val player = players[p.thisObject] ?: return@after
            val candidate = player.candidate ?: return@after
            if (p.result == false && enabled && !candidate.declined && player.mix == null &&
                candidate.id.lead == uidOfHolder(p.args[0]) && candidate.id.follow == uidOfHolder(p.args[1]) &&
                read("prepared", p.args[0]) == true && read("prepared", p.args[1]) == true) {
                p.result = true
            }
        }
        before("nativeFadeOut") { p ->
            val player = players[p.thisObject] ?: return@before
            if (player.mix != null || (read("phase", player.control) === idle &&
                    player.candidate?.id?.lead == uidOfHolder(p.args[0]) && enabled)) p.result = null
        }
        before("startFade") { p -> start(p) }
        after("prepareFade") { p ->
            val player = players[p.thisObject] ?: return@after
            val mix = player.mix ?: return@after
            duringMix(player) {
                check(deck(player, mix.follow)?.renderer === mix.b.renderer)
                armIncomingDeck(mix.b, mix.decision, mix.inPreRoll)
                if (mix.inPreRoll) {
                    gain(mix.b, 0f)
                } else {
                    applyEnvelope(mix, contentPosition(mix.a, mix.lead), contentPosition(mix.b, mix.follow))
                }
            }
        }
        before("crossFade") { p ->
            val player = players[p.thisObject] ?: return@before
            val mix = player.mix ?: return@before
            p.result = null
            if (mix.paused) return@before
            duringMix(player) {
                if (mix.tailDraining) {
                    checkSmartTailCompletion(player, mix, SystemClock.elapsedRealtime())
                } else if (p.args[0] === mix.lead && p.args[1] === mix.follow) {
                    tick(player, mix)
                } else {
                    abort(player, "periodChanged")
                }
            }
        }
        before("handoff") { p ->
            val player = enginePlayer(p.thisObject!!) ?: return@before
            val mix = player.mix ?: return@before
            if (!mix.handedOff && read("phase", player.control) === fadeIn) duringMix(player) {
                if (call("playing", player.queue) === mix.lead && followChanged(player, mix)) {
                    p.result = null
                    abort(player, "queueChanged", blockPair = false)
                    return@duringMix
                }
                call("resetClock", read("engineClock", p.thisObject), position(mix.b))
            }
        }
        after("handoff") { p ->
            val player = enginePlayer(p.thisObject!!) ?: return@after
            val mix = player.mix ?: return@after
            if (!mix.handedOff && call("playing", player.queue) === mix.follow) duringMix(player) {
                mix.handedOff = true
                player.candidate = null
                player.handedOffPeriodId = read("periodId", read("periodInfo", mix.follow))
                val now = SystemClock.uptimeMillis()
                mix.lastVisual?.let { sample ->
                    val handoff = sample.copy(stamp = Stamp(mix.serial, Phase.HandedOff, now), handoffMs = now)
                    mix.lastVisual = handoff
                    visual.publish(handoff)
                }
            }
        }
        after("resetFade") { p -> players[p.thisObject]?.let { resetDsp(it) } }
        before("playWhenReady") { p ->
            val playWhenReady = p.args[0] as? Boolean ?: return@before
            val player = enginePlayer(p.thisObject!!) ?: return@before
            val mix = player.mix ?: return@before
            val now = SystemClock.elapsedRealtime()
            if (!playWhenReady) {
                if (mix.pause(now)) event(player, mix.id, "pause")
            } else if (mix.paused) {
                val delta = mix.resume(now)
                event(player, mix.id, "resume", fields = "pausedMs=$delta")
            }
        }
        before("seekInternal") { p ->
            val player = enginePlayer(p.thisObject!!) ?: return@before
            if (player.mix != null) abort(player, "seek", blockPair = false)
            clearReleasedPitchTail(player)
            // The host seek rebuilds the queue. Retire the object captured by the analysis worker.
            disarmCandidateLead(player.candidate, recoverOutGain = true)
            player.candidate = null
            player.handedOffPeriodId = null
            player.blocked = null
            player.nextRefresh = 0
        }
        before("setRepeat") { p ->
            val engine = p.thisObject!!
            if (read("engineRepeat", engine) != p.args[0]) {
                enginePlayer(engine)?.let { abort(it, "repeatChanged", blockPair = false) }
            }
        }
        before("setShuffle") { p ->
            val engine = p.thisObject!!
            if (read("engineShuffle", engine) != p.args[0]) {
                enginePlayer(engine)?.let { abort(it, "shuffleChanged", blockPair = false) }
            }
        }
        before("engineReset") { p ->
            enginePlayer(p.thisObject!!)?.let { player ->
                player.handedOffPeriodId = null
                disarmCandidateLead(player.candidate, recoverOutGain = false)
                resetDsp(player, normalFadeReset = false)
                player.candidate = null
            }
        }
        before("setMode") { p ->
            if (call("mode", p.thisObject) != p.args[0]) {
                players[p.thisObject]?.let { player ->
                    post(player) { abort(player, "hostModeChanged", blockPair = false) }
                }
            }
        }
        after("release") { p ->
            val player = enginePlayer(p.thisObject!!) ?: return@after
            disarmCandidateLead(player.candidate, recoverOutGain = false)
            player.candidate = null
            resetDsp(player, normalFadeReset = false)
            player.queue?.let { queues.remove(it) }
            players.remove(player.control)
            for (renderer in renderers(player)) {
                if (renderer == null) continue
                processors.remove(renderer)
                read("nativeSink", renderer)?.let { sinkBindings.remove(it) }
            }
        }
    }

    private fun holderForBinding(binding: SinkBinding): Any? {
        val mix = binding.player.mix
        if (mix != null) {
            if (mix.a.renderer === binding.renderer) return mix.lead
            if (mix.b.renderer === binding.renderer) return mix.follow
        }
        val queue = binding.player.queue ?: return null
        val playing = playingMethod.invoke(queue)
        if (playing != null && (holderIndexMethod.invoke(playing) as Int) == binding.rendererIndex) return playing
        val reading = readingMethod.invoke(queue)
        if (reading != null && reading !== playing &&
            (holderIndexMethod.invoke(reading) as Int) == binding.rendererIndex) return reading
        val next = playing?.let { holderNextMethod.invoke(it) }
        if (next != null && next !== reading &&
            (holderIndexMethod.invoke(next) as Int) == binding.rendererIndex) return next
        return null
    }

    fun registerPlayer(host: Any, control: Any) = Player(host, control).also { players[control] = it }

    fun configure(enabled: Boolean, core: PlannerCore) {
        this.core = core
        this.enabled = enabled
        if (!enabled) visual.clear()
        for (player in players.values) post(player) {
            if (!enabled) {
                abort(player, "disabled", blockPair = false)
            } else if (player.mix == null) {
                // A running mix owns its decks and positioned period until native release.
                val candidate = player.candidate
                if (candidate != null && candidate.core != core) cancelCandidate(player, candidate)
                player.blocked = null
                player.nextRefresh = 0
            }
        }
    }

    private fun appendProcessor(existing: Array<*>, proxy: Any): Any {
        val expanded = java.lang.reflect.Array.newInstance(existing.javaClass.componentType!!, existing.size + 1)
        System.arraycopy(existing, 0, expanded, 0, existing.size)
        java.lang.reflect.Array.set(expanded, existing.size, proxy)
        return expanded
    }

    private fun onWork(engine: Any) {
        if (!enabled && queues.isEmpty()) return
        val player = enginePlayer(engine) ?: return
        if (player.engine !== engine) {
            clearReleasedPitchTail(player)
            player.queue?.let { queues.remove(it) }
            player.engine = engine
            player.queue = read("engineQueue", engine)!!.also { queues[it] = player }
            player.handler = Handler(Looper.myLooper()!!)
        }
        if (!enabled) {
            if (player.candidate != null || player.mix != null || player.releasedPitchTail != null) {
                abort(player, "disabled", blockPair = false)
            }
            return
        }
        player.releasedPitchTail?.let { tail ->
            if (!tail.processor.hasIncomingPitchTail) {
                player.releasedPitchTail = null
            } else {
                val playingUid = uidOfHolder(call("playing", player.queue))
                if (playingUid != null && playingUid != tail.followUid) clearReleasedPitchTail(player)
            }
        }
        val mix = player.mix
        if (mix != null) {
            val current = call("playing", player.queue)
            val item = videoKind?.let { call("currentItem", player.host)?.let { entry -> call("queueItem", entry) } }
            if (item != null && !isAudioTrack(item)) {
                abort(player, "videoTrack")
            } else if (mix.tailDraining) {
                if (current !== mix.follow) abort(player, "queueChanged")
                else if (!mix.paused) checkSmartTailCompletion(player, mix, SystemClock.elapsedRealtime())
            } else if (current !== mix.follow && (current !== mix.lead || followChanged(player, mix))) {
                abort(player, "queueChanged", blockPair = false)
            }
            return
        }
        if (read("enginePlaying", engine) != true) return
        val now = SystemClock.elapsedRealtime()
        if (now < player.nextRefresh) return
        player.nextRefresh = now + 250
        refreshCandidate(player, now)
    }

    private fun refreshCandidate(player: Player, now: Long) {
        val engine = player.engine!!
        val queue = player.queue!!
        val lead = call("playing", queue) ?: return
        val current = call("currentItem", player.host) ?: return
        if (call("queueId", current) != uidOfHolder(lead)) return
        val a = track(current)
        val entry = nextItem(player)
        val previous = player.candidate
        if (entry == null && previous != null && previous.id.lead == a?.uid &&
            !followRemoved(player, previous.id)) return
        val b = track(entry)
        val id = if (a != null && b != null) PairId(a.uid, b.uid) else null
        if (previous != null && id != previous.id) {
            cancelCandidate(player, previous, nextChanged = entry == null || call("queueId", entry) != previous.id.follow)
        }
        if (id == null || a == null || b == null || id == player.blocked || player.candidate?.declined == true) return
        val reason = when {
            a.uid == b.uid || read("engineRepeat", engine) == 1 -> "repeatOne"
            read("supportsFade", null) != true -> "hostUnavailable"
            call("sequential", null, a.item, b.item) == true -> "sequential"
            !seekable(engine, a.uid) -> "unseekableA"
            renderers(player).count { processors.containsKey(it) } < 2 -> "singleRenderer"
            deck(player, lead)?.let(::unsupportedPcm) == true -> "unsupportedPcmA"
            else -> null
        }
        if (reason != null) {
            event(player, id, "skip", reason)
            if (player.candidate != null) abort(player, reason, blockPair = false)
            return
        }
        val candidate = player.candidate ?: Candidate(id, a, b, core).also {
            player.blocked = null
            player.candidate = it
            event(player, id, "candidate")
        }
        // Keep the queue occurrence and plan while taking a fresh item snapshot for the next read.
        candidate.lead = a
        candidate.follow = b
        val pos = seconds(call("periodTime", lead, read("enginePosition", engine)) as Long)
        candidate.positionMs = (pos * 1_000.0).roundToLong()
        val following = call("holderNext", lead)?.takeIf { uidOfHolder(it) == b.uid }
        readCandidateAnalysis(player, candidate, now, lead, following)
        val decision = candidate.decision
        val plan = decision?.plan
        val preRoll = plan?.let(::preRollWindow)
        val follow = following ?: run {
            disarmCandidateLead(candidate, recoverOutGain = true)
            return
        }
        val alternate = selectableDeck(player, follow)
        candidate.alternateSelected = alternate != null
        val followStartSec = seconds(read("startPosition", read("periodInfo", follow)) as Long)
        // Arm outgoing DSP 3s ahead only after follow is on the alternate deck at the planned entry,
        // and only once per (deck, decision) so Smart 33/44 does not rebuild its reverb state every tick.
        val canArm = plan != null && preRoll != null && alternate != null &&
            abs(followStartSec - preRoll.effectiveIncomingStartSec) <= 0.12 &&
            pos >= min(plan.outgoingStartMs / 1_000.0, preRoll.triggerOutgoingSec) - 3.0
        val armed = candidate.armedLead
        val leadDeck = if (canArm || armed != null) deck(player, lead) else null
        if (armed != null && armed.proc !== leadDeck?.proc) disarmCandidateLead(candidate, recoverOutGain = true)
        if (canArm && leadDeck != null && candidate.armedDecision !== decision) {
            armOutgoingDeck(leadDeck, decision)
            candidate.armedLead = leadDeck
            candidate.armedDecision = decision
        }
        val triggerStart = preRoll?.triggerOutgoingSec ?: (candidate.lead.durationSec - 2.0).coerceAtLeast(0.0)
        val desiredIncomingStart = preRoll?.effectiveIncomingStartSec ?: 0.0
        val needsAlternate = alternate == null && !candidate.reselected && pos + 2.5 < duration(lead)
        val needsPosition = alternate != null && plan != null && desiredIncomingStart > 0.0 &&
            !candidate.positioned && !candidate.repositioned && pos + 2.5 < triggerStart
        if (read("prepared", follow) == true && seekable(engine, b.uid) &&
            call("reading", queue) === lead && read("phase", player.control) === idle &&
            (needsAlternate || needsPosition)) {
            candidate.reselected = candidate.reselected || needsAlternate
            candidate.repositioned = candidate.repositioned || needsPosition
            call("resetCaching", queue)
            call("invalidateNext", engine)
        }
    }

    private fun preposition(param: ModernMethodHook.MethodHookParam) {
        if (!enabled) return
        val player = queues[param.thisObject] ?: return
        val candidate = player.candidate ?: return
        val plan = candidate.decision?.plan ?: return
        val info = param.result ?: return
        val preRoll = preRollWindow(plan)
        val targetStartSec = preRoll.effectiveIncomingStartSec
        if (targetStartSec <= 0.0 || uidOfHolder(param.args[0]) != candidate.id.lead ||
            uidOf(info) != candidate.id.follow || call("isAd", read("periodId", info)) == true) return
        if (!candidate.positioned) {
            val engine = player.engine!!
            val pos = seconds(call("periodTime", param.args[0], read("enginePosition", engine)) as Long)
            if (!candidate.alternateSelected || pos + 2.5 >= preRoll.triggerOutgoingSec ||
                !seekable(engine, candidate.id.follow)) return
        }
        val followDur = seconds(read("periodDuration", info) as Long)
        val inSpanSec = ((if (plan.incomingSpanMs > 0L) plan.incomingSpanMs else plan.durationMs) / 1_000.0).coerceAtLeast(0.3)
        if (plan.incomingStartMs / 1_000.0 + inSpanSec + 0.25 > followDur) return
        param.result = call("copyStart", info, micros(targetStartSec))
        candidate.positioned = true
    }

    private fun start(param: ModernMethodHook.MethodHookParam) {
        val player = players[param.thisObject] ?: return
        val candidate = player.candidate
        val lead = param.args[0] ?: return
        val follow = param.args[1] ?: return
        if (!enabled || candidate == null || uidOfHolder(lead) != candidate.id.lead ||
            uidOfHolder(follow) != candidate.id.follow || read("phase", player.control) !== idle) {
            if (call("mode", player.control) == OFF) param.result = false
            return
        }
        val engine = player.engine ?: return
        param.result = false
        if (candidate.declined || candidate.core != core) return
        if (read("enginePlaying", engine) != true || read("playbackState", read("engineInfo", engine)) != 3) return

        val startPositionUs = read("startPosition", read("periodInfo", follow)) as Long
        val incomingActualSec = seconds(startPositionUs)
        val pos = seconds(call("periodTime", lead, param.args[2]) as Long)
        val now = SystemClock.elapsedRealtime()
        val leadDur = duration(lead)
        val remaining = leadDur - pos

        var decision = candidate.decision ?: run {
            if (remaining > EMERGENCY_FALLBACK_WINDOW_SEC) return
            val emergency = candidate.inputs?.emergency(catalog, (pos * 1_000.0).roundToLong()) ?: return
            candidate.decision = emergency
            emergency
        }

        var plan = decision.plan
        var preRoll = preRollWindow(plan)
        if (pos < preRoll.triggerOutgoingSec) return
        if (nextChanged(player, candidate.id)) {
            cancelCandidate(player, candidate, nextChanged = true)
            player.nextRefresh = 0
            return
        }

        val late = pos > preRoll.triggerOutgoingSec + 0.25
        val incomingMatched = abs(incomingActualSec - preRoll.effectiveIncomingStartSec) <= 0.12
        if (late || !incomingMatched) {
            if (incomingActualSec > 0.12) {
                skipStart(player, candidate, if (late) "latePositioned" else "incomingMismatch")
                return
            }
            val emergency = candidate.inputs?.emergency(catalog, (pos * 1_000.0).roundToLong())
                ?: return skipStart(player, candidate, "lateInsufficient")
            disarmCandidateLead(candidate, recoverOutGain = true)
            candidate.decision = emergency
            decision = emergency
            plan = emergency.plan
            preRoll = preRollWindow(plan)
            if (pos < preRoll.triggerOutgoingSec) return
        }

        val a = deck(player, lead)
        val b = selectableDeck(player, follow)
        val outgoingStartSec = if (late) pos else plan.outgoingStartMs / 1_000.0
        val incomingStartSec = plan.incomingStartMs / 1_000.0
        val reject = when {
            a?.let(::unsupportedPcm) == true -> "unsupportedPcmA"
            read("engineRepeat", engine) == 1 -> "repeatOne"
            !seekable(engine, candidate.id.follow) -> "unseekableB"
            !withinMedia(plan, lead, follow, outgoingStartSec, incomingStartSec) -> "mediaBounds"
            else -> null
        }
        if (reject != null) return skipStart(player, candidate, reject)
        if (a == null || b == null || a.renderer === b.renderer || !pcmReady(a) ||
            read("prepared", lead) != true || read("prepared", follow) != true ||
            (call("bufferedPosition", follow) as Long) < startPositionUs + 500_000L) {
            return skipStart(player, candidate, "decksNotReady")
        }

        val inPreRoll = preRoll.songSec > 0.0 && incomingActualSec < incomingStartSec - 0.005
        if (candidate.armedLead?.proc !== a.proc || candidate.armedDecision !== decision) {
            if (candidate.armedLead?.proc !== a.proc) disarmCandidateLead(candidate, recoverOutGain = true)
            armOutgoingDeck(a, decision)
        }
        armIncomingDeck(b, decision, inPreRoll)
        candidate.armedLead = null
        candidate.armedDecision = null

        call("setOffset", follow, (param.args[2] as Long) - startPositionUs)
        val mix = Mix(
            id = candidate.id,
            decision = decision,
            late = late,
            lead = lead,
            follow = follow,
            a = a,
            b = b,
            leadStartSec = outgoingStartSec,
            followStartSec = incomingStartSec,
            startedMs = now,
            serial = visual.nextSerial(),
            leadDuration = leadDur,
            followDuration = duration(follow),
            leadColor = artworkColor(candidate.lead),
            followColor = artworkColor(candidate.follow),
            inPreRoll = inPreRoll,
        )
        write("phase", player.control, fadeOut)
        player.mix = mix
        param.result = true
    }

    private fun skipStart(player: Player, candidate: Candidate, reason: String) {
        event(player, candidate.id, "skip", reason)
        if (candidate.armedLead != null || candidate.positioned) abort(player, reason)
    }

    private fun withinMedia(
        plan: SmartAutoMixPlan,
        lead: Any,
        follow: Any,
        outSec: Double,
        inSec: Double,
    ): Boolean {
        val outSpan = ((if (plan.outgoingSpanMs > 0L) plan.outgoingSpanMs else plan.durationMs) / 1_000.0).coerceAtLeast(0.3)
        val inSpan = ((if (plan.incomingSpanMs > 0L) plan.incomingSpanMs else plan.durationMs) / 1_000.0).coerceAtLeast(0.3)
        return outSec >= 0.0 && inSec >= 0.0 &&
            duration(lead) - outSec + 0.25 >= outSpan &&
            duration(follow) - inSec + 0.25 >= inSpan
    }

    private fun duration(holder: Any) = seconds(read("periodDuration", read("periodInfo", holder)) as Long)

    private fun tick(player: Player, mix: Mix) {
        if (mix.paused) return
        val now = SystemClock.elapsedRealtime()
        if (mix.tailDraining) {
            checkSmartTailCompletion(player, mix, now)
            return
        }
        val phase = read("phase", player.control)
        if (phase === completed || now - mix.lastTick < 20) return
        mix.lastTick = now
        val unsupportedA = unsupportedPcm(mix.a)
        if (unsupportedA || unsupportedPcm(mix.b)) {
            abort(player, if (unsupportedA) "unsupportedPcmA" else "unsupportedPcmB")
            return
        }
        if (!pcmReady(mix.a)) { abort(player, "leadNotReady"); return }
        if (!pcmReady(mix.b) || call("rendererReady", mix.b.renderer) != true) {
            if (mix.inPreRoll) gain(mix.b, 0f)
            if (now - mix.startedMs > 750) abort(player, "followNotReady")
            return
        }
        if (!mix.started) {
            mix.started = true
            val float = floatSides(mix.a, mix.b)
            event(player, mix.id, "plan", mix.decision.source.name, planDetails(mix.decision, float, mix.inPreRoll))
            event(player, mix.id, "start", "style=${mix.decision.styleId}")
        }
        val aPosSec = contentPosition(mix.a, mix.lead)
        tryAlignPlayout(mix, aPosSec)
        val bPosSec = contentPosition(mix.b, mix.follow)
        if (mix.inPreRoll) {
            if (aPosSec < mix.entranceSec - 0.005 && bPosSec < mix.followStartSec - 0.005) {
                applyEnvelope(mix, aPosSec, bPosSec)
                if (now - mix.startedMs > 1_000L) abort(player, "preRollStalled")
                else mix.lastAdvance = now
                return
            }
            mix.inPreRoll = false
            mix.lastAdvance = now
        }

        val rawProgress = mix.progressAt(aPosSec, bPosSec)
        val endOfLead = call("rendererEnded", mix.a.renderer) == true
        mix.advance(rawProgress, endOfLead, now)?.let { return abort(player, it) }

        applyEnvelope(mix, aPosSec, bPosSec)
        if (mix.progress >= 0.5 && phase === fadeOut) write("phase", player.control, fadeIn)
        if (mix.progress >= 0.999 && mix.handedOff) {
            mix.completedNormally = true
            endVisual(mix, Phase.Complete)
            finishIncomingDeck(mix.b)
            val smartTail = isSmartReverbStyle(mix.decision.styleId) &&
                mix.a.proc.smartState.active && !mix.a.proc.smartState.tailFinished
            if (smartTail) {
                mix.tailDraining = true
                mix.tailDeadlineMs = now + SMART_TAIL_HOLD_MS
                mix.a.proc.filterState.reset(recoverOutGain = false)
                mix.a.proc.effectState.reset()
                mix.a.proc.effectState.clearPitchPlan()
                gain(mix.a, 1f)
                event(player, mix.id, "smartTailHold", "style=${mix.decision.styleId}")
            } else {
                disarmDeck(mix.a, recoverOutGain = false, gain = 0f)
                write("phase", player.control, completed)
                event(player, mix.id, "complete")
            }
        } else {
            publishVisual(mix, aPosSec, bPosSec)
        }
    }

    private fun tryAlignPlayout(mix: Mix, aPosSec: Double) {
        if (mix.playoutAligned) return
        if (mix.decision.source != CupertinoAutoMixSource.BeatMatched) {
            mix.playoutAligned = true
            return
        }
        val followEnt = mix.b.proc.entranceOutFrame
        if (followEnt == AutoMixDeckAudioProcessor.ENTRANCE_UNSET) return
        val leadTrack = read("audioTrack", mix.a.sink) as? AudioTrack ?: return
        val followTrack = read("audioTrack", mix.b.sink) as? AudioTrack ?: return
        if (leadTrack.playState != AudioTrack.PLAYSTATE_PLAYING ||
            followTrack.playState != AudioTrack.PLAYSTATE_PLAYING) return
        val leadHead = leadTrack.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        val followHead = followTrack.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        if (followHead <= 0L) return
        val leadSr = leadTrack.sampleRate
        val followSr = followTrack.sampleRate
        if (leadSr <= 0 || followSr <= 0) return

        val leadTs = AudioTimestamp()
        val followTs = AudioTimestamp()
        val hasLeadTs = leadTrack.getTimestamp(leadTs)
        val hasFollowTs = followTrack.getTimestamp(followTs)
        val nowNs = System.nanoTime()
        val leadTsFrame = if (hasLeadTs) {
            interpolateTimestampFrame(leadTs.framePosition, leadTs.nanoTime, nowNs, leadSr)
        } else {
            Double.NaN
        }
        val followTsFrame = if (hasFollowTs) {
            interpolateTimestampFrame(followTs.framePosition, followTs.nanoTime, nowNs, followSr)
        } else {
            Double.NaN
        }
        val clock = selectPlayoutClock(leadHead, leadTsFrame, followHead, followTsFrame, followSr) ?: return

        val procLeadEnt = mix.a.proc.entranceOutFrame
        val emittedLead = mix.a.proc.emittedOutputFramesSinceFlush
        val useProc = isProcLeadEntranceTrusted(procLeadEnt, emittedLead, leadHead, leadSr)
        val leadEnt = if (useProc) {
            procLeadEnt
        } else if (leadTsFrame.isFinite()) {
            val outT = if (aPosSec >= mix.plan.outgoingStartMs / 1_000.0) {
                autoMixRateLaneTransitionSec(mix.plan.outgoingRateLane, aPosSec)
            } else {
                null
            }
            val leadDacElapsedSec = if (outT != null) outT - mix.plan.incomingDelaySec else aPosSec - mix.entranceSec
            computeLeadEntranceFromTimestamp(leadTs.framePosition, leadTs.nanoTime, nowNs, leadSr, leadDacElapsedSec)
        } else {
            AutoMixDeckAudioProcessor.ENTRANCE_UNSET
        }
        if (leadEnt == AutoMixDeckAudioProcessor.ENTRANCE_UNSET) return

        val result = computePlayoutAlign(clock.leadFrame, leadEnt, leadSr, clock.followFrame, followEnt, followSr) ?: return
        mix.playoutAligned = true
        if (result.alignFrames != 0L) {
            mix.b.proc.schedulePlayoutAlignFrames(result.alignFrames)
        }
    }

    private fun checkSmartTailCompletion(player: Player, mix: Mix, now: Long) {
        val bPosSec = runCatching { contentPosition(mix.b, mix.follow) }.getOrDefault(0.0)
        val followRemaining = mix.followDuration - bPosSec
        val done = mix.a.proc.smartState.tailFinished ||
            !mix.a.proc.smartState.active ||
            call("rendererEnded", mix.a.renderer) == true ||
            now >= mix.tailDeadlineMs ||
            followRemaining <= SMART_TAIL_MIN_FOLLOW_REMAINING_SEC
        if (!done) return
        mix.tailDraining = false
        disarmDeck(mix.a, recoverOutGain = false, gain = 0f)
        write("phase", player.control, completed)
        event(player, mix.id, "complete", "smartTail")
    }

    private fun armOutgoingDeck(deck: Deck, decision: CupertinoAutoMixDecision) {
        val plan = decision.plan
        deck.proc.arm(decision, outgoing = true)
        if (!deck.proc.postPitch) armFilterSchedule(deck.proc, plan, outgoing = true)
        if (isSmartReverbStyle(decision.styleId)) {
            val outStartSec = plan.outgoingStartMs / 1_000.0
            val outSpanSec = ((if (plan.outgoingSpanMs > 0L) plan.outgoingSpanMs else plan.durationMs) / 1_000.0)
            val inStartSec = plan.incomingStartMs / 1_000.0
            val inSpanSec = ((if (plan.incomingSpanMs > 0L) plan.incomingSpanMs else plan.durationMs) / 1_000.0)
            deck.proc.smartState.activate(
                decision.styleId, outStartSec, outStartSec + outSpanSec, inStartSec, inStartSec + inSpanSec,
            )
        } else {
            deck.proc.smartState.clear()
        }
    }

    private fun armIncomingDeck(deck: Deck, decision: CupertinoAutoMixDecision, inPreRoll: Boolean) {
        val plan = decision.plan
        deck.proc.arm(decision, outgoing = false)
        deck.proc.smartState.clear()
        deck.proc.muteUntilSongUs = if (inPreRoll) plan.incomingStartMs * 1_000L else AutoMixPcmEncoding.TIME_UNSET
        if (deck.proc.postPitch) return
        armFilterSchedule(deck.proc, plan, outgoing = false)
        if (!plan.filtersInDsp) {
            plan.styleFilters?.let { filters ->
                autoMixFilterAt(0f, filters, filters.incoming)?.let { deck.proc.filterState.apply(it) }
            }
        }
        plan.styleEffects?.let { effects ->
            autoMixEffectAt(0f, effects, effects.incoming)?.let { deck.proc.effectState.apply(it) }
        }
    }

    private fun armFilterSchedule(proc: AutoMixDeckAudioProcessor, plan: SmartAutoMixPlan, outgoing: Boolean) {
        val filters = plan.styleFilters
        if (filters == null || !plan.filtersInDsp) {
            proc.filterState.clearSchedule(recoverOutGain = true)
            return
        }
        val span = (if (outgoing) plan.outgoingSpanMs else plan.incomingSpanMs).takeIf { it > 0L } ?: plan.durationMs
        val start = if (outgoing) plan.outgoingStartMs else plan.incomingStartMs
        proc.filterState.armSchedule(
            filters = filters,
            lane = if (outgoing) filters.outgoing else filters.incoming,
            ramps = if (outgoing) filters.outgoingRamps else filters.incomingRamps,
            startMs = start,
            endMs = start + span,
            outGainInDsp = plan.outGainInDsp,
            gainRampPerFrame = plan.gainRampPerFrame,
        )
    }

    private fun applyEnvelope(mix: Mix, aPosSec: Double, bPosSec: Double) {
        val plan = mix.plan
        val progress = mix.progress.toFloat()
        val outLaneProg = autoMixLaneProgress((aPosSec * 1_000.0).roundToLong(), mix.leadStartMs, mix.outgoingSpanMs, progress)
        val inLaneProg = autoMixLaneProgress((bPosSec * 1_000.0).roundToLong(), mix.followStartMs, mix.incomingSpanMs, progress)

        val outgoingDspGain = plan.outGainInDsp && mix.a.proc.controlsOutGain
        val incomingDspGain = plan.outGainInDsp && mix.b.proc.controlsOutGain
        if (outgoingDspGain && (incomingDspGain || mix.inPreRoll)) {
            gain(mix.a, 1f)
            gain(mix.b, if (mix.inPreRoll) 0f else 1f)
        } else {
            val (baseOut, baseIn) = equalPowerGains(mix.progress)
            val (outGain, inGain) = autoMixStyleGainsAt(
                outLaneProg, inLaneProg, baseOut.toFloat(), baseIn.toFloat(), plan.styleGains,
            )
            gain(mix.a, if (outgoingDspGain) 1f else outGain)
            gain(mix.b, when {
                mix.inPreRoll -> 0f
                incomingDspGain -> 1f
                else -> inGain
            })
        }
        if (mix.inPreRoll) return

        val outRate = autoMixTempoRate(
            plan.outgoingRateLane, aPosSec,
            linearRampRate(progress, 1f, plan.outgoingEndRate, plan.rateRampStart, plan.rateRampEnd),
        )
        val inRate = autoMixTempoRate(
            plan.incomingRateLane, bPosSec,
            linearRampRate(progress, plan.incomingStartRate, 1f, plan.rateRampStart, plan.rateRampEnd),
        )
        mix.a.proc.effectState.updatePitchFallback(outRate)
        mix.b.proc.effectState.updatePitchFallback(inRate)

        if (mix.a.proc.postPitch) return
        val outDspProg = dspProgress(mix.a.proc.effectState, mix.leadStartMs, mix.outgoingSpanMs, outLaneProg)
        val inDspProg = dspProgress(mix.b.proc.effectState, mix.followStartMs, mix.incomingSpanMs, inLaneProg)
        if (!plan.filtersInDsp) {
            plan.styleFilters?.let { filters ->
                autoMixFilterAt(outDspProg, filters, filters.outgoing)?.let { mix.a.proc.filterState.apply(it) }
                autoMixFilterAt(inDspProg, filters, filters.incoming)?.let { mix.b.proc.filterState.apply(it) }
            }
        }
        plan.styleEffects?.let { effects ->
            autoMixEffectAt(outDspProg, effects, effects.outgoing)?.let { mix.a.proc.effectState.apply(it) }
            autoMixEffectAt(inDspProg, effects, effects.incoming)?.let { mix.b.proc.effectState.apply(it) }
        }
    }

    private fun dspProgress(state: AutoMixEffectState, startMs: Long, spanMs: Long, fallback: Float): Float {
        val writtenMs = state.writtenContentMs()
        if (writtenMs == Long.MIN_VALUE) return fallback
        return autoMixLaneProgress(writtenMs, startMs, spanMs, fallback)
    }

    private fun artworkColor(track: Track): Int {
        val color = runCatching { call("artworkBackground", track.item) as Int }.getOrDefault(0)
        if (Color.alpha(color) == 0 || color and 0x00ffffff == 0) return 0xffffe4c4.toInt()
        val hsv = FloatArray(3)
        Color.colorToHSV(color, hsv)
        hsv[1] = hsv[1].coerceIn(.32f, .72f)
        hsv[2] = hsv[2].coerceIn(.86f, 1f)
        return Color.HSVToColor(hsv)
    }

    private fun publishVisual(mix: Mix, leadPosition: Double, followPosition: Double) {
        if (!enabled) return
        val now = SystemClock.uptimeMillis()
        val previous = mix.lastVisual
        val force = mix.refreshVisual
        if (!force && previous != null && now - previous.stamp.sampledMs < 40) return
        mix.refreshVisual = false
        val phase = if (previous?.handoffMs != null) Phase.HandedOff else Phase.Active
        val sample = AutoMixVisualSample(
            Stamp(mix.serial, phase, now),
            (leadPosition / mix.leadDuration).toFloat().coerceIn(0f, 1f),
            (followPosition / mix.followDuration).toFloat().coerceIn(0f, 1f),
            mix.leadColor, mix.followColor, previous?.startMs ?: now, previous?.handoffMs,
            (mix.durationSec * 1000 * (1 - mix.progress)).toFloat(),
            mix.progress.toFloat(), (mix.durationSec * 1000).toLong(), mix.id.lead, mix.id.follow,
            (mix.leadDuration * 1000).toLong(), (mix.followDuration * 1000).toLong(), mix.decision.fallback,
        )
        mix.lastVisual = sample
        visual.publish(sample)
    }

    private fun endVisual(mix: Mix, phase: Phase) {
        if (mix.lastVisual?.stamp?.phase?.visible != true) return
        mix.lastVisual = null
        visual.publish(AutoMixVisualSample(Stamp(mix.serial, phase, SystemClock.uptimeMillis())))
    }

    fun cancelCandidate(player: Player, candidate: Candidate, nextChanged: Boolean = false) {
        player.candidate = null
        disarmCandidateLead(candidate, recoverOutGain = true)
        if (candidate.positioned || nextChanged) invalidateUnreadFollow(player, candidate.id)
    }

    private fun invalidateUnreadFollow(player: Player, id: PairId) {
        // invalidateNext removes *everything* after playing and ignores removeAfter's reading reset.
        // A source refresh may already have replaced our B with a newly prepared C.
        val queue = player.queue
        val lead = call("playing", queue) ?: return
        if (uidOfHolder(lead) != id.lead || call("reading", queue) !== lead ||
            uidOfHolder(call("holderNext", lead)) != id.follow || read("phase", player.control) !== idle) return
        call("resetCaching", queue)
        call("invalidateNext", player.engine)
    }

    fun abort(player: Player, reason: String, blockPair: Boolean = true) {
        clearReleasedPitchTail(player)
        val mix = player.mix
        if (blockPair) player.blocked = mix?.id ?: player.candidate?.id ?: player.blocked
        if (mix == null) {
            player.candidate?.let { cancelCandidate(player, it) }
            return
        }

        player.candidate = null
        player.nextRefresh = 0
        endVisual(mix, Phase.Abort)
        event(player, mix.id, "abort", reason)
        mix.completedNormally = false
        val tailDraining = mix.tailDraining
        mix.tailDraining = false
        mix.paused = false
        val engine = player.engine!!
        val playing = call("playing", player.queue)
        // A source refresh can already have reassigned A's renderer to a different playing holder.
        val replaced = playing !== mix.lead && playing !== mix.follow
        val keepLead = playing === mix.lead || (replaced && playing != null &&
            renderers(player).getOrNull(call("holderIndex", playing) as Int) === mix.a.renderer)
        guarded("disarm lead") { disarmDeck(mix.a, recoverOutGain = keepLead, gain = if (keepLead) 1f else 0f) }
        guarded("disarm follow") { disarmDeck(mix.b, recoverOutGain = !keepLead && !tailDraining, gain = if (keepLead) 0f else 1f) }

        if (playing === mix.follow && read("enginePlaying", engine) == true) {
            // Even forced release checks isCrossFadeEnabled. Keep mix until the host disables A
            // and calls resetFade. A declined release remains muted and eligible for the next work pass.
            write("phase", player.control, completed)
            call("forceReleaseTail", engine, true)
            return
        }

        // Timeline refresh may already have re-seeked A and disabled the old incoming renderer.
        val retiring = if (keepLead) mix.b else mix.a
        val offsetStillInstalled = playing === mix.lead && call("holderNext", playing) === mix.follow
        if (!replaced && (offsetStillInstalled || call("rendererState", retiring.renderer) != 0)) {
            val pid = read("periodId", read("periodInfo", playing))
            val position = read("playbackPosition", read("engineInfo", engine))
            call("reseek", engine, pid, position, true)
            call("updatePositions", engine)
        }
        if (call("rendererState", retiring.renderer) != 0) return
        player.mix = null
        call("resetFade", player.control)
        write("engineStarted", engine, false)
        write("engineMetadata", engine, false)
    }

    fun resetDsp(player: Player, normalFadeReset: Boolean = true) {
        if (!normalFadeReset) clearReleasedPitchTail(player)
        val mix = player.mix ?: return
        player.candidate = null
        player.mix = null
        mix.tailDraining = false
        mix.paused = false
        endVisual(mix, Phase.Abort)
        guarded("reset lead") { disarmDeck(mix.a, recoverOutGain = false, gain = 1f) }
        guarded("reset follow") {
            if (normalFadeReset && enabled && mix.completedNormally) {
                finishIncomingDeck(mix.b)
                if (mix.b.proc.hasIncomingPitchTail) {
                    player.releasedPitchTail = ReleasedPitchTail(mix.id.follow, mix.b.proc)
                }
            } else {
                disarmDeck(mix.b, recoverOutGain = false, gain = 1f)
            }
        }
    }

    private fun clearReleasedPitchTail(player: Player) {
        val tail = player.releasedPitchTail ?: return
        player.releasedPitchTail = null
        if (tail.processor.hasIncomingPitchTail) tail.processor.disarm()
    }

    private fun disarmCandidateLead(candidate: Candidate?, recoverOutGain: Boolean) {
        val armed = candidate?.armedLead ?: return
        candidate.armedLead = null
        candidate.armedDecision = null
        guarded("disarm candidate lead") { disarmDeck(armed, recoverOutGain = recoverOutGain, gain = 1f) }
    }

    private fun disarmDeck(deck: Deck, recoverOutGain: Boolean, gain: Float = 1f) {
        deck.proc.disarm(recoverOutGain)
        gain(deck, gain)
    }

    private fun finishIncomingDeck(deck: Deck) {
        deck.proc.finishIncomingTransition()
        gain(deck, 1f)
    }

    private fun readCandidateAnalysis(player: Player, candidate: Candidate, now: Long, lead: Any, follow: Any?) {
        val core27 = candidate.core == PlannerCore.CORE27
        if (candidate.analysisRunning || now < candidate.nextReadMs || (!core27 && candidate.decision != null)) return
        fun observedMs(holder: Any) = (read("periodDuration", read("periodInfo", holder)) as Long)
            .takeIf { it > 0 }?.div(1_000L)
        val leadMs = observedMs(lead)
        val a = candidate.lead
        val b = candidate.follow
        fun withinWindow() = !core27 || candidate.positionMs in 0..((leadMs ?: a.durationMs) - CORE27_PLANNING_MARGIN_MS)
        if (!withinWindow()) {
            finishCandidateRead(player, candidate)
            return
        }
        val followMs = follow?.let(::observedMs)
        fun active() = enabled && candidate.core == core && player.candidate === candidate && player.mix == null
        fun canFetch() = active() && withinWindow()
        candidate.analysisRunning = true
        try {
            val analysis = CompletableFuture.supplyAsync({
                fun audio(track: Track) = if (canFetch()) fetchTrackAnalysis(player.control, track)
                    else AutoMixLookup.Pending()
                audio(a) to audio(b)
            }, worker)
            val metadata = candidate.prepareInputs(leadMs, followMs, worker) { id ->
                if (canFetch()) analysisClient.fetchCatalog(id) else AutoMixLookup.Pending()
            }
            metadata.thenCombineAsync(analysis, { pair, audio ->
                if (!active()) return@thenCombineAsync null
                val inputs = pair.copy(
                    outgoing = pair.outgoing.copy(apple = audio.first.value),
                    incoming = pair.incoming.copy(apple = audio.second.value),
                )
                val pending = core27 && !inputs.catalogMissing && !inputs.catalogVeto &&
                    audio.first !is AutoMixLookup.Missing && audio.second !is AutoMixLookup.Missing &&
                    (inputs.catalogPending || audio.first is AutoMixLookup.Pending || audio.second is AutoMixLookup.Pending)
                val decision = inputs.plan(catalog, candidate.positionMs, if (pending) null else ::log)
                CandidatePlan(inputs, decision, pending)
            }, worker).whenComplete { result, error ->
                post(player) {
                    if (!active()) return@post
                    candidate.analysisRunning = false
                    if (candidatePairChanged(player, candidate.id)) {
                        cancelCandidate(player, candidate, nextChanged = true)
                        player.nextRefresh = 0
                        return@post
                    }
                    if (!core27 && candidate.decision != null) return@post
                    if (error != null) {
                        log("analysis/plan failed: ${error.message}")
                        if (withinWindow()) candidate.nextReadMs = SystemClock.elapsedRealtime() + ANALYSIS_ERROR_BACKOFF_MS
                        else finishCandidateRead(player, candidate)
                        return@post
                    }
                    val (inputs, decision, waitingForInputs) = result ?: return@post
                    candidate.inputs = inputs
                    val inWindow = withinWindow()
                    val retry = waitingForInputs && decision?.fallback != false && inWindow
                    candidate.nextReadMs = if (retry) SystemClock.elapsedRealtime() + analysisClient.missBackoffMs
                        else Long.MAX_VALUE
                    // A pending read or an expired planning window cannot invalidate an earlier fallback.
                    if (inputs.catalogVeto || (inWindow && (decision != null || !waitingForInputs))) {
                        replaceCandidateDecision(player, candidate, decision)
                    }
                    if (!retry) finishCandidateRead(player, candidate)
                    player.nextRefresh = 0
                }
            }
        } catch (_: RejectedExecutionException) {
            candidate.analysisRunning = false
            candidate.nextReadMs = now + ANALYSIS_ERROR_BACKOFF_MS
        }
    }

    private fun finishCandidateRead(player: Player, candidate: Candidate) {
        candidate.nextReadMs = Long.MAX_VALUE
        if (candidate.core == PlannerCore.CORE27 && candidate.decision == null) {
            candidate.declined = true
            event(player, candidate.id, "skip", "core27Declined")
        }
    }

    private fun replaceCandidateDecision(player: Player, candidate: Candidate, decision: CupertinoAutoMixDecision?) {
        val previous = candidate.decision
        if (previous == decision) return
        disarmCandidateLead(candidate, recoverOutGain = true)
        candidate.decision = decision
        val oldStart = previous?.plan?.let(::preRollWindow)?.effectiveIncomingStartSec
        val newStart = decision?.plan?.let(::preRollWindow)?.effectiveIncomingStartSec
        if (oldStart != newStart) {
            val wasPositioned = candidate.positioned
            candidate.positioned = false
            candidate.repositioned = false
            if (wasPositioned) invalidateUnreadFollow(player, candidate.id)
        }
        if (decision != null) {
            event(player, candidate.id, "planReady", decision.source.name,
                planDetails(decision, "pending", preRollWindow(decision.plan).songSec > 0.0))
        }
    }

    private fun candidatePairChanged(player: Player, id: PairId): Boolean {
        val playing = uidOfHolder(call("playing", player.queue))
        val current = call("currentItem", player.host)
        return (playing != null && playing != id.lead) ||
            (current != null && call("queueId", current) != id.lead) || nextChanged(player, id)
    }

    private fun fetchTrackAnalysis(control: Any, track: Track): AutoMixLookup<AppleAudioAnalysis> {
        val catalogId = track.catalog ?: return AutoMixLookup.Missing(hostOfflineAnalysis(control, track))
        return analysisClient.fetch(catalogId) { hostOfflineAnalysis(control, track) }
    }

    private fun hostOfflineAnalysis(control: Any, track: Track): AppleAudioAnalysis? {
        val raw = call("analysis", control, track.item) ?: return null
        val beatsObj = call("Beats", raw)
        val bpmObj = call("BPM", raw)
        @Suppress("UNCHECKED_CAST")
        fun numbers(role: String, owner: Any?) = call(role, owner) as? Array<out Number?>
        val mainBpm = (call("bpmMain", bpmObj) as? Number)?.toDouble()
            ?.takeIf { it.isFinite() && it in 30.0..350.0 } ?: return null
        val beatsMs = numbers("beats", beatsObj)
            ?.mapNotNull { it?.toLong()?.takeIf { value -> value >= 0L } }?.toLongArray()
            ?: LongArray(0)
        if (beatsMs.isEmpty()) return null
        val barsMs = numbers("bars", beatsObj)
            ?.mapNotNull { it?.toLong()?.takeIf { value -> value >= 0L } }?.toLongArray()
            ?: LongArray(0)
        val loudnessCurve = numbers("curveValues", call("LoudnessCurve", raw))
            ?.mapNotNull { it?.toDouble()?.takeIf(Double::isFinite) }
            .orEmpty()
        return AppleAudioAnalysis(
            bpm = mainBpm,
            bpmBeginning = (call("bpmBeginning", bpmObj) as? Number)?.toDouble()?.takeIf(Double::isFinite),
            bpmEnding = (call("bpmEnding", bpmObj) as? Number)?.toDouble()?.takeIf(Double::isFinite),
            beatsMs = beatsMs,
            barsMs = barsMs,
            loudnessCurve = loudnessCurve,
        )
    }

    private fun track(queueItem: Any?): Track? {
        val item = call("queueItem", queueItem) ?: return null
        if (!isAudioTrack(item)) return null
        val durationMs = call("itemDuration", item) as Long
        if (durationMs < 2_000) return null
        return Track(call("queueId", queueItem) as Long, item, catalog(item), durationMs)
    }

    private fun isAudioTrack(item: Any): Boolean =
        call("itemType", item) == 1 && videoKind?.invoke(item) != true

    private fun nextItem(player: Player): Any? {
        val index = call("nextItemIndex", player.host) as Int
        return if (index >= 0) call("itemAtIndex", player.host, index) else null
    }

    private fun followRemoved(player: Player, id: PairId): Boolean {
        val timeline = read("timeline", read("engineInfo", player.engine)) ?: return false
        return (call("periodIndex", timeline, id.lead) as Int) >= 0 &&
            (call("periodIndex", timeline, id.follow) as Int) < 0
    }

    // The running mix owns the original holders' renderer offsets.
    private fun followChanged(player: Player, mix: Mix) =
        call("holderNext", mix.lead) !== mix.follow || nextChanged(player, mix.id)

    fun nextChanged(player: Player, id: PairId): Boolean {
        // The controller can briefly lack an item during a queue publication.
        val current = call("currentItem", player.host) ?: return false
        if (call("queueId", current) != id.lead) return false
        val entry = nextItem(player) ?: return followRemoved(player, id)
        return call("queueId", entry) != id.follow
    }

    private fun seekable(engine: Any, uid: Long): Boolean {
        val timeline = read("timeline", read("engineInfo", engine)) ?: return false
        val index = call("periodIndex", timeline, uid) as Int
        if (index < 0) return false
        val period = call("getPeriod", timeline, index, members.constructor("period").newInstance())
        val window = call("getWindow", timeline, read("windowIndex", period), members.constructor("window").newInstance())
        return read("windowSeekable", window) == true && read("windowDynamic", window) == false &&
            read("windowLive", window) == false &&
            read("firstPeriod", window) == read("lastPeriod", window)
    }

    private fun deck(player: Player, holder: Any): Deck? {
        val index = call("holderIndex", holder) as Int
        val renderer = renderers(player).getOrNull(index) ?: return null
        return deck(renderer)
    }

    private fun deck(renderer: Any): Deck? {
        val proc = processors[renderer] ?: return null
        val sink = read("nativeSink", renderer) ?: return null
        return Deck(renderer, sink, proc)
    }

    private fun selectableDeck(player: Player, holder: Any): Deck? {
        if (read("prepared", holder) != true) return null
        for ((index, renderer) in renderers(player).withIndex()) {
            if (renderer == null) continue
            val mime = formatMime(holder, index)
            val linear = mime == "audio/mp4a-latm" || mime == LOSSLESS_MIME
            if (linear && call("rendererState", renderer) == 0) return deck(renderer)
        }
        return null
    }

    private fun formatMime(holder: Any, index: Int): Any? {
        if (index < 0) return null
        val selections = read("selections", call("trackSelection", holder)) ?: return null
        val track = call("availableTrack", selections, index) ?: return null
        return read("mime", call("selectedFormat", track) ?: return null)
    }

    private fun pcmReady(deck: Deck): Boolean {
        val output = outputEncoding(deck)
        return AutoMixDeckAudioProcessor.supports(output) && deck.proc.encoding == output && !unsupportedPcm(deck) &&
            read("audioTrack", deck.sink) != null
    }

    private fun unsupportedPcm(deck: Deck): Boolean = deck.proc.multichannel || read("tunneling", deck.sink) == true ||
        unsupportedConfiguration(read("sinkConfiguration", deck.sink)) ||
        unsupportedConfiguration(read("pendingConfiguration", deck.sink))

    private fun unsupportedConfiguration(config: Any?): Boolean = config != null &&
        (read("inputPcm", config) != true || read("processingEnabled", config) != true ||
            !AutoMixDeckAudioProcessor.supports(read("outputEncoding", config) as Int))

    private fun outputEncoding(deck: Deck) = read("outputEncoding", read("sinkConfiguration", deck.sink)) as? Int

    private fun floatSides(a: Deck, b: Deck): String {
        val floatA = outputEncoding(a) == AutoMixDeckAudioProcessor.PCM_FLOAT
        val floatB = outputEncoding(b) == AutoMixDeckAudioProcessor.PCM_FLOAT
        return when { floatA && floatB -> "AB"; floatA -> "A"; floatB -> "B"; else -> "none" }
    }

    fun preRollWindow(plan: SmartAutoMixPlan): PreRollWindow {
        val incomingStartSec = plan.incomingStartMs / 1_000.0
        val hasIncomingTempo = abs(plan.incomingStartRate - 1f) >= 1e-4f ||
            plan.incomingRateLane?.steps?.any { abs(it.rate - 1f) >= 1e-4f } == true
        if (!hasIncomingTempo || incomingStartSec < PRE_ROLL_SONG_SEC) {
            return PreRollWindow(0.0, incomingStartSec, plan.incomingTriggerSongSec)
        }
        val rate = plan.incomingStartRate.toDouble().coerceIn(0.5, 2.0)
        val wallSec = PRE_ROLL_SONG_SEC / rate
        return PreRollWindow(
            songSec = PRE_ROLL_SONG_SEC,
            effectiveIncomingStartSec = (incomingStartSec - PRE_ROLL_SONG_SEC).coerceAtLeast(0.0),
            triggerOutgoingSec = plan.outgoingSongAtTransitionSec(plan.incomingDelaySec - wallSec).coerceAtLeast(0.0),
        )
    }

    private fun linearRampRate(progress: Float, startRate: Float, endRate: Float, rampStart: Float, rampEnd: Float): Float {
        if (rampEnd <= rampStart) return if (progress >= rampEnd) endRate else startRate
        val u = ((progress - rampStart) / (rampEnd - rampStart)).coerceIn(0f, 1f)
        return startRate + (endRate - startRate) * u
    }

    private fun isSmartReverbStyle(styleId: Int): Boolean = styleId == 33 || styleId == 44

    private fun position(deck: Deck) = call("rendererPosition", deck.renderer) as Long
    private fun contentPosition(deck: Deck, holder: Any) = seconds(call("periodTime", holder, position(deck)) as Long)
    private fun gain(deck: Deck, value: Float) = call("rendererMessage", deck.renderer, 2, value)
    private fun enginePlayer(engine: Any): Player? = read("engineControl", engine)?.let { players[it] }
    private fun uidOfHolder(holder: Any?) = uidOf(read("periodInfo", holder))
    private fun uidOf(info: Any?) = read("periodUid", read("periodId", info)) as? Long
    private fun renderers(player: Player) = read("renderers", player.control) as Array<*>
    private fun catalog(item: Any) = (call("itemId", item) as? String)?.takeIf { it.toLongOrNull()?.let { id -> id > 0 } == true }
    private fun seconds(us: Long) = us / 1_000_000.0
    private fun micros(seconds: Double) = (seconds * 1_000_000.0).roundToLong()
    private fun post(player: Player, action: () -> Unit) { player.handler?.post { guarded("settings", action) } }

    private fun before(role: String, action: (ModernMethodHook.MethodHookParam) -> Unit) = hook(role, true, action)
    private fun after(role: String, action: (ModernMethodHook.MethodHookParam) -> Unit) = hook(role, false, action)
    private fun hook(role: String, before: Boolean, action: (ModernMethodHook.MethodHookParam) -> Unit) =
        hook(members.method(role), before, action)
    private fun hook(member: Executable, before: Boolean, action: (ModernMethodHook.MethodHookParam) -> Unit) {
        check(ModernXposedRuntime.hookMethod(member, object : ModernMethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (before) guarded(member.name) { action(param) }
            }
            override fun afterHookedMethod(param: MethodHookParam) {
                if (!before && param.throwable == null) guarded(member.name) { action(param) }
            }
        }, scope)) { "AutoMix hook unavailable: $member" }
    }

    private fun call(role: String, target: Any?, vararg args: Any?): Any? {
        val method = members.method(role)
        return if (target != null || java.lang.reflect.Modifier.isStatic(method.modifiers)) method.invoke(target, *args) else null
    }

    private fun read(role: String, owner: Any?): Any? {
        val field = members.field(role)
        return if (owner != null || java.lang.reflect.Modifier.isStatic(field.modifiers)) field.get(owner) else null
    }

    private fun write(role: String, owner: Any, value: Any?) = members.field(role).set(owner, value)
    private fun duringMix(player: Player, action: () -> Unit) {
        runCatching(action).getOrElse {
            guarded("recover transition") { abort(player, "transition${(it.cause ?: it).javaClass.simpleName}") }
        }
    }
    private fun guarded(where: String, action: () -> Unit) {
        runCatching(action).onFailure { log("$where failed: ${(it.cause ?: it).javaClass.simpleName}") }
    }
    private fun log(message: String) = ModernXposedRuntime.log("[AutoMix] $message")

    private fun planDetails(decision: CupertinoAutoMixDecision, float: String, preRoll: Boolean): String {
        val p = decision.plan
        return "core=${decision.core} style=${decision.styleId}(${decision.styleName}) outMs=${p.outgoingStartMs} inMs=${p.incomingStartMs} " +
            "durMs=${p.durationMs} rateA=${p.outgoingEndRate} rateB=${p.incomingStartRate} " +
            "outGainInDsp=${p.outGainInDsp} preRoll=$preRoll float=$float"
    }

    private fun event(player: Player, id: PairId, state: String, detail: String = "", fields: String = "") {
        val seen = player.events.getOrPut(id) {
            if (player.events.size >= 32) player.events.remove(player.events.keys.first())
            HashSet()
        }
        if (!seen.add("$state/$detail")) return
        val extra = if (detail.isEmpty()) "" else " detail=$detail"
        log("pair=${id.lead}>${id.follow} event=$state$extra $fields".trimEnd())
    }

    internal data class PlayoutClock(
        val leadFrame: Long,
        val followFrame: Long,
        val source: String,
    )

    internal data class PlayoutAlignComputation(
        val leadElapsedSec: Double,
        val followElapsedSec: Double,
        val lagSec: Double,
        val alignFrames: Long,
    )

    internal companion object {
        private const val OFF = 2
        private const val LOSSLESS_MIME = "audio/alac"
        private const val PRE_ROLL_SONG_SEC = 4096.0 / 48_000.0
        private const val EMERGENCY_FALLBACK_WINDOW_SEC = 3.5
        // Matches the request margin in CupertinoAutoMixBridge.planWithFallback.
        private const val CORE27_PLANNING_MARGIN_MS = 10_500L
        private const val ANALYSIS_ERROR_BACKOFF_MS = 5_000L
        private const val SMART_TAIL_HOLD_MS = 8_000L
        private const val SMART_TAIL_MIN_FOLLOW_REMAINING_SEC = 12.0
        private const val MAX_TEMPO_STRETCH_RATIO = 1.18
        internal const val ALIGN_DEADBAND_SEC = 0.008
        internal const val MAX_ALIGN_LAG_SEC = 1.5
        internal const val MAX_ALIGN_LEAD_ELAPSED_SEC = 10.0
        internal const val MAX_LEAD_TIMESTAMP_AGE_SEC = 0.5
        internal const val MAX_FOLLOW_TS_WAIT_SEC = 0.35
        internal const val MAX_PROC_BUFFER_LEAD_SEC = 2L
        internal const val PROC_BUFFER_UNDERFLOW_TOLERANCE_FRAMES = 4096L

        internal fun interpolateTimestampFrame(
            tsFramePosition: Long,
            tsNanoTime: Long,
            nowNs: Long,
            sampleRate: Int,
        ): Double {
            if (tsFramePosition <= 0L || sampleRate <= 0) return Double.NaN
            val ageSec = (nowNs - tsNanoTime) / 1_000_000_000.0
            if (ageSec < 0.0 || ageSec > MAX_LEAD_TIMESTAMP_AGE_SEC) return Double.NaN
            return tsFramePosition.toDouble() + ageSec * sampleRate.toDouble()
        }

        internal fun isProcLeadEntranceTrusted(
            procLeadEnt: Long,
            emittedFrames: Long,
            leadHead: Long,
            leadSampleRate: Int,
        ): Boolean {
            if (procLeadEnt == AutoMixDeckAudioProcessor.ENTRANCE_UNSET || leadSampleRate <= 0) return false
            val buffered = emittedFrames - leadHead
            return buffered >= -PROC_BUFFER_UNDERFLOW_TOLERANCE_FRAMES &&
                buffered <= leadSampleRate.toLong() * MAX_PROC_BUFFER_LEAD_SEC
        }

        internal fun selectPlayoutClock(
            leadHead: Long,
            leadTsFrame: Double,
            followHead: Long,
            followTsFrame: Double,
            followSampleRate: Int,
        ): PlayoutClock? {
            if (followHead <= 0L || followSampleRate <= 0) return null
            if (leadTsFrame.isFinite()) {
                if (followTsFrame.isFinite()) {
                    return PlayoutClock(leadTsFrame.roundToLong(), followTsFrame.roundToLong(), "ts")
                }
                if (followHead.toDouble() / followSampleRate.toDouble() < MAX_FOLLOW_TS_WAIT_SEC) {
                    return null
                }
            }
            return PlayoutClock(leadHead, followHead, "head")
        }

        internal fun computeLeadEntranceFromTimestamp(
            tsFramePosition: Long,
            tsNanoTime: Long,
            nowNs: Long,
            leadSampleRate: Int,
            leadDacElapsedSec: Double,
        ): Long {
            if (!leadDacElapsedSec.isFinite()) return AutoMixDeckAudioProcessor.ENTRANCE_UNSET
            val leadDacFrame = interpolateTimestampFrame(tsFramePosition, tsNanoTime, nowNs, leadSampleRate)
            if (!leadDacFrame.isFinite()) return AutoMixDeckAudioProcessor.ENTRANCE_UNSET
            return (leadDacFrame - leadDacElapsedSec * leadSampleRate.toDouble()).roundToLong()
        }

        internal fun computePlayoutAlign(
            leadHead: Long,
            leadEntranceOutFrame: Long,
            leadSampleRate: Int,
            followHead: Long,
            followEntranceOutFrame: Long,
            followSampleRate: Int,
        ): PlayoutAlignComputation? {
            if (leadEntranceOutFrame == AutoMixDeckAudioProcessor.ENTRANCE_UNSET ||
                followEntranceOutFrame == AutoMixDeckAudioProcessor.ENTRANCE_UNSET ||
                leadSampleRate <= 0 || followSampleRate <= 0 || followHead <= 0L) {
                return null
            }
            val leadElapsedSec = (leadHead - leadEntranceOutFrame).toDouble() / leadSampleRate.toDouble()
            val followElapsedSec = (followHead - followEntranceOutFrame).toDouble() / followSampleRate.toDouble()
            val lagSec = leadElapsedSec - followElapsedSec
            val alignFrames = when {
                !lagSec.isFinite() -> 0L
                abs(leadElapsedSec) >= MAX_ALIGN_LEAD_ELAPSED_SEC -> 0L
                abs(lagSec) <= ALIGN_DEADBAND_SEC + 1e-9 -> 0L
                abs(lagSec) > MAX_ALIGN_LAG_SEC -> 0L
                lagSec > 0.0 -> (lagSec * followSampleRate.toDouble()).roundToLong()
                else -> -((-lagSec) * followSampleRate.toDouble()).roundToLong()
            }
            return PlayoutAlignComputation(leadElapsedSec, followElapsedSec, lagSec, alignFrames)
        }
    }
}
