package dev.amenhancer.module.ui

import android.app.Activity
import android.widget.Toast
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.amenhancer.module.hook.LyricsPlaybackRuntimeRegistry
import dev.amenhancer.module.i18n.ModuleText
import dev.amenhancer.module.lyrics.LlmLyricsClient
import dev.amenhancer.module.lyrics.LlmLyricsConfig
import dev.amenhancer.module.lyrics.LlmLyricsPhase
import dev.amenhancer.module.lyrics.LlmLyricsStatusSnapshot
import dev.amenhancer.module.model.LlmLyricsApiFormat
import dev.amenhancer.module.model.LlmLyricsThinkingEffort
import dev.amenhancer.module.model.LlmLyricsThinkingFormat
import dev.amenhancer.module.model.ModuleSettings
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.CircularProgressIndicator
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.glass.GlassDropdownPreference
import top.yukonga.miuix.kmp.glass.GlassTextField
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** Miuix content for the shared OpenAI-compatible translation and transliteration settings. */
@Composable
internal fun EmbeddedSettingsHost.EmbeddedLlmLyricsPage(
    activity: Activity,
    settings: ModuleSettings,
    onSettingsChanged: (ModuleSettings) -> Unit,
    active: Boolean = true,
) {
    val host = this
    val currentSettings by rememberUpdatedState(settings)
    val currentOnSettingsChanged by rememberUpdatedState(onSettingsChanged)
    val currentActive by rememberUpdatedState(active)
    val llmFallbackActive = settings.customLyricsEnabled && settings.automaticLyricsEnabled
    val liveLlmStatus by LyricsPlaybackRuntimeRegistry.llmStatus.collectAsState()
    val currentSongAppleMusicId = remember(liveLlmStatus, active, settings) {
        runCatching { controller.currentSongDetails()?.appleMusicId ?: 0L }.getOrDefault(0L)
    }
    val apiFormat = settings.llmLyricsApiFormat
    val gemini = apiFormat == LlmLyricsApiFormat.GEMINI
    val thinkingFormat = settings.llmLyricsThinkingFormat
    val hasThinkingSwitch = !gemini && thinkingFormat == LlmLyricsThinkingFormat.THINKING_TYPE
    val effortEnabled = !hasThinkingSwitch || settings.llmLyricsThinkingEnabled
    val request = remember(
        settings.llmLyricsBaseUrl,
        settings.llmLyricsApiKey,
        settings.llmLyricsModel,
        settings.llmLyricsCustomHeaders,
        settings.llmLyricsThinkingEnabled,
        settings.llmLyricsThinkingEffort,
        settings.llmLyricsThinkingFormat,
        apiFormat,
        settings.llmLyricsGeminiThinkingEffort,
    ) { LlmConnectionRequest() }
    val connectionConfig = remember(request) { LlmLyricsConfig.fromSettings(settings) }
    val scope = rememberCoroutineScope()
    var testingConnection by remember(request) { mutableStateOf(false) }

    DisposableEffect(request, active) {
        if (!active) {
            request.cancel()
            testingConnection = false
        }
        onDispose { request.cancel() }
    }

    LlmLyricsStatusSection(rememberLlmLyricsStatus(settings, liveLlmStatus, currentSongAppleMusicId))
    EmbeddedSettingsSection(title = localizedText(ModuleText.FEATURES)) {
        EmbeddedSettingsGroup {
            EmbeddedSettingSwitch(
                title = localizedText(ModuleText.LLM_LYRICS_ENABLED),
                summary = localizedText(
                    if (llmFallbackActive) ModuleText.LLM_LYRICS_ENABLED_SUMMARY
                    else ModuleText.LLM_LYRICS_REQUIRES_AUTO,
                ),
                checked = settings.llmLyricsEnabled,
                enabled = llmFallbackActive,
                onCheckedChange = { checked ->
                    currentOnSettingsChanged(currentSettings.copy(llmLyricsEnabled = checked))
                },
            )
            EmbeddedSettingSwitch(
                title = localizedText(ModuleText.LLM_LYRICS_TRANSLITERATION_ENABLED),
                summary = localizedText(ModuleText.LLM_LYRICS_TRANSLITERATION_ENABLED_SUMMARY),
                checked = settings.llmLyricsTransliterationEnabled,
                onCheckedChange = { checked ->
                    currentOnSettingsChanged(
                        currentSettings.copy(llmLyricsTransliterationEnabled = checked),
                    )
                },
            )
        }
    }

    LlmLyricsCacheCard(activity, active)

    EmbeddedSettingsSection(
        title = localizedText(ModuleText.LLM_LYRICS_API_SETTINGS),
        summary = localizedText(ModuleText.LLM_LYRICS_SHARED_API_CONFIG),
    ) {
        EmbeddedSettingsGroup {
            val apiFormats = LlmLyricsApiFormat.entries
            GlassDropdownPreference(
                backdrop = LocalEmbeddedPageBackdrop.current,
                items = apiFormats.map { host.llmApiFormatLabel(it) },
                selectedIndex = apiFormats.indexOf(apiFormat),
                onSelectedIndexChange = { index ->
                    currentOnSettingsChanged(currentSettings.copy(llmLyricsApiFormat = apiFormats[index]))
                },
                title = localizedText(ModuleText.LLM_LYRICS_API_FORMAT),
                insideMargin = EmbeddedPreferencePadding,
            )
            LlmEditableField.entries.forEach { field ->
                val value = settings.llmValue(field)
                EmbeddedSettingLink(
                    title = localizedText(field.title),
                    summary = when {
                        value.isBlank() -> localizedText(ModuleText.LLM_LYRICS_NOT_CONFIGURED)
                        field == LlmEditableField.CustomHeaders -> LlmLyricsConfig.parseCustomHeaders(value)
                            ?.let { localizedText(ModuleText.LLM_LYRICS_CUSTOM_HEADERS_COUNT, it.size) }
                            ?: localizedText(ModuleText.LLM_LYRICS_CUSTOM_HEADERS_INVALID)
                        field.masked -> "••••••"
                        else -> value
                    },
                    onClick = {
                        host.showLlmFieldDialog(
                            activity = activity,
                            field = field,
                            settings = currentSettings,
                            onSettingsChanged = currentOnSettingsChanged,
                        )
                    },
                )
            }
            EmbeddedSettingVisibility(visible = !gemini) {
                val thinkingFormats = LlmLyricsThinkingFormat.entries
                GlassDropdownPreference(
                    backdrop = LocalEmbeddedPageBackdrop.current,
                    items = thinkingFormats.map { host.llmThinkingFormatLabel(it) },
                    selectedIndex = thinkingFormats.indexOf(thinkingFormat),
                    onSelectedIndexChange = { index ->
                        currentOnSettingsChanged(currentSettings.copy(llmLyricsThinkingFormat = thinkingFormats[index]))
                    },
                    title = localizedText(ModuleText.LLM_LYRICS_THINKING_FORMAT),
                    summary = localizedText(llmThinkingFormatSummary(thinkingFormat)),
                    insideMargin = EmbeddedPreferencePadding,
                    enabled = !gemini,
                )
            }
            EmbeddedSettingVisibility(visible = hasThinkingSwitch) {
                EmbeddedSettingSwitch(
                    title = localizedText(ModuleText.LLM_LYRICS_THINKING),
                    summary = localizedText(ModuleText.LLM_LYRICS_THINKING_SUMMARY),
                    checked = settings.llmLyricsThinkingEnabled,
                    enabled = hasThinkingSwitch,
                    onCheckedChange = { checked ->
                        currentOnSettingsChanged(
                            currentSettings.copy(llmLyricsThinkingEnabled = checked),
                        )
                    },
                )
            }
            val showThinkingEffort = gemini || thinkingFormat != LlmLyricsThinkingFormat.NONE
            EmbeddedSettingVisibility(visible = showThinkingEffort) {
                val choices = LlmLyricsThinkingEffort.entries.filter { effort ->
                    if (gemini) effort.supportsApiFormat(apiFormat) else thinkingFormat.supportsEffort(effort)
                }
                val savedEffort = if (gemini) settings.llmLyricsGeminiThinkingEffort else settings.llmLyricsThinkingEffort
                GlassDropdownPreference(
                    backdrop = LocalEmbeddedPageBackdrop.current,
                    items = choices.map { host.llmThinkingEffortLabel(it, apiFormat) },
                    selectedIndex = choices.indexOf(savedEffort).coerceAtLeast(0),
                    onSelectedIndexChange = { index ->
                        val effort = choices[index]
                        currentOnSettingsChanged(
                            if (gemini) currentSettings.copy(llmLyricsGeminiThinkingEffort = effort)
                            else currentSettings.copy(llmLyricsThinkingEffort = effort),
                        )
                    },
                    title = localizedText(ModuleText.LLM_LYRICS_THINKING_EFFORT),
                    summary = if (gemini) localizedText(ModuleText.LLM_LYRICS_GEMINI_THINKING_EFFORT_SUMMARY) else null,
                    insideMargin = EmbeddedPreferencePadding,
                    enabled = showThinkingEffort && effortEnabled,
                )
            }
        }
    }

    TextButton(
        text = localizedText(
            if (testingConnection) ModuleText.LLM_LYRICS_TEST_RUNNING
            else ModuleText.LLM_LYRICS_TEST_CONNECTION,
        ),
        onClick = {
            if (currentActive && !testingConnection) {
                testingConnection = true
                val requestId = request.begin()
                scope.launch {
                    val result = try {
                        withContext(Dispatchers.IO) {
                            runCatching {
                                LlmLyricsClient().testConnection(connectionConfig) {
                                    request.isCancelled
                                }
                            }.getOrElse {
                                LlmLyricsClient.ConnectionResult("transport")
                            }
                        }
                    } catch (_: CancellationException) {
                        return@launch
                    } catch (_: Throwable) {
                        LlmLyricsClient.ConnectionResult("transport")
                    }
                    if (!currentActive ||
                        !request.isCurrent(requestId) ||
                        activity.isFinishing ||
                        activity.isDestroyed ||
                        host.currentActivity() !== activity
                    ) {
                        return@launch
                    }
                    testingConnection = false
                    val title = localizedText(ModuleText.LLM_LYRICS_TEST_CONNECTION)
                    host.showEmbeddedMiuixDialog(
                        activity = activity,
                        title = title,
                    ) { dismiss ->
                        EmbeddedDialogText(host.llmConnectionResultText(result))
                        EmbeddedDialogActions(
                            dismissText = localizedText(ModuleText.CLOSE),
                            onDismiss = dismiss,
                        )
                    }
                }
            }
        },
        modifier = Modifier.fillMaxWidth(),
        enabled = currentActive && !testingConnection,
    )
}

