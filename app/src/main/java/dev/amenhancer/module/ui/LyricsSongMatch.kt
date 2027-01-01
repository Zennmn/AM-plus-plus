package dev.amenhancer.module.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import dev.amenhancer.module.CurrentSongDetails
import dev.amenhancer.module.hook.TtmlTimingMode
import dev.amenhancer.module.i18n.ModuleText
import dev.amenhancer.module.lyrics.LyricsPlaybackControls
import dev.amenhancer.module.lyrics.source.PlatformSong
import dev.amenhancer.module.lyrics.source.PlatformSongLyricsInfo
import dev.amenhancer.module.lyrics.source.lyricsQueries
import dev.amenhancer.module.model.CustomLyricsSources
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.CircularProgressIndicator
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.TabRowDefaults
import top.yukonga.miuix.kmp.basic.TabRowWithContour
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.verticalScrollBar
import top.yukonga.miuix.kmp.glass.GlassDialogButton
import top.yukonga.miuix.kmp.glass.GlassTextField
import top.yukonga.miuix.kmp.glass.GlassTextFieldDefaults
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.SearchBoxClear
import top.yukonga.miuix.kmp.interfaces.ExperimentalScrollBarApi
import top.yukonga.miuix.kmp.icon.symbol.Search
import top.yukonga.miuix.kmp.theme.MiuixTheme

