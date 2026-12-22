package dev.amenhancer.module.hook

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import dev.amenhancer.host.applemusic.AppleMusicHostProfile
import dev.amenhancer.host.applemusic.AppleMusicHostProfiles
import dev.amenhancer.module.automix.AutoMixAnalysis
import dev.amenhancer.module.automix.AutoMixEnvelope
import dev.amenhancer.module.automix.AutoMixPlan
import dev.amenhancer.module.automix.AutoMixPlanner
import dev.amenhancer.module.automix.AutoMixProgressMorph.Phase
import dev.amenhancer.module.automix.AutoMixProgressMorph.Stamp
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToLong

internal class AppleMusicAutoMixTarget(
    private val profile: AppleMusicHostProfile,
    private val loader: ClassLoader,
    private var initialEnabled: Boolean,
) : AutoMixTarget {
    private var session: AutoMixPlayback? = null
    fun observeVisual(coordinator: View, listener: ((AutoMixVisualSample) -> Unit)?) {
        session?.visual?.observe(coordinator, listener)
    }

    val installed get() = session != null

    override fun install(): TargetCapabilityInstall {
        val contract = AppleMusicHostProfiles.autoMixMembers(profile)
            ?: return TargetCapabilityInstall.Unsupported("AutoMix has no exact host contract")
        val scope = HookRegistrationScope()
        return runCatching {
            val standalone = profile.document.optJSONObject("standalonePlayer")?.takeIf { it.has("musicVideo") }
            val members = FragmentProfileMembers(loader, contract, "autoMix", FragmentMemberRequirements())
            val main = Handler(Looper.getMainLooper())
            val visual = AutoMixVisualSamples { main.post(it) }
            val overlay = if (profile.supportsPlayer) null
                else AutoMixProgressOverlay(members, contract.getJSONObject("progressUi"), visual)
            val videoKind = standalone?.let { members.method("isMediaKindVideo") }
            val playback = AutoMixPlayback(members, scope, visual, initialEnabled, videoKind)
            if (overlay != null) scope.onClose(overlay::close)
            playback.install(overlay)
            scope.activate()
            session = playback
            TargetCapabilityInstall.Active("AutoMix installed for ${profile.id}")
        }.getOrElse {
            scope.close()
            TargetCapabilityInstall.Degraded("AutoMix installation failed: ${it.message}")
        }
    }

    override fun setEnabled(enabled: Boolean) {
        initialEnabled = enabled
        session?.setEnabled(enabled)
    }
}

