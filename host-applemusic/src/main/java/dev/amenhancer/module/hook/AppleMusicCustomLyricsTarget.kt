package dev.amenhancer.module.hook

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import dev.amenhancer.module.config.TargetConfigClient
import dev.amenhancer.module.lyrics.CustomLyricsFilePolicy
import dev.amenhancer.module.lyrics.CustomLyricsFileReader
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
        autoSession = autoLyricsRuntime?.let { runtime ->
            AutoLyricsReplacementSession(
                fetchCandidate = { appleMusicId, sources, cached, current ->
                    val details = currentSong.current()?.details?.takeIf { it.appleMusicId == appleMusicId }
                    runtime.resolver.fetch(appleMusicId, sources, details, cached, current)?.let { candidate ->
                        if (candidate === cached[candidate.source]) return@let candidate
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
                lookupTimeMs = SystemClock::uptimeMillis,
            )
        }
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
                        (playback?.preferredSource(id) == CustomLyricsSources.AM_NATIVE ||
                            (playback?.manualEntry(id)?.enabled != true &&
                                !session.isMapped(id) &&
                                autoSession?.readyReplacementFor(id) == null))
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
            val sources = automaticLyricsLookupSources(settings, native != null, metadata)
            var automatic: Any? = null
            var automaticPending = false
            var waitingForAutomatic = false
            val activeAutoSession = autoSession
            if (explicit == null && manual == null && automaticEnabled && preferred == null && activeAutoSession != null) {
                activeAutoSession.configureSources(id, sources)
                if (sources.isNotEmpty()) {
                    automatic = activeAutoSession.replacementFor(id)
                    automaticPending = automatic == null && activeAutoSession.hasPendingLookup(id)
                    waitingForAutomatic = automaticPending && (native == null ||
                        activeAutoSession.shouldHoldNative(id) { delayMs, isCurrent ->
                            resultBridge.onReplacementPublished(id, delayMs, isCurrent)
                        })
                    if (automatic == null && !waitingForAutomatic) automatic = activeAutoSession.readyReplacementFor(id)
                }
            }
            val candidate = autoSession?.candidateFor(id)
            val waitingForSource = explicit == null && manual == null && automatic == null &&
                (waitingForAutomatic || selectionPending && preferred != CustomLyricsSources.AM_NATIVE)
            val nativeSelected = explicit?.source == CustomLyricsSources.AM_NATIVE ||
                (explicit == null && manual == null && automatic == null && native != null && !waitingForSource)
            val base = explicit?.payload ?: manual ?: automatic ?: native.takeUnless { waitingForSource }
            val source = explicit?.source ?: when {
                manual != null -> CustomLyricsSources.MANUAL
                automatic != null -> candidate?.source ?: CustomLyricsSources.AUTO_CACHE
                else -> CustomLyricsSources.AM_NATIVE
            }
            val raw = when {
                explicit != null -> explicit.ttml
                manual != null || automatic != null -> base?.let(parser::documentOf)
                else -> nativeRaw
            }
            val sourceSelected = explicit != null || manual != null || automatic != null || nativeSelected
            if (base != null) playback?.onSelected(id, source, base, raw)
            refreshSession?.onSongChanged(id, cacheReady = sourceSelected && source in setOf(
                CustomLyricsSources.AMLL,
                CustomLyricsSources.AM_LYRICS,
                CustomLyricsSources.LUNABEAT,
            ))
            val translationEligible = nativeSelected && automaticEnabled &&
                playback?.isSuppressed(id) != true &&
                (explicit != null || (playback?.manualEntry(id)?.enabled != true &&
                    !session.isMapped(id))) &&
                metadata?.hasTranslation != true && (metadata == null || metadata.language == null || metadata.isForeign)
            val enhanced = if (selectionPending || (automaticPending && nativeSelected)) {
                llmSession?.pauseForSourceChange(id, raw)
            } else if (sourceSelected && base != null) {
                llmSession?.onSelected(id)
                val details = currentSong.current()?.takeIf { it.details.appleMusicId == id }?.details
                if (raw != null) llmSession?.replacementFor(id, raw, details?.title, details?.artist,
                    allowTranslation = translationEligible,
                    translationSkipReason = when {
                        !nativeSelected -> dev.amenhancer.module.lyrics.LlmLyricsPhase.NATIVE_ONLY
                        metadata?.hasTranslation == true -> dev.amenhancer.module.lyrics.LlmLyricsPhase.EXISTS
                        metadata?.language != null && !metadata.isForeign -> dev.amenhancer.module.lyrics.LlmLyricsPhase.NOT_NEEDED
                        else -> dev.amenhancer.module.lyrics.LlmLyricsPhase.UNSUPPORTED
                    })
                else { llmSession?.onNativeInputUnavailable(id); null }
            } else { llmSession?.onHigherPriorityResult(id); null }
            LyricsDocumentSelection(enhanced ?: base, waitingForSource, source)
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

        session.start()
        val identitySubscription = currentSong.addListener { current ->
            val appleMusicId = current?.details?.appleMusicId
            if (observedManual?.appleMusicId != appleMusicId) observedManual = null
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
