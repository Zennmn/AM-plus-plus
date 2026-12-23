package dev.amenhancer.module.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.amenhancer.module.BuildConfig
import dev.amenhancer.module.i18n.ModuleText
import kotlin.math.roundToInt
import top.yukonga.miuix.kmp.basic.BasicComponentDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Slider
import top.yukonga.miuix.kmp.basic.SliderDefaults
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.glass.GlassDialogButton
import top.yukonga.miuix.kmp.glass.GlassDialogButtonRole
import top.yukonga.miuix.kmp.glass.GlassIconButton
import top.yukonga.miuix.kmp.glass.GlassTextField
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Back
import top.yukonga.miuix.kmp.icon.symbol.Next
import top.yukonga.miuix.kmp.icon.symbol.OpenWithOtherApp
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.symbol.Symbol
import top.yukonga.miuix.kmp.symbol.SymbolWeights
import top.yukonga.miuix.kmp.symbol.VariableSymbol
import top.yukonga.miuix.kmp.symbol.rememberSymbolPainter
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.PressFeedbackType

internal val EmbeddedPreferencePadding = BasicComponentDefaults.InsideMargin
internal val EmbeddedDialogRowPadding = PaddingValues(vertical = 12.dp)
internal val EmbeddedLyricsListControlPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)
// Align a 24.dp glyph centred in the 40.dp action slot with the other row content.
internal val EmbeddedLyricsListRowPadding = PaddingValues(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 12.dp)

@Composable
internal fun EmbeddedSettingsGroup(content: @Composable ColumnScope.() -> Unit) =
    Card(modifier = Modifier.fillMaxWidth(), content = content)

@Composable
internal fun EmbeddedSettingVisibility(
    visible: Boolean,
    content: @Composable ColumnScope.() -> Unit,
) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(160)) + expandVertically(tween(200)),
        exit = fadeOut(tween(140)) + shrinkVertically(tween(180)),
    ) {
        Column(content = content)
    }
}

@Composable
internal fun EmbeddedSettingsSection(
    title: String,
    summary: String? = null,
    endAction: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            SmallTitle(
                text = title,
                modifier = Modifier.weight(1f).semantics { heading() },
                insideMargin = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 4.dp),
            )
            if (endAction != null) {
                Box(Modifier.padding(end = 16.dp)) { endAction() }
            }
        }
        if (summary != null) {
            EmbeddedDialogText(summary, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp))
        }
        content()
    }
}

@Composable
internal fun EmbeddedSettingSwitch(
    title: String,
    summary: String? = null,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    SwitchPreference(
        checked = checked,
        onCheckedChange = onCheckedChange,
        title = title,
        summary = summary,
        enabled = enabled,
    )
}

@Composable
internal fun EmbeddedSettingLink(
    title: String,
    summary: String? = null,
    icon: VariableSymbol? = null,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    insideMargin: PaddingValues = EmbeddedPreferencePadding,
    onClick: () -> Unit,
) {
    val start: (@Composable () -> Unit)? = if (icon == null) null else {
        {
            EmbeddedSettingsIcon(
                icon,
                tint = if (enabled) {
                    MiuixTheme.colorScheme.onSurfaceVariantSummary
                } else {
                    MiuixTheme.colorScheme.disabledOnSecondaryVariant
                },
            )
        }
    }
    ArrowPreference(
        modifier = modifier,
        title = title,
        summary = summary,
        enabled = enabled,
        startAction = start,
        insideMargin = insideMargin,
        onClick = onClick,
    )
}

