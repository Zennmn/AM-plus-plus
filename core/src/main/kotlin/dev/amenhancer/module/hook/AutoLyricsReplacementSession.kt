// The app runtime has a same-package Kotlin file with the same name.
@file:kotlin.jvm.JvmName("AutoLyricsReplacementCoreKt")

package dev.amenhancer.module.hook

import dev.amenhancer.module.lyrics.LyricsPlaybackChoice
import dev.amenhancer.module.lyrics.LyricsPlaybackRuntime
import dev.amenhancer.module.lyrics.TtmlInputPolicy
import dev.amenhancer.module.lyrics.source.AutoLyricsSourceResolver
import dev.amenhancer.module.model.CustomLyricsSources
import dev.amenhancer.module.model.ModuleSettings
import dev.amenhancer.module.model.LyricsTextMatch
import java.util.LinkedHashMap
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit


/** A validated candidate returned by one of the automatic lyric sources. */
data class AutoLyricsCandidate(
    val source: String,
    val ttml: String,
    val displayName: String? = null,
    val textMatch: LyricsTextMatch? = null,
    val platformId: String? = null,
) {
    /** A manually selected recording remains usable only while its binding still exists. */
    fun matchesRecording(boundId: String?): Boolean =
        platformId != null && (if (boundId != null) platformId == boundId else textMatch != null)
}

/** Selects remote providers to query; AM_NATIVE itself is handled by the host. */
fun automaticLyricsLookupSources(
    settings: ModuleSettings,
    nativeAvailable: Boolean,
    metadata: TtmlDocumentMetadata?,
): List<String> {
    if (!settings.customLyricsEnabled || !settings.automaticLyricsEnabled) return emptyList()
    val order = settings.activeLyricsSourceOrder
    // Original providers still follow the native timing, language and translation rules.
    if (nativeAvailable && metadata?.timingMode != TtmlTimingMode.NON_WORD &&
        metadata?.needsTranslationFallback != true
    ) {
        return order.takeWhile { it != CustomLyricsSources.AM_NATIVE }
    }
    // A verified Word observation also covers the interval before the native pointer arrives.
    val hasNativeWords = metadata?.timingMode == TtmlTimingMode.WORD
    return order.filterNot { it == CustomLyricsSources.AM_NATIVE || hasNativeWords && it in CustomLyricsSources.FALLBACKS }
}

/** Persistent provider cache seam; candidate reads and writes run in the prepare worker. */
interface AutoLyricsCache {
    /** Returns only the stored candidate for [source], never another provider's most recent entry. */
    fun readCandidate(appleMusicId: Long, source: String): AutoLyricsCandidate?
    fun generation(): Long
    fun writeCandidateIfCurrent(
        appleMusicId: Long,
        candidate: AutoLyricsCandidate,
        generation: Long,
    ): Boolean
}

/** Target-process wiring for the opt-in automatic resolver. */
data class AutoLyricsRuntime(
    val resolver: AutoLyricsSourceResolver,
    val cache: AutoLyricsCache,
    val executor: Executor,
    val playback: LyricsPlaybackRuntime,
    val refreshSong: ((Long, () -> Boolean) -> dev.amenhancer.module.model.CustomLyricsEntry?)? = null,
    val refreshExecutor: Executor? = null,
    val closeRefresh: () -> Unit = {},
    val llm: LlmLyricsRuntime? = null,
    val networkExecutor: Executor = executor,
)

/**
 * Prepares automatic replacements off-hook. The I2 path only checks the
 * bounded native-pointer cache and queues this session when it is cold.
 */