@Composable
private fun EmbeddedSettingsHost.LlmLyricsCacheCard(activity: Activity, active: Boolean) {
    val playback = LyricsPlaybackRuntimeRegistry.controls()
    val scope = rememberCoroutineScope()
    var usageBytes by remember(playback) { mutableStateOf<Long?>(null) }
    var clearing by remember { mutableStateOf(false) }
    LaunchedEffect(playback, active) {
        if (active && playback != null) usageBytes = withContext(Dispatchers.IO) { playback.llmCacheUsageBytes() }
    }

    EmbeddedSettingsGroup {
        BasicComponent(
            title = localizedText(ModuleText.LYRICS_LLM_CACHE),
            summary = when {
                clearing -> localizedText(ModuleText.LYRICS_CACHE_WORKING)
                playback == null -> localizedText(ModuleText.LYRICS_CACHE_UNAVAILABLE)
                else -> usageBytes?.let { localizedText(ModuleText.LYRICS_LLM_CACHE_USAGE, formatLyricsCacheSize(it)) }
                    ?: localizedText(ModuleText.LYRICS_CACHE_LOADING)
            },
            insideMargin = EmbeddedPreferencePadding,
            endActions = if (playback == null || (usageBytes ?: 0L) <= 0L) null else {
                {
                    EmbeddedCacheClearButton(
                        text = localizedText(ModuleText.LYRICS_CACHE_CLEAR),
                        enabled = active && !clearing,
                        onClick = {
                            showEmbeddedMiuixDialog(activity, title = localizedText(ModuleText.LYRICS_LLM_CACHE_CLEAR)) { dismiss ->
                                EmbeddedDialogText(localizedText(ModuleText.LYRICS_LLM_CACHE_CLEAR_CONFIRM))
                                EmbeddedDialogActions(
                                    dismissText = localizedText(ModuleText.CANCEL),
                                    onDismiss = dismiss,
                                    confirmText = localizedText(ModuleText.DELETE),
                                    destructive = true,
                                    onConfirm = {
                                        dismiss()
                                        clearing = true
                                        scope.launch {
                                            val (cleared, remaining) = withContext(Dispatchers.IO) {
                                                playback.clearLlmCache() to playback.llmCacheUsageBytes()
                                            }
                                            usageBytes = remaining
                                            clearing = false
                                            val message = if (cleared) ModuleText.LYRICS_LLM_CACHE_CLEARED
                                                else ModuleText.LYRICS_LLM_CACHE_CLEAR_FAILED
                                            Toast.makeText(activity, localizedText(message), Toast.LENGTH_SHORT).show()
                                        }
                                    },
                                )
                            }
                        },
                    )
                }
            },
        )
    }
}

