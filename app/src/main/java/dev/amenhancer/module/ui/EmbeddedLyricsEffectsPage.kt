package dev.amenhancer.module.ui

import android.app.Activity
import android.graphics.Typeface
import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.amenhancer.module.hook.LyricsPlaybackRuntimeRegistry
import dev.amenhancer.module.hook.tabletmedia.LyricsAudioOutput
import dev.amenhancer.module.i18n.ModuleText
import dev.amenhancer.module.model.LyricsDeviceOffset
import dev.amenhancer.module.model.LyricsFontManifest
import dev.amenhancer.module.model.LyricsInlinePronunciationAlignment
import dev.amenhancer.module.model.LyricsTypographyOverrides
import dev.amenhancer.module.model.ModuleSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private data class FontWeightPreset(
    val weight: Int,
    val label: ModuleText,
)

private val LyricsFontWeightPresets = listOf(
    FontWeightPreset(0, ModuleText.LYRICS_TYPOGRAPHY_DEFAULT),
    FontWeightPreset(300, ModuleText.LYRICS_WEIGHT_LIGHT),
    FontWeightPreset(400, ModuleText.LYRICS_WEIGHT_REGULAR),
    FontWeightPreset(500, ModuleText.LYRICS_WEIGHT_MEDIUM),
    FontWeightPreset(600, ModuleText.LYRICS_WEIGHT_SEMIBOLD),
    FontWeightPreset(700, ModuleText.LYRICS_WEIGHT_BOLD),
    FontWeightPreset(800, ModuleText.LYRICS_WEIGHT_EXTRABOLD),
    FontWeightPreset(900, ModuleText.LYRICS_WEIGHT_BLACK),
)