@Composable
internal fun EmbeddedSettingsNotice(text: String) {
    EmbeddedDialogText(text, Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
}

@Composable
internal fun EmbeddedDialogText(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
) {
    Text(
        text = text,
        modifier = modifier.fillMaxWidth(),
        style = MiuixTheme.textStyles.body2,
        color = color,
    )
}

@Composable
internal fun EmbeddedSettingsResetAction(text: String, onClick: () -> Unit) {
    Text(
        text = text,
        modifier = Modifier.clip(RoundedCornerShape(8.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(vertical = 6.dp),
        style = MiuixTheme.textStyles.body2.copy(fontWeight = FontWeight.Medium),
        color = MiuixTheme.colorScheme.primary,
    )
}

@Composable
internal fun EmbeddedCacheClearButton(text: String, enabled: Boolean, onClick: () -> Unit) {
    TextButton(
        text = text,
        onClick = onClick,
        enabled = enabled,
        minHeight = 34.dp,
        cornerRadius = 17.dp,
        insideMargin = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
        textStyle = MiuixTheme.textStyles.body2,
    )
}

@Composable
internal fun EmbeddedSettingsIcon(
    icon: VariableSymbol,
    contentDescription: String? = null,
    modifier: Modifier = Modifier,
    tint: Color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
) {
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val mirror = rtl && icon == MiuixIcons.Symbol.Back
    Symbol(
        symbol = icon,
        contentDescription = contentDescription,
        modifier = modifier.size(24.dp).then(if (mirror) Modifier.graphicsLayer { scaleX = -1f } else Modifier),
        weight = SymbolWeights.Regular,
        tint = tint,
    )
}

@Composable
internal fun EmbeddedTrailingArrow(
    contentDescription: String? = null,
    enabled: Boolean = true,
) {
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val tint = if (enabled) MiuixTheme.colorScheme.onSurfaceVariantActions
    else MiuixTheme.colorScheme.disabledOnSecondaryVariant
    Image(
        painter = rememberSymbolPainter(MiuixIcons.Symbol.Next, weight = SymbolWeights.Light),
        contentDescription = contentDescription,
        modifier = Modifier.size(width = 10.dp, height = 16.dp)
            .wrapContentSize(unbounded = true)
            .size(width = 12.dp, height = 32.dp)
            .then(if (rtl) Modifier.graphicsLayer { scaleX = -1f } else Modifier),
        colorFilter = ColorFilter.tint(tint),
    )
}

@Composable
internal fun EmbeddedSettingsIconAction(
    icon: VariableSymbol,
    label: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val buttonSemantics = if (enabled) {
        Modifier.semantics {
            contentDescription = label
            role = Role.Button
        }
    } else {
        Modifier
            .focusProperties { canFocus = false }
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial).consume()
                }
            }
            .clearAndSetSemantics {
                contentDescription = label
                role = Role.Button
                disabled()
            }
    }
    GlassIconButton(
        onClick = { if (enabled) onClick() },
        modifier = buttonSemantics,
    ) {
        EmbeddedSettingsIcon(
            icon = icon,
            tint = if (enabled) {
                MiuixTheme.colorScheme.onSurface
            } else {
                MiuixTheme.colorScheme.disabledOnSecondaryVariant
            },
        )
    }
}

@Composable
internal fun EmbeddedDialogActions(
    dismissText: String,
    onDismiss: () -> Unit,
    confirmText: String? = null,
    confirmEnabled: Boolean = true,
    dismissEnabled: Boolean = true,
    primarySingleAction: Boolean = false,
    destructive: Boolean = false,
    onConfirm: (() -> Unit)? = null,
) {
    val buttonPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
    val buttonStyle = MiuixTheme.textStyles.button
    if (confirmText != null && onConfirm != null) {
        Row(
            modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            GlassDialogButton(
                onClick = onDismiss,
                modifier = Modifier.weight(1f).fillMaxHeight(),
                enabled = dismissEnabled,
                role = GlassDialogButtonRole.Normal,
                insideMargin = buttonPadding,
            ) { Text(dismissText, style = buttonStyle, textAlign = TextAlign.Center) }
            GlassDialogButton(
                onClick = onConfirm,
                modifier = Modifier.weight(1f).fillMaxHeight(),
                enabled = confirmEnabled,
                role = if (destructive) GlassDialogButtonRole.Destructive else GlassDialogButtonRole.Primary,
                insideMargin = buttonPadding,
            ) { Text(confirmText, style = buttonStyle, textAlign = TextAlign.Center) }
        }
    } else {
        GlassDialogButton(
            onClick = onDismiss,
            modifier = Modifier.fillMaxWidth(),
            enabled = dismissEnabled,
            role = if (primarySingleAction) GlassDialogButtonRole.Primary else GlassDialogButtonRole.Normal,
            insideMargin = buttonPadding,
        ) { Text(dismissText, style = buttonStyle, textAlign = TextAlign.Center) }
    }
}