/** The menu summary and both detail views must describe the same song and API configuration. */
@Composable
internal fun rememberLlmLyricsStatus(
    settings: ModuleSettings,
    snapshot: LlmLyricsStatusSnapshot?,
    currentAppleMusicId: Long,
): LlmLyricsStatusSnapshot {
    val config = remember(settings) { LlmLyricsConfig.fromSettings(settings) }
    return remember(settings, snapshot, currentAppleMusicId) {
        resolveLlmLyricsStatus(settings, config, snapshot, currentAppleMusicId)
    }
}

internal fun resolveLlmLyricsStatus(
    settings: ModuleSettings,
    config: LlmLyricsConfig,
    snapshot: LlmLyricsStatusSnapshot?,
    currentAppleMusicId: Long,
): LlmLyricsStatusSnapshot {
    val key = config.hashCode()
    val current = snapshot?.takeIf {
        currentAppleMusicId > 0 && it.appleMusicId == currentAppleMusicId &&
            (it.configurationKey == null || it.configurationKey == key)
    }
    fun phase(enabled: Boolean, reported: LlmLyricsPhase?, needsAuto: Boolean = false) = when {
        !enabled -> LlmLyricsPhase.OFF
        needsAuto && (!settings.customLyricsEnabled || !settings.automaticLyricsEnabled) -> LlmLyricsPhase.REQUIRES_AUTO
        !config.isConfigured -> LlmLyricsPhase.CONFIG_REQUIRED
        reported == null || reported == LlmLyricsPhase.OFF -> LlmLyricsPhase.WAITING
        else -> reported
    }
    return LlmLyricsStatusSnapshot(
        appleMusicId = currentAppleMusicId,
        configurationKey = key,
        model = current?.model?.trim().orEmpty().ifBlank { settings.llmLyricsModel.trim() },
        songTitle = current?.songTitle,
        translation = phase(settings.llmLyricsEnabled, current?.translation, needsAuto = true),
        transliteration = phase(settings.llmLyricsTransliterationEnabled, current?.transliteration),
    )
}

