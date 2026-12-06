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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.amenhancer.module.i18n.ModuleText
import dev.amenhancer.module.model.LyricsFontManifest
import dev.amenhancer.module.model.LyricsInlinePronunciationAlignment
import dev.amenhancer.module.model.LyricsTypographyOverrides
import dev.amenhancer.module.model.ModuleSettings
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Slider
import top.yukonga.miuix.kmp.basic.SliderDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.basic.ArrowRight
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

    // Live preview states update immediately while dragging sliders; persistence commits on release.
    var sizeOffsetPreview by remember(typography.textSizeOffsetSp) {
        mutableIntStateOf(typography.textSizeOffsetSp.coerceIn(LyricsTypographyOverrides.TEXT_SIZE_OFFSET_RANGE))
    }
    var spacingOffsetPreview by remember(typography.lineSpacingOffsetDp) {
        mutableIntStateOf(typography.lineSpacingOffsetDp.coerceIn(LyricsTypographyOverrides.LINE_SPACING_OFFSET_RANGE))
    }
    var blurOffsetPreview by remember(settings.lyricBlurRadiusOffsetPx) {
        mutableIntStateOf(
            settings.lyricBlurRadiusOffsetPx.coerceIn(
                ModuleSettings.MIN_LYRIC_BLUR_RADIUS_OFFSET_PX,
                ModuleSettings.MAX_LYRIC_BLUR_RADIUS_OFFSET_PX,
            ),
        )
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

    EmbeddedSettingsSection(localizedText(ModuleText.LYRICS_VISUAL_EFFECTS))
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
            icon = EmbeddedSvgIcon.LyricsBlur,
            onCheckedChange = { value -> onEdit { it.copy(futureBlurEnabled = value) } },
        )
        if (usesLegacyLyrics) {
            EmbeddedSettingSwitch(
                title = localizedText(ModuleText.CJK_KARAOKE_ANIMATION),
                summary = localizedText(ModuleText.CJK_KARAOKE_ANIMATION_SUMMARY),
                checked = settings.cjkKaraokeAnimationEnabled,
                icon = EmbeddedSvgIcon.Karaoke,
                onCheckedChange = { value -> onEdit { it.copy(cjkKaraokeAnimationEnabled = value) } },
            )
            EmbeddedSettingSwitch(
                title = localizedText(ModuleText.LYRIC_EFFECTS_OPTIMIZATION),
                summary = localizedText(ModuleText.LYRIC_EFFECTS_OPTIMIZATION_SUMMARY),
                checked = settings.lyricEffectsOptimizationEnabled,
                icon = EmbeddedSvgIcon.LyricEffects,
                onCheckedChange = { value -> onEdit { it.copy(lyricEffectsOptimizationEnabled = value) } },
            )
        } else {
            EmbeddedSettingSwitch(
                title = localizedText(ModuleText.LYRICS_LIGHTWEIGHT_MODE),
                summary = localizedText(ModuleText.LYRICS_LIGHTWEIGHT_MODE_SUMMARY),
                checked = settings.lyricsLightweightMode,
                icon = EmbeddedSvgIcon.LyricEffects,
                onCheckedChange = { value -> onEdit { it.copy(lyricsLightweightMode = value) } },
            )
        }
        EmbeddedSettingSwitch(
            title = localizedText(ModuleText.HIDE_CHINESE_PRONUNCIATION),
            summary = localizedText(ModuleText.HIDE_CHINESE_PRONUNCIATION_SUMMARY),
            checked = settings.hideChinesePronunciation,
            icon = EmbeddedSvgIcon.LyricEffects,
            onCheckedChange = { value -> onEdit { it.copy(hideChinesePronunciation = value) } },
        )
        AnimatedVisibility(
            visible = blurEffective,
            enter = fadeIn(tween(180)) + expandVertically(tween(220)),
            exit = fadeOut(tween(150)) + shrinkVertically(tween(200)),
        ) {
            Column(Modifier.fillMaxWidth()) {
                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                LyricsOffsetSliderRow(
                    activity = activity,
                    title = localizedText(ModuleText.LYRIC_BLUR_OFFSET),
                    summary = localizedText(ModuleText.LYRICS_BLUR_OFFSET_SUMMARY),
                    value = blurOffsetPreview,
                    range = ModuleSettings.MIN_LYRIC_BLUR_RADIUS_OFFSET_PX..ModuleSettings.MAX_LYRIC_BLUR_RADIUS_OFFSET_PX,
                    unit = " px",
                    onPreviewChange = { blurOffsetPreview = it },
                    onCommit = { committed -> onEdit { it.copy(lyricBlurRadiusOffsetPx = committed) } },
                )
            }
        }
    }

    if (!usesLegacyLyrics) {
        val typographyModified = sizeOffsetPreview != 0 ||
            spacingOffsetPreview != 0 ||
            typography.fontWeight != 0 ||
            typography.inlinePronunciationAlignment != LyricsInlinePronunciationAlignment.CENTERED
        EmbeddedSettingsSection(
            title = localizedText(ModuleText.LYRICS_TYPOGRAPHY),
            endAction = {
                AnimatedVisibility(
                    visible = typographyModified,
                    enter = fadeIn(tween(150)),
                    exit = fadeOut(tween(150)),
                ) {
                    Text(
                        text = localizedText(ModuleText.RESET_DEFAULT),
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(role = Role.Button) {
                                sizeOffsetPreview = 0
                                spacingOffsetPreview = 0
                                onEdit { it.copy(lyricsTypography = LyricsTypographyOverrides()) }
                            }
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        style = MiuixTheme.textStyles.body2.copy(fontWeight = FontWeight.Medium),
                        color = MiuixTheme.colorScheme.primary,
                    )
                }
            },
        )
        EmbeddedSettingsGroup {
            LyricsOffsetSliderRow(
                activity = activity,
                title = localizedText(ModuleText.LYRICS_TEXT_SIZE_OFFSET),
                summary = localizedText(ModuleText.LYRICS_TEXT_SIZE_OFFSET_SUMMARY),
                value = sizeOffsetPreview,
                range = LyricsTypographyOverrides.TEXT_SIZE_OFFSET_RANGE,
                unit = " sp",
                onPreviewChange = { sizeOffsetPreview = it },
                onCommit = { committed ->
                    onEdit { it.copy(lyricsTypography = it.lyricsTypography.copy(textSizeOffsetSp = committed)) }
                },
            )
            HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
            LyricsOffsetSliderRow(
                activity = activity,
                title = localizedText(ModuleText.LYRICS_LINE_SPACING),
                summary = localizedText(ModuleText.LYRICS_LINE_SPACING_SUMMARY),
                value = spacingOffsetPreview,
                range = LyricsTypographyOverrides.LINE_SPACING_OFFSET_RANGE,
                unit = " dp",
                onPreviewChange = { spacingOffsetPreview = it },
                onCommit = { committed ->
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

    EmbeddedSettingsSection(localizedText(ModuleText.LYRICS_FONT))
    LyricsFontCard(
        font = font,
        customTypeface = customTypeface,
        previewWeight = if (usesLegacyLyrics) 0 else typography.fontWeight,
        onChooseFont = { launchSafPicker(activity, EmbeddedSafOperation.Font, "*/*", EMBEDDED_FONT_MIME_TYPES) },
        onRestoreFont = { runAsync(activity, controller::clearFont) },
    )
}

@Composable
private fun EmbeddedSettingsHost.LyricsOffsetSliderRow(
    activity: Activity,
    title: String,
    summary: String,
    value: Int,
    range: IntRange,
    unit: String,
    onPreviewChange: (Int) -> Unit,
    onCommit: (Int) -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    var latestValue by remember(value) { mutableIntStateOf(value) }
    val isDefault = value == 0
    val defaultLabel = localizedText(ModuleText.LYRICS_TYPOGRAPHY_DEFAULT)
    val formattedValue = when {
        isDefault -> defaultLabel
        value > 0 -> "+$value$unit"
        else -> "$value$unit"
    }
    val valueTint by animateColorAsState(
        targetValue = if (isDefault) Color.Transparent else MiuixTheme.colorScheme.primary.copy(alpha = 0.14f),
        animationSpec = tween(160),
    )
    val valueTextColor by animateColorAsState(
        targetValue = if (isDefault) MiuixTheme.colorScheme.onSurfaceVariantSummary else MiuixTheme.colorScheme.primary,
        animationSpec = tween(160),
    )
    val canDecrease = value > range.first
    val canIncrease = value < range.last

    fun stepBy(delta: Int) {
        val next = (value + delta).coerceIn(range)
        if (next == value) return
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        latestValue = next
        onPreviewChange(next)
        onCommit(next)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    style = MiuixTheme.textStyles.headline1,
                    color = MiuixTheme.colorScheme.onSurface,
                )
                Text(
                    text = summary,
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
            Row(
                modifier = Modifier
                    .height(32.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(MiuixTheme.colorScheme.secondaryContainer),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(width = 30.dp, height = 32.dp)
                        .semantics {
                            contentDescription = localizedText(ModuleText.LYRICS_TYPOGRAPHY_OFFSET_DECREASE, title)
                            role = Role.Button
                        }
                        .clickable(enabled = canDecrease) { stepBy(-1) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "\u2212",
                        style = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.Medium),
                        color = if (canDecrease) {
                            MiuixTheme.colorScheme.onSurface
                        } else {
                            MiuixTheme.colorScheme.disabledOnSecondaryVariant
                        },
                    )
                }
                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .height(14.dp)
                        .background(MiuixTheme.colorScheme.dividerLine.copy(alpha = 0.6f)),
                )
                Box(
                    modifier = Modifier
                        .widthIn(min = 52.dp)
                        .fillMaxHeight()
                        .background(valueTint)
                        .semantics {
                            contentDescription = "$title, $formattedValue"
                            role = Role.Button
                        }
                        .clickable {
                            showLyricsOffsetInputDialog(activity, title, value, range, unit) { entered ->
                                latestValue = entered
                                onPreviewChange(entered)
                                onCommit(entered)
                            }
                        }
                        .padding(horizontal = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = formattedValue,
                        style = MiuixTheme.textStyles.body2.copy(
                            fontWeight = if (isDefault) FontWeight.Medium else FontWeight.SemiBold,
                        ),
                        color = valueTextColor,
                    )
                }
                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .height(14.dp)
                        .background(MiuixTheme.colorScheme.dividerLine.copy(alpha = 0.6f)),
                )
                Box(
                    modifier = Modifier
                        .size(width = 30.dp, height = 32.dp)
                        .semantics {
                            contentDescription = localizedText(ModuleText.LYRICS_TYPOGRAPHY_OFFSET_INCREASE, title)
                            role = Role.Button
                        }
                        .clickable(enabled = canIncrease) { stepBy(1) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "+",
                        style = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.Medium),
                        color = if (canIncrease) {
                            MiuixTheme.colorScheme.onSurface
                        } else {
                            MiuixTheme.colorScheme.disabledOnSecondaryVariant
                        },
                    )
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        Slider(
            value = value.toFloat(),
            onValueChange = { next ->
                val snapped = next.roundToInt().coerceIn(range)
                latestValue = snapped
                onPreviewChange(snapped)
            },
            modifier = Modifier.fillMaxWidth(),
            valueRange = range.first.toFloat()..range.last.toFloat(),
            steps = (range.last - range.first - 1).coerceAtLeast(0),
            onValueChangeFinished = { onCommit(latestValue) },
            hapticEffect = SliderDefaults.SliderHapticEffect.Step,
            showKeyPoints = true,
            keyPoints = listOf(0f),
            magnetThreshold = 0.04f,
        )

        Spacer(Modifier.height(4.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "${range.first}$unit",
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.72f),
            )
            Text(
                text = "+${range.last}$unit",
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.72f),
            )
        }
    }
}