@Composable
internal fun EmbeddedSettingsHost.EmbeddedSettingRange(
    activity: Activity,
    title: String,
    value: Int,
    range: IntRange,
    unit: String,
    summary: String,
    defaultValue: Int,
    step: Int = 1,
    signed: Boolean = false,
    onChanged: (Int) -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    var preview by remember(value, range) { mutableIntStateOf(value.coerceIn(range)) }
    val isDefault = preview == defaultValue
    fun format(number: Int) = if (signed && number > 0) "+$number$unit" else "$number$unit"
    val valueLabel = if (signed && isDefault) localizedText(ModuleText.LYRICS_TYPOGRAPHY_DEFAULT) else format(preview)
    val valueTint by animateColorAsState(
        MiuixTheme.colorScheme.primary.copy(alpha = if (isDefault) 0f else 0.14f),
        tween(160),
    )
    val valueTextColor by animateColorAsState(
        if (isDefault) MiuixTheme.colorScheme.onSurfaceVariantSummary else MiuixTheme.colorScheme.primary,
        tween(160),
    )
    val sliderRange = range.first.toFloat()..range.last.toFloat()

    fun commit(next: Int) {
        preview = next
        onChanged(next)
    }

    fun stepBy(delta: Int) {
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        commit((preview + delta).coerceIn(range))
    }

    fun snapToStep(target: Float): Int =
        (range.first + ((target - range.first) / step).roundToInt() * step).coerceIn(range)

    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MiuixTheme.textStyles.headline1, color = MiuixTheme.colorScheme.onSurface)
                Text(summary, style = MiuixTheme.textStyles.body2, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
            }
            Row(
                modifier = Modifier.height(IntrinsicSize.Min)
                    .clip(RoundedCornerShape(10.dp))
                    .background(MiuixTheme.colorScheme.secondaryContainer),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                EmbeddedRangeStepButton(
                    label = "−",
                    description = localizedText(ModuleText.LYRICS_TYPOGRAPHY_OFFSET_DECREASE, title),
                    enabled = preview > range.first,
                    onClick = { stepBy(-step) },
                )
                val divider = Modifier.width(1.dp).height(14.dp)
                    .background(MiuixTheme.colorScheme.dividerLine.copy(alpha = 0.6f))
                Box(divider)
                Box(
                    modifier = Modifier.widthIn(min = 52.dp).fillMaxHeight()
                        .background(valueTint)
                        .semantics { contentDescription = "$title, $valueLabel" }
                        .clickable(role = Role.Button) {
                            showEmbeddedRangeInputDialog(activity, title, preview, range, unit, defaultValue, signed, ::commit)
                        }
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = valueLabel,
                        style = MiuixTheme.textStyles.body2.copy(
                            fontWeight = if (isDefault) FontWeight.Medium else FontWeight.SemiBold,
                        ),
                        color = valueTextColor,
                    )
                }
                Box(divider)
                EmbeddedRangeStepButton(
                    label = "+",
                    description = localizedText(ModuleText.LYRICS_TYPOGRAPHY_OFFSET_INCREASE, title),
                    enabled = preview < range.last,
                    onClick = { stepBy(step) },
                )
            }
        }

        Spacer(Modifier.height(12.dp))

        // Miuix only applies the key-point magnet to continuous sliders. Quantize their output
        // here so the drag keeps its configured step size and the default still snaps into place.
        Slider(
            value = preview.toFloat(),
            onValueChange = { target ->
                val next = snapToStep(target)
                if (next != preview && next != defaultValue && next != range.first && next != range.last) {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                }
                preview = next
            },
            modifier = Modifier.fillMaxWidth().semantics {
                contentDescription = title
                progressBarRangeInfo = ProgressBarRangeInfo(
                    preview.toFloat(), sliderRange, ((range.last - range.first) / step - 1).coerceAtLeast(0),
                )
                setProgress { target ->
                    val next = snapToStep(target)
                    if (next == preview) false else {
                        commit(next)
                        true
                    }
                }
            },
            valueRange = sliderRange,
            onValueChangeFinished = { onChanged(preview) },
            hapticEffect = SliderDefaults.SliderHapticEffect.Step,
            showKeyPoints = true,
            keyPoints = listOf(defaultValue.toFloat()),
            magnetThreshold = 0.04f,
        )

        Spacer(Modifier.height(4.dp))

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            val style = MiuixTheme.textStyles.footnote1
            val color = MiuixTheme.colorScheme.onSurfaceVariantSummary
            Text(format(range.first), style = style, color = color)
            Text(format(range.last), style = style, color = color)
        }
    }
}

