package dev.amenhancer.module.ui

import android.app.Activity
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.amenhancer.module.i18n.ModuleText
import dev.amenhancer.module.model.EnhancementDefaults
import dev.amenhancer.module.model.ModuleSettings
import top.yukonga.miuix.kmp.basic.HorizontalDivider

@Composable
internal fun EmbeddedSettingsHost.EmbeddedAnimationSettingsPage(
    settings: ModuleSettings,
    activity: Activity,
    onEdit: ((ModuleSettings) -> ModuleSettings) -> Unit,
) {
    val modified = settings.phoneLiquidGlassCollapseReboundPercent != EnhancementDefaults.GLASS_COLLAPSE_REBOUND_PERCENT ||
        settings.phoneLiquidGlassMiniReboundPercent != EnhancementDefaults.GLASS_MINI_REBOUND_PERCENT ||
        settings.phoneLiquidGlassMiniSinkBounceDp != EnhancementDefaults.GLASS_MINI_SINK_BOUNCE_DP ||
        settings.phoneLiquidGlassExpandReboundPercent != EnhancementDefaults.GLASS_EXPAND_REBOUND_PERCENT
    EmbeddedSettingsSection(
        title = localizedText(ModuleText.BOTTOM_BAR_ANIMATION_SETTINGS),
        endAction = if (modified) {
            {
                EmbeddedSettingsResetAction(localizedText(ModuleText.RESET_DEFAULT)) {
                    onEdit {
                        it.copy(
                            phoneLiquidGlassCollapseReboundPercent = EnhancementDefaults.GLASS_COLLAPSE_REBOUND_PERCENT,
                            phoneLiquidGlassMiniReboundPercent = EnhancementDefaults.GLASS_MINI_REBOUND_PERCENT,
                            phoneLiquidGlassMiniSinkBounceDp = EnhancementDefaults.GLASS_MINI_SINK_BOUNCE_DP,
                            phoneLiquidGlassExpandReboundPercent = EnhancementDefaults.GLASS_EXPAND_REBOUND_PERCENT,
                        )
                    }
                }
            }
        } else null,
    ) {
        EmbeddedSettingsGroup {
            EmbeddedSettingRange(
                activity = activity,
                title = localizedText(ModuleText.BOTTOM_BAR_COLLAPSE_REBOUND),
                value = settings.phoneLiquidGlassCollapseReboundPercent,
                range = ModuleSettings.MIN_PHONE_LIQUID_GLASS_COLLAPSE_REBOUND_PERCENT..ModuleSettings.MAX_PHONE_LIQUID_GLASS_COLLAPSE_REBOUND_PERCENT,
                unit = "%",
                summary = localizedText(ModuleText.BOTTOM_BAR_COLLAPSE_REBOUND_SUMMARY),
                defaultValue = EnhancementDefaults.GLASS_COLLAPSE_REBOUND_PERCENT,
            ) { value -> onEdit { it.copy(phoneLiquidGlassCollapseReboundPercent = value) } }
            HorizontalDivider(Modifier.padding(horizontal = 16.dp))
            EmbeddedSettingRange(
                activity = activity,
                title = localizedText(ModuleText.BOTTOM_BAR_MINI_REBOUND),
                value = settings.phoneLiquidGlassMiniReboundPercent,
                range = ModuleSettings.MIN_PHONE_LIQUID_GLASS_MINI_REBOUND_PERCENT..ModuleSettings.MAX_PHONE_LIQUID_GLASS_MINI_REBOUND_PERCENT,
                unit = "%",
                summary = localizedText(ModuleText.BOTTOM_BAR_MINI_REBOUND_SUMMARY),
                defaultValue = EnhancementDefaults.GLASS_MINI_REBOUND_PERCENT,
            ) { value -> onEdit { it.copy(phoneLiquidGlassMiniReboundPercent = value) } }
            HorizontalDivider(Modifier.padding(horizontal = 16.dp))
            EmbeddedSettingRange(
                activity = activity,
                title = localizedText(ModuleText.BOTTOM_BAR_MINI_SINK_BOUNCE),
                value = settings.phoneLiquidGlassMiniSinkBounceDp,
                range = ModuleSettings.MIN_PHONE_LIQUID_GLASS_MINI_SINK_BOUNCE_DP..ModuleSettings.MAX_PHONE_LIQUID_GLASS_MINI_SINK_BOUNCE_DP,
                unit = " dp",
                summary = localizedText(ModuleText.BOTTOM_BAR_MINI_SINK_BOUNCE_SUMMARY),
                defaultValue = EnhancementDefaults.GLASS_MINI_SINK_BOUNCE_DP,
            ) { value -> onEdit { it.copy(phoneLiquidGlassMiniSinkBounceDp = value) } }
            HorizontalDivider(Modifier.padding(horizontal = 16.dp))
            EmbeddedSettingRange(
                activity = activity,
                title = localizedText(ModuleText.BOTTOM_BAR_EXPAND_REBOUND),
                value = settings.phoneLiquidGlassExpandReboundPercent,
                range = ModuleSettings.MIN_PHONE_LIQUID_GLASS_EXPAND_REBOUND_PERCENT..ModuleSettings.MAX_PHONE_LIQUID_GLASS_EXPAND_REBOUND_PERCENT,
                unit = "%",
                summary = localizedText(ModuleText.BOTTOM_BAR_EXPAND_REBOUND_SUMMARY),
                defaultValue = EnhancementDefaults.GLASS_EXPAND_REBOUND_PERCENT,
            ) { value -> onEdit { it.copy(phoneLiquidGlassExpandReboundPercent = value) } }
        }
    }
}
