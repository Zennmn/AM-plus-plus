package dev.amenhancer.module.hook

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.Trace
import dev.amenhancer.module.config.TargetConfigClient
import dev.amenhancer.module.lyrics.AmllTtmlFormatConverter
import dev.amenhancer.module.lyrics.ChineseLyricsPronunciation
import dev.amenhancer.module.lyrics.CustomLyricsFilePolicy
import dev.amenhancer.module.lyrics.CustomLyricsFileReader
import dev.amenhancer.module.model.CustomLyricsEntry
import dev.amenhancer.module.model.CustomLyricsSources
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Delivers the selected text directly and observes native installs for the fallback source. */
internal interface LyricsDocumentSink {
    fun onInstalled(fragment: Any, currentSongId: Long?, pointer: Any?, finalTtml: String?)
    fun holdNative(fragment: Any, currentSongId: Long)
    fun supportsDirect(): Boolean
    fun offerDirect(fragment: Any, currentSongId: Long, source: String, document: OpaqueTtmlParser.Document?, onFallback: () -> Unit): Boolean
    fun hasDirect(fragment: Any, currentSongId: Long): Boolean
}

/** Owns the native parser seam and submits prepared lyrics through the host result contract. */
internal class AppleMusicCustomLyricsTarget(
    private val config: TargetConfigClient,
    private val symbols: TargetSymbolResolver,
    private val currentSong: CurrentSongIdentityCache,
    private val autoLyricsRuntime: AutoLyricsRuntime? = null,
    private val legacyLyrics: Boolean,
    private val installMenu: ((HookRegistrationScope) -> TargetCapabilityInstall)? = null,
    private val lyricsDocumentSink: LyricsDocumentSink? = null,
    private val installDirectEntry: ((HookRegistrationScope, (Any) -> Boolean, (() -> Unit) -> Unit) -> TargetCapabilityInstall)? = null,
) : CustomLyricsTarget {
    lateinit var standaloneBridge: LyricsResultSubmissionBridge
        private set
    @Volatile private var manualLookup: TargetCurrentSong? = null

    @Synchronized fun installStandalone(): TargetCapabilityInstall = installFeed(standalone = true)

    fun newStandaloneReceiver(activity: android.app.Activity, changed: () -> Unit, selection: () -> LyricSelection) =
        StandaloneLyricsReceiver(activity, standaloneBridge, autoLyricsRuntime?.playback, timingObservations,
            { manualLookup?.details?.appleMusicId == it }, changed, selection)

    private var installedResult: TargetCapabilityInstall? = null
    private val registration = HookRegistrationScope()
    private var installedParserResult: TargetCapabilityInstall? = null
    private val parserRegistration = HookRegistrationScope()
    private var installedLyricsDataResult: TargetCapabilityInstall? = null
    private val lyricsDataRegistration = HookRegistrationScope()
    private val timingObservations = TtmlTimingObservationRegistry()
    @Volatile private var parserObserver: ((String, Any?) -> Unit)? = null
    @Volatile private var directReadiness: ((Any) -> Boolean)? = null

    internal fun isDirectLyricsReady(item: Any): Boolean =
        registration.isActive && directReadiness?.invoke(item) == true

    /** Native input repair is independent of enabling user-managed lyric replacement. */
    @Synchronized fun installParserRepair(): TargetCapabilityInstall {
        installedParserResult?.let { return it }
        val result = runCatching {
            val resolution = symbols.resolve(AppleMusicSymbols.TtmlSongInfoFromTtml)
            val method = resolution.valueOrNull()
                ?: return@runCatching TargetCapabilityInstall.Degraded(resolution.summary)
            method.isAccessible = true
            check(ModernXposedRuntime.hookMethod(method, object : ModernMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val ttml = param.args.getOrNull(0) as? String ?: return
                    if (!legacyLyrics) return
                    runCatching {
                        val settings = config.settings()
                        var display = ttml
                        if (settings.lyricEffectsOptimizationEnabled && isSimplifiedLyricsLocale(Locale.getDefault())) {
                            display = AmllTtmlFormatConverter.repairSimplifiedReplacementBackgrounds(display)
                        }
                        if (settings.hideChinesePronunciation) display = ChineseLyricsPronunciation.strip(display)
                        if (display != ttml) {
                            param.extras["originalTtml"] = ttml
                            param.args[0] = display
                        }
                    }.onFailure { error ->
                        ModernXposedRuntime.log("native TTML preparation failed: $error")
                    }
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.throwable != null) return
                    // Observations retain the exact host input, not the repaired display document.
                    val original = param.extras["originalTtml"] as? String
                        ?: param.args.getOrNull(0) as? String ?: return
                    parserObserver?.invoke(original, param.result)
                }
            }, parserRegistration)) { "Native TTML parser hook unavailable" }
            parserRegistration.activate()
            TargetCapabilityInstall.Active("Native TTML parser hook installed")
        }.getOrElse { error ->
            TargetCapabilityInstall.Degraded("Native TTML parser repair unavailable: ${error.message}")
        }
        if (result !is TargetCapabilityInstall.Active) parserRegistration.close()
        installedParserResult = result
        return result
    }

    /**
     * Delivers native documents without enabling the custom-lyrics runtime. This
     * path owns no menu, ViewModel submission, source lookup or availability
     * changes; the full installer remains responsible when custom lyrics are on.
     */
    @Synchronized fun installLyricsData(): TargetCapabilityInstall {
        val sink = lyricsDocumentSink
            ?: return TargetCapabilityInstall.Unsupported("No lyrics document consumer is active")
        if (registration.isActive) return checkNotNull(installedResult)
        installedLyricsDataResult?.let { return it }

        val installResolution = symbols.resolve(AppleMusicSymbols.LyricsInstallMethod)
        val installMethod = installResolution.valueOrNull()
            ?: return TargetCapabilityInstall.Degraded(installResolution.summary)
        val seam = CurrentItemIdentitySeam(symbols)
        seam.resolve(installMethod)?.let { return TargetCapabilityInstall.Degraded(it) }

        parserObserver = { ttml, pointer ->
            timingObservations.record(
                pointer = pointer,
                metadata = TtmlTimingPolicy.metadataOf(ttml),
                nativeTtml = ttml,
            )
        }
        val parserResult = installParserRepair()
        if (parserResult !is TargetCapabilityInstall.Active) {
            parserObserver = null
            return parserResult
        }

        val result = runCatching {
            installMethod.isAccessible = true
            check(ModernXposedRuntime.hookMethod(installMethod, object : ModernMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!registration.isActive) beginNativeInstallTrace(param)
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    endNativeInstallTrace(param)
                    if (param.throwable != null || !lyricsDataRegistration.isActive || registration.isActive ||
                        Looper.myLooper() != Looper.getMainLooper()
                    ) return
                    val fragment = param.thisObject ?: return
                    val pointer = param.args.getOrNull(0)
                    deliverNativeLyrics(fragment, pointer, seam, sink)
                }
            }, lyricsDataRegistration)) { "Native lyric installation hook unavailable" }
            lyricsDataRegistration.activate()
            TargetCapabilityInstall.Active("Native lyric document observation installed")
        }.getOrElse { error ->
            lyricsDataRegistration.close()
            parserObserver = null
            TargetCapabilityInstall.Degraded("Native lyric document observation unavailable: ${error.message}")
        }
        if (result is TargetCapabilityInstall.Active) {
            lyricsDataRegistration.onClose { parserObserver = null }
            installedLyricsDataResult = result
        }
        return result
    }

    private fun deliverNativeLyrics(
        fragment: Any,
        pointer: Any?,
        seam: CurrentItemIdentitySeam,
        sink: LyricsDocumentSink,
    ) {
        val current = currentSong.current()
        val published = current?.details?.appleMusicId
        val fragmentId = seam.currentItemCanonicalIdOf(fragment, current)
        // A recently seen old fragment can still receive a late native install.
        if (fragmentId != null && published != null && fragmentId != published &&
            currentSong.canRebind(fragmentId, published)
        ) return
        val currentSongId = fragmentId ?: published
        val ttml = pointer?.let(timingObservations::nativeTtmlOf)
        sink.onInstalled(fragment, currentSongId, pointer, ttml)
    }

    @Synchronized override fun install(): TargetCapabilityInstall = installFeed(standalone = false)

    private fun installFeed(standalone: Boolean): TargetCapabilityInstall {
        installedResult?.let { return it }
        return try {
            installOnce(standalone).also { result ->
                if (result is TargetCapabilityInstall.Active) registration.activate()
                else if (!standalone && result.message.startsWith("Custom lyric ViewModel submission installed")) registration.activate()
                else registration.close()
                installedResult = result
            }
        } catch (error: Throwable) { registration.close(); throw error }
    }
    private fun hook(method: java.lang.reflect.Executable, callback: ModernMethodHook): Boolean =
        ModernXposedRuntime.hookMethod(method,callback,registration)

    private fun beginNativeInstallTrace(param: ModernMethodHook.MethodHookParam) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || !Trace.isEnabled()) return
        param.extras[NATIVE_INSTALL_TRACE] = true
        Trace.beginSection("AM++/lyrics/native-install")
    }

    private fun endNativeInstallTrace(param: ModernMethodHook.MethodHookParam) {
        if (param.extras[NATIVE_INSTALL_TRACE] == true) Trace.endSection()
    }

    private fun installOnce(standalone: Boolean): TargetCapabilityInstall {
        if (!standalone && !legacyLyrics && lyricsDocumentSink?.supportsDirect() != true) {
            return TargetCapabilityInstall.Unsupported("Custom lyrics require direct component delivery")
        }
        val installMethodResolution = if (standalone) null else symbols.resolve(AppleMusicSymbols.LyricsInstallMethod)
        val installMethod = installMethodResolution?.let { resolution ->
            val method = resolution.valueOrNull() ?: return TargetCapabilityInstall.Degraded(resolution.summary)
            if (runCatching { method.isAccessible = true }.isFailure) {
                return TargetCapabilityInstall.Degraded("PlayerLyricsViewFragment.I2 could not be made accessible; " + resolution.summary)
            }
            method
        }
        val ptrResolution = symbols.resolve(AppleMusicSymbols.SongInfoPtr)
        val ptrClass = ptrResolution.valueOrNull()
            ?: return TargetCapabilityInstall.Degraded(ptrResolution.summary)
        val nativeResolution = symbols.resolve(AppleMusicSymbols.SongInfoNative)
        val nativeClass = nativeResolution.valueOrNull()
            ?: return TargetCapabilityInstall.Degraded(nativeResolution.summary)
        val parserResolution = symbols.resolve(AppleMusicSymbols.TtmlParserNative)
        val parserClass = parserResolution.valueOrNull()
            ?: return TargetCapabilityInstall.Degraded(parserResolution.summary)
        val parseMethodResolution = symbols.resolve(AppleMusicSymbols.TtmlSongInfoFromTtml)
        val parseMethod = parseMethodResolution.valueOrNull()
            ?: return TargetCapabilityInstall.Degraded(parseMethodResolution.summary)
        val seam = installMethod?.let { method ->
            CurrentItemIdentitySeam(symbols).also { identity ->
                identity.resolve(method)?.let { return TargetCapabilityInstall.Degraded(it) }
            }
        }
        val nativeParser = TtmlNativeParser.create(
            parserClass = parserClass,
            parseMethod = parseMethod,
            ptrClass = ptrClass,
            nativeClass = nativeClass,
            allowNativeSubmission = legacyLyrics,
        ) ?: return TargetCapabilityInstall.Degraded(
            "TTML native parser surface was unavailable; " +
                listOf(
                    parserResolution.summary,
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
        val parser = OpaqueTtmlParser(
            native = nativeParser,
            allowNativeSubmission = legacyLyrics,
            executor = preparationExecutor,
            onSubmissionReady = { id ->
                mainHandler.post {
                    if (registration.isActive) resultBridge.onReplacementPublished(id)
                }
            },
            logger = ModernXposedRuntime::log,
        )
        var refreshDirectEntry: () -> Unit = {}
        val useDirect = if (!standalone && lyricsDocumentSink?.supportsDirect() == true) {
            val entry = installDirectEntry?.invoke(registration, ::isDirectLyricsReady) { refreshDirectEntry = it }
            if (entry != null && entry !is TargetCapabilityInstall.Active) {
                ModernXposedRuntime.log("Direct lyrics entry unavailable: ${entry.message}")
            }
            entry is TargetCapabilityInstall.Active
        } else false
        if (!standalone && config.settings().customLyricsEnabled) {
            installMenu?.invoke(registration)?.also {
                if (it !is TargetCapabilityInstall.Active) ModernXposedRuntime.log("Lyric menu unavailable: ${it.message}")
            }
        }
        if (!standalone && !useDirect && !legacyLyrics) {
            return TargetCapabilityInstall.Unsupported("Direct lyrics entry is unavailable")
        }
        val prepareLyrics = if (standalone || useDirect) parser::prepareDocument else parser::parse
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
            fragmentSongId = { seam?.currentItemCanonicalIdOf(it, currentSong.current()) },
            nativeFragmentSongId = { seam?.currentItemAdamIdOf(it) },
            itemSongId = { seam?.canonicalAdamIdOf(it, currentSong.current()) },
            selectDocument = selectDocument,
            allowNativeSubmission = legacyLyrics,
            forNativeSubmission = parser::forSubmission,
            isSubmissionPending = parser::isSubmissionPending,
            holdNative = { fragment, id -> lyricsDocumentSink?.holdNative(fragment, id) },
            deliverDirect = { fragment, id, source, document ->
                useDirect && lyricsDocumentSink?.offerDirect(fragment, id, source, document) {
                    if (registration.isActive) resultBridge.onReplacementPublished(id)
                } == true
            },
            hasDirect = { fragment, id -> lyricsDocumentSink?.hasDirect(fragment, id) == true },
            refreshDirectEntry = { if (useDirect) refreshDirectEntry() },
            automaticLookupCanDeliver = { id ->
                autoSession?.let { it.hasPendingLookup(id) || it.readyReplacementFor(id) != null } == true
            },
            isAlive = parser::isAlive,
            isCurrentSubmission = parser::isCurrentSubmission,
            documentOf = parser::documentOf,
            directDocumentOf = parser::directDocumentOf,
            logger = ModernXposedRuntime::log,
            standalone = standalone,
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

        val parserHooked = installParserRepair() is TargetCapabilityInstall.Active
        if (standalone) {
            if (!parserHooked) return TargetCapabilityInstall.Degraded("Standalone native TTML observation unavailable")
            registration.onClose(parserRegistration::close)
        }
        if (parserHooked) {
            val previousObserver = parserObserver
            parserObserver = { ttml, pointer ->
                if (registration.isActive) {
                    runCatching {
                        val moduleParse = parser.isModuleParse()
                        val metadata = TtmlTimingPolicy.metadataOf(ttml)
                        val appleMusicId = pointer?.let(parser::adamIdOf)
                        timingObservations.record(pointer, metadata, appleMusicId.takeUnless { moduleParse },
                            nativeTtml = ttml.takeIf {
                                !moduleParse &&
                                    (standalone || lyricsDocumentSink != null || autoLyricsRuntime?.llm != null || playback != null)
                            })
                        if (
                            !moduleParse &&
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
            }
            registration.onClose { parserObserver = previousObserver }
        }
        if (installMethod != null && seam != null) {
            // Attach the exact host ViewModel and guard an empty native fallback.
            // Selection and recovery still publish through the upstream result channel.
            val hooked = hook(installMethod, object : ModernMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val fragment = param.thisObject ?: return
                    val emptyInstall = param.args.isNotEmpty() && param.args[0] == null
                    resultBridge.attach(fragment, publish = !emptyInstall)
                    val pointer = param.args.getOrNull(0)
                    if (resultBridge.deferNativeInstall(fragment, pointer) ||
                        (emptyInstall && resultBridge.suppressEmptyInstall(fragment))) {
                        param.extras[SUPPRESSED_EMPTY_INSTALL] = true
                        param.result = null
                    } else if (lyricsDocumentSink != null) beginNativeInstallTrace(param)
                }
                override fun afterHookedMethod(param: MethodHookParam) {
                    endNativeInstallTrace(param)
                    if (param.throwable != null || param.extras[SUPPRESSED_EMPTY_INSTALL] == true) return
                    val fragment = param.thisObject ?: return
                    val pointer = param.args.getOrNull(0)
                    val sink = lyricsDocumentSink
                    if (sink == null) {
                        resultBridge.onInstalled(fragment, pointer)
                        return
                    }
                    resultBridge.onInstalled(fragment, pointer) { currentId, installed ->
                        val ttml = installed?.let { parser.documentOf(it) ?: timingObservations.nativeTtmlOf(it) }
                        sink.onInstalled(fragment, currentId, installed, ttml)
                    }
                }
            })
            if (!hooked) return TargetCapabilityInstall.Degraded("Lyric ViewModel owner hook unavailable")
        }
        fun replacementReady(id: Long): Boolean = session.replacementOrPrepareFor(id) != null ||
            autoSession?.replacementFor(id) != null || playback?.hasReadyLyrics(id) == true

        if (useDirect && seam != null) {
            directReadiness = readiness@{ item ->
                if (!config.settings().customLyricsEnabled) return@readiness false
                val current = currentSong.current() ?: return@readiness false
                val id = seam.canonicalAdamIdOf(item, current) ?: return@readiness false
                id == current.details.appleMusicId && (session.readyReplacementFor(id) != null ||
                    autoSession?.readyReplacementFor(id) != null || playback?.hasReadyLyrics(id) == true)
            }
            registration.onClose { directReadiness = null }
        }
        // Standalone lookups are driven by the current song, parser, and selection above.
        val availabilityResolution = if (standalone) null else symbols.resolve(AppleMusicSymbols.LyricsAvailabilityPredicate)
        val availabilityMethod = availabilityResolution?.valueOrNull()
        val availabilityHooked = availabilityMethod != null && seam != null && runCatching {
            availabilityMethod.isAccessible = true
            hook(availabilityMethod, object : ModernMethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    runCatching {
                        val nativeLyricsAvailable = param.result as? Boolean ?: return@runCatching
                        if (nativeLyricsAvailable) return@runCatching
                        val appleMusicId = seam.canonicalAdamIdOf(param.args.getOrNull(0), currentSong.current())
                            ?: return@runCatching
                        val sources = automaticLyricsLookupSources(config.settings(), false, null)
                        session.ensureRequested(appleMusicId)
                        autoSession?.configureSources(appleMusicId, sources)
                        autoSession?.ensureRequested(appleMusicId)
                        val replacementReady = replacementReady(appleMusicId)
                        // The first host check can gate both the item update and its lyrics request.
                        val cachedLyricsAvailable = !replacementReady && playback?.hasCachedLyrics(
                            appleMusicId,
                            sources.takeUnless { autoSession?.hasLookupMiss(appleMusicId) == true }.orEmpty(),
                        ) == true
                        if (
                            shouldExposeCustomLyrics(
                                nativeLyricsAvailable = nativeLyricsAvailable,
                                appleMusicId = appleMusicId,
                                replacementReady = replacementReady,
                                cachedLyricsAvailable = cachedLyricsAvailable,
                            ) || resultBridge.keepLyricsOpenForLookup(appleMusicId)
                        ) {
                            param.result = true
                        }
                    }.onFailure { error ->
                        ModernXposedRuntime.log("custom lyrics availability hook failed: $error")
                    }
                }
            })
        }.getOrDefault(false)
        session.start()
        val identitySubscription = currentSong.addListener { current ->
            val appleMusicId = current?.details?.appleMusicId
            if (observedManual?.appleMusicId != appleMusicId) observedManual = null
            appleMusicId?.let(session::ensureRequested)
            if (standalone && appleMusicId != null && config.settings().customLyricsEnabled) {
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
        if (availabilityResolution != null && !availabilityHooked) {
            return TargetCapabilityInstall.Degraded(
                "Custom lyric ViewModel submission installed, but unavailable-lyrics entry could not be enabled; " +
                    availabilityResolution.summary,
            )
        }
        if (!parserHooked && config.settings().let { it.llmLyricsEnabled || it.llmLyricsTransliterationEnabled }) {
            return TargetCapabilityInstall.Degraded(
                "Custom lyric ViewModel submission installed, but LLM native TTML observation unavailable; " +
                    parseMethodResolution.summary,
            )
        }
        if (standalone) return TargetCapabilityInstall.Active("Standalone lyrics data installed")
        return TargetCapabilityInstall.Active(
            "Custom lyric ViewModel submission installed" +
                (if (autoSession != null) " with automatic Word-TTML fallback" else "") + "; " +
                listOf(
                    checkNotNull(installMethodResolution).summary,
                    checkNotNull(availabilityResolution).summary,
                    if (useDirect) "delivery=Fantastic" else "delivery=ViewModel-result",
                    ptrResolution.summary,
                    nativeResolution.summary,
                    parserResolution.summary,
                    parseMethodResolution.summary,
                    "timingHooked=$parserHooked",
                    seam?.fieldSummary.orEmpty(),
                ).joinToString("; "),
        )
    }

    private companion object {
        const val SUPPRESSED_EMPTY_INSTALL = "lyricInstall.suppressedEmpty"
        const val NATIVE_INSTALL_TRACE = "lyricInstall.nativeTrace"
    }
}

/** Explicit script wins over region; ambiguous Chinese locales are left unchanged. */
internal fun isSimplifiedLyricsLocale(locale: Locale): Boolean {
    if (!locale.language.equals("zh", ignoreCase = true)) return false
    return if (locale.script.isNotEmpty()) locale.script.equals("Hans", ignoreCase = true)
        else locale.country.equals("CN", ignoreCase = true) || locale.country.equals("SG", ignoreCase = true)
}

internal fun selectLyricsInjectionAdamId(
    original: Any?,
    fragmentAdamId: Long?,
    publishedAdamId: Long?,
): Long? = if (
    original == null &&
    publishedAdamId != null &&
    publishedAdamId > 0L &&
    publishedAdamId != fragmentAdamId
) {
    publishedAdamId
} else {
    fragmentAdamId
}

/**
 * Apple emits a null SongInfoPtr when a playback item has no native lyrics,
 * and a live SongInfoPtr otherwise. Both forms can be recorded by the
 * ready-late reapply ledger while their custom replacement is preparing; the
 * ledger applies the same current-item and lifecycle gates to both.
 */
internal fun acceptsLyricsInstallArguments(args: Array<Any?>, ptrClass: Class<*>): Boolean =
    args.isNotEmpty() && (args[0] == null || ptrClass.isInstance(args[0]))

/**
 * Automatic lookup is fail-open for a missing native pointer and opt-in only
 * when the parser seam proved that the original document is not Word-timed or
 * is a foreign Word-timed document without a translation track. An unobserved
 * live pointer is left untouched rather than guessing.
 */
internal fun shouldTryAutoLyrics(
    original: Any?,
    metadata: TtmlDocumentMetadata?,
): Boolean = original == null ||
    shouldTryAutoLyricsForMetadata(metadata)

internal fun shouldTryAutoLyricsForMetadata(metadata: TtmlDocumentMetadata?): Boolean =
    metadata?.timingMode == TtmlTimingMode.NON_WORD || metadata?.needsTranslationFallback == true

internal fun shouldPrepareAutomaticLyrics(
    manualReplacement: Any?,
    autoEligible: Boolean,
): Boolean = manualReplacement == null && autoEligible

internal fun shouldExposeCustomLyrics(
    nativeLyricsAvailable: Boolean,
    appleMusicId: Long?,
    replacementReady: Boolean,
    cachedLyricsAvailable: Boolean = false,
): Boolean = nativeLyricsAvailable ||
    (appleMusicId != null && appleMusicId > 0L && (replacementReady || cachedLyricsAvailable))