@Composable
internal fun EmbeddedSettingsHost.EmbeddedLyricsEffectsPage(
    activity: Activity,
    settings: ModuleSettings,
    revision: Int,
    onEdit: ((ModuleSettings) -> ModuleSettings) -> Unit,
    onOpenOffset: () -> Unit,
) {
    val usesLegacyLyrics = nativeBridge.usesLegacyLyrics(activity)
    if (!usesLegacyLyrics && !nativeBridge.supportsLyricsComponent(activity)) {
        EmbeddedSettingsNotice(localizedText(ModuleText.LYRICS_COMPONENT_UNAVAILABLE))
        return
    }

    val typography = settings.lyricsTypography
    val font = remember(revision) {
        runCatching { controller.currentSettings().fontManifest }.getOrDefault(settings.fontManifest)
    }

    var customTypeface by remember(font.enabled, font.fileId) { mutableStateOf<Typeface?>(null) }
    LaunchedEffect(font.enabled, font.fileId) {
        customTypeface = if (font.enabled && font.fileId.isNotBlank()) {
            withContext(Dispatchers.IO) { runCatching { controller.loadCustomFontTypeface() }.getOrNull() }
        } else {
            null
        }
    }

    val blurEffective = settings.futureBlurEnabled && (usesLegacyLyrics || !settings.lyricsLightweightMode)

    EmbeddedSettingsSection(localizedText(ModuleText.LYRICS_VISUAL_EFFECTS)) {
        EmbeddedSettingsGroup {
            val blurSummary = if (usesLegacyLyrics) {
                ModuleText.NATIVE_LYRIC_BLUR_SUMMARY
            } else {
                ModuleText.BIDIRECTIONAL_LYRIC_BLUR_SUMMARY
            }
            EmbeddedSettingSwitch(
                title = localizedText(ModuleText.BIDIRECTIONAL_LYRIC_BLUR),
                summary = localizedText(blurSummary),
                checked = settings.futureBlurEnabled,
                onCheckedChange = { value -> onEdit { it.copy(futureBlurEnabled = value) } },
            )
            if (usesLegacyLyrics) {
                EmbeddedSettingSwitch(
                    title = localizedText(ModuleText.CJK_KARAOKE_ANIMATION),
                    summary = localizedText(ModuleText.CJK_KARAOKE_ANIMATION_SUMMARY),
                    checked = settings.cjkKaraokeAnimationEnabled,
                    onCheckedChange = { value -> onEdit { it.copy(cjkKaraokeAnimationEnabled = value) } },
                )
                EmbeddedSettingSwitch(
                    title = localizedText(ModuleText.LYRIC_EFFECTS_OPTIMIZATION),
                    summary = localizedText(ModuleText.LYRIC_EFFECTS_OPTIMIZATION_SUMMARY),
                    checked = settings.lyricEffectsOptimizationEnabled,
                    onCheckedChange = { value -> onEdit { it.copy(lyricEffectsOptimizationEnabled = value) } },
                )
            } else {
                EmbeddedSettingSwitch(
                    title = localizedText(ModuleText.LYRICS_LIGHTWEIGHT_MODE),
                    summary = localizedText(ModuleText.LYRICS_LIGHTWEIGHT_MODE_SUMMARY),
                    checked = settings.lyricsLightweightMode,
                    onCheckedChange = { value -> onEdit { it.copy(lyricsLightweightMode = value) } },
                )
            }
            EmbeddedSettingSwitch(
                title = localizedText(ModuleText.HIDE_CHINESE_PRONUNCIATION),
                summary = localizedText(ModuleText.HIDE_CHINESE_PRONUNCIATION_SUMMARY),
                checked = settings.hideChinesePronunciation,
                onCheckedChange = { value -> onEdit { it.copy(hideChinesePronunciation = value) } },
            )
            AnimatedVisibility(
                visible = blurEffective,
                enter = fadeIn(tween(180)) + expandVertically(tween(220)),
                exit = fadeOut(tween(150)) + shrinkVertically(tween(200)),
            ) {
                Column(Modifier.fillMaxWidth()) {
                    HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                    EmbeddedSettingRange(
                        activity = activity,
                        title = localizedText(ModuleText.LYRIC_BLUR_OFFSET),
                        summary = localizedText(ModuleText.LYRICS_BLUR_OFFSET_SUMMARY),
                        value = settings.lyricBlurRadiusOffsetPx,
                        range = ModuleSettings.MIN_LYRIC_BLUR_RADIUS_OFFSET_PX..ModuleSettings.MAX_LYRIC_BLUR_RADIUS_OFFSET_PX,
                        unit = " px",
                        defaultValue = 0,
                        signed = true,
                        onChanged = { committed -> onEdit { it.copy(lyricBlurRadiusOffsetPx = committed) } },
                    )
                }
            }
        }
    }

    if (!usesLegacyLyrics) {
        EmbeddedSettingsSection(
            title = localizedText(ModuleText.LYRICS_TYPOGRAPHY),
            endAction = if (typography != LyricsTypographyOverrides()) {
                {
                    EmbeddedSettingsResetAction(localizedText(ModuleText.RESET_DEFAULT)) {
                        onEdit { it.copy(lyricsTypography = LyricsTypographyOverrides()) }
                    }
                }
            } else null,
        ) {
            EmbeddedSettingsGroup {
                EmbeddedSettingRange(
                    activity = activity,
                    title = localizedText(ModuleText.LYRICS_TEXT_SIZE_OFFSET),
                    summary = localizedText(ModuleText.LYRICS_TEXT_SIZE_OFFSET_SUMMARY),
                    value = typography.textSizeOffsetSp,
                    range = LyricsTypographyOverrides.TEXT_SIZE_OFFSET_RANGE,
                    unit = " sp",
                    defaultValue = 0,
                    signed = true,
                    onChanged = { committed ->
                        onEdit { it.copy(lyricsTypography = it.lyricsTypography.copy(textSizeOffsetSp = committed)) }
                    },
                )
                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                EmbeddedSettingRange(
                    activity = activity,
                    title = localizedText(ModuleText.LYRICS_LINE_SPACING),
                    summary = localizedText(ModuleText.LYRICS_LINE_SPACING_SUMMARY),
                    value = typography.lineSpacingOffsetDp,
                    range = LyricsTypographyOverrides.LINE_SPACING_OFFSET_RANGE,
                    unit = " dp",
                    defaultValue = 0,
                    signed = true,
                    onChanged = { committed ->
                        onEdit { it.copy(lyricsTypography = it.lyricsTypography.copy(lineSpacingOffsetDp = committed)) }
                    },
                )
                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                LyricsFontWeightRow(
                    weight = typography.fontWeight,
                    customTypeface = customTypeface,
                    onSelected = { selectedWeight ->
                        onEdit { it.copy(lyricsTypography = it.lyricsTypography.copy(fontWeight = selectedWeight)) }
                    },
                )
                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                LyricsInlinePronunciationAlignmentRow(
                    alignment = typography.inlinePronunciationAlignment,
                    onSelected = { selectedAlignment ->
                        onEdit {
                            it.copy(
                                lyricsTypography = it.lyricsTypography.copy(
                                    inlinePronunciationAlignment = selectedAlignment,
                                ),
                            )
                        }
                    },
                )
            }
        }
        LyricsOffsetSettings(activity, onOpen = onOpenOffset)
    }

    EmbeddedSettingsSection(localizedText(ModuleText.LYRICS_FONT)) {
        LyricsFontCard(
            font = font,
            customTypeface = customTypeface,
            previewWeight = if (usesLegacyLyrics) 0 else typography.fontWeight,
            onChooseFont = { launchSafPicker(activity, EmbeddedSafOperation.Font, "*/*", EMBEDDED_FONT_MIME_TYPES) },
            onRestoreFont = { runAsync(activity, controller::clearFont) },
        )
    }
}