internal fun LlmLyricsStatusSnapshot.menuSummary(): ModuleText {
    fun has(phase: LlmLyricsPhase) = translation == phase || transliteration == phase
    return when {
        translation == LlmLyricsPhase.GENERATING && transliteration == LlmLyricsPhase.GENERATING ->
            ModuleText.LLM_STATUS_GENERATING
        translation == LlmLyricsPhase.GENERATING -> ModuleText.LLM_MENU_TRANSLATING
        transliteration == LlmLyricsPhase.GENERATING -> ModuleText.LLM_MENU_TRANSLITERATING
        has(LlmLyricsPhase.APPLYING) -> ModuleText.LLM_STATUS_APPLYING
        has(LlmLyricsPhase.QUEUED) -> ModuleText.LLM_STATUS_QUEUED
        translation.isFailure() || transliteration.isFailure() -> ModuleText.LLM_MENU_FAILED
        has(LlmLyricsPhase.CONFIG_REQUIRED) -> ModuleText.LLM_MENU_SETUP
        has(LlmLyricsPhase.WAITING) -> ModuleText.LLM_STATUS_WAITING
        has(LlmLyricsPhase.READY) || has(LlmLyricsPhase.CACHED) -> ModuleText.LLM_MENU_COMPLETE
        translation == LlmLyricsPhase.EXISTS && transliteration == LlmLyricsPhase.EXISTS -> ModuleText.LLM_MENU_COMPLETE
        translation == LlmLyricsPhase.EXISTS -> ModuleText.LLM_MENU_HAS_TRANSLATION
        transliteration == LlmLyricsPhase.EXISTS -> ModuleText.LLM_MENU_HAS_TRANSLITERATION
        has(LlmLyricsPhase.NATIVE_ONLY) -> ModuleText.LLM_STATUS_NATIVE_ONLY
        has(LlmLyricsPhase.NOT_NEEDED) || has(LlmLyricsPhase.CHINESE_HIDDEN) -> ModuleText.LLM_STATUS_NOT_NEEDED
        translation == LlmLyricsPhase.OFF && transliteration == LlmLyricsPhase.OFF -> ModuleText.LLM_MENU_OFF
        else -> ModuleText.LLM_MENU_UNAVAILABLE
    }
}

