package dev.amenhancer.module.hook

import android.app.Application
import dev.amenhancer.module.config.TargetConfigClient
import dev.amenhancer.module.settings.EmbeddedRuntimeSettingsController
import dev.amenhancer.module.ui.EmbeddedSettingsHost
import dev.amenhancer.module.ui.showEmbeddedLyricsMenu

internal fun assembleAppleMusicTarget(
    config: TargetConfigClient,
    application: Application,
    classLoader: ClassLoader,
    lyricsTypefaceSession: LyricsTypefaceResourceBinding,
    currentSong: CurrentSongIdentityCache,
    settingsController: EmbeddedRuntimeSettingsController,
    settingsHost: () -> EmbeddedSettingsHost?,
): TargetAdaptation {
    val automatic = createAutoLyricsRuntime(
        application,
        content = settingsController.content,
        catalogCache = settingsController::catalogCache,
        currentSong = currentSong,
        configuration = config::settings,
    )
    return AppleMusicHostFactory.appleMusic(config, application, classLoader, lyricsTypefaceSession, currentSong, automatic,
        onOpenLyricsMenu = { activity ->
            showEmbeddedLyricsMenu(
                activity, currentSong, automatic.playback, config::settings,
                controller = settingsController,
                settingsHost = settingsHost(),
            )
        },
        saveAutoMix = settingsController.saveAutoMix,
    ).also { target ->
        settingsController.onAutoMixChanged = target.autoMix::configure
        settingsController.onTitleCorrectionChanged = target.hleMetadata::setMode
    }
}