class AutoLyricsReplacementSession(
    private val fetchCandidate: (Long, List<String>, () -> Unit, () -> Boolean) -> AutoLyricsCandidate?,
    private val cache: AutoLyricsCache,
    private val parseTtml: (String) -> Any?,
    private val isAlive: (Any?) -> Boolean,
    private val verifyPtr: (Any?) -> Boolean,
    private val readAdamId: (Any) -> Long?,
    private val bindAdamId: (Any, Long) -> Boolean,
    private val onLookupSettled: ((Long) -> Unit)? = null,
    private val isAllowed: (Long) -> Boolean = { true },
    private val executor: Executor,
    private val logger: (String) -> Unit,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val retryCooldownMs: Long = DEFAULT_RETRY_COOLDOWN_MS,
    private val onFreshCandidate: ((Long) -> Unit)? = null,
    private val lookupTimeMs: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) },
    private val networkExecutor: Executor = executor,
) {
    private class Request(
        val generation: Long,
        val sources: List<String>,
        val cacheGeneration: Long,
        val refreshSource: String?,
    ) {
        val isLookup: Boolean get() = refreshSource == null
        var reachedNative = false
        var timeoutScheduled = false
    }

    private val pointers = object : LinkedHashMap<Long, Any>(CACHE_CAPACITY, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Any>?): Boolean =
            size > CACHE_CAPACITY
    }
    private val lock = Any()
    private val pending = mutableMapOf<Long, Request>()
    private val failedUntil = mutableMapOf<Long, Long>()
    private val sourcePlans = mutableMapOf<Long, List<String>>()
    private val currentRequests = mutableMapOf<Long, Long>()
    private val candidates = mutableMapOf<Long, AutoLyricsCandidate>()
    private val lookupMisses = mutableMapOf<Long, Long>()
    private var nextRequestStamp = 0L
    private var activeSongKnown = false
    private var activeAppleMusicId: Long? = null
    // Keep only recent IDs, never native lyric bodies. A change of lookup plan
    // during the same visit must not restart the first-play grace period.
    private val recentLookups = linkedSetOf<Long>()
    private var nativeDeadline: Long? = null

    /** Invalidates in-flight results and native pointers only when playback changes. */
    fun onSongChanged(appleMusicId: Long?) = synchronized(lock) {
        val sameSong = activeSongKnown == (appleMusicId != null) &&
            activeAppleMusicId == appleMusicId
        if (!sameSong) {
            activeSongKnown = appleMusicId != null
            activeAppleMusicId = appleMusicId
            nativeDeadline = null
            pending.clear()
            failedUntil.clear()
            sourcePlans.clear()
            currentRequests.clear()
            lookupMisses.clear()
            candidates.clear()
            synchronized(pointers) {
                pointers.clear()
            }
        }
    }

    /** Replaces one song's lookup plan without disturbing work for other songs. */
    fun configureSources(appleMusicId: Long, sources: List<String>, recordingChanged: Boolean = false) {
        if (appleMusicId <= 0L) return
        val plan = sources.toList()
        val wake = synchronized(lock) {
            if (!isCurrentSongLocked(appleMusicId) || !recordingChanged && sourcePlans[appleMusicId] == plan) return
            val previous = sourcePlans.put(appleMusicId, plan)
            val displayed = candidates[appleMusicId]?.source
            // A late native observation can exclude lower sources without affecting the
            // displayed recording or any in-flight search above it.
            if (!recordingChanged && displayed in plan &&
                previous?.takeWhile { it != displayed } == plan.takeWhile { it != displayed }) return
            currentRequests.remove(appleMusicId)
            failedUntil.remove(appleMusicId)
            lookupMisses.remove(appleMusicId)
            candidates.remove(appleMusicId)
            synchronized(pointers) {
                pointers.remove(appleMusicId)
            }
            pending.remove(appleMusicId)?.isLookup == true
        }
        if (wake) notifyLookupSettled(appleMusicId)
    }

    /** A late catalog title may rescue a completed miss. Never preempt a running or successful lookup. */
    fun retryMiss(appleMusicId: Long) {
        synchronized(lock) {
            val stamp = currentRequests[appleMusicId] ?: return
            if (lookupMisses[appleMusicId] != stamp || sourcePlans[appleMusicId].isNullOrEmpty()) return
            lookupMisses.remove(appleMusicId)
            failedUntil.remove(appleMusicId)
        }
        ensureRequested(appleMusicId)
    }

    /** Loads a changed cache body for the displayed provider without dropping the live lyrics. */
    fun refreshCached(appleMusicId: Long, source: String) {
        if (appleMusicId > 0L && isAllowed(appleMusicId)) request(appleMusicId, refreshSource = source)
    }

    fun replacementFor(appleMusicId: Long): Any? = replacementChoiceFor(appleMusicId)?.payload

    fun replacementChoiceFor(appleMusicId: Long): LyricsPlaybackChoice? {
        if (appleMusicId <= 0L || !isCurrentSong(appleMusicId) || !isAllowed(appleMusicId)) return null
        readyChoiceFor(appleMusicId)?.let { return it }
        request(appleMusicId)
        return readyChoiceFor(appleMusicId)
    }

    fun ensureRequested(appleMusicId: Long) {
        if (appleMusicId > 0L && isCurrentSong(appleMusicId) && isAllowed(appleMusicId)) {
            request(appleMusicId)
        }
    }

    /** True only while the active request's source plan has produced no usable candidate. */
    fun hasLookupMiss(appleMusicId: Long): Boolean = synchronized(lock) {
        if (appleMusicId <= 0L || !isCurrentSongLocked(appleMusicId) || !isAllowed(appleMusicId)) {
            false
        } else {
            val plan = sourcePlans[appleMusicId]
            plan != null && plan.isEmpty() ||
                currentRequests[appleMusicId]?.let { lookupMisses[appleMusicId] == it } == true
        }
    }

    fun hasPendingLookup(appleMusicId: Long): Boolean = synchronized(lock) {
        val request = pending[appleMusicId] ?: return@synchronized false
        request.isLookup && isCurrentRequestLocked(appleMusicId, request.generation)
    }

    /** Only a cold first visit can defer a ready native document. A cache hit always wins immediately. */
    fun shouldHoldNative(
        appleMusicId: Long,
        scheduleFallback: (Long, () -> Boolean) -> Unit,
    ): Boolean {
        val (request, delay) = synchronized(lock) {
            val request = pending[appleMusicId] ?: return false
            if (!request.isLookup || request.reachedNative || candidates.containsKey(appleMusicId) ||
                !isCurrentRequestLocked(appleMusicId, request.generation)) return false
            val delay = (nativeDeadline ?: return false) - lookupTimeMs()
            if (delay <= 0L) return false
            if (request.timeoutScheduled) return true
            request.timeoutScheduled = true
            request to delay
        }
        scheduleFallback(delay) {
            synchronized(lock) {
                pending[appleMusicId] === request && !request.reachedNative &&
                    !candidates.containsKey(appleMusicId) && isCurrentRequestLocked(appleMusicId, request.generation)
            }
        }
        return true
    }

    fun readyReplacementFor(appleMusicId: Long): Any? {
        if (appleMusicId <= 0L || !isAllowed(appleMusicId)) return null
        synchronized(lock) {
            if (!isCurrentSongLocked(appleMusicId)) return null
            synchronized(pointers) {
                val pointer = pointers[appleMusicId] ?: return null
                if (runCatching { isAlive(pointer) }.getOrDefault(false)) return pointer
                pointers.remove(appleMusicId)
            }
        }
        return null
    }

    // A promotion may complete between two reads. Keep the source and its document together.
    fun readyChoiceFor(appleMusicId: Long): LyricsPlaybackChoice? = synchronized(lock) {
        val pointer = readyReplacementFor(appleMusicId) ?: return null
        val candidate = candidates[appleMusicId] ?: return null
        LyricsPlaybackChoice(candidate.source, pointer, candidate.ttml)
    }

    fun candidateFor(appleMusicId: Long): AutoLyricsCandidate? = synchronized(lock) {
        candidates[appleMusicId].takeIf { isCurrentSongLocked(appleMusicId) }
    }

    /** Retire old network work after a cache clear without blanking displayed lyrics. */
    fun cancelPending(appleMusicId: Long) {
        val wake = synchronized(lock) {
            currentRequests.remove(appleMusicId)
            failedUntil.remove(appleMusicId)
            pending.remove(appleMusicId)?.isLookup == true
        }
        if (wake) notifyLookupSettled(appleMusicId)
    }

    private fun request(appleMusicId: Long, refreshSource: String? = null) {
        val request = synchronized(lock) {
            if (!isCurrentSongLocked(appleMusicId)) return
            if (pending[appleMusicId] != null) return
            if (refreshSource != null) {
                if (candidates[appleMusicId]?.source != refreshSource) return
            } else {
                synchronized(pointers) {
                    if (appleMusicId in pointers) return
                }
            }
            val retryAt = failedUntil[appleMusicId] ?: 0L
            if (retryAt > nowMs()) return
            val requestGeneration = ++nextRequestStamp
            currentRequests[appleMusicId] = requestGeneration
            val sources = sourcePlans[appleMusicId].orEmpty()
            if (refreshSource == null && sources.isEmpty()) {
                markLookupMissLocked(appleMusicId, requestGeneration)
                null
            } else {
                if (refreshSource == null) {
                    lookupMisses.remove(appleMusicId)
                    if (nativeDeadline == null) {
                        val replay = recentLookups.remove(appleMusicId)
                        recentLookups.add(appleMusicId)
                        if (recentLookups.size > CACHE_CAPACITY) recentLookups.remove(recentLookups.first())
                        nativeDeadline = if (replay) 0L else lookupTimeMs() + NATIVE_FALLBACK_WAIT_MS
                    }
                }
                Request(requestGeneration, sources, cache.generation(), refreshSource).also {
                    pending[appleMusicId] = it
                }
            }
        }
        if (request == null) {
            notifyLookupSettled(appleMusicId)
            return
        }

        submit(executor, appleMusicId, request) { prepare(appleMusicId, request) }
    }

    private fun submit(worker: Executor, appleMusicId: Long, request: Request, task: () -> Unit) {
        try {
            worker.execute(task)
        } catch (_: RejectedExecutionException) {
            val wake = synchronized(lock) {
                if (pending[appleMusicId] !== request) return@synchronized false
                pending.remove(appleMusicId)
                // The callback can immediately select again. Back off a rejected
                // lookup without marking its sources as exhausted.
                if (request.isLookup) failedUntil[appleMusicId] = nowMs() + retryCooldownMs
                request.isLookup
            }
            logger("automatic lyrics prepare was rejected for $appleMusicId")
            if (wake) notifyLookupSettled(appleMusicId)
        }
    }

    private fun prepare(appleMusicId: Long, request: Request, networkSources: List<String>? = null) {
        val requestGeneration = request.generation
        val cacheGeneration = request.cacheGeneration
        val refreshSource = request.refreshSource
        var lookupMissed = false
        var refreshUpdated = false
        var handedOff = false
        fun current() = synchronized(lock) {
            isCurrentRequestLocked(appleMusicId, requestGeneration) && cache.generation() == cacheGeneration
        }
        try {
            if (!current()) return
            if (refreshSource != null) {
                val candidate = runCatching { cache.readCandidate(appleMusicId, refreshSource) }
                    .getOrNull()?.takeIf { it.source == refreshSource } ?: return
                if (candidate.ttml == candidateFor(appleMusicId)?.ttml || !current()) return
                val updated = preparePointer(candidate, appleMusicId, requestGeneration, cacheGeneration)
                refreshUpdated = updated != null && current()
                return
            }

            val requestedSources = networkSources ?: request.sources.filterNot { it == CustomLyricsSources.AM_NATIVE }
            if (requestedSources.isEmpty()) {
                lookupMissed = true
                return
            }
            if (networkSources == null) {
                // Publish the first usable recording immediately, including named matches
                // and the two supplemental sources. A bad cache must not hide the next one.
                var higher = requestedSources
                for (source in requestedSources + CustomLyricsSources.AUTO_CACHE) {
                    if (!current()) return
                    val saved = runCatching { cache.readCandidate(appleMusicId, source) }.getOrNull() ?: continue
                    if (saved.source != source || !TtmlInputPolicy.isAcceptable(saved.ttml) ||
                        !TtmlTimingPolicy.isWord(saved.ttml)) continue
                    if (preparePointer(saved, appleMusicId, requestGeneration, cacheGeneration) == null) continue
                    higher = requestedSources.takeWhile { it != source }
                    if (higher.isEmpty()) return
                    notifyLookupSettled(appleMusicId)
                    break
                }
                if (!current()) return
                handedOff = true
                submit(networkExecutor, appleMusicId, request) { prepare(appleMusicId, request, higher) }
                return
            }

            // The resolver still checks exact IDs before titles, only within the
            // sources that can improve on the cached result.
            fun releaseNative() {
                val wake = synchronized(lock) {
                    if (pending[appleMusicId] !== request || request.reachedNative) return
                    request.reachedNative = true
                    request.timeoutScheduled
                }
                if (wake) notifyLookupSettled(appleMusicId)
            }
            val ready = runCatching { fetchCandidate(appleMusicId, networkSources, ::releaseNative, ::current) }
                .getOrNull()?.takeIf { it.source in networkSources }
            if (!current()) return
            val pointer = ready?.let { preparePointer(it, appleMusicId, requestGeneration, cacheGeneration) }
            if (pointer == null) {
                lookupMissed = readyReplacementFor(appleMusicId) == null
                return
            }
            if (current()) {
                onFreshCandidate?.invoke(appleMusicId)
                if (current()) runCatching { cache.writeCandidateIfCurrent(appleMusicId, ready, cacheGeneration) }
            }
            if (current()) {
                synchronized(lock) {
                    if (isCurrentRequestLocked(appleMusicId, requestGeneration)) {
                        failedUntil.remove(appleMusicId)
                        lookupMisses.remove(appleMusicId)
                    }
                }
            } else {
                removePointerIf(appleMusicId, pointer)
            }
        } finally {
            if (!handedOff) {
                val wake = synchronized(lock) {
                    if (pending[appleMusicId] !== request) return@synchronized false
                    pending.remove(appleMusicId)
                    if (lookupMissed && current()) markLookupMissLocked(appleMusicId, requestGeneration)
                    request.isLookup || refreshUpdated
                }
                if (wake) notifyLookupSettled(appleMusicId)
            }
        }
    }

    private fun preparePointer(
        candidate: AutoLyricsCandidate,
        appleMusicId: Long,
        requestGeneration: Long,
        cacheGeneration: Long,
    ): Any? {
        val ttml = candidate.ttml
        val source = candidate.source
        if (!TtmlTimingPolicy.isWord(ttml)) {
            logger("automatic lyrics candidate rejected as non-word source=$source id=$appleMusicId")
            return null
        }
        val pointer = runCatching { parseTtml(ttml) }.getOrNull() ?: return null
        if (!isPrepared(pointer, appleMusicId) && !runCatching {
                bindAdamId(pointer, appleMusicId)
            }.getOrDefault(false)
        ) {
            logger("automatic lyrics pointer binding failed source=$source id=$appleMusicId")
            return null
        }
        if (!isPrepared(pointer, appleMusicId)) {
            logger("automatic lyrics pointer was unusable source=$source id=$appleMusicId")
            return null
        }
        val accepted = synchronized(lock) {
            if (!isCurrentRequestLocked(appleMusicId, requestGeneration) || cache.generation() != cacheGeneration) {
                false
            } else {
                candidates[appleMusicId] = candidate
                synchronized(pointers) { pointers[appleMusicId] = pointer }
                true
            }
        }
        return pointer.takeIf { accepted }
    }

    private fun markLookupMissLocked(appleMusicId: Long, requestGeneration: Long) {
        failedUntil[appleMusicId] = nowMs() + retryCooldownMs
        lookupMisses[appleMusicId] = requestGeneration
    }

    /** Wake the selector to re-read the current lookup and any prepared result. */
    private fun notifyLookupSettled(appleMusicId: Long) {
        if (isCurrentSong(appleMusicId)) runCatching { onLookupSettled?.invoke(appleMusicId) }
    }

    private fun isPrepared(pointer: Any?, appleMusicId: Long): Boolean = runCatching {
        pointer != null && verifyPtr(pointer) && readAdamId(pointer) == appleMusicId
    }.getOrDefault(false)

    private fun isCurrentSong(appleMusicId: Long): Boolean = synchronized(lock) {
        isCurrentSongLocked(appleMusicId)
    }

    private fun isCurrentSongLocked(appleMusicId: Long): Boolean =
        !activeSongKnown || activeAppleMusicId == appleMusicId

    private fun isCurrentRequestLocked(appleMusicId: Long, requestGeneration: Long): Boolean =
        currentRequests[appleMusicId] == requestGeneration &&
            isCurrentSongLocked(appleMusicId) &&
            isAllowed(appleMusicId)

    private fun removePointerIf(appleMusicId: Long, pointer: Any?) {
        if (pointer == null) return
        synchronized(pointers) {
            if (pointers[appleMusicId] === pointer) pointers.remove(appleMusicId)
        }
    }

    private companion object {
        const val CACHE_CAPACITY = 32
        const val DEFAULT_RETRY_COOLDOWN_MS = 30_000L
        const val NATIVE_FALLBACK_WAIT_MS = 1_500L
    }
}
