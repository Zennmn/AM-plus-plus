package dev.amenhancer.module.hook

import dev.amenhancer.module.ModuleConstants

internal class AutoMixFeature : FeatureHook {
    override val key = ModuleConstants.FEATURE_AUTO_MIX

    override fun install(context: HookContext): FeatureInstallResult =
        context.target.autoMix.install().toFeatureInstallResult()
}