private fun EmbeddedSettingsHost.showLyricsOffsetInputDialog(
    activity: Activity,
    title: String,
    current: Int,
    range: IntRange,
    unit: String,
    onSelected: (Int) -> Unit,
) {
    showEmbeddedMiuixDialog(activity, title, maxWidth = 380.dp) { dismiss ->
        var input by remember { mutableStateOf(current.toString()) }
        var invalid by remember { mutableStateOf(false) }
        Text(
            text = localizedText(ModuleText.LYRICS_OFFSET_INPUT_HINT, range.first, range.last, unit),
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
        TextField(
            value = input,
            onValueChange = {
                input = it
                invalid = false
            },
            modifier = Modifier.fillMaxWidth(),
            label = title,
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
        )
        if (invalid) {
            Text(
                text = localizedText(ModuleText.LYRICS_OFFSET_INPUT_INVALID, range.first, range.last),
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.error,
            )
        }
        if (current != 0) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                Text(
                    text = localizedText(ModuleText.RESET_DEFAULT),
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(role = Role.Button) {
                            onSelected(0)
                            dismiss()
                        }
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    style = MiuixTheme.textStyles.body2.copy(fontWeight = FontWeight.Medium),
                    color = MiuixTheme.colorScheme.primary,
                )
            }
        }
        EmbeddedDialogActions(localizedText(ModuleText.CANCEL), dismiss, localizedText(ModuleText.SAVE)) {
            val parsed = input.trim().toIntOrNull()
            if (parsed == null || parsed !in range) {
                invalid = true
            } else {
                onSelected(parsed)
                dismiss()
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
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = localizedText(ModuleText.LYRICS_FONT_WEIGHT),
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
            Icon(
                imageVector = MiuixIcons.Basic.ArrowRight,
                contentDescription = localizedText(ModuleText.CHOOSE_FONT),
                tint = MiuixTheme.colorScheme.onSurfaceVariantActions,
            )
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
                    icon = EmbeddedSvgIcon.RestoreDefault,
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
