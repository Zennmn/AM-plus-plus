package dev.amenhancer.module.hook

import android.app.Application
import android.app.Activity
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import dev.amenhancer.module.ModuleConstants
import dev.amenhancer.module.config.TargetConfigClient
import dev.amenhancer.module.config.TitleCorrectionMode
import dev.amenhancer.module.model.LyricsTextMatch

/** Apple Music composition; the application supplies configuration and automatic-lyric services. */
object AppleMusicHostFactory {
    fun installDensity(application: Application, configuredDpi: Int): AppleMusicDpiOverrideStatus = AppleMusicDpiOverrideRuntime.install(application,configuredDpi)
    fun densityStatus(): AppleMusicDpiOverrideStatus = AppleMusicDpiOverrideRuntime.status

    fun settingsActivityMatcher(context: android.content.Context): SettingsActivityMatcher =
        FragmentSettingsNativeFactory.activityMatcher(context)

    fun settingsViewBridge(context: android.content.Context, onOpen: (Activity) -> Unit): SettingsViewBridge =
        FragmentSettingsNativeFactory.viewBridge(context, onOpen)

    fun installSettingsEntry(context: android.content.Context, loader: ClassLoader, observer: SettingsEntryObserver) {
        FragmentSettingsNativeFactory.install(context, loader, observer)
    }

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

    fun newTypefaceResources(): LyricsTypefaceResourceBinding = LyricsTypefaceSession()
    fun installLayoutCallbacks() = LayoutInflationRegistry.install()

    fun appleMusic(
        config: TargetConfigClient,
        application: Application,
        classLoader: ClassLoader,
        lyricsTypefaceSession: LyricsTypefaceResourceBinding,
        currentSong: CurrentSongIdentityCache = CurrentSongIdentityCache(),
        autoLyricsRuntime: AutoLyricsRuntime? = null,
        onOpenLyricsMenu: (Activity) -> Unit = {},
        saveAutoMix: ((Boolean) -> Boolean)? = null,
    ): TargetAdaptation {
        val build = targetBuild(application)
        val profile = checkNotNull(dev.amenhancer.host.applemusic.AppleMusicHostProfiles.find(build.packageName, build.versionName, build.versionCode))
        check(profile.supportsPlayer) {
            "Host family ${profile.family} needs its own verified native capability factory"
        }
        val resolver = IndexedTargetSymbolResolver(
            build = build,
            source = ApkTargetClassSource(application, classLoader),
        )
        val typefaceSession = lyricsTypefaceSession as LyricsTypefaceSession
        val settings = config.settings()
        LyricsPronunciationMatching.install(profile, classLoader)
        val lyricsMenuTarget = AppleMusicLyricsMenuTarget(
            profile, onOpenLyricsMenu,
            { config.settings().customLyricsEnabled },
        )
        val customLyrics = AppleMusicCustomLyricsTarget(
            config = config,
            symbols = resolver,
            currentSong = currentSong,
            autoLyricsRuntime = autoLyricsRuntime,
        )
        val autoMix = AppleMusicAutoMixTarget(
            application, profile, classLoader, settings.autoMixEnabled, settings.autoMixAlgorithm,
        )
        val metadataRuntime = ModernXposedRuntime.activeModule()?.let { module ->
            runCatching { HleMetadataRuntime(module, application, classLoader, profile, resolver) }
                .onFailure { ModernXposedRuntime.log("HLE metadata runtime unavailable", it) }.getOrNull()?.also { runtime ->
                    runCatching { runtime.installArtwork() }
                        .onFailure { ModernXposedRuntime.log("Apple Music artwork continuity installation failed", it) }
                }
        }
        currentSong.lyricsCorrection = { id ->
            if (config.settings().titleCorrectionEnabled) {
                metadataRuntime?.effectiveAlias(id.toString())?.let { LyricsTextMatch(it.title, it.artist) }
            } else null
        }
        currentSong.lyricsAlbumCorrection = { id ->
            if (config.settings().titleCorrectionEnabled) {
                metadataRuntime?.effectiveAlias(id.toString())?.album?.takeIf(String::isNotBlank)
            } else null
        }
        val standaloneLyrics = run {
            runCatching { RetiredFragmentPane.install(classLoader, profile) }.onFailure {
                ModernXposedRuntime.log("Could not install retired player pane cleanup", it)
            }
            runCatching {
                val playback = StandalonePlayback(
                    classLoader, profile, currentSong, customLyrics, typefaceSession, autoMix, saveAutoMix, lyricsMenuTarget,
                    { metadataRuntime },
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
        }
        return TargetAdaptation(
            identity = build.displayName,
            build = build,
            currentSong = currentSong,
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
            cellularDataEntry = FragmentCellularDataEntryTarget(
                resolver, build, classLoader, { config.settings().forceCellularDataEntryEnabled },
            ),
            lyricsTypeface = LyricsTypefaceTarget(typefaceSession::install),
            customLyrics = CustomLyricsTarget { standaloneLyrics },
            currentSongIdentity = AppleMusicCurrentSongIdentityTarget(
                resolver,
                currentSong,
            ),
            hleMetadata = object : HleMetadataTarget {
                override fun install(): TargetCapabilityInstall = installMode(config.settings().titleCorrectionMode)

                override fun setMode(mode: TitleCorrectionMode?) {
                    if (mode == null) metadataRuntime?.setMode(null)
                    else installMode(mode)
                }

                private fun installMode(mode: TitleCorrectionMode): TargetCapabilityInstall {
                    val runtime = metadataRuntime ?: return TargetCapabilityInstall.Degraded("Modern Xposed module was not attached")
                    return runCatching { runtime.install(mode) }.getOrElse { error ->
                        ModernXposedRuntime.log("HLE metadata runtime install failed", error)
                        TargetCapabilityInstall.Degraded("HLE metadata runtime failed: " + (error.message ?: error.javaClass.simpleName))
                    }
                }
            },
        )
    }
}