@Composable
internal fun EmbeddedSettingsHost.LyricsOffsetSettings(activity: Activity, onOpen: (() -> Unit)? = null) {
    val output = rememberLyricsOutput(activity)
    val locale = menuLocale(activity)
    val key = output.stableKey
    val name = output.displayName(locale)
    var offsets by remember { mutableStateOf(controller.currentSettings()) }
    DisposableEffect(controller) {
        val subscription = LyricsPlaybackRuntimeRegistry.controls()?.observe { offsets = controller.currentSettings() }
        onDispose { subscription?.close() }
    }
    val global = offsets.globalLyricsOffsetMs
    val saved = offsets.deviceLyricsOffsets
    fun value(ms: Int) = formatLyricsOffset(ms.toLong(), locale)
    val activeSummary = saved[key]?.let { value(it.offsetMs) }
        ?: localizedText(ModuleText.LYRICS_OFFSET_FOLLOWING, value(global))
    if (onOpen != null) {
        EmbeddedSettingsGroup {
            EmbeddedSettingLink(
                title = localizedText(ModuleText.LYRICS_OFFSET_TITLE),
                summary = localizedText(ModuleText.LYRICS_OFFSET_SUMMARY, name, activeSummary),
                onClick = onOpen,
            )
        }
        return
    }

    fun editOffset(title: String, deviceKey: String? = null, activeOutput: Boolean = false) {
        val device = saved[deviceKey]
        showEmbeddedMiuixDialog(
            activity = activity,
            title = title,
            maxWidth = 380.dp,
        ) { dismiss ->
            LyricsOffsetEditor(
                locale = locale,
                initial = device?.offsetMs ?: global,
                deviceDefault = global.takeIf { deviceKey != null },
                onDismiss = dismiss,
                remove = if (deviceKey != null && device != null) {
                    { controller.saveDeviceLyricsOffset(deviceKey, null) }
                } else null,
                stillCurrent = { !activeOutput || LyricsAudioOutput.refresh().stableKey == deviceKey },
                save = { value ->
                    if (deviceKey == null) controller.saveGlobalLyricsOffset(value)
                    else controller.saveDeviceLyricsOffset(deviceKey, LyricsDeviceOffset(title, value))
                },
                onSaved = {
                    offsets = controller.currentSettings()
                    dismiss()
                },
            )
        }
    }

    EmbeddedSettingsSection(localizedText(ModuleText.LYRICS_OFFSET_TITLE)) {
        EmbeddedSettingsGroup {
            val title = localizedText(ModuleText.LYRICS_OFFSET_GLOBAL)
            EmbeddedSettingLink(title, value(global)) { editOffset(title) }
            HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
            EmbeddedSettingLink(
                title = localizedText(ModuleText.LYRICS_OFFSET_ACTIVE, name),
                summary = activeSummary,
                enabled = key != null,
            ) { editOffset(name, key, activeOutput = true) }
        }
    }
    if (saved.isNotEmpty()) EmbeddedSettingsSection(localizedText(ModuleText.LYRICS_OFFSET_SAVED)) {
        EmbeddedSettingsGroup {
            saved.entries.sortedBy { it.value.name }.forEachIndexed { index, (deviceKey, device) ->
                if (index > 0) HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                EmbeddedSettingLink(device.name, value(device.offsetMs)) {
                    editOffset(device.name, deviceKey)
                }
            }
        }
    }
}

