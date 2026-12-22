package dev.amenhancer.module.hook

import android.app.Application
import android.app.Activity
import android.content.res.Resources
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.amenhancer.host.applemusic.AppleMusicHostProfile
import dev.amenhancer.module.ModuleConstants
import dev.amenhancer.module.config.TargetConfigClient
import java.util.concurrent.atomic.AtomicReference

/** Apple Music composition; the application supplies configuration and automatic-lyric services. */
object AppleMusicHostFactory {
    fun installDensity(application: Application, configuredDpi: Int): AppleMusicDpiOverrideStatus = AppleMusicDpiOverrideRuntime.install(application,configuredDpi)
    fun densityStatus(): AppleMusicDpiOverrideStatus = AppleMusicDpiOverrideRuntime.status

    private fun settingsNames(context: android.content.Context): org.json.JSONObject {
        val build=targetBuild(context)
        return checkNotNull(dev.amenhancer.host.applemusic.AppleMusicHostProfiles.find(build.packageName,build.versionName,build.versionCode)).document.getJSONObject("settings")
    }
    private fun fragmentFamily(context: android.content.Context): Boolean {
        val build = targetBuild(context)
        return dev.amenhancer.host.applemusic.AppleMusicHostProfiles.find(
            build.packageName, build.versionName, build.versionCode,
        )?.family == "fragment-content"
    }
    internal fun usesLegacyLyrics(context: android.content.Context): Boolean {
        val build = targetBuild(context)
        return dev.amenhancer.host.applemusic.AppleMusicHostProfiles.find(
            build.packageName, build.versionName, build.versionCode,
        )?.let { it.productionEnabled && it.usesLegacyLyrics } == true
    }
    fun preservesNativeEditorialVideo(context: android.content.Context): Boolean = fragmentFamily(context)
    fun settingsActivityMatcher(context: android.content.Context, playerClass: Class<*>?): SettingsActivityMatcher =
        if (fragmentFamily(context)) FragmentSettingsNativeFactory.activityMatcher(context)
        else settingsNames(context).let { LegacySettingsActivityMatcher(playerClass,it.getString("playerActivity"),it.getString("mainActivity"),context.packageName) }
    fun settingsViewBridge(context: android.content.Context, onOpen: (android.app.Activity)->Unit): SettingsViewBridge =
        if (fragmentFamily(context)) FragmentSettingsNativeFactory.viewBridge(context,onOpen)
        else LegacySettingsViewBridge(context,onOpen)
    fun installSettingsEntry(context: android.content.Context, loader: ClassLoader, observer: SettingsEntryObserver) =
        if (fragmentFamily(context)) { FragmentSettingsNativeFactory.install(context,loader,observer); Unit }
        else LegacySettingsEntryInstaller(context).install(loader,observer)

    fun bindChrome(activity: android.app.Activity): ChromeHostBinding = LegacyChromeHostBinding(activity)
    fun miniPlayerTextViews(root: View): List<TextView> =
        listOf("mini_player_title", "mini_player_artist").mapNotNull { name ->
            val id = root.resources.getIdentifier(name, "id", ModuleConstants.TARGET_PACKAGE)
            root.findViewById<View>(id) as? TextView
        }
    fun miniPlayerTintIcons(root: View): List<ImageView> =
        listOf("mini_player_play_btn", "mini_player_back_btn", "mini_player_next_btn").mapNotNull { name ->
            val id = root.resources.getIdentifier(name, "id", ModuleConstants.TARGET_PACKAGE)
            root.findViewById<View>(id) as? ImageView
        }

    fun installChromeHooks(loader: ClassLoader, build: TargetBuild, observer: ChromeHookObserver): HostSubscription =
        LegacyChromeHookInstaller.install(loader, build, observer)
    fun newTypefaceResources(): LyricsTypefaceResourceBinding = LyricsTypefaceSession()
    fun registerDualPaneResources() {
        DualPaneResourceHook.install()
        FragmentDualPaneResources.install()
    }
    fun registerLyricAuxiliaryResources() = LyricCreditsRowResourceHook.install()
    fun installLayoutCallbacks() = LayoutInflationRegistry.install()
    fun registerChromeResources(observer: (View) -> Unit) {
        listOf("bottom_navigation", "mini_player").forEach { name ->
            LayoutInflationRegistry.register(name, observer)
        }
    }