@Composable
internal fun LlmLyricsStatusSection(status: LlmLyricsStatusSnapshot, compact: Boolean = false) {
    val locale = LocalConfiguration.current.locales[0] ?: Locale.ROOT
    val colors = MiuixTheme.colorScheme
    val translation = status.translation
    val transliteration = status.transliteration
    val songTitle = status.songTitle?.trim()?.takeIf(String::isNotEmpty)
    val model = status.model.takeIf(String::isNotEmpty)
        ?: if (compact) ModuleText.LLM_LYRICS_NOT_CONFIGURED.text(locale = locale) else null
    if (compact) {
        val dark = colors.background.luminance() < 0.5f
        Column(
            modifier = Modifier.fillMaxWidth().animateContentSize(tween(190)),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(colors.onSurface.copy(alpha = if (dark) 0.06f else 0.045f)),
            ) {
                if (model != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = ModuleText.LLM_LYRICS_MODEL.text(locale = locale),
                            style = MiuixTheme.textStyles.body1,
                            color = colors.onSurface,
                        )
                        Text(
                            text = model,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.End,
                            style = MiuixTheme.textStyles.body2,
                            color = colors.onSurfaceVariantSummary,
                        )
                    }
                    HorizontalDivider(Modifier.padding(horizontal = 14.dp))
                }
                LlmLyricsStatusRow(
                    label = ModuleText.LLM_STATUS_TRANSLATION.text(locale = locale),
                    phase = translation,
                    existsText = ModuleText.LLM_STATUS_EXISTS_TRANSLATION,
                    locale = locale,
                    animationLabel = "llm-translation-status",
                    compact = true,
                )
                HorizontalDivider(Modifier.padding(horizontal = 14.dp))
                LlmLyricsStatusRow(
                    label = ModuleText.LLM_STATUS_TRANSLITERATION.text(locale = locale),
                    phase = transliteration,
                    existsText = ModuleText.LLM_STATUS_EXISTS_TRANSLITERATION,
                    locale = locale,
                    animationLabel = "llm-transliteration-status",
                    compact = true,
                )
            }
            if (translation.isFailure() || transliteration.isFailure()) {
                Text(
                    text = ModuleText.LLM_STATUS_ORIGINAL_KEPT.text(locale = locale),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                    style = MiuixTheme.textStyles.footnote1,
                    textAlign = TextAlign.Center,
                    color = colors.onSurfaceVariantSummary,
                )
            }
        }
        return
    }
    EmbeddedSettingsGroup {
        Column(
            modifier = Modifier.fillMaxWidth().animateContentSize(tween(190)).padding(
                horizontal = 16.dp,
                vertical = 14.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(bottom = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = ModuleText.LLM_STATUS_TITLE.text(locale = locale),
                    style = MiuixTheme.textStyles.body2.copy(fontWeight = FontWeight.Medium),
                    color = colors.onSurfaceVariantSummary,
                )
                model?.let {
                    Text(
                        text = it,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.End,
                        style = MiuixTheme.textStyles.body2.copy(fontSize = 11.sp, lineHeight = 16.sp),
                        color = colors.onSurfaceVariantSummary,
                    )
                }
            }
            if (songTitle != null) {
                Text(
                    text = songTitle,
                    modifier = Modifier.padding(bottom = 2.dp),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    style = MiuixTheme.textStyles.body1,
                    color = colors.onSurface,
                )
            }
            LlmLyricsStatusRow(
                label = ModuleText.LLM_STATUS_TRANSLATION.text(locale = locale),
                phase = translation,
                existsText = ModuleText.LLM_STATUS_EXISTS_TRANSLATION,
                locale = locale,
                animationLabel = "llm-translation-status",
                compact = false,
            )
            LlmLyricsStatusRow(
                label = ModuleText.LLM_STATUS_TRANSLITERATION.text(locale = locale),
                phase = transliteration,
                existsText = ModuleText.LLM_STATUS_EXISTS_TRANSLITERATION,
                locale = locale,
                animationLabel = "llm-transliteration-status",
                compact = false,
            )
            if (translation.isFailure() || transliteration.isFailure()) {
                Text(
                    text = ModuleText.LLM_STATUS_ORIGINAL_KEPT.text(locale = locale),
                    style = MiuixTheme.textStyles.body2.copy(fontSize = 12.sp, lineHeight = 18.sp),
                    color = colors.onSurfaceVariantSummary,
                )
            }
        }
    }
}

@Composable
private fun LlmLyricsStatusRow(
    label: String,
    phase: LlmLyricsPhase,
    existsText: ModuleText,
    locale: Locale,
    animationLabel: String,
    compact: Boolean,
) {
    val colors = MiuixTheme.colorScheme
    val dark = colors.background.luminance() < 0.5f
    Row(
        modifier = if (compact) {
            Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 10.dp)
        } else {
            Modifier.fillMaxWidth().heightIn(min = 32.dp)
        },
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = if (compact) MiuixTheme.textStyles.body1 else MiuixTheme.textStyles.body2,
            color = colors.onSurface,
        )
        AnimatedContent(
            targetState = phase,
            modifier = Modifier.weight(1f).wrapContentWidth(Alignment.End)
                .semantics { liveRegion = LiveRegionMode.Polite },
            transitionSpec = {
                (fadeIn(tween(140)) togetherWith fadeOut(tween(90)))
                    .using(SizeTransform(clip = true))
            },
            contentAlignment = Alignment.CenterEnd,
            label = animationLabel,
        ) { targetPhase ->
            val failure = targetPhase.isFailure()
            val emphasized = targetPhase.isBusy() || targetPhase == LlmLyricsPhase.READY ||
                targetPhase == LlmLyricsPhase.CACHED
            val tint = when {
                failure -> colors.error
                emphasized -> colors.primary
                else -> colors.onSurfaceVariantSummary
            }
            val badgeBackground = when {
                failure -> colors.error.copy(alpha = if (dark) 0.16f else 0.10f)
                emphasized -> colors.primary.copy(alpha = if (dark) 0.18f else 0.12f)
                else -> colors.onSurface.copy(alpha = if (dark) 0.09f else 0.06f)
            }
            Row(
                modifier = Modifier
                    .background(
                        color = if (compact) badgeBackground else tint.copy(alpha = if (failure) 0.07f else 0.10f),
                        shape = RoundedCornerShape(8.dp),
                    )
                    .padding(horizontal = if (compact) 10.dp else 9.dp, vertical = 5.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (targetPhase.isBusy()) {
                    Box(Modifier.size(14.dp).clipToBounds(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(12.dp),
                            size = 12.dp,
                            strokeWidth = 1.5.dp,
                        )
                    }
                }
                Text(
                    text = llmStatusText(targetPhase, existsText, locale),
                    modifier = Modifier.weight(1f, fill = false),
                    style = if (compact) {
                        MiuixTheme.textStyles.footnote1.copy(
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                            fontWeight = if (emphasized || failure) FontWeight.Medium else FontWeight.Normal,
                        )
                    } else {
                        MiuixTheme.textStyles.body2.copy(fontSize = 13.sp, lineHeight = 18.sp)
                    },
                    textAlign = TextAlign.End,
                    color = tint,
                )
            }
        }
    }
}