@OptIn(ExperimentalScrollBarApi::class)
@Composable
internal fun LyricsSongMatchContent(
    song: CurrentSongDetails,
    controls: LyricsPlaybackControls,
    locale: Locale,
    initialSource: String,
    active: Boolean,
    onBack: () -> Unit,
) {
    fun text(key: ModuleText, vararg args: Any?) = key.text(*args, locale = locale)
    val id = song.appleMusicId
    val colors = MiuixTheme.colorScheme
    val focus = LocalFocusManager.current
    val sources = CustomLyricsSources.FALLBACKS
    var source by remember(id) { mutableStateOf(initialSource) }
    val bound = remember(id, source) { controls.matchedSong(id, source) }
    val input = remember(id) {
        val names = song.lyricsQueries().firstOrNull()
        TextFieldState(names?.let { "${it.title} ${it.artist}" } ?: song.title.orEmpty())
    }
    // Search on opening, switching service or submitting. Editing alone never starts a request.
    var submitted by remember(id, source) { mutableStateOf(input.text.toString().trim()) }
    var revision by remember(id) { mutableIntStateOf(0) }
    var results by remember(id, source, revision) { mutableStateOf<List<PlatformSong>?>(null) }
    var searching by remember(id, source, revision) { mutableStateOf(submitted.isNotEmpty()) }
    val timings = remember(id, source) { mutableStateMapOf<String, PlatformSongLyricsInfo>() }
    val search: () -> Unit = {
        val keyword = input.text.toString().trim()
        focus.clearFocus()
        if (keyword.isNotEmpty() && (keyword != submitted || !searching)) {
            submitted = keyword
            revision++
        }
    }
    LaunchedEffect(active, id, source, submitted, revision) {
        val keyword = submitted
        if (!active || keyword.isEmpty()) return@LaunchedEffect
        val service = source
        results = withContext(Dispatchers.IO) {
            controls.searchSongs(id, service, keyword) { isActive }
        }
        searching = false
    }
    LaunchedEffect(active, id, source, bound, results) {
        if (!active) return@LaunchedEffect
        val targets = (listOfNotNull(bound) + results.orEmpty())
            .distinctBy { it.id }
            .filterNot { it.id in timings }
        if (targets.isEmpty()) return@LaunchedEffect
        val service = source
        val uiScope = this
        withContext(Dispatchers.IO) {
            controls.probeSongTimings(id, service, targets, { isActive }) { trackId, mode ->
                uiScope.launch { timings[trackId] = mode }
            }
        }
    }

    fun choose(track: PlatformSong?) {
        if (!active) return
        focus.clearFocus()
        controls.matchSong(id, source, track)
        onBack()
    }

    // In landscape or above a keyboard, let the header scroll too. The actions stay visible.
    BoxWithConstraints(Modifier.imePadding()) {
        val scrollAll = maxHeight < 330.dp
        EmbeddedDialogLayout(
            scrollContent = scrollAll,
            footer = {
                if (bound == null) {
                    EmbeddedDialogActions(text(ModuleText.BACK), onBack, primarySingleAction = true)
                } else {
                    EmbeddedDialogActions(
                        dismissText = text(ModuleText.LYRICS_MATCH_RESET),
                        onDismiss = { choose(null) },
                        confirmText = text(ModuleText.BACK),
                        onConfirm = onBack,
                    )
                }
            },
        ) {
            TabRowWithContour(
                tabs = sources.map {
                    text(if (it == CustomLyricsSources.NETEASE) ModuleText.LYRICS_MATCH_NETEASE else ModuleText.LYRICS_SOURCE_QQ)
                },
                selectedTabIndex = sources.indexOf(source),
                onTabSelected = { index ->
                    focus.clearFocus()
                    source = sources[index]
                },
                height = 46.dp,
                cornerRadius = 11.dp,
                colors = TabRowDefaults.tabRowColors(
                    backgroundColor = GlassTextFieldDefaults.textFieldColors().backgroundColor,
                    contentColor = colors.onSurfaceVariantSummary,
                    selectedBackgroundColor = if (colors.background.luminance() < .5f) colors.onBackground.copy(alpha = .16f)
                        else colors.surfaceContainer,
                    selectedContentColor = colors.onSurface,
                ),
            )
            MatchSearchField(input, locale, search)
            val showResults = submitted.isNotEmpty() && input.text.toString().trim() == submitted
            val message = when {
                !showResults -> null
                searching -> ModuleText.LYRICS_MATCH_SEARCHING
                results == null -> ModuleText.LYRICS_MATCH_ERROR
                results.isNullOrEmpty() -> ModuleText.LYRICS_MATCH_EMPTY
                else -> null
            }
            key(source, submitted, revision) {
                val scroll = rememberScrollState()
                val viewport = if (scrollAll) Modifier else Modifier.height(268.dp)
                    .verticalScrollBar(scroll, isFadeEnabled = false, thumbWidth = 2.dp, interactive = false)
                    .verticalScroll(scroll)
                Column(Modifier.fillMaxWidth().then(viewport)) {
                    if (bound != null) {
                        RecordingRow(bound, song.durationMs, locale, timing = timings[bound.id], saved = true) {
                            choose(bound)
                        }
                    }
                    if (message != null) {
                        MatchNotice(message, locale, search)
                    }
                    val rise = with(LocalDensity.current) { 8.dp.roundToPx() }
                    AnimatedVisibility(
                        visible = showResults && !results.isNullOrEmpty(),
                        enter = fadeIn(tween(160)) + slideInVertically(tween(200)) { rise },
                        exit = ExitTransition.None,
                    ) {
                        Column {
                            results.orEmpty().filterNot { it.id == bound?.id }.forEachIndexed { index, item ->
                                if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 10.dp))
                                RecordingRow(item, song.durationMs, locale, timing = timings[item.id]) { choose(item) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MatchSearchField(input: TextFieldState, locale: Locale, search: () -> Unit) {
    fun text(key: ModuleText) = key.text(locale = locale)
    val colors = MiuixTheme.colorScheme
    var focused by remember { mutableStateOf(false) }
    GlassTextField(
        state = input,
        modifier = Modifier.fillMaxWidth().onFocusChanged { focused = it.hasFocus },
        label = text(ModuleText.LYRICS_CACHE_SEARCH),
        useLabelAsPlaceholder = true,
        insideMargin = DpSize(14.dp, 10.dp),
        cornerRadius = 14.dp,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        onKeyboardAction = { search() },
        lineLimits = TextFieldLineLimits.SingleLine,
        trailingIcon = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (focused && input.text.isNotEmpty()) {
                    IconButton(modifier = Modifier.size(40.dp), onClick = { input.clearText() }) {
                        EmbeddedSettingsIcon(
                            icon = MiuixIcons.Symbol.SearchBoxClear,
                            contentDescription = text(ModuleText.LYRICS_MATCH_CLEAR),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                IconButton(modifier = Modifier.size(46.dp), enabled = input.text.isNotBlank(), onClick = search) {
                    EmbeddedSettingsIcon(
                        icon = MiuixIcons.Symbol.Search,
                        contentDescription = text(ModuleText.LYRICS_MATCH_SEARCH),
                        tint = if (input.text.isBlank()) colors.disabledOnSecondaryVariant else colors.primary,
                    )
                }
            }
        },
    )
}

@Composable
private fun MatchNotice(message: ModuleText, locale: Locale, retry: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().heightIn(min = 176.dp).padding(12.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically),
    ) {
        if (message == ModuleText.LYRICS_MATCH_SEARCHING) {
            CircularProgressIndicator(modifier = Modifier.size(20.dp), size = 20.dp, strokeWidth = 2.dp)
        }
        Text(
            text = message.text(locale = locale),
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            style = MiuixTheme.textStyles.body2,
            textAlign = TextAlign.Center,
        )
        if (message == ModuleText.LYRICS_MATCH_ERROR) {
            GlassDialogButton(onClick = retry, minHeight = 44.dp) {
                Text(ModuleText.LYRICS_MATCH_RETRY.text(locale = locale), style = MiuixTheme.textStyles.body2)
            }
        }
    }
}

internal fun matchDurationDifference(trackMs: Long, currentMs: Long?, locale: Locale): String? {
    if (trackMs <= 0L || currentMs == null || currentMs <= 0L) return null
    val delta = BigDecimal.valueOf(trackMs - currentMs, 3).setScale(1, RoundingMode.HALF_UP)
    if (delta.signum() == 0) return ModuleText.LYRICS_MATCH_SAME_DURATION.text(locale = locale)
    val seconds = delta.abs().stripTrailingZeros().toPlainString()
    val label = if (delta.signum() < 0) ModuleText.LYRICS_MATCH_SHORTER else ModuleText.LYRICS_MATCH_LONGER
    return label.text(seconds, locale = locale)
}

@Composable
private fun TimingTag(info: PlatformSongLyricsInfo, locale: Locale) {
    val colors = MiuixTheme.colorScheme
    val dark = colors.background.luminance() < .5f
    val word = info.timingMode == TtmlTimingMode.WORD
    val background = when {
        word -> colors.primary.copy(alpha = if (dark) .18f else .12f)
        else -> colors.onSurface.copy(alpha = if (dark) .10f else .07f)
    }
    val contentColor = if (word) colors.primary else colors.onSurfaceVariantSummary
    val translationColor = if (word) colors.primary else colors.onSurface.copy(alpha = if (dark) .78f else .72f)
    val label = if (word) ModuleText.LYRICS_MATCH_TIMING_WORD else ModuleText.LYRICS_MATCH_TIMING_LINE
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(background)
            .padding(horizontal = 6.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Text(
            text = label.text(locale = locale),
            color = contentColor,
            style = MiuixTheme.textStyles.footnote1.copy(
                fontWeight = if (word) FontWeight.Medium else FontWeight.Normal,
            ),
            maxLines = 1,
            softWrap = false,
        )
        if (info.hasTranslation) {
            Text(
                text = "·",
                color = contentColor.copy(alpha = .45f),
                style = MiuixTheme.textStyles.footnote1,
                maxLines = 1,
                softWrap = false,
            )
            Text(
                text = ModuleText.LYRICS_MATCH_TRANSLATED.text(locale = locale),
                color = translationColor,
                style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.Medium),
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
private fun RecordingRow(
    track: PlatformSong,
    currentMs: Long?,
    locale: Locale,
    timing: PlatformSongLyricsInfo? = null,
    saved: Boolean = false,
    onClick: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    BasicComponent(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
            .then(if (saved) Modifier.background(colors.primary.copy(alpha = .09f)) else Modifier),
        insideMargin = PaddingValues(horizontal = 10.dp, vertical = 11.dp),
        onClick = onClick,
        endActions = {
            val hasDuration = track.durationMs > 0L
            if (hasDuration || timing != null) {
                val seconds = track.durationMs / 1000
                val difference = remember(track.durationMs, currentMs, locale) {
                    if (hasDuration) matchDurationDifference(track.durationMs, currentMs, locale) else null
                }
                Column(
                    modifier = Modifier.padding(start = 8.dp),
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        AnimatedVisibility(
                            visible = timing != null,
                            enter = fadeIn(tween(150)),
                            exit = ExitTransition.None,
                        ) {
                            timing?.let { TimingTag(it, locale) }
                        }
                        if (hasDuration) Text(
                            "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}",
                            color = colors.onSurface,
                            style = MiuixTheme.textStyles.body2.copy(fontFeatureSettings = "tnum"),
                            maxLines = 1,
                        )
                    }
                    if (difference != null) Text(
                        difference,
                        color = colors.onSurfaceVariantSummary,
                        style = MiuixTheme.textStyles.footnote1.copy(fontFeatureSettings = "tnum"),
                        maxLines = 1,
                    )
                }
            }
        },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                track.title, modifier = Modifier.weight(1f, fill = false), maxLines = 2,
                overflow = TextOverflow.Ellipsis, style = MiuixTheme.textStyles.body1, color = colors.onSurface,
            )
            if (saved) Text(
                ModuleText.LYRICS_MATCH_SAVED.text(locale = locale),
                style = MiuixTheme.textStyles.body2, color = colors.primary,
            )
        }
        val description = listOf(track.artist, track.album).filter(String::isNotBlank).joinToString(" · ")
        if (description.isNotEmpty()) {
            Text(
                description, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = colors.onSurfaceVariantSummary, style = MiuixTheme.textStyles.body2,
            )
        }
    }
}
