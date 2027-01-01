package dev.amenhancer.module.hook

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import dev.amenhancer.module.CurrentSongDetails
import dev.amenhancer.module.config.TargetConfigClient
import io.github.proify.lyricon.amprovider.xposed.PlaybackManager
import dev.amenhancer.module.lyrics.CustomLyricsFilePolicy
import dev.amenhancer.module.lyrics.CustomLyricsFileReader
import dev.amenhancer.module.lyrics.LyricsPlaybackChoice
import dev.amenhancer.module.model.CustomLyricsEntry
import dev.amenhancer.module.model.CustomLyricsSources
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Owns the native parser seam and submits prepared lyrics through the host result contract. */
internal class AppleMusicCustomLyricsTarget(
    private val config: TargetConfigClient,
    private val symbols: TargetSymbolResolver,
    private val currentSong: CurrentSongIdentityCache,
    private val autoLyricsRuntime: AutoLyricsRuntime? = null,
) {
    lateinit var standaloneBridge: LyricsResultSubmissionBridge
        private set
    @Volatile private var manualLookup: TargetCurrentSong? = null
    @Volatile private var lastLookup: CurrentSongDetails? = null

    fun newStandaloneReceiver(activity: android.app.Activity, changed: () -> Unit, selection: () -> LyricSelection) =
        StandaloneLyricsReceiver(activity, standaloneBridge, autoLyricsRuntime?.playback, timingObservations,
            { manualLookup?.details?.appleMusicId == it }, changed, selection)

    private var installedResult: TargetCapabilityInstall? = null
    private val registration = HookRegistrationScope()
    private val timingObservations = TtmlTimingObservationRegistry()
    @Synchronized fun installStandalone(): TargetCapabilityInstall {
        installedResult?.let { return it }
        return try {
            installOnce().also { result ->
                if (result is TargetCapabilityInstall.Active) registration.activate()
                else registration.close()
                installedResult = result
            }
        } catch (error: Throwable) { registration.close(); throw error }
    }

    private fun installOnce(): TargetCapabilityInstall {
        val ptrResolution = symbols.resolve(AppleMusicSymbols.SongInfoPtr)
        val ptrClass = ptrResolution.valueOrNull()
            ?: return TargetCapabilityInstall.Degraded(ptrResolution.summary)
        val nativeResolution = symbols.resolve(AppleMusicSymbols.SongInfoNative)
        val nativeClass = nativeResolution.valueOrNull()
            ?: return TargetCapabilityInstall.Degraded(nativeResolution.summary)
        val parseMethodResolution = symbols.resolve(AppleMusicSymbols.TtmlSongInfoFromTtml)
        val parseMethod = parseMethodResolution.valueOrNull()
            ?: return TargetCapabilityInstall.Degraded(parseMethodResolution.summary)
        val nativeParser = TtmlNativeParser.create(
            ptrClass = ptrClass,
            nativeClass = nativeClass,
        ) ?: return TargetCapabilityInstall.Degraded(
            "TTML native parser surface was unavailable; " +
                listOf(
                    parseMethodResolution.summary,
                    ptrResolution.summary,
                    nativeResolution.summary,
                ).joinToString("; "),
        )
        val mainHandler = Handler(Looper.getMainLooper())
        lateinit var resultBridge: LyricsResultSubmissionBridge
        val preparationExecutor = ThreadPoolExecutor(
            1,
            1,
            0L,
            TimeUnit.MILLISECONDS,
            ArrayBlockingQueue(8),
            { runnable -> Thread(runnable, "ampp-custom-lyrics").apply { isDaemon = true } },
            ThreadPoolExecutor.AbortPolicy(),
        )
        registration.onClose { preparationExecutor.shutdownNow() }
        val parser = OpaqueTtmlParser(nativeParser)
        val prepareLyrics = parser::prepareDocument
        val fileReader = CustomLyricsFileReader { fileId ->
            config.openFile(fileId)?.let { input ->
                runCatching {
                    input.use(CustomLyricsFilePolicy::readBounded)
                }.getOrNull()
            }
        }
        var refreshSession: AutoLyricsRefreshSession? = null
        var llmSession: LlmLyricsReplacementSession? = null
        var autoSession: AutoLyricsReplacementSession? = null
        val playback = autoLyricsRuntime?.playback
        val session = CustomLyricsReplacementSession(
            index = CustomLyricsIndexProvider {
                (if (config.settings().customLyricsEnabled) config.customLyricsManifest().entries
                    .filter { it.source == CustomLyricsSources.MANUAL } else emptyList())
                    .associateBy(
                    CustomLyricsEntry::appleMusicId,
                )
            },
            readTtml = fileReader::read,
            parseTtml = prepareLyrics,
            isAlive = parser::isAlive,
            verifyPtr = parser::isValid,
            readAdamId = parser::adamIdOf,
            bindAdamId = parser::bindAdamId,
            onReplacementPublished = { appleMusicId ->
                mainHandler.post {
                    if (registration.isActive) {
                        resultBridge.onReplacementPublished(appleMusicId)
                    }
                }
            },
            executor = preparationExecutor,
            logger = ModernXposedRuntime::log,
        )
        refreshSession = autoLyricsRuntime?.let { runtime ->
            val refreshSong = runtime.refreshSong ?: return@let null
            val refreshExecutor = runtime.refreshExecutor ?: return@let null
            AutoLyricsRefreshSession(
                executor = refreshExecutor,
                refreshSong = refreshSong,
                isEnabled = { config.settings().let { it.customLyricsEnabled && it.automaticLyricsEnabled } },
                onUpdated = { entry, isCancelled ->
                    if (!isCancelled()) mainHandler.post {
                        if (registration.isActive && !isCancelled()) {
                            autoSession?.refreshCached(entry.appleMusicId, entry.source)
                        }
                    }
                },
                logger = ModernXposedRuntime::log,
            ).also { refresh -> registration.onClose {
                refresh.close()
                runtime.closeRefresh()
            } }
        }
        fun retryCorrectedTitle(id: Long) {
            val attempted = lastLookup?.takeIf { it.appleMusicId == id } ?: return
            if (autoSession?.hasLookupMiss(id) != true) return
            val corrected = currentSong.lyricsDetails(id)?.corrected ?: return
            if (corrected != attempted.corrected) autoSession?.retryMiss(id)
        }
        autoSession = autoLyricsRuntime?.let { runtime ->
            AutoLyricsReplacementSession(
                fetchCandidate = { appleMusicId, sources, releaseNative, current ->
                    val details = currentSong.lyricsDetails(appleMusicId)
                    if (current()) lastLookup = details
                    val beforeNative = config.settings().activeLyricsSourceOrder.takeWhile { it != CustomLyricsSources.AM_NATIVE }
                    runtime.resolver.fetch(appleMusicId, sources, details, current = current,
                        onFinalPass = { if (it !in beforeNative) releaseNative() })?.let { candidate ->
                        val displayName = listOfNotNull(
                            details?.title?.takeIf(String::isNotBlank),
                            details?.artist?.takeIf(String::isNotBlank),
                        ).joinToString(" - ").ifBlank { null }
                        candidate.copy(displayName = displayName)
                    }
                },
                cache = runtime.cache,
                parseTtml = prepareLyrics,
                isAlive = parser::isAlive,
                verifyPtr = parser::isValid,
                readAdamId = parser::adamIdOf,
                bindAdamId = parser::bindAdamId,
                onLookupSettled = { appleMusicId ->
                    mainHandler.post {
                        if (registration.isActive) {
                            retryCorrectedTitle(appleMusicId)
                            resultBridge.onReplacementPublished(appleMusicId)
                        }
                    }
                },
                isAllowed = { appleMusicId ->
                    config.settings().let { it.customLyricsEnabled && it.automaticLyricsEnabled } &&
                        !runtime.playback.isSuppressed(appleMusicId) &&
                        (playback?.manualEntry(appleMusicId)?.enabled != true) &&
                        (!session.isMapped(appleMusicId)) &&
                        playback?.preferredSource(appleMusicId) == null
                },
                executor = runtime.executor,
                networkExecutor = runtime.networkExecutor,
                lookupTimeMs = SystemClock::uptimeMillis,
                logger = ModernXposedRuntime::log,
                onFreshCandidate = { id ->
                    mainHandler.post {
                        if (registration.isActive && currentSong.current()?.details?.appleMusicId == id &&
                            autoSession?.readyReplacementFor(id) != null
                        ) {
                            refreshSession?.onSongChanged(id, cacheReady = false)
                            refreshSession?.markDownloaded(id)
                        }
                    }
                },
            )
        }
        fun supportsLlmTranslation(source: String): Boolean =
            source == CustomLyricsSources.AM_NATIVE || source in CustomLyricsSources.FALLBACKS
        llmSession = autoLyricsRuntime?.llm?.let { runtime ->
            LlmLyricsReplacementSession(
                runtime = runtime,
                parseTtml = prepareLyrics,
                isAlive = parser::isAlive,
                verifyPtr = parser::isValid,
                readAdamId = parser::adamIdOf,
                bindAdamId = parser::bindAdamId,
                isAllowed = { id ->
                    currentSong.current()?.details?.appleMusicId == id && config.settings().let {
                        it.llmLyricsTransliterationEnabled ||
                            (it.customLyricsEnabled && it.automaticLyricsEnabled && it.llmLyricsEnabled)
                    }
                },
                isTranslationAllowed = { id ->
                    playback?.isSuppressed(id) != true &&
                        (playback?.preferredSource(id)?.let(::supportsLlmTranslation) == true ||
                            (playback?.preferredSource(id) == null &&
                                playback?.manualEntry(id)?.enabled != true &&
                                !session.isMapped(id) &&
                                autoSession?.readyChoiceFor(id)?.source?.let(::supportsLlmTranslation) != false))
                },
                onReplacementPublished = { id ->
                    mainHandler.post {
                        if (registration.isActive) resultBridge.onReplacementPublished(id)
                    }
                },
            ).also { translation ->
                translation.onSongChanged(currentSong.current()?.details?.appleMusicId)
                registration.onClose(translation::close)
            }
        }
        // Select source and annotations once before deciding how to display the result.
        var observedMatches: Pair<Long, Map<String, String?>>? = null
        val selectDocument: (Long, Any?) -> LyricsDocumentSelection = { id, original ->
            val settings = config.settings()
            val automaticEnabled = settings.customLyricsEnabled && settings.automaticLyricsEnabled
            val manual = when {
                !settings.customLyricsEnabled -> null
                resultBridge.hasStandalone(id) -> session.readyReplacementFor(id)
                else -> session.replacementFor(id)
            }
            val native = parser.wrap(original, id)
            val metadata = timingObservations.metadataOf(original)
            val nativeRaw = timingObservations.nativeTtmlOf(original)
            val manualRaw = manual?.let(parser::documentOf)
            var explicit = if (settings.customLyricsEnabled) playback?.select(id, native, nativeRaw, manual, manualRaw) else null
            val selectionPending = settings.customLyricsEnabled && playback?.snapshot(id)?.pendingSource != null
            val preferred = playback?.preferredSource(id)
            if (settings.customLyricsEnabled && explicit == null && !selectionPending && preferred != null) {
                // A preferred source may finish between selection and the pending check.
                explicit = playback?.select(id, native, nativeRaw, manual, manualRaw)
            }
            // Until delivery, keep known word timing from the same song's parser observation.
            // An explicit empty native result must allow all providers again.
            val lookupMetadata = if (native == null && resultBridge.awaitingNative(id)) {
                timingObservations.metadataOfAppleMusicId(id)
            } else metadata
            val sources = automaticLyricsLookupSources(settings, native != null, lookupMetadata)
            var automatic: LyricsPlaybackChoice? = null
            var automaticPending = false
            var holdNative = false
            val activeAutoSession = autoSession
            if (explicit == null && manual == null && automaticEnabled && preferred == null && activeAutoSession != null) {
                // A version can be changed or unlinked while an auto-selected document is still live.
                val currentMatches = CustomLyricsSources.FALLBACKS.associateWith { playback?.matchedSong(id, it)?.id }
                val previousMatches = observedMatches?.takeIf { it.first == id }?.second
                observedMatches = id to currentMatches
                val cached = activeAutoSession.candidateFor(id)
                val recordingChanged = (previousMatches != null && previousMatches != currentMatches) ||
                    (cached != null && cached.source in CustomLyricsSources.FALLBACKS &&
                        !cached.matchesRecording(currentMatches[cached.source]))
                activeAutoSession.configureSources(id, sources, recordingChanged)
                if (sources.isNotEmpty()) {
                    automatic = activeAutoSession.replacementChoiceFor(id)
                    automaticPending = activeAutoSession.hasPendingLookup(id)
                    if (automatic == null && native != null && automaticPending &&
                        settings.activeLyricsSourceOrder.firstOrNull() != CustomLyricsSources.AM_NATIVE) {
                        holdNative = activeAutoSession.shouldHoldNative(id) { delay, current ->
                            resultBridge.onReplacementPublished(id, delay, current)
                        }
                    }
                    if (automatic == null && !holdNative) automatic = activeAutoSession.readyChoiceFor(id)
                }
            }
            val waitingForSource = explicit == null && manual == null && automatic == null &&
                (holdNative || automaticPending && native == null || selectionPending && preferred != CustomLyricsSources.AM_NATIVE)
            val nativeSelected = explicit?.source == CustomLyricsSources.AM_NATIVE ||
                (explicit == null && manual == null && automatic == null && native != null && !waitingForSource)
            val base = explicit?.payload ?: manual ?: automatic?.payload ?: native.takeUnless { waitingForSource }
            val source = explicit?.source ?: when {
                manual != null -> CustomLyricsSources.MANUAL
                automatic != null -> automatic.source
                else -> CustomLyricsSources.AM_NATIVE
            }
            val raw = when {
                explicit != null -> explicit.ttml
                manual != null -> manualRaw
                automatic != null -> automatic.ttml
                else -> nativeRaw
            }
            val sourceSelected = explicit != null || manual != null || automatic != null || nativeSelected
            if (base != null) playback?.onSelected(id, source, base, raw)
            refreshSession?.onSongChanged(id, cacheReady = !automaticPending && sourceSelected && source in CustomLyricsSources.REMOTE)
            val selectedMetadata = if (nativeSelected) metadata else raw?.let(TtmlTimingPolicy::metadataOf)
            val translationSourceSupported = supportsLlmTranslation(source)
            val platformLyrics = source in CustomLyricsSources.FALLBACKS
            val translationEligible = sourceSelected && translationSourceSupported && automaticEnabled &&
                playback?.isSuppressed(id) != true &&
                (explicit != null || (playback?.manualEntry(id)?.enabled != true &&
                    !session.isMapped(id))) &&
                selectedMetadata?.hasTranslation != true &&
                (platformLyrics || selectedMetadata == null || selectedMetadata.language == null || selectedMetadata.isForeign)
            val enhanced = if (selectionPending || (automaticPending && nativeSelected)) {
                llmSession?.pauseForSourceChange(id, raw, platformLyrics)
            } else if (sourceSelected && base != null) {
                llmSession?.onSelected(id)
                val details = currentSong.current()?.takeIf { it.details.appleMusicId == id }?.details
                val creditIdentities = introCreditNames(
                    currentSong.lyricsDetails(id),
                    if (platformLyrics) playback?.matchedSong(id, source) else null,
                )
                if (raw != null) llmSession?.replacementFor(id, raw, details?.title, details?.artist,
                    allowTranslation = translationEligible,
                    platformLyrics = platformLyrics,
                    translationSkipReason = when {
                        selectedMetadata?.hasTranslation == true -> dev.amenhancer.module.lyrics.LlmLyricsPhase.EXISTS
                        selectedMetadata?.language != null && !selectedMetadata.isForeign -> dev.amenhancer.module.lyrics.LlmLyricsPhase.NOT_NEEDED
                        !translationSourceSupported -> dev.amenhancer.module.lyrics.LlmLyricsPhase.NATIVE_ONLY
                        else -> dev.amenhancer.module.lyrics.LlmLyricsPhase.UNSUPPORTED
                    },
                    creditIdentities = creditIdentities)
                else { llmSession?.onNativeInputUnavailable(id); null }
            } else { llmSession?.onHigherPriorityResult(id); null }
            // Include the native document shown while automatic lookup is still running.
            val automaticSelection = automaticEnabled && base != null && explicit == null && manual == null &&
                preferred == null && playback?.isSuppressed(id) != true
            LyricsDocumentSelection(enhanced ?: base, waitingForSource, source, automaticSelection)
        }
        resultBridge = LyricsResultSubmissionBridge.create(
            symbols = symbols,
            registration = registration,
            currentSong = currentSong,
            selectDocument = selectDocument,
            isAlive = parser::isAlive,
            directDocumentOf = parser::directDocumentOf,
            logger = ModernXposedRuntime::log,
        ) ?: return TargetCapabilityInstall.Degraded("Lyric ViewModel result contract unavailable")
        standaloneBridge = resultBridge
        var observedManual: CustomLyricsEntry? = null
        var observedCacheGeneration = playback?.cacheGeneration()
        playback?.let { controls ->
            controls.onSongChanged(currentSong.current()?.details?.appleMusicId)
            registration.onClose(controls.bind(
                prepare = { id, ttml ->
                    prepareLyrics(ttml)?.takeIf { payload ->
                        parser.isValid(payload) && parser.bindAdamId(payload, id) && parser.adamIdOf(payload) == id
                    }
                },
                isAlive = parser::isAlive,
                onReady = { id ->
                    if (registration.isActive && currentSong.current()?.details?.appleMusicId == id) {
                        val nextGeneration = controls.cacheGeneration()
                        if (nextGeneration != observedCacheGeneration) {
                            observedCacheGeneration = nextGeneration
                            autoSession?.cancelPending(id)
                        }
                        val entry = controls.manualEntry(id)
                        if (entry != observedManual) {
                            observedManual = entry
                            controls.invalidateSource(id, CustomLyricsSources.MANUAL)
                            if (entry?.enabled == true) session.refreshEntry(entry)
                            else session.refreshMappings {
                                if (registration.isActive) resultBridge.onReplacementPublished(id)
                            }
                        }
                        resultBridge.onReplacementPublished(id)
                    }
                },
            )::close)
        }

        parseMethod.isAccessible = true
        val observing = ModernXposedRuntime.hookMethod(parseMethod, object : ModernMethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (param.throwable != null) return
                val ttml = param.args.getOrNull(0) as? String ?: return
                val pointer = param.result
                runCatching {
                    val metadata = TtmlTimingPolicy.metadataOf(ttml)
                    val appleMusicId = pointer?.let(parser::adamIdOf)
                    timingObservations.record(pointer, metadata, appleMusicId, nativeTtml = ttml)
                    if (
                        appleMusicId != null &&
                        currentSong.current()?.details?.appleMusicId == appleMusicId &&
                        !session.isMapped(appleMusicId) && playback?.preferredSource(appleMusicId) == null
                    ) {
                        val sources = automaticLyricsLookupSources(config.settings(), true, metadata)
                        autoSession?.configureSources(appleMusicId, sources)
                        if (sources.isNotEmpty()) autoSession?.ensureRequested(appleMusicId)
                    }
                }.onFailure { error ->
                    ModernXposedRuntime.log("custom lyrics TTML timing observation failed: $error")
                }
            }
        }, registration)
        if (!observing) return TargetCapabilityInstall.Degraded("Standalone native TTML observation unavailable")

        val catalogSubscription = PlaybackManager.observeCatalogMetadata(
            post = { mainHandler.post(it) },
            matches = { currentSong.current()?.details?.appleMusicId?.toString() == it },
            refresh = {
                if (registration.isActive) currentSong.current()?.details?.appleMusicId?.let(::retryCorrectedTitle)
            },
        )
        registration.onClose(catalogSubscription::close)
        session.start()
        val identitySubscription = currentSong.addListener { current ->
            val appleMusicId = current?.details?.appleMusicId
            if (observedManual?.appleMusicId != appleMusicId) observedManual = null
            if (lastLookup?.appleMusicId != appleMusicId) lastLookup = null
            appleMusicId?.let(session::ensureRequested)
            if (appleMusicId != null && config.settings().customLyricsEnabled) {
                // The serial executor finishes index lookup and parsing before this barrier, even on a miss.
                manualLookup = current
                runCatching {
                    preparationExecutor.execute {
                        mainHandler.post {
                            if (manualLookup === current) {
                                manualLookup = null
                                if (registration.isActive) resultBridge.onReplacementPublished(appleMusicId)
                            }
                        }
                    }
                }.onFailure {
                    manualLookup = null
                    ModernXposedRuntime.log("Standalone manual lookup unavailable", it)
                }
            }
            autoSession?.onSongChanged(appleMusicId)
            playback?.onSongChanged(appleMusicId)
            llmSession?.onSongChanged(appleMusicId)
            resultBridge.onSongChanged(appleMusicId)
            refreshSession?.onSongChanged(appleMusicId, cacheReady = false)
            appleMusicId?.let { id ->
                timingObservations.metadataOfAppleMusicId(id)
                    ?.takeIf { !session.isMapped(id) && playback?.preferredSource(id) == null }
                    ?.let { metadata ->
                        val sources = automaticLyricsLookupSources(config.settings(), true, metadata)
                        autoSession?.configureSources(id, sources)
                        if (sources.isNotEmpty()) autoSession?.ensureRequested(id)
                    }
            }
        }
        registration.onClose(identitySubscription::close)
        return TargetCapabilityInstall.Active("Standalone lyrics data installed")
    }
}
