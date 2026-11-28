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
        val settings = config.settings()
        if (settings.lyricsPronunciationEnabled) LyricsPronunciationMatching.install(profile, classLoader)
        val customLyrics = AppleMusicCustomLyricsTarget(
            config = config,
            symbols = resolver,
            currentSong = currentSong,
            autoLyricsRuntime = autoLyricsRuntime,
            installMenu = { registration -> AppleMusicLyricsMenuTarget(profile, classLoader, onOpenLyricsMenu).install(registration) },
        )
        val karaokeAnimation = AppleMusicCjkKaraokeAnimationTarget(
            symbols = resolver,
            foregroundTextField = profile.document.optJSONObject("cjk")
                ?.optString("foregroundTextField", "U") ?: "U",
            maxSpanGlowCharacters = profile.document.optJSONObject("cjk")
                ?.optInt("maxSpanGlowCharacters", 1) ?: 1,
        )
        val backgroundGlow by lazy {
            installLyricBackgroundGlow(profile, classLoader, application.resources,
                nativeEnabled = settings.lyricEffectsOptimizationEnabled,
                cjkEnabled = settings.cjkKaraokeAnimationEnabled)
        }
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
            val scrollMotion = installLyricScrollMotion(profile, classLoader)
            val backgroundPlacement = installLyricBackgroundPlacement(profile, classLoader)
            val optionalRepairs = listOf(alignment, pronunciationAlignment, terminal, splitGlow, scrollMotion,
                backgroundPlacement, backgroundGlow)
            val repairs = listOf(parser) + optionalRepairs.filterNot { it is TargetCapabilityInstall.Unsupported }
            val message = (listOf(parser) + optionalRepairs).joinToString("; ") { it.message }
            when {
                repairs.all { it is TargetCapabilityInstall.Active } -> TargetCapabilityInstall.Active(message)
                repairs.all { it is TargetCapabilityInstall.Unsupported } -> TargetCapabilityInstall.Unsupported(message)
                else -> TargetCapabilityInstall.Degraded(message)
            }
        }
        return TargetAdaptation(
            identity = build.displayName,
            build = build,
            currentSong = currentSong,
            playerRecovery = FragmentPlayerRecoveryTarget(resolver, build),
            startupPagePrewarm = FragmentStartupPagePrewarmTarget(
                application, classLoader, { config.settings().startupPagePrewarmEnabled },
                onFailure = { error -> config.reportHealth(dev.amenhancer.module.model.FeatureHealth(
                    dev.amenhancer.module.ModuleConstants.FEATURE_STARTUP_PAGE_PREWARM,
                    dev.amenhancer.module.model.FeatureState.DEGRADED,
                    "Startup page prewarming stopped: ${error.cause?.message ?: error.message ?: error.javaClass.simpleName}",
                    build.displayName,
                )) },
            ),
            dualPane = if (profile.family == "fragment-content") FragmentDualPaneTarget(resolver, build)
                else AppleMusicDualPaneTarget(resolver, build),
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
            bidirectionalLyricBlur = AppleMusicBidirectionalLyricBlurTarget(profile, classLoader),
            cjkKaraokeAnimation = CjkKaraokeAnimationTarget {
                val foreground = karaokeAnimation.install()
                when (val background = backgroundGlow) {
                    is TargetCapabilityInstall.Unsupported -> foreground
                    else -> {
                        val message = "${foreground.message}; ${background.message}"
                        if (foreground is TargetCapabilityInstall.Active && background is TargetCapabilityInstall.Active) {
                            TargetCapabilityInstall.Active(message)
                        } else TargetCapabilityInstall.Degraded(message)
                    }
                }
            },
            lyricWrapSweep = AppleMusicLyricWrapSweepTarget(profile, classLoader),
            lyricBackgroundHighlight = AppleMusicLyricBackgroundHighlightTarget(profile, classLoader,
                onFailure = { message -> config.reportHealth(dev.amenhancer.module.model.FeatureHealth(
                    dev.amenhancer.module.ModuleConstants.FEATURE_LYRIC_BACKGROUND_HIGHLIGHT,
                    dev.amenhancer.module.model.FeatureState.DEGRADED, message, build.displayName,
                )) },
            ),
            lyricsTypeface = AppleMusicLyricsTypefaceTarget(
                symbols = resolver,
                session = lyricsTypefaceSession as LyricsTypefaceSession,
            ),
            customLyrics = customLyrics,
            lyricsParser = LyricsParserTarget { lyricRepairs },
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
                    HleMetadataRuntime(
                        module = activeModule,
                        application = application,
                        classLoader = classLoader,
                        mode = settings.titleCorrectionMode,
                    ).install()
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