@Composable
private fun EmbeddedRangeStepButton(label: String, description: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier.width(30.dp).heightIn(min = 32.dp).fillMaxHeight()
            .semantics { contentDescription = description }
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MiuixTheme.textStyles.body1.copy(fontWeight = FontWeight.Medium),
            color = if (enabled) MiuixTheme.colorScheme.onSurface else MiuixTheme.colorScheme.disabledOnSecondaryVariant,
        )
    }
}

private fun EmbeddedSettingsHost.showEmbeddedRangeInputDialog(
    activity: Activity,
    title: String,
    current: Int,
    range: IntRange,
    unit: String,
    defaultValue: Int,
    signed: Boolean,
    onSelected: (Int) -> Unit,
) {
    showEmbeddedMiuixDialog(activity, title, maxWidth = 380.dp) { dismiss ->
        var input by remember { mutableStateOf(current.toString()) }
        var invalid by remember { mutableStateOf(false) }
        val hint = if (signed) {
            localizedText(ModuleText.LYRICS_OFFSET_INPUT_HINT, range.first, range.last, unit)
        } else {
            "${range.first}$unit – ${range.last}$unit"
        }
        val errorText = if (signed) {
            localizedText(ModuleText.LYRICS_OFFSET_INPUT_INVALID, range.first, range.last)
        } else {
            hint
        }
        fun save() {
            val parsed = input.trim().toIntOrNull()
            if (parsed == null || parsed !in range) {
                invalid = true
            } else {
                onSelected(parsed)
                dismiss()
            }
        }

        EmbeddedDialogText(
            text = if (invalid) errorText else hint,
            color = if (invalid) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
        GlassTextField(
            value = input,
            onValueChange = { input = it; invalid = false },
            modifier = Modifier.fillMaxWidth().semantics { if (invalid) error(errorText) },
            label = title,
            singleLine = true,
            keyboardOptions = KeyboardOptions(
                keyboardType = if (range.first < 0) KeyboardType.Text else KeyboardType.Number,
                imeAction = ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(onDone = { save() }),
        )
        if (current != defaultValue) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                EmbeddedSettingsResetAction(localizedText(ModuleText.RESET_DEFAULT)) {
                    onSelected(defaultValue)
                    dismiss()
                }
            }
        }
        EmbeddedDialogActions(localizedText(ModuleText.CANCEL), dismiss, localizedText(ModuleText.SAVE), onConfirm = ::save)
    }
}

private const val GITHUB_REPOSITORY_URL = "https://github.com/Zennmn/AM-plus-plus"
private const val GITHUB_REPOSITORY_LABEL = "github.com/Zennmn/AM-plus-plus"