internal fun LlmLyricsPhase.isBusy(): Boolean = when (this) {
    LlmLyricsPhase.QUEUED,
    LlmLyricsPhase.GENERATING,
    LlmLyricsPhase.APPLYING,
    -> true
    else -> false
}

internal fun LlmLyricsPhase.isFailure(): Boolean = when (this) {
    LlmLyricsPhase.REQUEST_FAILED,
    LlmLyricsPhase.AUTH_FAILED,
    LlmLyricsPhase.RATE_LIMITED,
    LlmLyricsPhase.TIMED_OUT,
    LlmLyricsPhase.INVALID_RESPONSE,
    -> true
    else -> false
}

private fun llmStatusText(
    phase: LlmLyricsPhase,
    existsText: ModuleText,
    locale: Locale,
): String {
    val status = when (phase) {
        LlmLyricsPhase.OFF -> ModuleText.LLM_STATUS_OFF
        LlmLyricsPhase.WAITING -> ModuleText.LLM_STATUS_WAITING
        LlmLyricsPhase.CONFIG_REQUIRED -> ModuleText.LLM_STATUS_CONFIG_REQUIRED
        LlmLyricsPhase.REQUIRES_AUTO -> ModuleText.LLM_STATUS_REQUIRES_AUTO
        LlmLyricsPhase.NATIVE_ONLY -> ModuleText.LLM_STATUS_NATIVE_ONLY
        LlmLyricsPhase.EXISTS -> existsText
        LlmLyricsPhase.NOT_NEEDED -> if (existsText == ModuleText.LLM_STATUS_EXISTS_TRANSLITERATION)
            ModuleText.LLM_STATUS_NO_TRANSLITERATION_NEEDED else ModuleText.LLM_STATUS_NOT_NEEDED
        LlmLyricsPhase.CHINESE_HIDDEN -> ModuleText.LLM_STATUS_CHINESE_TRANSLITERATION_HIDDEN
        LlmLyricsPhase.UNSUPPORTED -> ModuleText.LLM_STATUS_UNSUPPORTED
        LlmLyricsPhase.QUEUED -> ModuleText.LLM_STATUS_QUEUED
        LlmLyricsPhase.GENERATING -> ModuleText.LLM_STATUS_GENERATING
        LlmLyricsPhase.APPLYING -> ModuleText.LLM_STATUS_APPLYING
        LlmLyricsPhase.READY -> ModuleText.LLM_STATUS_READY
        LlmLyricsPhase.CACHED -> ModuleText.LLM_STATUS_CACHED
        LlmLyricsPhase.REQUEST_FAILED -> ModuleText.LLM_STATUS_REQUEST_FAILED
        LlmLyricsPhase.AUTH_FAILED -> ModuleText.LLM_STATUS_AUTH_FAILED
        LlmLyricsPhase.RATE_LIMITED -> ModuleText.LLM_STATUS_RATE_LIMITED
        LlmLyricsPhase.TIMED_OUT -> ModuleText.LLM_STATUS_TIMED_OUT
        LlmLyricsPhase.INVALID_RESPONSE -> ModuleText.LLM_STATUS_INVALID_RESPONSE
    }.text(locale = locale)
    return status
}

private enum class LlmEditableField(
    val title: ModuleText,
    val summary: ModuleText,
    val hint: ModuleText,
    val maxLength: Int,
    val keyboardType: KeyboardType,
    val masked: Boolean = false,
) {
    BaseUrl(
        title = ModuleText.LLM_LYRICS_BASE_URL,
        summary = ModuleText.LLM_LYRICS_BASE_URL_SUMMARY,
        hint = ModuleText.LLM_LYRICS_INPUT_HINT_BASE_URL,
        maxLength = ModuleSettings.MAX_LLM_LYRICS_BASE_URL_LENGTH,
        keyboardType = KeyboardType.Uri,
    ),
    ApiKey(
        title = ModuleText.LLM_LYRICS_API_KEY,
        summary = ModuleText.LLM_LYRICS_API_KEY_SUMMARY,
        hint = ModuleText.LLM_LYRICS_INPUT_HINT_API_KEY,
        maxLength = ModuleSettings.MAX_LLM_LYRICS_API_KEY_LENGTH,
        keyboardType = KeyboardType.Password,
        masked = true,
    ),
    Model(
        title = ModuleText.LLM_LYRICS_MODEL,
        summary = ModuleText.LLM_LYRICS_MODEL_SUMMARY,
        hint = ModuleText.LLM_LYRICS_INPUT_HINT_MODEL,
        maxLength = ModuleSettings.MAX_LLM_LYRICS_MODEL_LENGTH,
        keyboardType = KeyboardType.Text,
    ),
    CustomHeaders(
        title = ModuleText.LLM_LYRICS_CUSTOM_HEADERS,
        summary = ModuleText.LLM_LYRICS_CUSTOM_HEADERS_SUMMARY,
        hint = ModuleText.LLM_LYRICS_INPUT_HINT_CUSTOM_HEADERS,
        maxLength = ModuleSettings.MAX_LLM_LYRICS_CUSTOM_HEADERS_LENGTH,
        keyboardType = KeyboardType.Text,
    ),
}

