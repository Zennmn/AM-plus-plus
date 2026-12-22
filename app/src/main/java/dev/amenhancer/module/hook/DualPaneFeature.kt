package dev.amenhancer.module.hook

import dev.amenhancer.module.ModuleConstants

internal class DualPaneFeature : FeatureHook {
    override val key: String = ModuleConstants.FEATURE_DUAL_PANE

    override fun install(context: HookContext): FeatureInstallResult =
        context.target.dualPane.install().toFeatureInstallResult()
}
