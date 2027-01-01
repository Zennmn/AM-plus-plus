package dev.amenhancer.module.hook

import android.os.Handler
import android.os.Looper
import dev.amenhancer.module.config.EmbeddedContentManager
import dev.amenhancer.module.config.LyricsCacheSnapshot
import dev.amenhancer.module.config.cachedSongDisplayName
import dev.amenhancer.module.config.isCompleteCacheSongName
import dev.amenhancer.module.i18n.ModuleText
import dev.amenhancer.module.lyrics.*
import dev.amenhancer.module.lyrics.source.LyricFetchFailure
import dev.amenhancer.module.lyrics.source.PlatformLyricsClient
import dev.amenhancer.module.lyrics.source.PlatformSong
import dev.amenhancer.module.lyrics.source.PlatformSongLyricsInfo
import dev.amenhancer.module.model.CustomLyricsEntry
import dev.amenhancer.module.model.CustomLyricsSources
import dev.amenhancer.module.model.ModuleSettings
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/** Per-song choices and prepared source candidates; the host owns all native parsing and submission. */
internal class EmbeddedLyricsPlaybackRuntime(
    private val content: EmbeddedContentManager,
    private val settings: () -> ModuleSettings,
    private val executor: Executor,
    private val fetch: (Long, String) -> Pair<AutoLyricsCandidate?, LyricFetchFailure?>,
    private val lookupCacheSongNames: (List<Long>, () -> Boolean) -> Map<Long, String>,
    private val llmCache: FileLlmLyricsCache,
    private val main: Executor = Handler(Looper.getMainLooper()).let { handler -> Executor { handler.post(it) } },
    private val platforms: PlatformLyricsClient? = null,
) : LyricsPlaybackRuntime {
    private data class Binding(val prepare: (Long, String) -> Any?, val alive: (Any?) -> Boolean,
        val ready: (Long) -> Unit)
    private data class Display(val owner: Any, val appleMusicId: Long, val source: String, val timed: Boolean) {
        var effectiveOffsetMs = 0L
    }
    private data class PreparedChoice(val choice: LyricsPlaybackChoice, val version: Pair<String, String>?)
    private val store get() = content.sourceCache
    private val lock = Any()
    // Workers only. Never hold lock while waiting here or doing store I/O.
    private val commitLock = Any()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private var binding: Binding? = null
    private var songId: Long? = null
    private var generation = 0L
    private var pendingSource: String? = null
    private var pendingInteractive = false
    private var preparingChoice = false
    private var failedPreferred = false
    private var message: String? = null
    private var selected: LyricsPlaybackChoice? = null
    private var displayed: Display? = null
    private var nativeChoice: LyricsPlaybackChoice? = null
    private val prepared = mutableMapOf<String, PreparedChoice>()
    private var offsetGeneration = 0L
    private var clearingCache = false
    private var closed = false
    private val subscription = store.observe { sourcesChanged -> notifyChanged(wake = sourcesChanged) }

    override fun bind(prepare: (Long, String) -> Any?, isAlive: (Any?) -> Boolean,
        onReady: (Long) -> Unit): AutoCloseable {
        val next = Binding(prepare, isAlive, onReady)
        synchronized(lock) { binding = next }
        synchronized(lock) { songId }?.let(::preparePreferredSource)
        return AutoCloseable { synchronized(lock) { if (binding === next) binding = null } }
    }

    fun onOffsetsChanged() = notifyChanged()

    override fun onSettingsChanged() {
        val config = settings()
        if (!config.customLyricsEnabled || !config.fallbackLyricsEnabled) synchronized(lock) {
            if (pendingSource in CustomLyricsSources.FALLBACKS) {
                generation++
                pendingSource = null
                pendingInteractive = false
                preparingChoice = false
            }
            prepared.keys.removeAll(CustomLyricsSources.FALLBACKS)
            if (selected?.source in CustomLyricsSources.FALLBACKS) selected = null
        }
        notifyChanged(wake = true)
    }

    private fun available(source: String) =
        source !in CustomLyricsSources.FALLBACKS || settings().fallbackLyricsEnabled

    override fun onSongChanged(appleMusicId: Long?) {
        val changed = synchronized(lock) {
            if (songId == appleMusicId) false else {
                songId = appleMusicId
                generation++
                pendingSource = null
                pendingInteractive = false
                preparingChoice = false
                failedPreferred = false
                message = null
                selected = null
                if (displayed?.appleMusicId != appleMusicId) displayed = null
                nativeChoice = null
                prepared.clear()
                true
            }
        }
        if (changed) {
            notifyChanged()
            appleMusicId?.let(::preparePreferredSource)
        }
    }

    private fun preparePreferredSource(id: Long) {
        if (!settings().customLyricsEnabled) return
        store.preferredSource(id)?.takeIf { available(it) && (it in REMOTE_SOURCES || it == CustomLyricsSources.MANUAL) }?.let {
            queueChoice(id, it, interactive = false)
        }
    }

    override fun hasReadyLyrics(appleMusicId: Long): Boolean {
        val source = store.preferredSource(appleMusicId) ?: return false
        val version = sourceVersion(appleMusicId, source)
        val enabled = sourceEnabled(appleMusicId, source)
        return synchronized(lock) {
            if (closed || songId != appleMusicId || failedPreferred || !enabled) return@synchronized false
            val backend = binding ?: return@synchronized false
            preparedChoiceLocked(source, version)?.let { backend.alive(it.payload) } == true
        }
    }

    override fun hasCachedLyrics(appleMusicId: Long, automaticSources: List<String>): Boolean {
        if (!settings().customLyricsEnabled || synchronized(lock) { closed || clearingCache }) return false
        val source = preferredSource(appleMusicId, includeUpcoming = true)
        if (source != null) {
            return source in REMOTE_SOURCES && store.entryFor(appleMusicId, source)?.enabled == true
        }
        if (automaticSources.isEmpty() || store.manualEntry(appleMusicId)?.enabled == true ||
            store.isSuppressed(appleMusicId)) return false
        return store.entries().any {
            it.appleMusicId == appleMusicId && it.enabled &&
                (it.source in automaticSources || it.source == CustomLyricsSources.AUTO_CACHE)
        }
    }

    override fun isSuppressed(appleMusicId: Long): Boolean = store.isSuppressed(appleMusicId)
    override fun manualEntry(appleMusicId: Long): CustomLyricsEntry? = store.manualEntry(appleMusicId)
    override fun cacheGeneration(): Long = store.generation()
    override fun invalidateSource(appleMusicId: Long, source: String) {
        synchronized(lock) {
            if (songId != appleMusicId) return
            prepared.remove(source)
        }
        notifyChanged(wake = true)
    }

    override fun preferredSource(appleMusicId: Long): String? =
        preferredSource(appleMusicId, includeUpcoming = false)

    private fun preferredSource(appleMusicId: Long, includeUpcoming: Boolean): String? {
        val configured = store.preferredSource(appleMusicId)?.takeIf { sourceEnabled(appleMusicId, it) }
        return synchronized(lock) {
            when {
                closed -> null
                songId != appleMusicId -> configured.takeIf { includeUpcoming }
                failedPreferred -> null
                else -> pendingSource.takeIf { pendingInteractive } ?: configured
            }
        }
    }

    override fun snapshot(appleMusicId: Long): LyricsPlaybackSnapshot {
        val preferred = store.preferredSource(appleMusicId)?.takeIf(::available) ?: LyricsPlaybackSources.AUTOMATIC
        val manual = store.manualEntry(appleMusicId)?.enabled == true
        val enabled = settings().customLyricsEnabled
        return synchronized(lock) {
            val display = displayed?.takeIf { it.appleMusicId == appleMusicId }
            val source = (display?.source ?: selected?.source).takeIf { songId == appleMusicId }
            LyricsPlaybackSnapshot(appleMusicId, preferred, source,
                pendingSource.takeIf { songId == appleMusicId }, source?.let { store.offsetMs(appleMusicId, it) } ?: 0, manual,
                enabled && songId == appleMusicId && display?.timed == true,
                message.takeIf { songId == appleMusicId },
                isCurrentSong = songId == appleMusicId && !closed,
                effectiveOffsetMs = display?.effectiveOffsetMs ?: 0L)
        }
    }

    override fun select(appleMusicId: Long, native: Any?, nativeTtml: String?, manual: Any?,
        manualTtml: String?): LyricsPlaybackChoice? {
        onSongChanged(appleMusicId)
        val configured = store.preferredSource(appleMusicId)?.takeIf(::available)
        val enabled = configured == null || sourceEnabled(appleMusicId, configured)
        val version = configured?.let { sourceVersion(appleMusicId, it) }
        val currentBinding = synchronized(lock) { binding } ?: return null
        var request: String? = null
        val result = synchronized(lock) {
            nativeChoice = native?.let { LyricsPlaybackChoice(CustomLyricsSources.AM_NATIVE, it, nativeTtml) }
            if (closed || failedPreferred) return@synchronized null
            val source = pendingSource.takeIf { pendingInteractive } ?: configured ?: return@synchronized null
            if (preparingChoice || clearingCache || source == LyricsPlaybackSources.AUTOMATIC) {
                return@synchronized selected?.takeIf { currentBinding.alive(it.payload) }
            }
            if (!enabled) {
                prepared.remove(source)
                return@synchronized null
            }
            if (source == CustomLyricsSources.AM_NATIVE && !pendingInteractive && native != null) {
                return@synchronized nativeChoice
            }
            if (source == CustomLyricsSources.MANUAL && !pendingInteractive && manual != null) {
                return@synchronized LyricsPlaybackChoice(source, manual, manualTtml)
            }
            preparedChoiceLocked(source, version)?.takeIf { currentBinding.alive(it.payload) }
                ?.let { return@synchronized it }
            if (!preparingChoice) request = source
            selected?.takeIf { currentBinding.alive(it.payload) }
        }
        request?.let { queueChoice(appleMusicId, it, interactive = false) }
        return result
    }

    override fun selectSource(appleMusicId: Long, source: String) {
        if (source !in SOURCES || synchronized(lock) { songId != appleMusicId || closed }) return
        if (!settings().customLyricsEnabled || !available(source)) return
        if (source == LyricsPlaybackSources.AUTOMATIC) selectAutomatic(appleMusicId)
        else queueChoice(appleMusicId, source, interactive = true)
    }

    fun previewLyrics(id: Long, source: String): AutoLyricsCandidate? =
        if (source in REMOTE_SOURCES && available(source)) fetch(id, source).first else null

    override fun matchedSong(id: Long, source: String) = store.matchedSong(id, source)

    override fun searchSongs(id: Long, source: String, query: String, current: () -> Boolean): List<PlatformSong>? =
        platforms?.search(source, query) { current() && synchronized(lock) { songId == id && !closed } }

    override fun probeSongTimings(
        id: Long,
        source: String,
        songs: List<PlatformSong>,
        current: () -> Boolean,
        onResolved: (String, PlatformSongLyricsInfo) -> Unit,
    ) {
        platforms?.probeTimings(
            source = source,
            songs = songs,
            current = { current() && synchronized(lock) { songId == id && !closed } },
            onResolved = onResolved,
        )
    }

    override fun matchSong(id: Long, source: String, song: PlatformSong?) {
        if (source !in CustomLyricsSources.FALLBACKS || !settings().customLyricsEnabled || !available(source)) return
        if (song == null) selectAutomatic(id, forget = source)
        else queueChoice(id, source, interactive = true, match = song)
    }

    private fun selectAutomatic(appleMusicId: Long, forget: String? = null) {
        val epoch = store.generation()
        val stamp = synchronized(lock) {
            if (closed || clearingCache || songId != appleMusicId) return
            generation++
            pendingSource = LyricsPlaybackSources.AUTOMATIC
            pendingInteractive = true
            preparingChoice = true
            failedPreferred = false
            message = null
            generation
        }
        notifyChanged(wake = true)
        val failed: () -> Unit = {
            if (choiceCurrent(appleMusicId, stamp, epoch)) {
                releaseChoice(appleMusicId, stamp, ModuleText.LYRICS_PREFERENCE_SAVE_FAILED.text())
            }
        }
        execute(onRejected = failed) {
            if (!choiceCurrent(appleMusicId, stamp, epoch)) return@execute
            val retained = store.preferredSource(appleMusicId)?.takeIf { forget != null && it != forget }
            val committed = commitPreference(appleMusicId, stamp, epoch, retained,
                version = retained?.let { sourceVersion(appleMusicId, it) }, matchSource = forget) {
                synchronized(lock) {
                    if (!isCurrentLocked(appleMusicId, stamp)) false else {
                        if (forget != null) prepared.remove(forget)
                        pendingSource = null
                        pendingInteractive = false
                        preparingChoice = false
                        true
                    }
                }
            }
            if (!committed) {
                if (choiceCurrent(appleMusicId, stamp, epoch)) failed()
                return@execute
            }
            notifyChanged(wake = true)
        }
    }

    private fun queueChoice(id: Long, source: String, interactive: Boolean, match: PlatformSong? = null) {
        if (!available(source)) return
        val epoch = store.generation()
        val (backend, native, stamp) = synchronized(lock) {
            if (closed || clearingCache || songId != id || (!interactive && pendingSource != null)) return
            val backend = binding ?: return
            generation++
            pendingSource = source
            pendingInteractive = interactive
            preparingChoice = true
            failedPreferred = false
            message = null
            Triple(backend, nativeChoice, generation)
        }
        notifyChanged(wake = true)
        execute(onRejected = {
            if (choiceCurrent(id, stamp, epoch)) failChoice(id, stamp, interactive, LyricFetchFailure.REQUEST)
        }) {
            if (!choiceCurrent(id, stamp, epoch)) return@execute
            fun restoreAllowed() = store.preferredSource(id) == source && sourceEnabled(id, source)
            if (!interactive && !restoreAllowed()) {
                releaseChoice(id, stamp)
                return@execute
            }
            var failure: LyricFetchFailure? = null
            val version = sourceVersion(id, source)
            var downloaded: AutoLyricsCandidate? = null
            val cached = if (match != null) null else when (source) {
                CustomLyricsSources.AM_NATIVE -> null
                CustomLyricsSources.MANUAL -> store.manualEntry(id)?.takeIf { it.enabled }
                    ?.let { content.readLyrics(id) }?.let { AutoLyricsCandidate(source, it) }
                else -> store.readCandidate(id, source)
            }
            if (!choiceCurrent(id, stamp, epoch)) return@execute
            if (sourceVersion(id, source) != version) {
                releaseChoice(id, stamp)
                return@execute
            }
            fun prepare(found: AutoLyricsCandidate?): LyricsPlaybackChoice? {
                if (found == null) return null
                val payload = if (found.source == source && TtmlInputPolicy.isAcceptable(found.ttml)) {
                    runCatching { backend.prepare(id, found.ttml) }.getOrNull()
                } else null
                if (payload == null) failure = LyricFetchFailure.INVALID
                return payload?.let { LyricsPlaybackChoice(source, it, found.ttml) }
            }
            var choice = if (source == CustomLyricsSources.AM_NATIVE) {
                native?.takeIf { backend.alive(it.payload) }
            } else if (interactive && cached?.textMatch != null) {
                // Explicit reselection checks whether the provider now has an exact ID.
                null
            } else prepare(cached)
            // One remote retry covers both a cache miss and a body rejected by native parsing.
            if (choice == null && source in REMOTE_SOURCES) {
                if (!choiceCurrent(id, stamp, epoch)) return@execute
                if (!interactive && !restoreAllowed()) {
                    releaseChoice(id, stamp)
                    return@execute
                }
                if (!available(source)) {
                    releaseChoice(id, stamp)
                    return@execute
                }
                if (match != null) {
                    downloaded = platforms?.fetch(source, match.id, match.durationMs) { choiceCurrent(id, stamp, epoch) }
                        ?.copy(displayName = listOf(match.title, match.artist).filter(String::isNotBlank).joinToString(" - "))
                } else {
                    val fetched = fetch(id, source)
                    downloaded = fetched.first
                    failure = fetched.second ?: failure
                }
                if (!choiceCurrent(id, stamp, epoch)) return@execute
                choice = prepare(downloaded)
                if (choice == null && interactive && cached?.textMatch != null) {
                    downloaded = null
                    choice = prepare(cached)
                }
            }
            if (!choiceCurrent(id, stamp, epoch)) return@execute
            if (sourceVersion(id, source) != version) {
                releaseChoice(id, stamp)
                return@execute
            }
            if (!interactive && !restoreAllowed()) {
                releaseChoice(id, stamp)
                return@execute
            }
            val ready = choice ?: run {
                failChoice(id, stamp, interactive, failure ?: LyricFetchFailure.NOT_FOUND)
                return@execute
            }
            val fresh = downloaded
            // Commit the preference before replacing this recording's cache. A failed save must leave
            // the previous selection playable offline. The mutation lock also excludes imports and clears.
            val publish = publish@{
                val allowed = if (interactive) sourceEnabled(id, source) else restoreAllowed()
                if (!allowed || !isCurrent(id, stamp) || sourceVersion(id, source) != version) return@publish false
                // A failed disk write still leaves the prepared lyrics usable for this visit.
                if (fresh != null) store.writeCandidate(id, fresh, epoch)
                val publishedVersion = sourceVersion(id, source)
                synchronized(lock) {
                    if (!isCurrentLocked(id, stamp) || binding !== backend) false
                    else {
                        prepared[source] = PreparedChoice(ready, publishedVersion)
                        pendingSource = null
                        pendingInteractive = false
                        preparingChoice = false
                        failedPreferred = false
                        message = null
                        true
                    }
                }
            }
            val committed = if (interactive) commitPreference(
                id = id,
                stamp = stamp,
                epoch = epoch,
                source = if (match != null) store.preferredSource(id) else source,
                version = version,
                versionSource = source,
                matchSource = match?.let { source },
                match = match,
                publish = publish,
            )
            else store.writeIfCurrent(epoch, publish)
            if (!committed) {
                if (!choiceCurrent(id, stamp, epoch)) return@execute
                if (!interactive || sourceVersion(id, source) != version) {
                    releaseChoice(id, stamp)
                } else {
                    releaseChoice(id, stamp, ModuleText.LYRICS_PREFERENCE_SAVE_FAILED.text())
                }
                return@execute
            }
            notifyChanged(wake = true)
        }
    }

    private fun CustomLyricsEntry.bodyVersion(): Pair<String, String> = fileId to sha256

    private fun sourceVersion(id: Long, source: String): Pair<String, String>? =
        if (source in REMOTE_SOURCES) store.entryFor(id, source)?.bodyVersion() else null

    private fun sourceEnabled(id: Long, source: String): Boolean = when (source) {
        CustomLyricsSources.MANUAL -> store.manualEntry(id)?.enabled == true
        in REMOTE_SOURCES -> available(source) && store.entryFor(id, source)?.enabled != false
        else -> true
    }

    private fun preparedChoiceLocked(source: String, version: Pair<String, String>?): LyricsPlaybackChoice? {
        val cached = prepared[source] ?: return null
        if (cached.version == version) return cached.choice
        prepared.remove(source)
        return null
    }

    private fun choiceCurrent(id: Long, stamp: Long, epoch: Long): Boolean {
        if (!isCurrent(id, stamp)) return false
        // Rejection callbacks can run on main; only workers enter the store mutation lock.
        if (store.generation() == epoch) return isCurrent(id, stamp)
        releaseChoice(id, stamp)
        return false
    }

    private fun releaseChoice(id: Long, stamp: Long, error: String? = null) {
        synchronized(lock) {
            if (!isCurrentLocked(id, stamp)) return
            pendingSource = null
            pendingInteractive = false
            preparingChoice = false
            message = error
        }
        notifyChanged(wake = true)
    }

    private fun commitPreference(
        id: Long,
        stamp: Long,
        epoch: Long,
        source: String?,
        version: Pair<String, String>? = null,
        versionSource: String? = source,
        matchSource: String? = null,
        match: PlatformSong? = null,
        publish: () -> Boolean,
    ): Boolean = synchronized(commitLock) {
        val current = {
            isCurrent(id, stamp) && (versionSource == null || sourceVersion(id, versionSource) == version)
        }
        if (!store.writeIfCurrent(epoch, current)) return@synchronized false
        val disabled = versionSource?.takeIf { it in REMOTE_SOURCES }
            ?.let { store.entryFor(id, it) }?.takeIf { !it.enabled }
        if (disabled != null && !store.setSourceEnabled(id, disabled.source, true)) return@synchronized false

        var committed = false
        try {
            committed = persistAndPublish(epoch, source to match,
                { store.preferredSource(id) to matchSource?.let { store.matchedSong(id, it) } },
                { (preference, recording) -> store.setPreferredSource(id, preference, matchSource, recording) },
                current, publish)
            committed
        } finally {
            if (!committed && disabled != null && sourceVersion(id, disabled.source) == disabled.bodyVersion()) {
                restoreValue { store.setSourceEnabled(id, disabled.source, false) }
            }
        }
    }

    /** Serialize preference commits on the worker. Publish only while the cache generation is current. */
    private fun <T> persistAndPublish(
        epoch: Long,
        value: T,
        read: () -> T,
        write: (T) -> Boolean,
        current: () -> Boolean,
        publish: () -> Boolean,
    ): Boolean {
        val previous = read()
        if (!store.writeIfCurrent(epoch, current)) return false
        val changed = previous != value
        if (changed && !write(value)) return false
        var committed = false
        try {
            committed = store.writeIfCurrent(epoch, publish)
            return committed
        } finally {
            if (!committed && changed && read() == value) restoreValue { write(previous) }
        }
    }

    private fun restoreValue(write: () -> Boolean) {
        if (!runCatching(write).getOrDefault(false)) {
            ModernXposedRuntime.log("could not restore stale lyric preference")
        }
    }

    private fun failChoice(id: Long, stamp: Long, interactive: Boolean, failure: LyricFetchFailure) {
        synchronized(lock) {
            if (!isCurrentLocked(id, stamp)) return
            val failedName = sourceNameForMessage()
            pendingSource = null
            pendingInteractive = false
            preparingChoice = false
            failedPreferred = !interactive
            message = if (!interactive) ModuleText.LYRICS_SOURCE_FALLBACK.text() else when (failure) {
                LyricFetchFailure.NOT_FOUND -> ModuleText.LYRICS_SOURCE_NOT_FOUND.text(failedName)
                LyricFetchFailure.REQUEST -> ModuleText.LYRICS_SOURCE_REQUEST_FAILED.text()
                LyricFetchFailure.INVALID -> ModuleText.LYRICS_SOURCE_INVALID.text()
            }
        }
        notifyChanged(wake = true)
    }

    private fun sourceNameForMessage(): String = when (pendingSource) {
        CustomLyricsSources.AMLL -> "AMLL"
        CustomLyricsSources.AM_LYRICS -> "AM-Lyrics"
        CustomLyricsSources.LUNABEAT -> "Lunabeat"
        CustomLyricsSources.QQ_MUSIC -> ModuleText.LYRICS_SOURCE_QQ.text()
        CustomLyricsSources.NETEASE -> ModuleText.LYRICS_SOURCE_NETEASE.text()
        CustomLyricsSources.AM_NATIVE -> "Apple Music"
        else -> "TTML"
    }

    override fun onSelected(appleMusicId: Long, source: String, payload: Any, ttml: String?) {
        val changed = synchronized(lock) {
            if (songId != appleMusicId || closed) return
            val old = selected
            selected = LyricsPlaybackChoice(source, payload, ttml)
            old?.source != source || old.ttml != ttml
        }
        if (changed) notifyChanged()
    }

    override fun onDisplayed(owner: Any, appleMusicId: Long, source: String, timed: Boolean) {
        val isCurrentSong = synchronized(lock) {
            if (closed) return
            val next = Display(owner, appleMusicId, source, timed)
            if (displayed == next) return
            displayed = next
            songId == appleMusicId
        }
        if (isCurrentSong) notifyChanged()
    }

    override fun onEffectiveOffset(owner: Any, offsetMs: Long) {
        synchronized(lock) {
            val display = displayed ?: return
            if (display.owner !== owner || display.effectiveOffsetMs == offsetMs) return
            display.effectiveOffsetMs = offsetMs
        }
        notifyChanged()
    }

    override fun onDisplayCleared(owner: Any) {
        synchronized(lock) {
            if (displayed?.owner !== owner) return
            displayed = null
        }
        notifyChanged()
    }

    override fun setOffset(appleMusicId: Long, source: String, offsetMs: Int): Boolean {
        if (!settings().customLyricsEnabled) return false
        val epoch = store.generation()
        val stamp: Long
        val request: Long
        val current = synchronized(lock) {
            if (closed || clearingCache || preparingChoice || songId != appleMusicId) return false
            val display = displayed?.takeIf { it.appleMusicId == appleMusicId && it.source == source && it.timed } ?: return false
            stamp = generation
            request = ++offsetGeneration
            display
        }
        fun currentLocked() = isCurrentLocked(appleMusicId, stamp) && offsetGeneration == request && displayed === current
        fun fail(): Boolean {
            if (store.writeIfCurrent(epoch) {
                    synchronized(lock) {
                        if (!currentLocked()) false else {
                            message = ModuleText.LYRICS_OFFSET_SAVE_FAILED.text()
                            true
                        }
                    }
                }) notifyChanged()
            return false
        }
        val committed = synchronized(commitLock) {
            persistAndPublish(epoch, offsetMs, { store.offsetMs(appleMusicId, source) },
                { store.setOffsetMs(appleMusicId, source, it) }, { synchronized(lock) { currentLocked() } }) {
                synchronized(lock) {
                    if (!currentLocked()) false else {
                        message = null
                        true
                    }
                }
            }
        }
        if (!committed) return fail()
        notifyChanged()
        return true
    }

    override fun cacheUsageBytes(): Long = store.sizeBytes()
    fun cacheSnapshot(): LyricsCacheSnapshot = store.cacheSnapshot()
    fun llmCacheUsageBytes(): Long = llmCache.usageBytes()
    fun clearLlmCache(): Boolean = llmCache.clear()

    /** The player metadata callback queues an index-only write on the lyrics worker. */
    fun backfillCacheSongName(appleMusicId: Long, name: String) {
        val expectedGeneration = store.generation()
        execute { writeCacheSongNames(mapOf(appleMusicId to name), expectedGeneration) }
    }

    /** Backfills incomplete legacy display names without changing active playback state. */
    fun refreshCacheSongNames(isCancelled: () -> Boolean) {
        if (isCancelled() || synchronized(lock) { closed || clearingCache }) return
        val expectedGeneration = store.generation()
        val snapshot = runCatching { store.cacheSnapshot() }.getOrNull() ?: return
        if (!snapshot.indexAvailable) return
        val appleMusicIds = snapshot.entries.asSequence()
            .map { it.entry }
            .filter { entry ->
                entry.cachedSongDisplayName()?.isCompleteCacheSongName() != true
            }
            .map { it.appleMusicId }
            .filter { it > 0L }
            .distinct()
            .toList()
        if (appleMusicIds.isEmpty() || isCancelled()) return
        val names = runCatching { lookupCacheSongNames(appleMusicIds, isCancelled) }
            .getOrDefault(emptyMap())
        if (names.isEmpty() || isCancelled()) return
        writeCacheSongNames(names, expectedGeneration, isCancelled)
    }

    private fun writeCacheSongNames(
        names: Map<Long, String>,
        expectedGeneration: Long,
        isCancelled: () -> Boolean = { false },
    ) {
        synchronized(commitLock) {
            if (!isCancelled() && !synchronized(lock) { closed || clearingCache }) {
                runCatching { store.updateCacheSongNames(names, expectedGeneration) }
            }
        }
    }

    fun deleteCachedLyrics(appleMusicId: Long, source: String? = null): Boolean {
        synchronized(lock) {
            if (clearingCache || closed) return false
            clearingCache = true
        }
        fun matches(storedSource: String): Boolean = if (source == null) {
            storedSource in REMOTE_SOURCES || storedSource == CustomLyricsSources.AUTO_CACHE
        } else {
            storedSource == source
        }
        var deleted = false
        return try {
            deleted = synchronized(commitLock) { store.deleteCachedLyrics(appleMusicId, source) }
            deleted
        } finally {
            synchronized(lock) {
                if (deleted && songId == appleMusicId) {
                    prepared.keys.removeAll(::matches)
                    // The active document remains usable for this visit after its cache file is gone.
                    selected?.takeIf { matches(it.source) }?.let { choice ->
                        prepared[choice.source] = PreparedChoice(choice, null)
                    }
                }
                clearingCache = false
            }
            if (deleted) notifyChanged(wake = true)
        }
    }

    override fun clearCache(): Boolean {
        synchronized(lock) {
            if (clearingCache || closed) return false
            clearingCache = true
            generation++
            pendingSource = null
            pendingInteractive = false
            preparingChoice = false
            prepared.clear()
        }
        return try {
            synchronized(commitLock) { store.clear() }
        } finally {
            synchronized(lock) {
                selected?.let { selected ->
                    prepared[selected.source] = PreparedChoice(selected, null)
                }
                clearingCache = false
            }
            notifyChanged(wake = true)
        }
    }

    override fun observe(listener: () -> Unit): AutoCloseable {
        listeners += listener
        return AutoCloseable { listeners -= listener }
    }

    private fun notifyChanged(wake: Boolean = false) {
        main.execute {
            if (synchronized(lock) { closed }) return@execute
            listeners.forEach { runCatching(it) }
            if (wake) {
                val target = synchronized(lock) { songId?.let { it to binding } }
                target?.second?.ready?.invoke(target.first)
            }
        }
    }

    private fun execute(onRejected: () -> Unit = {}, block: () -> Unit) {
        try { executor.execute { runCatching(block).onFailure {
            ModernXposedRuntime.log("lyric menu operation failed: ${it.javaClass.simpleName}")
            onRejected()
        } } } catch (_: RejectedExecutionException) { onRejected() }
    }
    private fun isCurrent(id: Long, stamp: Long): Boolean = synchronized(lock) { isCurrentLocked(id, stamp) }
    private fun isCurrentLocked(id: Long, stamp: Long): Boolean = !closed && songId == id && generation == stamp
    override fun close() {
        synchronized(lock) { closed = true; generation++; binding = null; prepared.clear(); selected = null; displayed = null }
        subscription.close()
        listeners.clear()
        LyricsPlaybackRuntimeRegistry.detach(this)
    }

    private companion object {
        val REMOTE_SOURCES = CustomLyricsSources.REMOTE
        val SOURCES = REMOTE_SOURCES + setOf(LyricsPlaybackSources.AUTOMATIC, CustomLyricsSources.AM_NATIVE, CustomLyricsSources.MANUAL)
    }
}