/** The analysis worker reads the host cache. Plans and playback state are published on Exo's looper. */
private class AutoMixPlayback(
    private val members: FragmentProfileMembers,
    private val scope: HookRegistrationScope,
    val visual: AutoMixVisualSamples,
    @Volatile private var enabled: Boolean,
    private val videoKind: Method?,
) {
    private data class Track(val uid: Long, val item: Any, val catalog: String?, val duration: Double)
    private data class PairId(val lead: Long, val follow: Long)
    private class Candidate(val id: PairId, val lead: Track, val follow: Track) {
        var plan: AutoMixPlan? = null
        var fallbackReason = "analysisPending"
        var analysisRunning = false
        var nextReadMs = 0L
        var fallbackDueMs = 0L
        // Once a cache row is found, only the missing side needs polling on the analysis worker.
        var analysisA: AutoMixAnalysis? = null
        var analysisB: AutoMixAnalysis? = null
        var reselected = false
        var repositioned = false
        var positioned = false
        var alternateSelected = false
    }

    private class Deck(val renderer: Any, val sink: Any, val eq: AutoMixPcmEqualizer, val lossless: Boolean = false)
    private class Mix(val id: PairId, val kind: String, val reason: String, val late: Boolean, val plan: AutoMixPlan, val lead: Any,
                      val follow: Any, val a: Deck, val b: Deck, val leadStart: Double, val followStart: Double,
                      val startedMs: Long, val serial: Long, val leadDuration: Double, val followDuration: Double,
                      val leadColor: Int, val followColor: Int) {
        var started = false
        var tempo = false
        var tempoWritten = false
        val rateA get() = if (tempo) plan.outgoingEndRate else 1.0
        val rateB get() = if (tempo) plan.incomingStartRate else 1.0
        var progress = 0.0
        var lastTick = 0L
        var lastTempo = 0L
        var lastAdvance = startedMs
        var handedOff = false
        var lastVisual: AutoMixVisualSample? = null
    }

    private class Player(val host: Any, val control: Any, val context: Any) {
        @Volatile var candidate: Candidate? = null
        @Volatile var handler: Handler? = null
        @Volatile var mix: Mix? = null
        var engine: Any? = null
        var queue: Any? = null
        var blocked: PairId? = null
        var nextRefresh = 0L
        val events = LinkedHashMap<PairId, MutableSet<String>>()
    }

    private val players = ConcurrentHashMap<Any, Player>()
    private val queues = ConcurrentHashMap<Any, Player>()
    private val processors = Collections.synchronizedMap(WeakHashMap<Any, AutoMixPcmEqualizer>())
    private val prefetched = LinkedHashMap<String, Long>()
    private val worker = ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, ArrayBlockingQueue(4), { work ->
        Thread(work, "AM++ AutoMix analysis").apply { isDaemon = true }
    }).apply { allowCoreThreadTimeOut(true) }
    private val idle = read("phaseIdle", null)
    private val fadeOut = read("phaseOut", null)
    private val fadeIn = read("phaseIn", null)
    private val completed = read("phaseComplete", null)
    private val neutral = members.constructor("playbackParameters").newInstance(1f, 1f)

    fun install(overlay: AutoMixProgressOverlay?) {
        scope.onClose { worker.shutdownNow() }
        scope.onClose(visual::clear)
        if (overlay != null) {
            after("progressCreate") { p ->
                (p.result as? ViewGroup)?.let { overlay.created(p.thisObject!!, it) }
            }
            before("progressDestroy") { p -> overlay.destroyed(p.thisObject!!) }
            after("progressPaneCreated") { p -> overlay.paneCreated(call("progressPaneParent", p.thisObject)) }
        }
        after("createFadeControl") { p ->
            val control = p.result ?: return@after
            players[control] = Player(p.args[0]!!, control, p.args[1]!!)
        }
        after("processors") { p ->
            val eq = AutoMixPcmEqualizer(members)
            processors[p.thisObject!!] = eq
            p.result = appendProcessor(p.result as Array<*>, eq.proxy)
        }
        hook(members.constructor("renderer"), false) { p ->
            val renderer = p.thisObject!!
            val eq = processors[renderer] ?: return@hook
            val sink = read("nativeSink", renderer)!!
            val floatProcessors = read("floatProcessors", sink) as Array<*>
            write("floatProcessors", sink, appendProcessor(floatProcessors, eq.proxy))
        }
        after("windowChange") { p ->
            val control = read("fadeControl", p.thisObject) ?: return@after
            val player = players[control] ?: return@after
            player.handler?.post { player.nextRefresh = 0 }
        }
        before("work") { p -> onWork(p.thisObject!!) }
        after("following") { p -> preposition(p) }
        before("leaseRequest") { p -> prefetch(p.thisObject!!) }
        after("isEnabled") { p ->
            if (p.result == false && read("supportsFade", null) == true) {
                val player = players[p.thisObject] ?: return@after
                if (player.mix != null || (enabled && player.candidate != null)) p.result = true
            }
        }
        after("canFade") { p ->
            val player = players[p.thisObject] ?: return@after
            val candidate = player.candidate ?: return@after
            if (p.result == false && enabled && player.mix == null &&
                candidate.id.lead == uidOfHolder(p.args[0]) && candidate.id.follow == uidOfHolder(p.args[1]) &&
                read("prepared", p.args[0]) == true && read("prepared", p.args[1]) == true) {
                // Native eligibility uses its own fade duration. start() checks this plan's actual budgets.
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
                applyEnvelope(mix, 0.0)
            }
        }
        before("crossFade") { p ->
            val player = players[p.thisObject] ?: return@before
            val mix = player.mix ?: return@before
            p.result = null
            duringMix(player) {
                if (p.args[0] === mix.lead && p.args[1] === mix.follow) tick(player, mix)
                else abort(player, "periodChanged")
            }
        }
        before("handoff") { p ->
            val player = enginePlayer(p.thisObject!!) ?: return@before
            val mix = player.mix ?: return@before
            if (!mix.handedOff && read("phase", player.control) === fadeIn) duringMix(player) {
                // The native handoff detaches A and registers B. Seed the standalone clock with B's clock.
                call("resetClock", read("engineClock", p.thisObject), position(mix.b))
            }
        }
        after("handoff") { p ->
            val player = enginePlayer(p.thisObject!!) ?: return@after
            val mix = player.mix ?: return@after
            if (!mix.handedOff && call("playing", player.queue) === mix.follow) duringMix(player) {
                mix.handedOff = true
                val now = SystemClock.uptimeMillis()
                mix.lastVisual?.let { sample ->
                    val handoff = sample.copy(stamp = Stamp(mix.serial, Phase.HandedOff, now), handoffMs = now)
                    mix.lastVisual = handoff
                    visual.publish(handoff)
                }
                applyTempo(mix, mix.progress, force = true)
            }
        }
        before("resetFade") { p -> players[p.thisObject]?.let { resetDsp(it) } }
        before("pauseFade", ::suppressNativePauseResume)
        before("resumeFade", ::suppressNativePauseResume)
        before("playWhenReady") { p ->
            if (p.args[0] == false) enginePlayer(p.thisObject!!)?.takeIf { it.mix != null }
                ?.let { abort(it, "paused", blockPair = false) }
        }
        before("seekInternal") { p ->
            val player = enginePlayer(p.thisObject!!) ?: return@before
            if (player.mix != null) abort(player, "seek", blockPair = false)
            player.blocked = null
            player.candidate?.let {
                it.nextReadMs = 0
                it.fallbackDueMs = 0
                it.reselected = false
            }
            player.nextRefresh = 0
        }
        before("setRepeat") { p ->
            val engine = p.thisObject!!
            if (read("engineRepeat", engine) != p.args[0]) enginePlayer(engine)?.let { abort(it, "repeatChanged", blockPair = false) }
        }
        before("setShuffle") { p ->
            val engine = p.thisObject!!
            if (read("engineShuffle", engine) != p.args[0]) enginePlayer(engine)?.let { abort(it, "shuffleChanged", blockPair = false) }
        }
        before("engineReset") { p -> enginePlayer(p.thisObject!!)?.let { resetDsp(it); it.candidate = null } }
        before("setMode") { p ->
            if (call("mode", p.thisObject) != p.args[0]) {
                players[p.thisObject]?.let { player -> post(player) { abort(player, "hostModeChanged", blockPair = false) } }
            }
        }
        after("release") { p ->
            val player = enginePlayer(p.thisObject!!) ?: return@after
            resetDsp(player)
            player.queue?.let { queues.remove(it) }
            players.remove(player.control)
        }
    }

    private fun suppressNativePauseResume(param: ModernMethodHook.MethodHookParam) {
        val player = players[param.thisObject] ?: return
        if (player.mix == null) return
        val phase = read("phase", player.control)
        if (phase === fadeOut || phase === fadeIn) param.result = null
    }

    fun setEnabled(value: Boolean) {
        enabled = value
        if (!value) visual.clear()
        for (player in players.values) post(player) {
            if (!value) abort(player, "disabled", blockPair = false)
            else {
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
            player.queue?.let { queues.remove(it) }
            player.engine = engine
            player.queue = read("engineQueue", engine)!!.also { queues[it] = player }
            player.handler = Handler(Looper.myLooper()!!)
        }
        if (!enabled) {
            if (player.candidate != null || player.mix != null) abort(player, "disabled", blockPair = false)
            return
        }
        val mix = player.mix
        if (mix != null) {
            val current = call("playing", player.queue)
            val item = videoKind?.let { call("currentItem", player.host)?.let { entry -> call("queueItem", entry) } }
            if (item != null && !isAudioTrack(item)) abort(player, "videoTrack")
            else if (current !== mix.lead && current !== mix.follow ||
                (current === mix.lead && call("holderNext", mix.lead) !== mix.follow)) abort(player, "queueChanged")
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
        val a = track(call("currentItem", player.host))
        val b = nextTrack(player)
        val id = if (a != null && b != null) PairId(a.uid, b.uid) else null
        if (id != player.candidate?.id && player.candidate != null) abort(player, "pairChanged", blockPair = false)
        if (id == null || a == null || b == null || a.uid != uidOfHolder(lead) || id == player.blocked) return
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
        val candidate = player.candidate ?: Candidate(id, a, b).also {
            player.blocked = null
            player.candidate = it
            event(player, id, "candidate")
        }
        val follow = call("holderNext", lead)?.takeIf { uidOfHolder(it) == b.uid }
        val alternate = follow?.let { selectableDeck(player, it) }
        readCandidateAnalysis(player, candidate, now, deck(player, lead), alternate)
        val plan = candidate.plan
        val pos = seconds(call("periodTime", lead, read("enginePosition", engine)) as Long)
        if (candidate.positioned && plan != null && pos > plan.outgoingStart + .20 && duration(lead) - pos < 3.25) {
            skipStart(player, candidate, "lateInsufficient")
            return
        }
        if (follow == null) return
        val start = plan?.outgoingStart ?: (candidate.lead.duration - 8).coerceAtLeast(0.0)
        candidate.alternateSelected = alternate != null
        // Existing successors can be rebuilt only before their streams have become the reading period.
        val needsAlternate = alternate == null && !candidate.reselected && pos + 3.75 < duration(lead)
        val needsPosition = alternate != null && plan != null && plan.incomingStart > 0 &&
            !candidate.positioned && !candidate.repositioned && pos + 5 < start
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
        val plan = candidate.plan ?: return
        val info = param.result ?: return
        if (plan.incomingStart <= 0 || uidOfHolder(param.args[0]) != candidate.id.lead ||
            uidOf(info) != candidate.id.follow || call("isAd", read("periodId", info)) == true) return
        if (!candidate.positioned) {
            val engine = player.engine!!
            val pos = seconds(call("periodTime", param.args[0], read("enginePosition", engine)) as Long)
            if (!candidate.alternateSelected || pos + 5 >= plan.outgoingStart || !seekable(engine, candidate.id.follow)) return
        }
        val duration = seconds(read("periodDuration", info) as Long)
        val consumed = maxOf(plan.duration, AutoMixEnvelope.content(plan.duration, plan.incomingStartRate, 1.0))
        if (plan.incomingStart > AutoMixPlanner.incomingLimit(duration, consumed)) return
        param.result = call("copyStart", info, micros(plan.incomingStart))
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
        if (read("enginePlaying", engine) != true || read("playbackState", read("engineInfo", engine)) != 3) return
        val fallback = AutoMixPlanner.plan(candidate.lead.duration, candidate.follow.duration, null, null) ?: return
        val smart = candidate.plan
        val startPosition = read("startPosition", read("periodInfo", follow)) as Long
        val incoming = seconds(startPosition)
        val pos = seconds(call("periodTime", lead, param.args[2]) as Long)
        if (pos < (smart ?: fallback).outgoingStart) return
        val matched = smart?.takeIf { abs(incoming - it.incomingStart) <= .12 }
        val smartEntry = matched != null
        val base = matched ?: fallback
        val late = pos > (smart ?: fallback).outgoingStart + .20
        if (!late && pos < base.outgoingStart) return
        val now = SystemClock.elapsedRealtime()
        val remaining = duration(lead) - pos
        if (smart == null && candidate.fallbackReason != "gridRejected" && remaining > 3.75 &&
            candidate.lead.catalog != null && candidate.follow.catalog != null) {
            if (candidate.fallbackDueMs == 0L) candidate.fallbackDueMs = now + 1_250
            if (now < candidate.fallbackDueMs) return
        }
        if (abs(incoming - base.incomingStart) > .12) {
            skipStart(player, candidate, "incomingMismatch")
            return
        }
        val plan = if (late) {
            AutoMixPlanner.lateOverlap(duration(lead), duration(follow), pos, incoming, base.duration)
                ?: return skipStart(player, candidate, "lateInsufficient")
        } else base
        val a = deck(player, lead)
        val b = selectableDeck(player, follow)
        val reject = when {
            a?.let(::unsupportedPcm) == true -> "unsupportedPcmA"
            read("engineRepeat", engine) == 1 -> "repeatOne"
            !seekable(engine, candidate.id.follow) -> "unseekableB"
            !withinMedia(plan, lead, follow, pos, incoming) -> "mediaBounds"
            else -> null
        }
        if (reject != null) return skipStart(player, candidate, reject)
        if (a == null || b == null || a.renderer === b.renderer || !pcmReady(a) ||
            read("prepared", lead) != true || read("prepared", follow) != true ||
            (call("bufferedPosition", follow) as Long) < startPosition + 500_000L) {
            event(player, candidate.id, "skip", "decksNotReady")
            return
        }
        // Align the follower's first selected sample to the current renderer clock before enable().
        call("setOffset", follow, (param.args[2] as Long) - startPosition)
        val kind = if (smartEntry && !late) "smart" else "fallback"
        val reason = when {
            late && smartEntry -> "lateStart"
            smart != null && !smartEntry -> "incomingNotPositioned"
            smart == null -> candidate.fallbackReason
            else -> ""
        }
        val mix = Mix(candidate.id, kind, reason, late, plan, lead, follow, a, b, pos, incoming, now,
            visual.nextSerial(), duration(lead), duration(follow), artworkColor(candidate.lead), artworkColor(candidate.follow))
        write("phase", player.control, fadeOut)
        player.mix = mix
        param.result = true
    }

    private fun skipStart(player: Player, candidate: Candidate, reason: String) {
        event(player, candidate.id, "skip", reason)
        if (candidate.positioned) abort(player, reason, blockPair = false)
    }

    private fun withinMedia(plan: AutoMixPlan, lead: Any, follow: Any, out: Double, into: Double): Boolean {
        val a = maxOf(plan.duration, AutoMixEnvelope.content(plan.duration, 1.0, plan.outgoingEndRate))
        val b = maxOf(plan.duration, AutoMixEnvelope.content(plan.duration, plan.incomingStartRate, 1.0))
        val followDuration = duration(follow)
        return duration(lead) - out + .22 >= a && followDuration - into >= b &&
            (into == 0.0 || into <= AutoMixPlanner.incomingLimit(followDuration, b))
    }

    private fun duration(holder: Any) = seconds(read("periodDuration", read("periodInfo", holder)) as Long)

    private fun tick(player: Player, mix: Mix) {
        val now = SystemClock.elapsedRealtime()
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
            if (now - mix.startedMs > 750) abort(player, "followNotReady")
            return
        }
        val plan = mix.plan
        val tempoAvailable = canApplyTempo(mix.a) && canApplyTempo(mix.b)
        if (!mix.started) {
            mix.started = true
            mix.tempo = tempoAvailable && (plan.outgoingEndRate != 1.0 || plan.incomingStartRate != 1.0)
            val float = floatSides(mix.a, mix.b)
            val details = planDetails(plan, mix.rateA, mix.rateB, float)
            event(player, mix.id, "plan", mix.kind, "reason=${mix.reason.ifEmpty { "beatGrid" }} late=${mix.late} $details")
            event(player, mix.id, "start", mix.kind)
        } else if (mix.tempo && !tempoAvailable) {
            abort(player, "tempoRouteChanged")
            return
        }
        val aElapsed = contentPosition(mix.a, mix.lead) - mix.leadStart
        val bElapsed = contentPosition(mix.b, mix.follow) - mix.followStart
        val out = AutoMixEnvelope.progress(aElapsed, plan.duration, 1.0, mix.rateA)
        val into = AutoMixEnvelope.progress(bElapsed, plan.duration, mix.rateB, 1.0)
        val progress = minOf(out, into)
        if (progress > mix.progress + .0001) {
            mix.progress = progress
            mix.lastAdvance = now
        }
        val endOfLead = call("rendererEnded", mix.a.renderer) == true
        if ((endOfLead && into < .9) || now - mix.lastAdvance > 900 ||
            now - mix.startedMs > (plan.duration * 1000).toLong() + 1_500) {
            abort(player, if (endOfLead && into < .9) "leadEnded" else "clockStalled")
            return
        }
        applyEnvelope(mix, mix.progress)
        if (mix.progress >= .5 && phase === fadeOut) write("phase", player.control, fadeIn)
        if (mix.progress >= .999 && mix.handedOff) {
            restoreDeck(mix.a, mix.tempoWritten, gain = 0f)
            restoreDeck(mix.b, mix.tempoWritten)
            restoreClockRate(player, mix)
            write("phase", player.control, completed)
            // Native tail release calls resetFade, which clears the mix after the outgoing renderer is detached.
            endVisual(mix, Phase.Complete)
            event(player, mix.id, "complete")
        } else publishVisual(mix, aElapsed + mix.leadStart, bElapsed + mix.followStart)
    }

    private fun artworkColor(track: Track): Int {
        val color = runCatching { call("artworkBackground", track.item) as Int }.getOrDefault(0)
        return AutoMixProgressOverlay.artworkColor(color)
    }

    private fun publishVisual(mix: Mix, leadPosition: Double, followPosition: Double) {
        if (!enabled) return
        val now = SystemClock.uptimeMillis()
        val previous = mix.lastVisual
        if (previous != null && now - previous.stamp.sampledMs < 40) return
        val phase = if (previous?.handoffMs != null) Phase.HandedOff else Phase.Active
        val sample = AutoMixVisualSample(Stamp(mix.serial, phase, now),
            (leadPosition / mix.leadDuration).toFloat().coerceIn(0f, 1f),
            (followPosition / mix.followDuration).toFloat().coerceIn(0f, 1f),
            mix.leadColor, mix.followColor, previous?.startMs ?: now, previous?.handoffMs,
            (mix.plan.duration * 1000 * (1 - mix.progress)).toFloat(),
            mix.progress.toFloat(), (mix.plan.duration * 1000).toLong(), mix.id.lead, mix.id.follow,
            (mix.leadDuration * 1000).toLong(), (mix.followDuration * 1000).toLong())
        mix.lastVisual = sample
        visual.publish(sample)
    }

    private fun endVisual(mix: Mix, phase: Phase) {
        if (mix.lastVisual?.stamp?.phase?.visible != true) return
        mix.lastVisual = null
        visual.publish(AutoMixVisualSample(Stamp(mix.serial, phase, SystemClock.uptimeMillis())))
    }

    private fun applyEnvelope(mix: Mix, progress: Double) {
        val (aGain, bGain) = AutoMixEnvelope.gains(progress)
        val (aEq, bEq) = AutoMixEnvelope.equalizer(progress)
        gain(mix.a, aGain)
        gain(mix.b, bGain)
        mix.a.eq.target = aEq
        mix.b.eq.target = bEq
        applyTempo(mix, progress, force = false)
    }

    private fun applyTempo(mix: Mix, progress: Double, force: Boolean) {
        if (!mix.tempo || !canApplyTempo(mix.a) || !canApplyTempo(mix.b)) return
        val now = SystemClock.elapsedRealtime()
        if (!force && now - mix.lastTempo < 160) return
        mix.lastTempo = now
        mix.tempoWritten = setRate(mix.a, AutoMixEnvelope.rate(progress, 1.0, mix.rateA).toFloat(), force) || mix.tempoWritten
        mix.tempoWritten = setRate(mix.b, AutoMixEnvelope.rate(progress, mix.rateB, 1.0).toFloat(), force) || mix.tempoWritten
    }

    private fun setRate(deck: Deck, rate: Float, force: Boolean): Boolean {
        if (!canApplyTempo(deck)) return false
        val pending = read("drainParameters", deck.sink)
        if (!force && pending != null) return false
        val requested = call("sinkParameters", deck.sink)
        if (abs((read("speed", requested) as Float) - rate) < .005f && !force) return false
        val params = if (rate == 1f) neutral else members.constructor("playbackParameters").newInstance(rate, 1f)
        call("sinkSetParameters", deck.sink, params)
        return true
    }

    private fun abort(player: Player, reason: String, blockPair: Boolean = true) {
        val candidate = player.candidate
        val mix = player.mix
        if (blockPair) player.blocked = candidate?.id ?: player.blocked
        player.candidate = null
        val engine = player.engine
        val queue = player.queue
        if (mix == null) {
            if (candidate?.positioned == true && engine != null && queue != null) {
                call("resetCaching", queue)
                call("invalidateNext", engine)
            }
            return
        }
        try {
            endVisual(mix, Phase.Abort)
            event(player, mix.id, "abort", reason)
            if (engine == null || queue == null) return
            val playing = call("playing", queue)
            if (playing === mix.follow && read("enginePlaying", engine) == true) {
                guarded("mute lead") { restoreDeck(mix.a, mix.tempoWritten, gain = 0f) }
                guarded("restore follow") { restoreDeck(mix.b, mix.tempoWritten) }
                call("forceReleaseTail", engine, true)
            } else if (playing != null && (playing === mix.lead || playing === mix.follow)) {
                guarded("restore lead tempo") { if (mix.tempoWritten) setRate(mix.a, 1f, force = true) }
                guarded("restore follow tempo") { if (mix.tempoWritten) setRate(mix.b, 1f, force = true) }
                guarded("restore clock tempo") { restoreClockRate(player, mix) }
                val pid = read("periodId", read("periodInfo", playing))
                val position = read("playbackPosition", read("engineInfo", engine))
                // Reset both renderer slots in the native seek path before returning control.
                call("reseek", engine, pid, position, true)
                call("updatePositions", engine)
            }
        } finally {
            resetDsp(player)
            guarded("restore clock tempo") { restoreClockRate(player, mix) }
            guarded("reset host fade") { call("resetFade", player.control) }
            if (engine != null) {
                write("engineStarted", engine, false)
                write("engineMetadata", engine, false)
            }
        }
    }

    private fun resetDsp(player: Player) {
        val mix = player.mix ?: return
        player.mix = null
        endVisual(mix, Phase.Abort)
        guarded("reset lead") { restoreDeck(mix.a, mix.tempoWritten) }
        guarded("reset follow") { restoreDeck(mix.b, mix.tempoWritten) }
    }

    private fun restoreDeck(deck: Deck, restoreTempo: Boolean, gain: Float = 1f) {
        deck.eq.resetGain()
        try { if (restoreTempo) setRate(deck, 1f, force = true) } finally { gain(deck, gain) }
    }

    private fun restoreClockRate(player: Player, mix: Mix) {
        // DefaultMediaClock also writes through to its renderer. Leave Float routes to the native clock.
        if (mix.tempoWritten && canApplyTempo(mix.a) && canApplyTempo(mix.b)) {
            call("setClockRate", read("engineClock", player.engine), neutral)
        }
    }

    private fun prefetch(request: Any) {
        if (!enabled) return
        val context = read("assetContext", request) ?: return
        val player = players.values.firstOrNull { it.context === context } ?: return
        if (call("configuredMode", context) != OFF) return
        val item = read("assetItem", request) ?: return
        if (!isAudioTrack(item)) return
        val id = catalog(item) ?: return
        submitAnalysis {
            guarded("prefetch") {
                if (enabled && call("configuredMode", context) == OFF && call("analysis", player.control, item) == null) {
                    fetchIfMissing(id) { call("prefetch", request, item) }
                }
            }
        }
    }

    private fun readCandidateAnalysis(player: Player, candidate: Candidate, now: Long, lead: Deck?, follow: Deck?) {
        if (candidate.analysisRunning || now < candidate.nextReadMs || candidate.plan != null ||
            candidate.fallbackReason == "gridRejected") return
        // B's sink may still expose the previous track's configuration until the new renderer starts.
        val allowTempo = (lead == null || (!lead.lossless && (outputEncoding(lead) == null || canApplyTempo(lead)))) &&
            follow?.lossless != true
        val accepted = submitAnalysis {
            var plan: AutoMixPlan? = null
            var reason = "analysisError"
            try {
                if (!enabled || player.candidate !== candidate) return@submitAnalysis
                val left = candidate.analysisA ?: analysis(player.control, candidate.lead).also { candidate.analysisA = it }
                val right = candidate.analysisB ?: analysis(player.control, candidate.follow).also { candidate.analysisB = it }
                if (left != null && right != null) {
                    plan = AutoMixPlanner.smartPlan(candidate.lead.duration, candidate.follow.duration, left, right, allowTempo)
                    reason = "gridRejected"
                } else {
                    reason = when {
                        left == null && right == null -> "missingAnalysisAB"
                        left == null -> "missingAnalysisA"
                        else -> "missingAnalysisB"
                    }
                    if (call("configuredMode", player.context) == OFF) {
                        if (left == null) candidate.lead.catalog?.let(::prefetchCatalog)
                        if (right == null) candidate.follow.catalog?.let(::prefetchCatalog)
                    }
                }
            } catch (_: Exception) {
                reason = "analysisError"
            } finally {
                post(player) {
                    if (!enabled || player.candidate !== candidate) return@post
                    candidate.analysisRunning = false
                    candidate.fallbackReason = reason
                    candidate.nextReadMs = SystemClock.elapsedRealtime() + 250
                    plan?.let { smart ->
                        candidate.plan = smart
                        player.nextRefresh = 0
                        event(player, candidate.id, "planReady", "smart",
                            planDetails(smart, smart.outgoingEndRate, smart.incomingStartRate, "pending"))
                    }
                }
            }
        }
        if (accepted) candidate.analysisRunning = true
    }

    private fun submitAnalysis(action: () -> Unit): Boolean = try {
        worker.execute(action)
        true
    } catch (_: RejectedExecutionException) {
        false // The next playback pass retries instead of queuing stale analyses.
    }

    private fun prefetchCatalog(id: String) {
        // The cache lookup initializes the same host singleton that BaseAssetRequest uses to enqueue work.
        val service = read("analysisService", null) ?: return
        fetchIfMissing(id) { call("enqueueAnalysis", service, listOf(id), read("analysisPlaybackReason", null)) }
    }

    // Only called by the analysis worker. A miss can be retried if the host was offline.
    private fun fetchIfMissing(id: String, fetch: () -> Unit) {
        val now = SystemClock.elapsedRealtime()
        if (prefetched[id]?.let { now - it < 10_000 } == true) return
        fetch()
        if (prefetched.size >= 64) prefetched.remove(prefetched.keys.first())
        prefetched[id] = now
    }

    private fun analysis(control: Any, track: Track): AutoMixAnalysis? {
        if (track.catalog == null) return null
        val raw = call("analysis", control, track.item) ?: return null
        val beats = call("Beats", raw)
        val bpm = call("BPM", raw)
        val fades = call("Fades", raw)
        @Suppress("UNCHECKED_CAST")
        fun numbers(role: String, owner: Any?) = call(role, owner) as? Array<out Number?>
        return AutoMixAnalysis.fromCloud(track.duration, numbers("beats", beats), numbers("bars", beats),
            call("bpmMain", bpm) as? Number, call("bpmBeginning", bpm) as? Number, call("bpmEnding", bpm) as? Number,
            numbers("curveValues", call("LoudnessCurve", raw)), call("fadeEnd", call("fadeIn", fades)) as? Number,
            call("fadeStart", call("fadeOut", fades)) as? Number)
    }

    private fun track(queueItem: Any?): Track? {
        val item = call("queueItem", queueItem) ?: return null
        if (!isAudioTrack(item)) return null
        val durationMs = call("itemDuration", item) as Long
        if (durationMs < 2_000) return null
        return Track(call("queueId", queueItem) as Long, item, catalog(item), durationMs / 1000.0)
    }

    private fun isAudioTrack(item: Any): Boolean =
        call("itemType", item) == 1 && videoKind?.invoke(item) != true

    private fun nextTrack(player: Player): Track? {
        val next = call("nextItemIndex", player.host) as Int
        return if (next >= 0) track(call("itemAtIndex", player.host, next)) else null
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
        return deck(renderer, formatMime(holder, index) == LOSSLESS_MIME)
    }

    private fun deck(renderer: Any, lossless: Boolean = false): Deck? {
        val eq = processors[renderer] ?: return null
        val sink = read("nativeSink", renderer) ?: return null
        return Deck(renderer, sink, eq, lossless)
    }

    private fun selectableDeck(player: Player, holder: Any): Deck? {
        if (read("prepared", holder) != true) return null
        for ((index, renderer) in renderers(player).withIndex()) {
            if (renderer == null) continue
            val mime = formatMime(holder, index)
            val linear = mime == "audio/mp4a-latm" || mime == LOSSLESS_MIME
            if (linear && call("rendererState", renderer) == 0) return deck(renderer, mime == LOSSLESS_MIME)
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
        return AutoMixPcmEqualizer.supports(output) && deck.eq.encoding == output && !unsupportedPcm(deck) &&
            read("audioTrack", deck.sink) != null
    }

    private fun unsupportedPcm(deck: Deck): Boolean = read("tunneling", deck.sink) == true ||
        unsupportedConfiguration(read("sinkConfiguration", deck.sink)) ||
        unsupportedConfiguration(read("pendingConfiguration", deck.sink))

    private fun unsupportedConfiguration(config: Any?): Boolean = config != null &&
        (read("inputPcm", config) != true || read("processingEnabled", config) != true ||
            !AutoMixPcmEqualizer.supports(read("outputEncoding", config) as Int))

    private fun outputEncoding(deck: Deck) = read("outputEncoding", read("sinkConfiguration", deck.sink)) as? Int

    private fun canApplyTempo(deck: Deck): Boolean = !deck.lossless &&
        read("canApplyParameters", read("sinkConfiguration", deck.sink)) == true &&
        read("canApplyParameters", read("pendingConfiguration", deck.sink)) != false

    private fun floatSides(a: Deck, b: Deck): String {
        val floatA = outputEncoding(a) == AutoMixPcmEqualizer.PCM_FLOAT
        val floatB = outputEncoding(b) == AutoMixPcmEqualizer.PCM_FLOAT
        return when { floatA && floatB -> "AB"; floatA -> "A"; floatB -> "B"; else -> "none" }
    }

    private fun position(deck: Deck) = call("rendererPosition", deck.renderer) as Long
    private fun contentPosition(deck: Deck, holder: Any) = seconds(call("periodTime", holder, position(deck)) as Long)
    private fun gain(deck: Deck, value: Float) = call("rendererMessage", deck.renderer, 2, value)
    private fun enginePlayer(engine: Any): Player? = read("engineControl", engine)?.let { players[it] }
    private fun uidOfHolder(holder: Any?) = uidOf(read("periodInfo", holder))
    private fun uidOf(info: Any?) = read("periodUid", read("periodId", info)) as? Long
    private fun renderers(player: Player) = read("renderers", player.control) as Array<*>
    private fun catalog(item: Any) = (call("itemId", item) as? String)?.takeIf { it.toLongOrNull()?.let { id -> id > 0 } == true }
    private fun seconds(us: Long) = us / 1_000_000.0
    private fun micros(seconds: Double) = (seconds * 1_000_000).roundToLong()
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

    private fun planDetails(plan: AutoMixPlan, rateA: Double, rateB: Double, float: String) =
        "outMs=${micros(plan.outgoingStart) / 1000} inMs=${micros(plan.incomingStart) / 1000} " +
            "durMs=${micros(plan.duration) / 1000} rateA=${rateA.toFloat()} rateB=${rateB.toFloat()} float=$float"

    private fun event(player: Player, id: PairId, state: String, detail: String = "", fields: String = "") {
        val seen = player.events.getOrPut(id) {
            if (player.events.size >= 32) player.events.remove(player.events.keys.first())
            HashSet()
        }
        if (!seen.add("$state/$detail")) return
        val extra = if (detail.isEmpty()) "" else " detail=$detail"
        log("pair=${id.lead}>${id.follow} event=$state$extra $fields".trimEnd())
    }

    private companion object {
        const val OFF = 2
        const val LOSSLESS_MIME = "audio/alac"
    }
}