private class LlmConnectionRequest {
    private val cancelled = AtomicBoolean(false)
    private val generation = AtomicInteger(0)

    val isCancelled: Boolean get() = cancelled.get()

    fun begin(): Int {
        cancelled.set(false)
        return generation.incrementAndGet()
    }

    fun cancel() {
        cancelled.set(true)
        generation.incrementAndGet()
    }

    fun isCurrent(requestId: Int): Boolean =
        !cancelled.get() && generation.get() == requestId
}

private fun ModuleSettings.llmValue(field: LlmEditableField): String = when (field) {
    LlmEditableField.BaseUrl -> llmLyricsBaseUrl
    LlmEditableField.ApiKey -> llmLyricsApiKey
    LlmEditableField.Model -> llmLyricsModel
    LlmEditableField.CustomHeaders -> llmLyricsCustomHeaders
}

private fun ModuleSettings.withLlmValue(
    field: LlmEditableField,
    value: String,
): ModuleSettings = when (field) {
    LlmEditableField.BaseUrl -> copy(llmLyricsBaseUrl = value)
    LlmEditableField.ApiKey -> copy(llmLyricsApiKey = value)
    LlmEditableField.Model -> copy(llmLyricsModel = value)
    LlmEditableField.CustomHeaders -> copy(llmLyricsCustomHeaders = value)
}

private fun EmbeddedSettingsHost.llmApiFormatLabel(format: LlmLyricsApiFormat): String =
    localizedText(
        when (format) {
            LlmLyricsApiFormat.OPENAI_COMPATIBLE -> ModuleText.LLM_LYRICS_API_FORMAT_OPENAI
            LlmLyricsApiFormat.GEMINI -> ModuleText.LLM_LYRICS_API_FORMAT_GEMINI
        },
    )

private fun llmThinkingFormatSummary(format: LlmLyricsThinkingFormat): ModuleText =
    when (format) {
        LlmLyricsThinkingFormat.NONE -> ModuleText.LLM_LYRICS_THINKING_FORMAT_NONE
        LlmLyricsThinkingFormat.THINKING_TYPE -> ModuleText.LLM_LYRICS_THINKING_FORMAT_TYPE_HINT
        LlmLyricsThinkingFormat.REASONING_EFFORT -> ModuleText.LLM_LYRICS_THINKING_FORMAT_EFFORT_HINT
    }

private fun EmbeddedSettingsHost.llmThinkingFormatLabel(format: LlmLyricsThinkingFormat): String =
    when (format) {
        LlmLyricsThinkingFormat.NONE -> localizedText(ModuleText.LLM_LYRICS_THINKING_FORMAT_NONE)
        LlmLyricsThinkingFormat.THINKING_TYPE -> "thinking.type"
        LlmLyricsThinkingFormat.REASONING_EFFORT -> "reasoning_effort"
    }

private fun EmbeddedSettingsHost.llmThinkingEffortLabel(
    effort: LlmLyricsThinkingEffort,
    apiFormat: LlmLyricsApiFormat,
): String =
    localizedText(
        when (effort) {
            LlmLyricsThinkingEffort.DEFAULT -> if (apiFormat == LlmLyricsApiFormat.GEMINI) {
                ModuleText.LLM_LYRICS_GEMINI_THINKING_EFFORT_DEFAULT
            } else {
                ModuleText.LLM_LYRICS_THINKING_EFFORT_DEFAULT
            }
            LlmLyricsThinkingEffort.MINIMAL -> ModuleText.LLM_LYRICS_THINKING_EFFORT_MINIMAL
            LlmLyricsThinkingEffort.LOW -> ModuleText.LLM_LYRICS_THINKING_EFFORT_LOW
            LlmLyricsThinkingEffort.MEDIUM -> ModuleText.LLM_LYRICS_THINKING_EFFORT_MEDIUM
            LlmLyricsThinkingEffort.HIGH -> ModuleText.LLM_LYRICS_THINKING_EFFORT_HIGH
            LlmLyricsThinkingEffort.XHIGH -> ModuleText.LLM_LYRICS_THINKING_EFFORT_XHIGH
            LlmLyricsThinkingEffort.MAX -> ModuleText.LLM_LYRICS_THINKING_EFFORT_MAX
        },
    )