private val GitHubMarkIcon: ImageVector by lazy(LazyThreadSafetyMode.NONE) {
    ImageVector.Builder(
        name = "GitHubMark",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        addPath(
            pathData = PathParser().parsePathString(
                "M12 1.27a11 11 0 0 0-3.48 21.46c.55.09.73-.28.73-.55v-1.84" +
                    "c-3.03.64-3.67-1.46-3.67-1.46-.55-1.29-1.28-1.65-1.28-1.65" +
                    "-.92-.65.1-.65.1-.65 1.1 0 1.73 1.1 1.73 1.1.92 1.65 2.57 1.2 3.21.92" +
                    "a2.16 2.16 0 0 1 .64-1.47c-2.47-.27-5.04-1.19-5.04-5.5" +
                    " 0-1.1.46-2.1 1.2-2.84a3.76 3.76 0 0 1 0-2.93s.91-.28 3.11 1.1" +
                    "c1.8-.49 3.7-.49 5.5 0 2.1-1.38 3.02-1.1 3.02-1.1a3.76 3.76 0 0 1 0 2.93" +
                    "c.83.74 1.2 1.74 1.2 2.94 0 4.21-2.57 5.13-5.04 5.4" +
                    ".45.37.82.92.82 2.02v3.03c0 .27.1.64.73.55A11 11 0 0 0 12 1.27Z",
            ).toNodes(),
            fill = SolidColor(Color.Black),
        )
    }.build()
}

@Composable
internal fun EmbeddedSettingsHost.EmbeddedGitHubRepoCard(activity: Activity) {
    val onSurface = MiuixTheme.colorScheme.onSurface
    val summaryColor = MiuixTheme.colorScheme.onSurfaceVariantSummary
    val primary = MiuixTheme.colorScheme.primary
    Card(
        modifier = Modifier.fillMaxWidth(),
        insideMargin = EmbeddedPreferencePadding,
        pressFeedbackType = PressFeedbackType.Sink,
        showIndication = true,
        onClick = { openGitHubRepository(activity) },
        onLongPress = { copyGitHubRepository(activity) },
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier.size(38.dp)
                    .clip(RoundedCornerShape(11.dp))
                    .background(onSurface.copy(alpha = 0.07f)),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    imageVector = GitHubMarkIcon,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    colorFilter = ColorFilter.tint(onSurface),
                )
            }
            Spacer(Modifier.width(14.dp))
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "AM++",
                        style = MiuixTheme.textStyles.headline1,
                        color = onSurface,
                        maxLines = 1,
                    )
                    Box(
                        modifier = Modifier.clip(RoundedCornerShape(6.dp))
                            .background(primary.copy(alpha = 0.12f))
                            .padding(horizontal = 7.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = "v${BuildConfig.VERSION_NAME}",
                            style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.Medium),
                            color = primary,
                            maxLines = 1,
                        )
                    }
                }
                Text(
                    text = GITHUB_REPOSITORY_LABEL,
                    style = MiuixTheme.textStyles.body2,
                    color = summaryColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(12.dp))
            Symbol(
                symbol = MiuixIcons.Symbol.OpenWithOtherApp,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                weight = SymbolWeights.Regular,
                tint = summaryColor.copy(alpha = 0.72f),
            )
        }
    }
}

private fun EmbeddedSettingsHost.openGitHubRepository(activity: Activity) {
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(GITHUB_REPOSITORY_URL))
        .addCategory(Intent.CATEGORY_BROWSABLE)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        activity.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        copyGitHubRepository(activity, fallback = true)
    } catch (_: SecurityException) {
        copyGitHubRepository(activity, fallback = true)
    }
}

private fun EmbeddedSettingsHost.copyGitHubRepository(activity: Activity, fallback: Boolean = false) {
    val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    clipboard?.setPrimaryClip(ClipData.newPlainText("AM++ GitHub", GITHUB_REPOSITORY_URL))
    val notice = if (fallback) ModuleText.GITHUB_REPO_OPEN_FAILED_COPIED else ModuleText.GITHUB_REPO_COPIED
    Toast.makeText(activity, localizedText(notice), Toast.LENGTH_SHORT).show()
}

// The legacy host entry is still a framework View.
internal fun EmbeddedSettingsHost.dp(activity: Activity, value: Int): Int =
    (value * activity.resources.displayMetrics.density).toInt()

internal fun EmbeddedSettingsHost.matchWidthWrapContent(): LinearLayout.LayoutParams =
    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
