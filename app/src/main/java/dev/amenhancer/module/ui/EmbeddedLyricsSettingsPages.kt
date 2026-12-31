package dev.amenhancer.module.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import dev.amenhancer.module.CurrentSongDetails
import dev.amenhancer.module.hook.LyricsPlaybackRuntimeRegistry
import dev.amenhancer.module.i18n.ModuleText
import dev.amenhancer.module.lyrics.LyricsPlaybackControls
import dev.amenhancer.module.model.CustomLyricsSources
import dev.amenhancer.module.model.ModuleSettings
import java.util.concurrent.ExecutorService
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.BasicComponentDefaults
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Surface
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.AddCircle
import top.yukonga.miuix.kmp.icon.symbol.Backup
import top.yukonga.miuix.kmp.icon.symbol.DrawerListHandle
import top.yukonga.miuix.kmp.icon.symbol.Import
import top.yukonga.miuix.kmp.icon.symbol.More
import top.yukonga.miuix.kmp.icon.symbol.Refresh
import top.yukonga.miuix.kmp.icon.symbol.Search
import top.yukonga.miuix.kmp.symbol.VariableSymbol
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun EmbeddedSettingsHost.EmbeddedCustomLyricsPage(
    activity: Activity,
    settings: ModuleSettings,
    revision: Int,
    onSettingsChanged: (ModuleSettings) -> Unit,
    onOpenPage: (EmbeddedSettingsPage) -> Unit,
) {
    val entries = remember(revision) {
        runCatching { controller.lyricsEntries() }.getOrDefault(emptyList())
    }
    val song = remember(revision) {
        runCatching { controller.currentSongDetails() }.getOrNull()
    }
    val lyricsState = customLyricsListState
    var searchText by remember { mutableStateOf(customLyricsSearchQuery) }
    var listRevision by remember { mutableIntStateOf(0) }
    val currentSettings by rememberUpdatedState(settings)
    val settingsChanged by rememberUpdatedState(onSettingsChanged)
    val focusManager = LocalFocusManager.current
    val visibleGroups = remember(entries, searchText, listRevision) {
        lyricsState.update(entries, searchText)
        lyricsState.visibleGroups
    }

    EmbeddedSettingsGroup {
        EmbeddedSettingSwitch(
            title = localizedText(ModuleText.CUSTOM_LYRICS_REPLACEMENT),
            summary = localizedText(ModuleText.CUSTOM_LYRICS_REPLACEMENT_SUMMARY),
            checked = settings.customLyricsEnabled,
            onCheckedChange = { enabled ->
                settingsChanged(currentSettings.copy(customLyricsEnabled = enabled))
                pageRefresh?.invoke()
            },
        )
        EmbeddedSettingLink(
            title = localizedText(ModuleText.AUTO_LYRICS),
            summary = localizedText(ModuleText.SHORT_AUTO_LYRICS_SUMMARY),
            onClick = { onOpenPage(EmbeddedSettingsPage.AUTOMATIC_LYRICS) },
        )
        EmbeddedSettingLink(
            title = localizedText(ModuleText.LYRICS_CACHE_MANAGEMENT),
            summary = localizedText(ModuleText.LYRICS_CACHE_MANAGEMENT_SUMMARY),
            onClick = { onOpenPage(EmbeddedSettingsPage.CACHED_LYRICS) },
        )
        EmbeddedSettingLink(
            title = localizedText(ModuleText.LLM_LYRICS_FALLBACK),
            summary = localizedText(ModuleText.SHORT_LLM_LYRICS_SUMMARY),
            onClick = { onOpenPage(EmbeddedSettingsPage.LLM_LYRICS) },
        )
    }

    EmbeddedSettingsGroup {
        CurrentSongRow(song)
        SettingsDivider()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LyricsActionButton(
                title = localizedText(ModuleText.ADD_LYRICS),
                shortLabel = localizedText(ModuleText.ADD),
                icon = MiuixIcons.Symbol.AddCircle,
                onClick = { showLyricsEditor(activity, null, song) },
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
            LyricsActionButton(
                title = localizedText(ModuleText.IMPORT_TTML),
                shortLabel = "TTML",
                icon = MiuixIcons.Symbol.Import,
                onClick = {
                    launchSafPicker(
                        activity,
                        EmbeddedSafOperation.Ttml,
                        "application/xml",
                        arrayOf("application/ttml+xml", "application/xml", "text/xml", "text/plain"),
                    )
                },
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
            LyricsActionButton(
                title = localizedText(ModuleText.LYRICS_UPDATE),
                shortLabel = localizedText(ModuleText.UPDATE),
                icon = MiuixIcons.Symbol.Refresh,
                onClick = { updateEmbeddedLyrics(activity) },
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
            LyricsActionButton(
                title = localizedText(ModuleText.BACKUP_AND_RESTORE),
                shortLabel = localizedText(ModuleText.BACKUP),
                icon = MiuixIcons.Symbol.Backup,
                onClick = { showBackupRestoreDialog(activity) },
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
        }
    }

    EmbeddedSettingsSection(
        title = localizedText(ModuleText.CONFIGURED),
        summary = localizedText(ModuleText.SONG_COUNT, entries.size),
    ) {
        EmbeddedSettingsGroup {
            TextField(
                value = searchText,
                onValueChange = { value ->
                    searchText = value
                    customLyricsSearchQuery = value
                    lyricsState.setQuery(value)
                    listRevision++
                },
                modifier = Modifier.fillMaxWidth().padding(EmbeddedLyricsListControlPadding),
                label = localizedText(ModuleText.SEARCH_LYRICS),
                useLabelAsPlaceholder = true,
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus() }),
                leadingIcon = {
                    EmbeddedSettingsIcon(
                        icon = MiuixIcons.Symbol.Search,
                        modifier = Modifier.padding(start = 12.dp, end = 8.dp),
                    )
                },
            )
            SettingsDivider()
            if (lyricsState.totalCount == 0) {
                EmptyLyricsState(
                    hasEntries = entries.isNotEmpty(),
                )
            } else {
                visibleGroups.forEachIndexed { index, group ->
                    key(group.appleMusicIds) {
                        CustomLyricsEntryRow(
                            group = group,
                            song = song,
                            onEnabledChange = { enabled ->
                                runAsync(activity) {
                                    controller.setLyricsEnabled(group.appleMusicIds, enabled)
                                }
                            },
                            onOpenActions = {
                                showLyricsActionsDialog(activity, group, song)
                            },
                        )
                    }
                    if (index < visibleGroups.lastIndex) SettingsDivider()
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(EmbeddedLyricsListControlPadding),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = localizedText(
                            ModuleText.LYRICS_VISIBLE_COUNT,
                            lyricsState.visibleCount,
                            lyricsState.totalCount,
                        ),
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    if (lyricsState.hasMore) {
                        TextButton(
                            text = localizedText(ModuleText.LOAD_MORE),
                            onClick = {
                                lyricsState.loadMore()
                                listRevision++
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun EmbeddedSettingsHost.EmbeddedAutomaticLyricsPage(
    activity: Activity,
    settings: ModuleSettings,
    onSettingsSaved: ((ModuleSettings) -> ModuleSettings) -> Unit,
) {
    fun applySettings(saved: Boolean, change: (ModuleSettings) -> ModuleSettings): Boolean {
        if (saved) onSettingsSaved(change)
        else Toast.makeText(activity, localizedText(ModuleText.SETTINGS_SAVE_FAILED), Toast.LENGTH_SHORT).show()
        return saved
    }
    EmbeddedSettingsGroup {
        EmbeddedSettingSwitch(
            title = localizedText(ModuleText.AUTO_LYRICS_ENABLED),
            summary = localizedText(ModuleText.AUTO_LYRICS_SUMMARY),
            checked = settings.automaticLyricsEnabled,
            enabled = settings.customLyricsEnabled,
            onCheckedChange = { enabled ->
                val saved = applySettings(controller.saveAutomaticLyricsEnabled(enabled)) {
                    it.copy(automaticLyricsEnabled = enabled)
                }
                if (saved) pageRefresh?.invoke()
            },
        )
        EmbeddedSettingSwitch(
            title = localizedText(ModuleText.FALLBACK_LYRICS),
            summary = localizedText(ModuleText.FALLBACK_LYRICS_SUMMARY),
            checked = settings.fallbackLyricsEnabled,
            enabled = settings.customLyricsEnabled,
            onCheckedChange = { enabled ->
                applySettings(controller.saveFallbackLyricsEnabled(enabled)) {
                    it.copy(fallbackLyricsEnabled = enabled)
                }
            },
        )
    }
    AutomaticLyricsSourceOrderEditor(
        order = settings.automaticLyricsSourceOrder,
        fallbackEnabled = settings.fallbackLyricsEnabled,
        localize = { key, arguments -> localizedText(key, *arguments) },
        onOrderChanged = { nextOrder ->
            applySettings(controller.saveAutomaticLyricsSourceOrder(nextOrder)) {
                it.copy(automaticLyricsSourceOrder = nextOrder)
            }
        },
        onReset = { pageRefresh?.invoke() },
    )
}

/** Shared drag and accessibility rules for settings and the lyrics popup. */
@Composable
internal fun AutomaticLyricsSourceOrderEditor(
    order: List<String>,
    fallbackEnabled: Boolean,
    localize: (ModuleText, Array<out Any?>) -> String,
    onOrderChanged: (List<String>) -> Boolean,
    onReset: (() -> Unit)? = null,
    compact: Boolean = false,
) {
    fun localizedText(key: ModuleText, vararg arguments: Any?) = localize(key, arguments)
    val normalizedOrder = remember(order, fallbackEnabled) {
        ModuleSettings.normalizeAutomaticLyricsSourceOrder(order, fallbackEnabled)
    }
    var visibleSources by remember(fallbackEnabled) { mutableStateOf(normalizedOrder) }
    var dragStartOrder by remember { mutableStateOf<List<String>?>(null) }
    var dragStartCenters by remember { mutableStateOf<Map<String, Float>>(emptyMap()) }
    var draggingSource by remember { mutableStateOf<String?>(null) }
    var dragDistancePx by remember { mutableFloatStateOf(0f) }
    var dragSettleJob by remember { mutableStateOf<Job?>(null) }
    var dragReleaseTargetIndex by remember { mutableIntStateOf(-1) }

    val sourceCenters = remember { mutableStateMapOf<String, Float>() }
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val orderChanged by rememberUpdatedState<(List<String>) -> Boolean>({ next ->
        // Reordering the four visible sources must not change the hidden pair.
        onOrderChanged(if (fallbackEnabled) next else next + order.filter { it in CustomLyricsSources.FALLBACKS })
    })

    LaunchedEffect(normalizedOrder, dragStartOrder, dragSettleJob) {
        if (dragStartOrder == null && dragSettleJob == null) {
            visibleSources = normalizedOrder
        }
    }

    fun canMoveIn(order: List<String>, from: Int, to: Int): Boolean {
        if (from !in order.indices || to !in order.indices || from == to) return false
        val nextSources = order.toMutableList().apply { add(to, removeAt(from)) }
        return ModuleSettings.normalizeAutomaticLyricsSourceOrder(nextSources) == nextSources
    }

    fun canMoveSource(from: Int, to: Int): Boolean = canMoveIn(visibleSources, from, to)

    fun startDrag(source: String) {
        if (dragStartOrder != null || dragSettleJob != null) return
        if (source !in visibleSources || visibleSources.any { sourceCenters[it] == null }) return
        dragStartOrder = visibleSources.toList()
        dragStartCenters = visibleSources.associateWith { sourceCenters.getValue(it) }
        draggingSource = source
        dragDistancePx = 0f
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
    }

    fun dragBy(source: String, deltaY: Float) {
        if (draggingSource != source || dragSettleJob != null) return
        val order = dragStartOrder ?: return
        val sourceCenter = dragStartCenters[source] ?: return
        val isFallback = source in CustomLyricsSources.FALLBACKS
        val centers = order.filter { (it in CustomLyricsSources.FALLBACKS) == isFallback }
            .mapNotNull(dragStartCenters::get).sorted()
        if (centers.isEmpty()) return
        dragDistancePx = (dragDistancePx + deltaY).coerceIn(
            minimumValue = centers.first() - sourceCenter,
            maximumValue = centers.last() - sourceCenter,
        )
    }

    fun dropTargetIndex(
        source: String,
        distancePx: Float,
        order: List<String>,
        centers: Map<String, Float>,
    ): Int {
        val from = order.indexOf(source)
        if (from < 0) return -1
        val startCenter = centers[source] ?: return from
        if (distancePx == 0f) return from
        val targetCenter = startCenter + distancePx
        val direction = if (distancePx > 0f) 1 else -1
        var workingOrder = order
        var position = from
        while (true) {
            val next = position + direction
            if (next !in order.indices) break
            val currentCenter = centers[order[position]] ?: break
            val nextCenter = centers[order[next]] ?: break
            val midpoint = (currentCenter + nextCenter) / 2f
            if ((targetCenter - midpoint) * direction < 0 || !canMoveIn(workingOrder, position, next)) break
            workingOrder = workingOrder.toMutableList().apply { add(next, removeAt(position)) }
            position = next
        }
        return position
    }

    fun finishDrag(commit: Boolean) {
        if (dragSettleJob != null) return
        val initialOrder = dragStartOrder ?: return
        val source = draggingSource ?: return
        val centers = dragStartCenters
        val targetIndex = dropTargetIndex(source, dragDistancePx, initialOrder, centers)
        val from = initialOrder.indexOf(source)
        val targetCenter = initialOrder.getOrNull(targetIndex)?.let(centers::get)
        val sourceCenter = centers[source]
        val committedOrder = if (commit &&
            from >= 0 &&
            targetIndex in initialOrder.indices &&
            from != targetIndex &&
            canMoveIn(initialOrder, from, targetIndex)
        ) {
            initialOrder.toMutableList().apply { add(targetIndex, removeAt(from)) }
                .takeIf { orderChanged(it) }
        } else {
            null
        }
        val targetDistance = if (committedOrder != null && targetCenter != null && sourceCenter != null) {
            targetCenter - sourceCenter
        } else {
            0f
        }
        dragReleaseTargetIndex = if (committedOrder != null) targetIndex else from

        dragSettleJob = scope.launch {
            try {
                animate(
                    initialValue = dragDistancePx,
                    targetValue = targetDistance,
                    animationSpec = tween(160),
                ) { value, _ ->
                    dragDistancePx = value
                }
                if (committedOrder != null) visibleSources = committedOrder
            } finally {
                dragSettleJob = null
                dragStartOrder = null
                dragStartCenters = emptyMap()
                draggingSource = null
                dragDistancePx = 0f
                dragReleaseTargetIndex = -1
            }
        }
    }

    fun moveForAccessibility(source: String, offset: Int): Boolean {
        if (dragStartOrder != null || dragSettleJob != null) return false
        val from = visibleSources.indexOf(source)
        val to = from + offset
        if (!canMoveSource(from, to)) return false
        val nextOrder = visibleSources.toMutableList().apply { add(to, removeAt(from)) }
        if (!orderChanged(nextOrder)) return false
        visibleSources = nextOrder
        return true
    }

    fun resetSourceOrder() {
        if (dragStartOrder != null || dragSettleJob != null) return
        val nextOrder = ModuleSettings.normalizeAutomaticLyricsSourceOrder(emptyList(), fallbackEnabled)
        if (!orderChanged(nextOrder)) return
        visibleSources = nextOrder
        onReset?.invoke()
    }

    DisposableEffect(Unit) {
        onDispose {
            dragSettleJob?.cancel()
            dragSettleJob = null
            dragStartOrder = null
            dragStartCenters = emptyMap()
            draggingSource = null
            dragDistancePx = 0f
            dragReleaseTargetIndex = -1
        }
    }

    val activeDragOrder = dragStartOrder
    val dragTargetIndex = if (dragSettleJob != null) {
        dragReleaseTargetIndex
    } else if (draggingSource != null && activeDragOrder != null) {
        dropTargetIndex(
            draggingSource.orEmpty(),
            dragDistancePx,
            activeDragOrder,
            dragStartCenters,
        )
    } else {
        -1
    }

    fun dragYieldOffset(index: Int): Float {
        val source = draggingSource ?: return 0f
        val targetIndex = dragTargetIndex
        if (targetIndex < 0) return 0f
        val from = activeDragOrder?.indexOf(source) ?: return 0f
        if (from < 0 || index !in visibleSources.indices || index == from) return 0f
        val order = activeDragOrder
        return when {
            from < targetIndex && index in (from + 1)..targetIndex -> {
                val previous = dragStartCenters[order[index - 1]] ?: return 0f
                val current = dragStartCenters[order[index]] ?: return 0f
                previous - current
            }
            from > targetIndex && index in targetIndex until from -> {
                val next = dragStartCenters[order[index + 1]] ?: return 0f
                val current = dragStartCenters[order[index]] ?: return 0f
                next - current
            }
            else -> 0f
        }
    }

    @Composable
    fun sourceGroup(range: IntRange) {
        val rows: @Composable ColumnScope.() -> Unit = {
            for (index in range) {
                val source = visibleSources[index]
                key(source) {
                    val isDragging = draggingSource == source
                    AutomaticLyricsSourceRow(
                        source = source,
                        sourceName = automaticLyricsSourceName(source) { localizedText(it) },
                        localize = localize,
                        compact = compact,
                        position = index,
                        dragging = isDragging,
                        released = dragSettleJob != null,
                        offsetY = if (isDragging) dragDistancePx else dragYieldOffset(index),
                        animateOffset = dragStartOrder != null && !isDragging,
                        showDivider = index < range.last,
                        canMoveUp = canMoveSource(index, index - 1),
                        canMoveDown = canMoveSource(index, index + 1),
                        onCenterPositioned = { center -> sourceCenters[source] = center },
                        onStartDrag = { startDrag(source) },
                        onDrag = { deltaY -> dragBy(source, deltaY) },
                        onFinishDrag = ::finishDrag,
                        onMoveForAccessibility = { offset -> moveForAccessibility(source, offset) },
                    )
                }
            }
        }
        if (compact) {
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                .background(MiuixTheme.colorScheme.background), content = rows)
        } else EmbeddedSettingsGroup(content = rows)
    }

    @Composable
    fun orderHint(message: ModuleText) {
        if (compact) EmbeddedDialogText(localizedText(message))
        else EmbeddedSettingsNotice(localizedText(message))
    }

    @Composable
    fun sourceRows() {
        val primaryCount = ModuleSettings.DEFAULT_AUTOMATIC_LYRICS_SOURCE_ORDER.size
        sourceGroup(0 until primaryCount)
        orderHint(ModuleText.LUNABEAT_AFTER_NATIVE)
        if (visibleSources.size > primaryCount) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = if (compact) 0.dp else 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    localizedText(ModuleText.FALLBACK_LYRICS_ORDER),
                    modifier = Modifier.weight(1f),
                    style = MiuixTheme.textStyles.body2,
                )
                Text(
                    localizedText(ModuleText.FALLBACK_LYRICS_SWAP),
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    style = MiuixTheme.textStyles.body2,
                )
            }
            sourceGroup(primaryCount..visibleSources.lastIndex)
            orderHint(ModuleText.FALLBACK_LYRICS_ORDER_HINT)
        }
    }
    val resetLabel = localizedText(ModuleText.RESET_DEFAULT)
    if (compact) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                EmbeddedDialogText(localizedText(ModuleText.DRAG_TO_REORDER), Modifier.weight(1f))
                EmbeddedSettingsResetAction(resetLabel, onClick = ::resetSourceOrder)
            }
            EmbeddedDialogText(localizedText(ModuleText.AUTO_LYRICS_SOURCE_ORDER_ALL))
            sourceRows()
        }
    } else {
        EmbeddedSettingsSection(
            title = localizedText(ModuleText.AUTO_LYRICS_SOURCE_ORDER),
            summary = localizedText(ModuleText.AUTO_LYRICS_SOURCE_ORDER_ALL) + "\n" +
                localizedText(ModuleText.DRAG_TO_REORDER),
            endAction = { EmbeddedSettingsResetAction(resetLabel, onClick = ::resetSourceOrder) },
        ) {
            Column(Modifier.fillMaxWidth().animateContentSize(tween(200))) { sourceRows() }
        }
    }
}

/** Shared cache-row state; stale worker results are ignored after [close]. */
internal class LyricsCacheStatusState(
    private val worker: ExecutorService,
    private val mainHandler: Handler,
    private val controls: () -> LyricsPlaybackControls?,
    private val isAlive: () -> Boolean,
) {
    var usageBytes by mutableStateOf<Long?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var message by mutableStateOf<ModuleText?>(null)
        private set

    private var closed = false
    private var refreshQueued = false

    fun refresh(clearFirst: Boolean = false) {
        if (closed || !isAlive()) return
        if (busy) {
            if (!clearFirst) refreshQueued = true
            return
        }
        val operation = controls() ?: return
        busy = true
        if (clearFirst) message = ModuleText.LYRICS_CACHE_CLEARING
        runCatching {
            worker.execute {
                val cleared = clearFirst && runCatching { operation.clearCache() }.getOrDefault(false)
                val bytes = runCatching { operation.cacheUsageBytes() }.getOrNull()
                mainHandler.post { finish(clearFirst, cleared, bytes) }
            }
        }.onFailure { finish(clearFirst, cleared = false, bytes = null) }
    }

    private fun finish(clearFirst: Boolean, cleared: Boolean, bytes: Long?) {
        if (closed || !isAlive()) return
        usageBytes = bytes?.coerceAtLeast(0L)
        busy = false
        message = when {
            clearFirst && !cleared -> ModuleText.LYRICS_CACHE_CLEAR_FAILED
            bytes == null -> ModuleText.LYRICS_CACHE_SIZE_UNAVAILABLE
            clearFirst -> ModuleText.LYRICS_CACHE_CLEARED
            message == ModuleText.LYRICS_CACHE_SIZE_UNAVAILABLE -> null
            else -> message
        }
        if (refreshQueued) {
            refreshQueued = false
            refresh()
        }
    }

    fun close() {
        closed = true
        refreshQueued = false
    }
}

@Composable
private fun EmbeddedSettingsHost.CurrentSongRow(song: CurrentSongDetails?) {
    val title = song?.let {
        localizedText(
            ModuleText.CURRENT_SONG_TITLE,
            it.title.orEmpty().ifBlank { localizedText(ModuleText.UNKNOWN_TITLE) },
        )
    } ?: localizedText(ModuleText.CURRENT_SONG_NOT_CAPTURED)
    val summary = song?.let {
        "Apple Music ID: ${it.appleMusicId}"
    } ?: localizedText(ModuleText.MUSIC_ID_PLAY_HINT)

    BasicComponent(
        title = title,
        summary = summary,
        insideMargin = EmbeddedPreferencePadding,
    )
}

@Composable
private fun LyricsActionButton(
    title: String,
    shortLabel: String,
    icon: VariableSymbol,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Button(
        onClick = onClick,
        modifier = modifier.semantics(mergeDescendants = true) {
            contentDescription = title
        },
        minWidth = 0.dp,
        minHeight = 68.dp,
        cornerRadius = 0.dp,
        insideMargin = PaddingValues(horizontal = 4.dp, vertical = 10.dp),
        colors = ButtonDefaults.buttonColors(
            color = Color.Transparent,
            contentColor = MiuixTheme.colorScheme.onBackground,
        ),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            EmbeddedSettingsIcon(
                icon = icon,
                tint = MiuixTheme.colorScheme.primary,
            )
            Text(
                text = shortLabel,
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onBackground,
                maxLines = 2,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun EmbeddedSettingsHost.CustomLyricsEntryRow(
    group: CustomLyricsUiGroup,
    song: CurrentSongDetails?,
    onEnabledChange: (Boolean) -> Unit,
    onOpenActions: () -> Unit,
) {
    val entry = group.primary
    val artist = song
        ?.takeIf { it.appleMusicId == entry.appleMusicId }
        ?.artist
        ?.takeIf(String::isNotBlank)
    val secondary = buildString {
        artist?.let {
            append(it)
            append(" · ")
        }
        append("Apple Music ID: ")
        append(entry.appleMusicId)
        if (group.entries.size > 1) {
            append(localizedText(ModuleText.LYRICS_ID_COUNT, group.entries.size))
        }
    }
    val title = entry.displayName.ifBlank { entry.appleMusicId.toString() }
    val switchDescription = localizedText(ModuleText.LYRICS_TOGGLE_ACCESSIBILITY, title)
    val moreDescription = localizedText(ModuleText.MORE_LYRICS_ACTIONS)

    BasicComponent(
        modifier = Modifier.fillMaxWidth(),
        title = title,
        summary = secondary,
        endActions = {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Switch(
                    checked = group.allEnabled,
                    onCheckedChange = onEnabledChange,
                    modifier = Modifier.semantics { contentDescription = switchDescription },
                )
                IconButton(
                    onClick = onOpenActions,
                ) {
                    EmbeddedSettingsIcon(
                        icon = MiuixIcons.Symbol.More,
                        contentDescription = moreDescription,
                        tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }
        },
        insideMargin = EmbeddedLyricsListRowPadding,
    )
}

@Composable
private fun EmbeddedSettingsHost.EmptyLyricsState(hasEntries: Boolean) {
    BasicComponent(
        title = localizedText(
            if (hasEntries) ModuleText.NO_SEARCH_RESULTS else ModuleText.NO_CUSTOM_LYRICS,
        ),
        summary = localizedText(
            if (hasEntries) ModuleText.SEARCH_LYRICS_EMPTY_HINT else ModuleText.ADD_LYRICS_EMPTY_HINT,
        ),
        insideMargin = EmbeddedPreferencePadding,
    )
}

@Composable
private fun AutomaticLyricsSourceRow(
    source: String,
    sourceName: String,
    localize: (ModuleText, Array<out Any?>) -> String,
    compact: Boolean,
    position: Int,
    dragging: Boolean,
    released: Boolean,
    offsetY: Float,
    animateOffset: Boolean,
    showDivider: Boolean,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    onCenterPositioned: (Float) -> Unit,
    onStartDrag: () -> Unit,
    onDrag: (Float) -> Unit,
    onFinishDrag: (Boolean) -> Unit,
    onMoveForAccessibility: (Int) -> Boolean,
) {
    val currentStartDrag by rememberUpdatedState(onStartDrag)
    val currentDrag by rememberUpdatedState(onDrag)
    val currentFinishDrag by rememberUpdatedState(onFinishDrag)
    val currentMoveForAccessibility by rememberUpdatedState(onMoveForAccessibility)
    val dragDescription = localize(ModuleText.DRAG_SOURCE, arrayOf(sourceName))
    val moveUp = localize(ModuleText.MOVE_UP, emptyArray())
    val moveDown = localize(ModuleText.MOVE_DOWN, emptyArray())
    val moveActions = buildList {
        if (canMoveUp) {
            add(CustomAccessibilityAction(moveUp) { currentMoveForAccessibility(-1) })
        }
        if (canMoveDown) {
            add(CustomAccessibilityAction(moveDown) { currentMoveForAccessibility(1) })
        }
    }
    val lifted = dragging && !released
    val animatedOffset = if (animateOffset) {
        val offset by animateFloatAsState(
            targetValue = offsetY,
            animationSpec = tween(160),
            label = "lyrics-source-yield",
        )
        offset
    } else {
        0f
    }
    val scale by animateFloatAsState(
        targetValue = if (lifted) 1.015f else 1f,
        animationSpec = tween(160),
        label = "lyrics-source-scale",
    )
    val liftColor by animateColorAsState(
        targetValue = if (lifted) MiuixTheme.colorScheme.secondaryContainerVariant else if (compact) MiuixTheme.colorScheme.background else MiuixTheme.colorScheme.surfaceContainer,
        animationSpec = tween(160),
        label = "lyrics-source-lift-color",
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .zIndex(if (dragging) 1f else 0f)
            .graphicsLayer { translationY = if (animateOffset) animatedOffset else offsetY },
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .graphicsLayer {
                    scaleY = scale
                },
            shape = RoundedCornerShape(CardDefaults.CornerRadius),
            color = liftColor,
            // Match the reference's single colour/scale effect. A translucent surface
            // with a fading shadow lets its own dark shadow show through during release.
            shadowElevation = 0.dp,
        ) {
            BasicComponent(
                modifier = Modifier
                    .fillMaxWidth()
                    .onGloballyPositioned {
                        onCenterPositioned(it.positionInRoot().y + it.size.height / 2f)
                    },
                title = sourceName,
                titleColor = BasicComponentDefaults.titleColor(
                    color = if (lifted) MiuixTheme.colorScheme.onSecondaryContainerVariant
                        else MiuixTheme.colorScheme.onBackground,
                ),
                startAction = {
                    Text(
                        text = (position + 1).toString(),
                        modifier = Modifier.widthIn(min = 16.dp),
                        style = MiuixTheme.textStyles.body2,
                        color = if (lifted) MiuixTheme.colorScheme.onSecondaryContainerVariant
                            else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        textAlign = TextAlign.Start,
                    )
                },
                endActions = {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .semantics {
                                contentDescription = dragDescription
                                customActions = moveActions
                            }
                            .focusable()
                            .pointerInput(source) {
                                detectDragGesturesAfterLongPress(
                                    onDragStart = { currentStartDrag() },
                                    onDragEnd = { currentFinishDrag(true) },
                                    onDragCancel = { currentFinishDrag(false) },
                                    onDrag = { change, dragAmount ->
                                        change.consume()
                                        if (dragAmount.y != 0f) currentDrag(dragAmount.y)
                                    },
                                )
                            },
                        contentAlignment = Alignment.CenterEnd,
                    ) {
                        EmbeddedSettingsIcon(
                            icon = MiuixIcons.Symbol.DrawerListHandle,
                            tint = if (lifted) MiuixTheme.colorScheme.onSecondaryContainerVariant
                                else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                },
                insideMargin = PaddingValues(
                    horizontal = if (compact) 12.dp else 16.dp,
                    vertical = if (compact) 0.dp else 4.dp,
                ),
            )
        }
        // Keep the row footprint stable while the lifted row temporarily hides its separator.
        Box(Modifier.graphicsLayer { alpha = if (showDivider && !lifted) 1f else 0f }) {
            if (compact) HorizontalDivider(Modifier.padding(horizontal = 12.dp)) else SettingsDivider()
        }
    }
}

@Composable
private fun SettingsDivider() {
    HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
}

private fun EmbeddedSettingsHost.showLyricsActionsDialog(
    activity: Activity,
    group: CustomLyricsUiGroup,
    song: CurrentSongDetails?,
) {
    val entry = group.primary
    var afterDismiss: (() -> Unit)? = null
    showEmbeddedMiuixDialog(
        activity = activity,
        title = localizedText(ModuleText.MORE_LYRICS_ACTIONS),
        onDismiss = {
            val action = afterDismiss
            afterDismiss = null
            if (!activity.isFinishing && !activity.isDestroyed && currentActivity() === activity) {
                action?.invoke()
            }
        },
    ) { dismiss ->
        Column(Modifier.fillMaxWidth()) {
            EmbeddedSettingLink(
                title = localizedText(ModuleText.EDIT),
                summary = entry.displayName.ifBlank { entry.appleMusicId.toString() },
                insideMargin = EmbeddedDialogRowPadding,
                onClick = {
                    afterDismiss = { showLyricsEditor(activity, group, song) }
                    dismiss()
                },
            )
            EmbeddedSettingLink(
                title = localizedText(ModuleText.COPY_MUSIC_ID),
                summary = group.appleMusicIds.joinToString(","),
                insideMargin = EmbeddedDialogRowPadding,
                onClick = {
                    val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    clipboard?.setPrimaryClip(
                        ClipData.newPlainText("Apple Music ID", group.appleMusicIds.joinToString(",")),
                    )
                    Toast.makeText(activity, localizedText(ModuleText.MUSIC_ID_COPIED), Toast.LENGTH_SHORT).show()
                    dismiss()
                },
            )
            EmbeddedSettingLink(
                title = localizedText(ModuleText.DELETE),
                insideMargin = EmbeddedDialogRowPadding,
                onClick = {
                    afterDismiss = { showDeleteLyricsDialog(activity, group) }
                    dismiss()
                },
            )
        }
        EmbeddedDialogActions(
            dismissText = localizedText(ModuleText.CANCEL),
            onDismiss = dismiss,
        )
    }
}

private fun EmbeddedSettingsHost.showDeleteLyricsDialog(
    activity: Activity,
    group: CustomLyricsUiGroup,
) {
    val entry = group.primary
    var confirmed = false
    showEmbeddedMiuixDialog(
        activity = activity,
        title = localizedText(ModuleText.DELETE),
        onDismiss = {
            if (confirmed && !activity.isFinishing && !activity.isDestroyed && currentActivity() === activity) {
                runAsync(activity) { controller.deleteLyrics(group.appleMusicIds) }
            }
        },
    ) { dismiss ->
        EmbeddedDialogText(
            localizedText(
                ModuleText.DELETE_LYRICS_CONFIRM,
                entry.displayName.ifBlank { entry.appleMusicId.toString() },
                group.entries.size,
            ),
        )
        EmbeddedDialogActions(
            dismissText = localizedText(ModuleText.CANCEL),
            onDismiss = dismiss,
            confirmText = localizedText(ModuleText.DELETE),
            destructive = true,
            onConfirm = {
                confirmed = true
                dismiss()
            },
        )
    }
}

private fun EmbeddedSettingsHost.showBackupRestoreDialog(activity: Activity) {
    var afterDismiss: (() -> Unit)? = null
    showEmbeddedMiuixDialog(
        activity = activity,
        title = localizedText(ModuleText.BACKUP_AND_RESTORE),
        onDismiss = {
            val action = afterDismiss
            afterDismiss = null
            if (!activity.isFinishing && !activity.isDestroyed && currentActivity() === activity) {
                action?.invoke()
            }
        },
    ) { dismiss ->
        Column(Modifier.fillMaxWidth()) {
            EmbeddedSettingLink(
                title = localizedText(ModuleText.BACKUP_LYRICS),
                insideMargin = EmbeddedDialogRowPadding,
                onClick = {
                    afterDismiss = {
                        launchSafPicker(activity, EmbeddedSafOperation.Backup, "application/zip")
                    }
                    dismiss()
                },
            )
            EmbeddedSettingLink(
                title = localizedText(ModuleText.RESTORE_BACKUP),
                insideMargin = EmbeddedDialogRowPadding,
                onClick = {
                    afterDismiss = {
                        launchSafPicker(
                            activity = activity,
                            operation = EmbeddedSafOperation.RestoreOverwrite,
                            mimeType = "*/*",
                            extraMimeTypes = arrayOf(
                                "application/zip",
                                "application/x-zip-compressed",
                                "application/octet-stream",
                            ),
                        )
                    }
                    dismiss()
                },
            )
        }
        EmbeddedDialogActions(
            dismissText = localizedText(ModuleText.CANCEL),
            onDismiss = dismiss,
        )
    }
}

internal fun automaticLyricsSourceName(source: String, localizedText: (ModuleText) -> String): String = when (source) {
    CustomLyricsSources.AUTO_CACHE -> localizedText(ModuleText.AUTO_CACHE)
    CustomLyricsSources.AMLL -> localizedText(ModuleText.LYRICS_SOURCE_AMLL)
    CustomLyricsSources.AM_LYRICS -> localizedText(ModuleText.LYRICS_SOURCE_AM_LYRICS)
    CustomLyricsSources.LUNABEAT -> localizedText(ModuleText.LYRICS_SOURCE_LUNABEAT)
    CustomLyricsSources.QQ_MUSIC -> localizedText(ModuleText.LYRICS_SOURCE_QQ)
    CustomLyricsSources.NETEASE -> localizedText(ModuleText.LYRICS_SOURCE_NETEASE)
    CustomLyricsSources.AM_NATIVE -> localizedText(ModuleText.AM_NATIVE)
    else -> localizedText(ModuleText.MANUAL_TTML)
}