private fun EmbeddedSettingsHost.showLlmFieldDialog(
    activity: Activity,
    field: LlmEditableField,
    settings: ModuleSettings,
    onSettingsChanged: (ModuleSettings) -> Unit,
) {
    showEmbeddedMiuixDialog(
        activity = activity,
        title = localizedText(field.title),
    ) { dismiss ->
        var input by remember {
            mutableStateOf(settings.llmValue(field).take(field.maxLength))
        }
        var invalidHeaders by remember { mutableStateOf(false) }
        val multiline = field == LlmEditableField.CustomHeaders
        val gemini = settings.llmLyricsApiFormat == LlmLyricsApiFormat.GEMINI
        val geminiBaseUrl = field == LlmEditableField.BaseUrl && gemini

        fun save() {
            val value = if (multiline) ModuleSettings.normalizeLlmLyricsCustomHeaders(input) else input.trim()
            if (multiline && LlmLyricsConfig.parseCustomHeaders(value) == null) {
                invalidHeaders = true
                return
            }
            onSettingsChanged(settings.withLlmValue(field, value))
            dismiss()
        }

        if (multiline) {
            Text(
                text = localizedText(field.summary),
                modifier = Modifier.fillMaxWidth(),
                style = MiuixTheme.textStyles.body2.copy(fontSize = 14.sp, lineHeight = 20.sp),
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        } else {
            val summary = if (geminiBaseUrl) ModuleText.LLM_LYRICS_GEMINI_BASE_URL_SUMMARY else field.summary
            EmbeddedDialogText(localizedText(summary))
        }
        GlassTextField(
            value = input,
            onValueChange = { value ->
                input = value.take(field.maxLength)
                invalidHeaders = false
            },
            modifier = Modifier.fillMaxWidth(),
            label = localizedText(if (geminiBaseUrl) ModuleText.LLM_LYRICS_GEMINI_INPUT_HINT_BASE_URL else field.hint),
            useLabelAsPlaceholder = true,
            keyboardOptions = KeyboardOptions(
                keyboardType = field.keyboardType,
                imeAction = if (multiline) ImeAction.Default else ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(onDone = { save() }),
            singleLine = !multiline,
            minLines = 1,
            maxLines = if (multiline) 6 else 1,
            visualTransformation = if (field.masked) {
                PasswordVisualTransformation()
            } else {
                VisualTransformation.None
            },
        )
        if (invalidHeaders) {
            Text(
                text = localizedText(ModuleText.LLM_LYRICS_CUSTOM_HEADERS_INVALID),
                modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
                style = MiuixTheme.textStyles.body2.copy(fontSize = 12.sp, lineHeight = 18.sp),
                color = MiuixTheme.colorScheme.error,
            )
        } else if (multiline) {
            Text(
                text = localizedText(
                    if (gemini) ModuleText.LLM_LYRICS_GEMINI_CUSTOM_HEADERS_OVERRIDE_HINT
                    else ModuleText.LLM_LYRICS_CUSTOM_HEADERS_OVERRIDE_HINT,
                ),
                modifier = Modifier.fillMaxWidth(),
                style = MiuixTheme.textStyles.body2.copy(fontSize = 12.sp, lineHeight = 18.sp),
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
        EmbeddedDialogActions(
            dismissText = localizedText(ModuleText.CANCEL),
            onDismiss = dismiss,
            confirmText = localizedText(ModuleText.SAVE),
            onConfirm = { save() },
        )
    }
}

private fun EmbeddedSettingsHost.llmConnectionResultText(
    result: LlmLyricsClient.ConnectionResult,
): String = when (result.failureReason) {
    null -> localizedText(ModuleText.LLM_LYRICS_TEST_SUCCESS)
    "invalid_endpoint" -> localizedText(ModuleText.LLM_LYRICS_TEST_INVALID_ENDPOINT)
    "missing_model" -> localizedText(ModuleText.LLM_LYRICS_TEST_MISSING_MODEL)
    "invalid_model" -> localizedText(ModuleText.LLM_LYRICS_TEST_INVALID_GEMINI_MODEL)
    "invalid_headers" -> localizedText(ModuleText.LLM_LYRICS_CUSTOM_HEADERS_INVALID)
    "http_status" -> when (result.httpStatus) {
        401, 403 -> localizedText(
            ModuleText.LLM_LYRICS_TEST_AUTH_FAILED,
            result.httpStatus,
        )
        404 -> localizedText(ModuleText.LLM_LYRICS_TEST_NOT_FOUND)
        429 -> localizedText(ModuleText.LLM_LYRICS_TEST_RATE_LIMITED)
        else -> localizedText(
            ModuleText.LLM_LYRICS_TEST_HTTP_FAILED,
            result.httpStatus,
        )
    }
    "timeout" -> localizedText(ModuleText.LLM_LYRICS_TEST_TIMEOUT)
    "dns" -> localizedText(ModuleText.LLM_LYRICS_TEST_DNS_FAILED)
    "tls" -> localizedText(ModuleText.LLM_LYRICS_TEST_TLS_FAILED)
    "connect", "network", "connection_unavailable" ->
        localizedText(ModuleText.LLM_LYRICS_TEST_NETWORK_FAILED)
    "invalid_response", "response_limit" ->
        localizedText(ModuleText.LLM_LYRICS_TEST_INVALID_RESPONSE)
    else -> localizedText(ModuleText.LLM_LYRICS_TEST_FAILED)
}
