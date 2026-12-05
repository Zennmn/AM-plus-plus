package dev.amenhancer.module.hook

import dev.amenhancer.module.ModuleConstants

/** Module setting and health adapter around user-managed lyric mappings. */
internal class CustomLyricsFeature : FeatureHook {
    override val key: String = ModuleConstants.FEATURE_CUSTOM_LYRICS

    override fun install(context: HookContext): FeatureInstallResult {
        val settings = context.config.settings()
        if (!settings.customLyricsEnabled && !settings.llmLyricsTransliterationEnabled) {
            return FeatureInstallResult.disabled()
        }
        return context.target.customLyrics.install().toFeatureInstallResult()
    }
}

/** Installs the replacement view and its document feed where the host supports them. */
internal class LyricsComponentFeature : FeatureHook {
    override val key: String = ModuleConstants.FEATURE_LYRICS_COMPONENT

    override fun install(context: HookContext): FeatureInstallResult =
        context.target.lyricsComponent.install().toFeatureInstallResult()
}

/** Parser repairs for profiles that use the native lyrics view. */
internal class LyricsParserFeature : FeatureHook {
    override val key: String = ModuleConstants.FEATURE_LYRICS_PARSER

    override fun install(context: HookContext): FeatureInstallResult {
        if (!context.config.settings().lyricEffectsOptimizationEnabled) {
            return FeatureInstallResult.disabled("歌词效果优化已关闭")
        }
        return context.target.lyricsParser.install().toFeatureInstallResult()
    }
}