@Composable
private fun EmbeddedSettingsHost.LyricsFontWeightRow(
    weight: Int,
    customTypeface: Typeface?,
    onSelected: (Int) -> Unit,
) {
    val isDefault = weight == 0
    val presetMatch = LyricsFontWeightPresets.firstOrNull { it.weight == weight }
    val badgeText = when {
        isDefault -> localizedText(ModuleText.LYRICS_TYPOGRAPHY_DEFAULT)
        presetMatch != null -> "${localizedText(presetMatch.label)} · $weight"
        else -> weight.toString()
    }
    val pillBackground by animateColorAsState(
        targetValue = if (isDefault) {
            MiuixTheme.colorScheme.secondaryContainer
        } else {
            MiuixTheme.colorScheme.primary.copy(alpha = 0.14f)
        },
        animationSpec = tween(160),
    )
    val pillTextColor by animateColorAsState(
        targetValue = if (isDefault) {
            MiuixTheme.colorScheme.onSurfaceVariantSummary
        } else {
            MiuixTheme.colorScheme.primary
        },
        animationSpec = tween(160),
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 14.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = localizedText(ModuleText.LYRICS_FONT_WEIGHT),
                modifier = Modifier.weight(1f),
                style = MiuixTheme.textStyles.headline1,
                color = MiuixTheme.colorScheme.onSurface,
            )
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(pillBackground)
                    .then(
                        if (!isDefault) {
                            Modifier
                                .semantics {
                                    contentDescription =
                                        "${localizedText(ModuleText.LYRICS_FONT_WEIGHT)}, ${localizedText(ModuleText.RESET_DEFAULT)}"
                                    role = Role.Button
                                }
                                .clickable { onSelected(0) }
                        } else {
                            Modifier
                        },
                    )
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = badgeText,
                    style = MiuixTheme.textStyles.body2.copy(
                        fontWeight = if (isDefault) FontWeight.Normal else FontWeight.SemiBold,
                    ),
                    color = pillTextColor,
                )
            }
        }

        Spacer(Modifier.height(12.dp))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            LyricsFontWeightPresets.forEach { preset ->
                val isSelected = weight == preset.weight
                val chipBackground by animateColorAsState(
                    targetValue = if (isSelected) {
                        MiuixTheme.colorScheme.primary
                    } else {
                        MiuixTheme.colorScheme.secondaryContainer
                    },
                    animationSpec = tween(160),
                )
                val chipTitleColor by animateColorAsState(
                    targetValue = if (isSelected) {
                        MiuixTheme.colorScheme.onPrimary
                    } else {
                        MiuixTheme.colorScheme.onSurface
                    },
                    animationSpec = tween(160),
                )
                val chipCaptionColor by animateColorAsState(
                    targetValue = if (isSelected) {
                        MiuixTheme.colorScheme.onPrimary.copy(alpha = 0.78f)
                    } else {
                        MiuixTheme.colorScheme.onSurfaceVariantSummary
                    },
                    animationSpec = tween(160),
                )
                val sampleWeight = if (preset.weight == 0) 600 else preset.weight
                val sampleFamily = remember(customTypeface, sampleWeight) {
                    resolvePreviewFontFamily(customTypeface, sampleWeight)
                }

                Column(
                    modifier = Modifier
                        .widthIn(min = 58.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(chipBackground)
                        .semantics {
                            selected = isSelected
                            role = Role.RadioButton
                        }
                        .clickable { onSelected(preset.weight) }
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = localizedText(preset.label),
                        style = TextStyle(
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight(sampleWeight),
                            fontFamily = sampleFamily,
                            color = chipTitleColor,
                        ),
                    )
                    Text(
                        text = if (preset.weight == 0) {
                            localizedText(ModuleText.LYRICS_TYPOGRAPHY_AUTO)
                        } else {
                            preset.weight.toString()
                        },
                        style = MiuixTheme.textStyles.footnote1,
                        color = chipCaptionColor,
                    )
                }
            }
        }
    }
}