    private fun installLyricPronunciationPairAlignment(
        profile: AppleMusicHostProfile,
        resources: Resources,
    ): TargetCapabilityInstall {
        val layoutName = profile.document.optJSONObject("layoutVariants")
            ?.optString("lyricPronunciationPairLayout").orEmpty()
        if (!profile.productionEnabled || layoutName.isBlank()) {
            return TargetCapabilityInstall.Unsupported("No verified word pronunciation pair layout")
        }
        if (resources.getIdentifier(layoutName, "layout", profile.packageName) == 0) {
            return TargetCapabilityInstall.Degraded("Word pronunciation pair layout is missing: $layoutName")
        }
        LayoutInflationRegistry.register(layoutName) { root ->
            if (root is LinearLayout && root.orientation == LinearLayout.VERTICAL &&
                root.layoutParams?.width == ViewGroup.LayoutParams.WRAP_CONTENT
            ) {
                // The wider child determines the group width. The host keeps its mixed-direction rows separate.
                root.setHorizontalGravity(Gravity.CENTER_HORIZONTAL)
                root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                    compensateLyricPronunciationEdges(root)
                }
            }
        }
        return TargetCapabilityInstall.Active("Word pronunciation pair alignment registered")
    }

    fun appleMusic(
        config: TargetConfigClient,
        application: Application,
        classLoader: ClassLoader,
        lyricsTypefaceSession: LyricsTypefaceResourceBinding,
        currentSong: CurrentSongIdentityCache = CurrentSongIdentityCache(),
        autoLyricsRuntime: AutoLyricsRuntime? = null,
        onOpenLyricsMenu: (Activity) -> Unit = {},
        saveAutoMix: ((Boolean) -> Boolean)? = null,
        createTabletTranslationGlass: (android.view.ViewGroup) -> TabletTranslationGlass? = { null },
    ): TargetAdaptation {
        val build = targetBuild(application)
        val profile = checkNotNull(dev.amenhancer.host.applemusic.AppleMusicHostProfiles.find(build.packageName, build.versionName, build.versionCode))
        check(profile.family in setOf("legacy-activity", "fragment-content")) {
            "Host family ${profile.family} needs its own verified native capability factory"
        }
        val resolver = IndexedTargetSymbolResolver(
            build = build,
            source = ApkTargetClassSource(application, classLoader),
        )
        val typefaceSession = lyricsTypefaceSession as LyricsTypefaceSession
        val settings = config.settings()
        val standalone = profile.supportsPlayer
        val legacyLyrics = profile.usesLegacyLyrics
        LyricsPronunciationMatching.install(profile, classLoader)
        val lyricsMenuTarget = AppleMusicLyricsMenuTarget(
            profile, classLoader, onOpenLyricsMenu,
            { config.settings().customLyricsEnabled },
            { currentSong.current()?.details?.appleMusicId },
        )
        fun installLyricsMenu(
            registration: HookRegistrationScope,
            presentation: LyricsComponentPresentation?,
        ): TargetCapabilityInstall = lyricsMenuTarget.install(registration, presentation)
        val lyricsComponent = if (profile.supportsLyricsComponent) {
            AppleMusicLyricsComponentTarget(profile, classLoader, currentSong, typefaceSession, autoLyricsRuntime?.playback, ::installLyricsMenu)
        } else null
        val componentInstall by lazy { lyricsComponent?.install() }
        val customLyrics = AppleMusicCustomLyricsTarget(
            config = config,
            symbols = resolver,
            currentSong = currentSong,
            autoLyricsRuntime = autoLyricsRuntime,
            legacyLyrics = legacyLyrics,
            installMenu = if (legacyLyrics) { registration -> installLyricsMenu(registration, null) } else null,
            installDirectEntry = if (standalone) null else { registration, ready, onRefreshAvailable ->
                installDirectLyricsEntry(profile, classLoader, resolver, registration, ready, onRefreshAvailable)
            },
            lyricsDocumentSink = lyricsComponent?.let { component ->
                object : LyricsDocumentSink {
                    override fun onInstalled(fragment: Any, currentSongId: Long?, pointer: Any?, finalTtml: String?) {
                        if (componentInstall is TargetCapabilityInstall.Active && component.ownsInstalledPointer(fragment, pointer)) {
                            component.onInstalled(fragment, currentSongId, finalTtml)
                        }
                    }

                    override fun supportsDirect(): Boolean =
                        componentInstall is TargetCapabilityInstall.Active && component.supportsDirect()

                    override fun holdNative(fragment: Any, currentSongId: Long) {
                        if (componentInstall is TargetCapabilityInstall.Active) component.holdNative(fragment, currentSongId)
                    }

                    override fun offerDirect(fragment: Any, currentSongId: Long, source: String, document: OpaqueTtmlParser.Document?, onFallback: () -> Unit): Boolean =
                        componentInstall is TargetCapabilityInstall.Active &&
                            component.offerDirect(fragment, currentSongId, source, document, onFallback)

                    override fun hasDirect(fragment: Any, currentSongId: Long): Boolean =
                        componentInstall is TargetCapabilityInstall.Active && component.hasDirect(fragment, currentSongId)
                }
            },
        )
        val autoMix = AppleMusicAutoMixTarget(profile, classLoader, settings.autoMixEnabled)
        val metadataRuntime = AtomicReference<HleMetadataRuntime?>()
        val standaloneLyrics = if (standalone) {
            runCatching { RetiredFragmentPane.install(classLoader, profile) }.onFailure {
                ModernXposedRuntime.log("Could not install retired player pane cleanup", it)
            }
            runCatching {
                val playback = StandalonePlayback(
                    classLoader, profile, currentSong, customLyrics, typefaceSession, autoMix, saveAutoMix, lyricsMenuTarget,
                    metadataRuntime::get,
                )
                try {
                    playback.install()
                    val feed = customLyrics.installStandalone()
                    check(feed is TargetCapabilityInstall.Active) { feed.message }
                    FragmentChromeFactory.playback = playback
                    feed
                } catch (error: Throwable) {
                    playback.close()
                    throw error
                }
            }.getOrElse { error ->
                ModernXposedRuntime.log("Standalone player installation failed", error)
                config.reportHealth(dev.amenhancer.module.model.FeatureHealth(
                    dev.amenhancer.module.ModuleConstants.FEATURE_STANDALONE_PLAYER,
                    dev.amenhancer.module.model.FeatureState.FAILED,
                    dev.amenhancer.module.i18n.ModuleText.STANDALONE_FAILED.text(
                        locale = application.resources.configuration.locales[0]), build.displayName))
                TargetCapabilityInstall.Degraded("Standalone lyric data unavailable: ${error.message ?: error.javaClass.simpleName}")
            }
        } else null
        val karaokeAnimation = AppleMusicCjkKaraokeAnimationTarget(
            symbols = resolver,
            foregroundTextField = profile.document.optJSONObject("cjk")
                ?.optString("foregroundTextField", "U") ?: "U",
            maxSpanGlowCharacters = profile.document.optJSONObject("cjk")
                ?.optInt("maxSpanGlowCharacters", 1) ?: 1,
        )
        val lyricRepairs by lazy {
            val parser = customLyrics.installParserRepair()
            val alignment = installLineLyricAgentAlignment(profile, classLoader, application.resources) {
                config.settings().lyricEffectsOptimizationEnabled
            }
            val pronunciationAlignment = installLyricPronunciationPairAlignment(profile, application.resources)
            val terminal = AppleMusicCjkTerminalGradientTarget(profile, classLoader).install()
            val splitGlow = karaokeAnimation.installSplitWordGlow(
                profile.document.optJSONObject("cjk")?.optJSONObject("splitWordGlow"),
            )
            val optionalRepairs = listOf(alignment, pronunciationAlignment, terminal, splitGlow)
            val repairs = listOf(parser) + optionalRepairs.filterNot { it is TargetCapabilityInstall.Unsupported }
            val message = (listOf(parser) + optionalRepairs).joinToString("; ") { it.message }
            when {
                repairs.all { it is TargetCapabilityInstall.Active } -> TargetCapabilityInstall.Active(message)
                repairs.all { it is TargetCapabilityInstall.Unsupported } -> TargetCapabilityInstall.Unsupported(message)
                else -> TargetCapabilityInstall.Degraded(message)
            }
        }
        val componentWithDocumentFeed by lazy {
            val component = componentInstall
                ?: return@lazy TargetCapabilityInstall.Unsupported("Lyrics component has no exact host contract")
            if (component !is TargetCapabilityInstall.Active) return@lazy component
            customLyrics.installLyricsData()
        }
        val nativeOnly = TargetCapabilityInstall.Unsupported(
            if (standalone) "The standalone player renders its own lyric effects" else "The lyrics component renders its own effects",
        )
        return TargetAdaptation(
            identity = build.displayName,
            build = build,
            currentSong = currentSong,
            playerRecovery = if (standalone) PlayerRecoveryTarget {
                TargetCapabilityInstall.Unsupported("The standalone player owns expanded artwork and background")
            } else FragmentPlayerRecoveryTarget(resolver, build),
            autoMix = autoMix,
            startupPagePrewarm = FragmentStartupPagePrewarmTarget(
                application, classLoader, { config.settings().startupPagePrewarmEnabled },
                onFailure = { error -> config.reportHealth(dev.amenhancer.module.model.FeatureHealth(
                    dev.amenhancer.module.ModuleConstants.FEATURE_STARTUP_PAGE_PREWARM,
                    dev.amenhancer.module.model.FeatureState.DEGRADED,
                    "Startup page prewarming stopped: ${error.cause?.message ?: error.message ?: error.javaClass.simpleName}",
                    build.displayName,
                )) },
            ),
            dualPane = when {
                standalone -> DualPaneTarget {
                    TargetCapabilityInstall.Unsupported("The standalone player owns the tablet layout")
                }
                profile.family == "fragment-content" -> FragmentDualPaneTarget(
                resolver, build, directLyricsReady = customLyrics::isDirectLyricsReady,
                translationActive = { lyricsComponent?.translationActive(it) == true },
                lyricsMenu = { lyricsMenuTarget },
                createTranslationGlass = createTabletTranslationGlass,
                )
                else -> AppleMusicDualPaneTarget(resolver, build)
            },
            editorialVideo = editorialVideoTargetForFamily(profile.family) {
                AppleMusicEditorialVideoTarget(application, resolver)
            },
            cellularDataEntry = if (profile.family == "fragment-content") FragmentCellularDataEntryTarget(
                resolver, build, classLoader, { config.settings().forceCellularDataEntryEnabled },
            ) else AppleMusicCellularDataEntryTarget(
                symbols = resolver,
                build = build,
                enabled = { config.settings().forceCellularDataEntryEnabled },
            ),
            bidirectionalLyricBlur = BidirectionalLyricBlurTarget {
                if (legacyLyrics) AppleMusicBidirectionalLyricBlurTarget(profile, classLoader).install() else nativeOnly
            },
            cjkKaraokeAnimation = CjkKaraokeAnimationTarget {
                if (legacyLyrics) karaokeAnimation.install() else nativeOnly
            },
            lyricWrapSweep = LyricWrapSweepTarget {
                if (legacyLyrics) AppleMusicLyricWrapSweepTarget(profile, classLoader).install() else nativeOnly
            },
            lyricBackgroundHighlight = LyricBackgroundHighlightTarget {
                if (legacyLyrics) AppleMusicLyricBackgroundHighlightTarget(profile, classLoader,
                    onFailure = { message -> config.reportHealth(dev.amenhancer.module.model.FeatureHealth(
                        ModuleConstants.FEATURE_LYRIC_BACKGROUND_HIGHLIGHT,
                        dev.amenhancer.module.model.FeatureState.DEGRADED, message, build.displayName,
                    )) },
                ).install() else nativeOnly
            },
            lyricsTypeface = LyricsTypefaceTarget {
                if (legacyLyrics) AppleMusicLyricsTypefaceTarget(resolver, typefaceSession).install() else nativeOnly
            },
            customLyrics = if (standaloneLyrics == null) customLyrics else CustomLyricsTarget { standaloneLyrics },
            lyricsParser = LyricsParserTarget {
                when {
                    !legacyLyrics -> nativeOnly
                    config.settings().lyricEffectsOptimizationEnabled -> lyricRepairs
                    else -> customLyrics.installParserRepair()
                }
            },
            lyricsComponent = LyricsComponentTarget { componentWithDocumentFeed },
            currentSongIdentity = AppleMusicCurrentSongIdentityTarget(
                resolver,
                currentSong,
            ),
            catalogLanguage = AppleMusicCatalogLanguageTarget(
                symbols = resolver,
                rawTargetLanguage = settings.titleCorrectionMode.catalogLanguage.orEmpty(),
            ),
            hleMetadata = HleMetadataTarget {
                val activeModule = ModernXposedRuntime.activeModule()
                    ?: return@HleMetadataTarget TargetCapabilityInstall.Degraded(
                        "Modern Xposed module was not attached",
                    )
                runCatching {
                    val runtime = HleMetadataRuntime(
                        module = activeModule,
                        application = application,
                        classLoader = classLoader,
                        mode = settings.titleCorrectionMode,
                    )
                    runtime.install().also { metadataRuntime.set(runtime) }
                }.getOrElse { error ->
                    ModernXposedRuntime.log("HLE metadata runtime install failed", error)
                    TargetCapabilityInstall.Degraded(
                        "HLE metadata runtime failed: ${error.message ?: error.javaClass.simpleName}",
                    )
                }
            },
        )
    }
}