@Composable
private fun EmbeddedSettingsHost.LyricsInlinePronunciationAlignmentRow(
    alignment: LyricsInlinePronunciationAlignment,
    onSelected: (LyricsInlinePronunciationAlignment) -> Unit,
) {
    val options = listOf(
        LyricsInlinePronunciationAlignment.CENTERED to ModuleText.LYRICS_INLINE_PRONUNCIATION_CENTERED,
        LyricsInlinePronunciationAlignment.ALIGNED to ModuleText.LYRICS_INLINE_PRONUNCIATION_ALIGNED,
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = localizedText(ModuleText.LYRICS_INLINE_PRONUNCIATION_ALIGNMENT),
                style = MiuixTheme.textStyles.headline1,
                color = MiuixTheme.colorScheme.onSurface,
            )
            Text(
                text = localizedText(ModuleText.LYRICS_INLINE_PRONUNCIATION_ALIGNMENT_SUMMARY),
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
        Row(
            modifier = Modifier
                .height(32.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(MiuixTheme.colorScheme.secondaryContainer)
                .padding(2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            options.forEach { (option, label) ->
                val isSelected = alignment == option
                val segmentBackground by animateColorAsState(
                    targetValue = if (isSelected) MiuixTheme.colorScheme.primary else Color.Transparent,
                    animationSpec = tween(160),
                )
                val segmentTextColor by animateColorAsState(
                    targetValue = if (isSelected) {
                        MiuixTheme.colorScheme.onPrimary
                    } else {
                        MiuixTheme.colorScheme.onSurface
                    },
                    animationSpec = tween(160),
                )
                Box(
                    modifier = Modifier
                        .widthIn(min = 50.dp)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(8.dp))
                        .background(segmentBackground)
                        .semantics {
                            selected = isSelected
                            role = Role.RadioButton
                        }
                        .clickable { if (!isSelected) onSelected(option) }
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = localizedText(label),
                        style = MiuixTheme.textStyles.body2.copy(
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                        ),
                        color = segmentTextColor,
                    )
                }
            }
        }
    }
}

@Composable
private fun EmbeddedSettingsHost.LyricsFontCard(
    font: LyricsFontManifest,
    customTypeface: Typeface?,
    previewWeight: Int,
    onChooseFont: () -> Unit,
    onRestoreFont: () -> Unit,
) {
    val specimenWeight = if (previewWeight == 0) 600 else previewWeight
    val specimenFamily = remember(customTypeface, specimenWeight) {
        resolvePreviewFontFamily(customTypeface, specimenWeight)
    }

    EmbeddedSettingsGroup {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(role = Role.Button, onClick = onChooseFont)
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = if (font.enabled) font.displayName else localizedText(ModuleText.ORIGINAL_FONT),
                    style = MiuixTheme.textStyles.headline1,
                    color = MiuixTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = localizedText(
                        if (font.enabled) ModuleText.LYRICS_FONT_ENABLED_SUMMARY else ModuleText.LYRICS_FONT_IMPORT_SUMMARY,
                    ),
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Box(
                modifier = Modifier
                    .size(46.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(
                        if (font.enabled) {
                            MiuixTheme.colorScheme.primary.copy(alpha = 0.14f)
                        } else {
                            MiuixTheme.colorScheme.secondaryContainer
                        },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "Aa",
                    style = TextStyle(
                        fontSize = 19.sp,
                        fontWeight = FontWeight(specimenWeight),
                        fontFamily = specimenFamily,
                        color = if (font.enabled) {
                            MiuixTheme.colorScheme.primary
                        } else {
                            MiuixTheme.colorScheme.onSurface
                        },
                    ),
                )
            }
            EmbeddedTrailingArrow(contentDescription = localizedText(ModuleText.CHOOSE_FONT))
        }
        AnimatedVisibility(
            visible = font.enabled,
            enter = fadeIn(tween(160)) + expandVertically(tween(200)),
            exit = fadeOut(tween(140)) + shrinkVertically(tween(180)),
        ) {
            Column(Modifier.fillMaxWidth()) {
                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                EmbeddedSettingLink(
                    title = localizedText(ModuleText.RESTORE_FONT),
                    onClick = onRestoreFont,
                )
            }
        }
    }
}

private fun resolvePreviewFontFamily(customTypeface: Typeface?, weight: Int): FontFamily {
    val base = customTypeface ?: return FontFamily.Default
    val weighted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        runCatching { Typeface.create(base, weight.coerceIn(1, 1000), false) }.getOrDefault(base)
    } else {
        base
    }
    return FontFamily(weighted)
}
