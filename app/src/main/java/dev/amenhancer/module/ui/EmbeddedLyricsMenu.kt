package dev.amenhancer.module.ui

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Toast
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import dev.amenhancer.module.CurrentSongDetails
import dev.amenhancer.module.hook.CurrentSongIdentityCache
import dev.amenhancer.module.hook.LyricsPlaybackRuntimeRegistry
import dev.amenhancer.module.hook.ModernXposedRuntime
import dev.amenhancer.module.hook.tabletmedia.AudioOutputKind
import dev.amenhancer.module.hook.tabletmedia.AudioOutputRoute
import dev.amenhancer.module.hook.tabletmedia.LyricsAudioOutput
import dev.amenhancer.module.i18n.ModuleText
import dev.amenhancer.module.model.LyricsDeviceOffset
import dev.amenhancer.module.lyrics.LyricsPlaybackControls
import dev.amenhancer.module.lyrics.LyricsPlaybackSnapshot
import dev.amenhancer.module.lyrics.LyricsPlaybackSources
import dev.amenhancer.module.model.CustomLyricsSources
import dev.amenhancer.module.model.ModuleSettings
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Slider
import top.yukonga.miuix.kmp.basic.SliderDefaults
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.TabRowDefaults
import top.yukonga.miuix.kmp.basic.TabRowWithContour
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassDialogButton
import top.yukonga.miuix.kmp.glass.GlassDialogDefaults
import top.yukonga.miuix.kmp.glass.GlassDropdownPopup
import top.yukonga.miuix.kmp.glass.GlassPopupDefaults
import top.yukonga.miuix.kmp.glass.GlassPopupItem
import top.yukonga.miuix.kmp.glass.GlassTextField
import top.yukonga.miuix.kmp.glass.GlassTextFieldDefaults
import top.yukonga.miuix.kmp.glass.glassDialogSurface
import top.yukonga.miuix.kmp.glass.glassPopupAnchorValue
import top.yukonga.miuix.kmp.glass.rememberGlassPopupAnchor
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.AiSummary
import top.yukonga.miuix.kmp.icon.symbol.Clock
import top.yukonga.miuix.kmp.icon.symbol.Close
import top.yukonga.miuix.kmp.icon.symbol.Cloud
import top.yukonga.miuix.kmp.icon.symbol.More
import top.yukonga.miuix.kmp.icon.symbol.Music
import top.yukonga.miuix.kmp.icon.symbol.Next
import top.yukonga.miuix.kmp.icon.symbol.Search
import top.yukonga.miuix.kmp.icon.symbol.SoundWave
import top.yukonga.miuix.kmp.layout.DialogMotion
import top.yukonga.miuix.kmp.overlay.OverlayDialog
import top.yukonga.miuix.kmp.symbol.VariableSymbol
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.MiuixPopupUtils.Companion.PopupLayout

private const val LYRICS_MENU_OFFSET_STEP_MS = 50
private const val LYRICS_OFFSET_SLIDER_MAX_MS = 2000
private val LyricsMenuFeedbackShape = RoundedCornerShape(12.dp)
private val LyricsMenuPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
private val activeLyricsMenuHosts = mutableSetOf<View>()

private enum class OffsetTarget(val label: ModuleText) {
    DEVICE(ModuleText.LYRICS_OFFSET_DEVICE), GLOBAL(ModuleText.LYRICS_OFFSET_DEFAULT), SONG(ModuleText.LYRICS_OFFSET_SONG)
}

private enum class LyricsMenuDetail { OFFSET, MATCH, LLM }

/** A source menu independent of the settings window and its AndroidX view-tree owners. */
internal fun showEmbeddedLyricsMenu(
    activity: Activity,
    songs: CurrentSongIdentityCache,
    controls: LyricsPlaybackControls?,
    readSettings: () -> ModuleSettings,
    controller: EmbeddedSettingsController,
    settingsHost: EmbeddedSettingsHost?,
) {
    if (activity.isFinishing || activity.isDestroyed) return
    fun showFailure() {
        val message = ModuleText.LYRICS_MENU_OPEN_FAILED.text(locale = menuLocale(activity))
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
    }
    if (controls == null) {
        showFailure()
        return
    }
    val hostView = activity.window.decorView
    if (!activeLyricsMenuHosts.add(hostView)) return
    val initialSong = songs.current()?.details
    val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ampp-lyrics-menu").apply { isDaemon = true }
    }
    val menuVisible = mutableStateOf(true)
    val visibleDetail = mutableStateOf<LyricsMenuDetail?>(null)
    var presented = false
    var closing = false
    fun requestDismiss(closeWindow: () -> Unit) {
        if (closing) return
        closing = true
        visibleDetail.value = null
        menuVisible.value = false
        // An overlay that never reached the popup host has no exit to wait for.
        if (!presented) closeWindow()
    }
    var hostWindowListener: View.OnAttachStateChangeListener? = null
    var released = false
    fun release() {
        if (released) return
        released = true
        activeLyricsMenuHosts.remove(hostView)
        hostWindowListener?.let(hostView::removeOnAttachStateChangeListener)
        hostWindowListener = null
        worker.shutdown()
    }
    val dialog = runCatching {
        createEmbeddedSettingsDialog(
            activity = activity,
            overlayOnly = true,
            onDismiss = ::release,
            onBack = { closeWindow ->
                if (visibleDetail.value != null) visibleDetail.value = null else requestDismiss(closeWindow)
            },
        ) { closeWindow ->
            EmbeddedLyricsMenuDialog(
                activity = activity,
                songs = songs,
                initialSong = initialSong,
                controls = controls,
                worker = worker,
                show = menuVisible.value,
                visibleDetail = visibleDetail,
                readSettings = readSettings,
                controller = controller,
                openSettings = { page, refresh ->
                    if (settingsHost == null) showFailure()
                    else settingsHost.showSettingsDialog(activity, page) {
                        if (!closing && !released) refresh()
                    }
                },
                dismiss = { requestDismiss(closeWindow) },
                onPresented = { presented = true },
                onDismissFinished = { if (closing) closeWindow() },
            )
        }
    }.getOrElse { error ->
        release()
        ModernXposedRuntime.log("Lyrics menu window creation failed", error)
        showFailure()
        return
    }
    hostWindowListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) = Unit
        override fun onViewDetachedFromWindow(view: View) = dialog.dismiss()
    }.also(hostView::addOnAttachStateChangeListener)
    runCatching {
        dialog.show()
    }.onFailure { error ->
        runCatching { dialog.dismiss() }
        release()
        ModernXposedRuntime.log("Lyrics menu window show failed", error)
        showFailure()
    }
    if (!dialog.isShowing) release()
}

@Composable
private fun EmbeddedLyricsMenuDialog(
    activity: Activity,
    songs: CurrentSongIdentityCache,
    initialSong: CurrentSongDetails?,
    controls: LyricsPlaybackControls,
    worker: java.util.concurrent.ExecutorService,
    show: Boolean,
    visibleDetail: MutableState<LyricsMenuDetail?>,
    readSettings: () -> ModuleSettings,
    controller: EmbeddedSettingsController,
    openSettings: (EmbeddedSettingsPage, onClosed: () -> Unit) -> Unit,
    dismiss: () -> Unit,
    onPresented: () -> Unit,
    onDismissFinished: () -> Unit,
) {
    val locale = LocalConfiguration.current.locales[0] ?: Locale.ROOT
    val llmStatus by LyricsPlaybackRuntimeRegistry.llmStatus.collectAsState()
    fun text(key: ModuleText, vararg arguments: Any?): String = key.text(*arguments, locale = locale)

    var song by remember(songs) { mutableStateOf(initialSong) }
    val appleMusicId = song?.appleMusicId ?: 0L
    val initial = remember(appleMusicId, controls) {
        appleMusicId.takeIf { it > 0L }?.let { id ->
            runCatching { controls.snapshot(id) }.getOrNull()?.takeIf { it.appleMusicId == id }
        } ?: LyricsPlaybackSnapshot(appleMusicId, isCurrentSong = false)
    }
    val currentAppleMusicId by rememberUpdatedState(appleMusicId)
    var snapshot by remember(appleMusicId, controls) { mutableStateOf(initial) }
    val currentControls by rememberUpdatedState(controls)
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    var detail by visibleDetail
    val showOffsetEditor = detail == LyricsMenuDetail.OFFSET
    val output = rememberLyricsOutput(activity)
    val deviceKey = output.stableKey
    var target by remember { mutableStateOf(OffsetTarget.GLOBAL) }
    var editingOutput by remember { mutableStateOf(output) }
    var editingSong by remember { mutableStateOf(0L) }
    var editingSource by remember { mutableStateOf<String?>(null) }
    var menuSettings by remember { mutableStateOf(runCatching(readSettings).getOrNull()) }
    val pendingAutomatic = remember { mutableStateListOf<Boolean>() }
    val pendingFallback = remember { mutableStateListOf<Boolean>() }
    val currentShow by rememberUpdatedState(show)
    val activeSource = snapshot.activeSource
    val songReady = appleMusicId > 0L && snapshot.isCurrentSong
    val songChanged = appleMusicId != editingSong || !songReady
    val customEnabled = menuSettings?.customLyricsEnabled == true
    val canOpenSettings = show && pendingAutomatic.isEmpty() && pendingFallback.isEmpty()
    val canSelectSource = songReady && snapshot.pendingSource == null
    val canAdjust = customEnabled && songReady && snapshot.canAdjustTiming && activeSource != null && snapshot.pendingSource == null
    val selectedSource = snapshot.preferredSource
    val fallbackEnabled = customEnabled && menuSettings?.fallbackLyricsEnabled == true
    val matchReveal by animateFloatAsState(
        targetValue = if (fallbackEnabled) 1f else 0f,
        animationSpec = tween(200),
        label = "lyrics-match-reveal",
    )
    val matchRowVisible by remember { derivedStateOf { matchReveal > 0f } }
    val effectiveOffset = formatLyricsOffset(snapshot.effectiveOffsetMs, locale)

    fun refreshSnapshot(latest: CurrentSongDetails? = songs.current()?.details) {
        // Metadata can briefly disappear while the player refreshes.
        if (latest == null) {
            snapshot = LyricsPlaybackSnapshot(currentAppleMusicId, isCurrentSong = false)
            return
        }
        if (currentAppleMusicId > 0L && latest.appleMusicId != currentAppleMusicId) {
            // Keep the offset selector available. The new song gets its own remembered snapshot.
            if (detail == LyricsMenuDetail.OFFSET) song = latest else dismiss()
            return
        }
        song = latest
        if (currentAppleMusicId <= 0L) return
        runCatching { currentControls.snapshot(currentAppleMusicId) }.getOrNull()?.let { next ->
            if (next.appleMusicId != currentAppleMusicId) return
            snapshot = next
        }
    }

    fun refreshFromRuntime() {
        menuSettings = runCatching(readSettings).getOrNull()
        refreshSnapshot()
    }

    // The single worker commits taps in order. Keep showing the last tap until its own write finishes.
    fun saveLyricsSwitch(pending: MutableList<Boolean>, value: Boolean, save: (Boolean) -> Boolean) {
        if (!show || !customEnabled || pending.lastOrNull() == value) return
        pending.add(value)
        fun finish(saved: Boolean) {
            if (!currentShow || activity.isFinishing || activity.isDestroyed) return
            pending.removeAt(0)
            if (saved) {
                refreshFromRuntime()
            } else if (pending.isEmpty()) {
                Toast.makeText(activity, text(ModuleText.SETTINGS_SAVE_FAILED), Toast.LENGTH_SHORT).show()
            }
        }
        runCatching {
            worker.execute {
                val saved = runCatching { save(value) }.getOrDefault(false)
                mainHandler.post { finish(saved) }
            }
        }.onFailure { finish(false) }
    }

    DisposableEffect(appleMusicId, controls, songs) {
        var active = true
        var observedSong = song
        fun refreshSong() {
            val latest = songs.current()?.details
            if (active && latest != observedSong) {
                observedSong = latest
                refreshSnapshot(latest)
            }
        }
        val subscription = runCatching { controls.observe { if (active) refreshFromRuntime() } }.getOrNull()
        val songSubscription = songs.addListener { mainHandler.post(::refreshSong) }
        refreshSong()
        onDispose {
            active = false
            songSubscription.close()
            subscription?.close()
        }
    }
    LaunchedEffect(fallbackEnabled, songReady) {
        if ((!fallbackEnabled || !songReady) && detail == LyricsMenuDetail.MATCH) detail = null
    }
    fun closeOffsetEditor() {
        if (detail == LyricsMenuDetail.OFFSET) detail = null
    }
    val settings = menuSettings
    val status = settings?.let {
        rememberLlmLyricsStatus(it, llmStatus, if (songReady) appleMusicId else 0L)
    }
    OverlayDialog(
        show = show,
        modifier = Modifier.semantics {
            if (!show || detail != null) hideFromAccessibility()
        }.then(
            // Stop input during dismissal without flashing the disabled colors for one frame.
            if (show) Modifier else Modifier.pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                }
            },
        ),
        insideMargin = DpSize(12.dp, 12.dp),
        enableWindowDim = true,
        dimColor = GlassDialogDefaults.ScrimColor,
        motion = DialogMotion.Glass,
        surface = glassDialogSurface(backdrop = null),
        onDismissRequest = dismiss,
        onDismissFinished = onDismissFinished,
        renderInRootScaffold = true,
        maxWidth = 380.dp,
    ) {
        SideEffect(onPresented)
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 2.dp).heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LyricsMenuButton(MiuixIcons.Symbol.More, text(ModuleText.LYRICS_MENU_SETTINGS), canOpenSettings) {
                    openSettings(EmbeddedSettingsPage.CUSTOM_LYRICS, ::refreshFromRuntime)
                }
                Text(
                    text(ModuleText.COMPACT_LYRICS),
                    modifier = Modifier.weight(1f).semantics { heading() },
                    textAlign = TextAlign.Center,
                    style = MiuixTheme.textStyles.title4.copy(fontWeight = FontWeight.Medium),
                )
                LyricsMenuButton(MiuixIcons.Symbol.Close, text(ModuleText.CLOSE), onClick = dismiss)
            }
            Column(Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState())) {
                if (customEnabled) {
                    LyricsSourceRow(
                        snapshot = snapshot,
                        songReady = songReady,
                        fallbackEnabled = fallbackEnabled,
                        enabled = canSelectSource,
                        locale = locale,
                    ) { source -> currentControls.selectSource(currentAppleMusicId, source) }
                    if (fallbackEnabled || matchRowVisible) {
                        // Keep the measured row through the exit, even when the source list has already changed.
                        Box(Modifier.clipToBounds().layout { measurable, constraints ->
                            val row = measurable.measure(constraints)
                            val height = (row.height * matchReveal).roundToInt()
                            layout(row.width, height) {
                                row.placeRelativeWithLayer(0, (height - row.height) / 2) {
                                    alpha = (matchReveal * 2f - 1f).coerceAtLeast(0f)
                                }
                            }
                        }) {
                            LyricsMenuLink(
                                icon = MiuixIcons.Symbol.Search,
                                title = text(ModuleText.LYRICS_MATCH_SONG),
                                enabled = canSelectSource && fallbackEnabled,
                                onClick = { detail = LyricsMenuDetail.MATCH },
                            )
                        }
                    }
                } else if (settings != null) {
                    BasicComponent(
                        modifier = Modifier.clip(LyricsMenuFeedbackShape),
                        title = text(ModuleText.LYRICS_SOURCE_SECTION),
                        summary = text(ModuleText.LYRICS_MENU_CUSTOM_DISABLED),
                        startAction = { LyricsMenuIcon(MiuixIcons.Symbol.Music) },
                        endActions = { EmbeddedTrailingArrow() },
                        insideMargin = LyricsMenuPadding,
                        onClick = { openSettings(EmbeddedSettingsPage.CUSTOM_LYRICS, ::refreshFromRuntime) },
                    )
                } else {
                    EmbeddedDialogText(text(ModuleText.SETTINGS_READ_FAILED), Modifier.padding(8.dp))
                }
                LyricsMenuLink(
                    icon = MiuixIcons.Symbol.Clock,
                    title = text(ModuleText.LYRICS_MENU_OFFSET),
                    value = effectiveOffset,
                    enabled = settings != null,
                    onClick = {
                        editingOutput = output
                        editingSong = appleMusicId
                        target = if (deviceKey != null) OffsetTarget.DEVICE else OffsetTarget.GLOBAL
                        detail = LyricsMenuDetail.OFFSET
                    },
                )
                if (status != null) {
                    LyricsMenuLink(
                        icon = MiuixIcons.Symbol.AiSummary,
                        title = text(ModuleText.LLM_STATUS_TITLE),
                        value = text(status.menuSummary()),
                        valueColor = when {
                            status.translation.isBusy() || status.transliteration.isBusy() -> MiuixTheme.colorScheme.primary
                            status.translation.isFailure() || status.transliteration.isFailure() -> MiuixTheme.colorScheme.error
                            else -> MiuixTheme.colorScheme.onSurfaceVariantSummary
                        },
                        onClick = { detail = LyricsMenuDetail.LLM },
                    )
                }
                if (settings?.customLyricsEnabled == true) {
                    HorizontalDivider(Modifier.padding(horizontal = 8.dp, vertical = 6.dp))
                    Text(
                        text(ModuleText.LYRICS_MENU_ALL_SONGS),
                        modifier = Modifier.padding(start = 8.dp, top = 6.dp, bottom = 2.dp).semantics { heading() },
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    LyricsMenuSwitch(
                        icon = MiuixIcons.Symbol.SoundWave,
                        title = text(ModuleText.LYRICS_MENU_AUTO),
                        checked = pendingAutomatic.lastOrNull() ?: settings.automaticLyricsEnabled,
                    ) { enabled ->
                        saveLyricsSwitch(pendingAutomatic, enabled, controller::saveAutomaticLyricsEnabled)
                    }
                    LyricsMenuSwitch(
                        icon = MiuixIcons.Symbol.Cloud,
                        title = text(ModuleText.FALLBACK_LYRICS),
                        wrapBefore = text(ModuleText.LYRICS_MATCH_NETEASE),
                        checked = pendingFallback.lastOrNull() ?: settings.fallbackLyricsEnabled,
                    ) { enabled ->
                        saveLyricsSwitch(pendingFallback, enabled, controller::saveFallbackLyricsEnabled)
                    }
                }
            }
        }
    }

    OverlayDialog(
        show = show && showOffsetEditor,
        title = text(ModuleText.LYRICS_OFFSET_TITLE),
        enableWindowDim = true,
        dimColor = GlassDialogDefaults.ScrimColor,
        motion = DialogMotion.Glass,
        surface = glassDialogSurface(backdrop = null),
        onDismissRequest = ::closeOffsetEditor,
        renderInRootScaffold = true,
        maxWidth = 380.dp,
    ) {
        val settings = menuSettings
        if (settings == null) {
            EmbeddedDialogText(text(ModuleText.LYRICS_MENU_OPEN_FAILED))
            EmbeddedDialogActions(text(ModuleText.BACK), ::closeOffsetEditor)
            return@OverlayDialog
        }
        val original = editingOutput
        val keyAtOpen = original.stableKey
        val idAtOpen = editingSong
        fun sameOutput(route: AudioOutputRoute) = route.stableKey == keyAtOpen
        val targets = OffsetTarget.entries.filter {
            when (it) {
                OffsetTarget.DEVICE -> keyAtOpen != null && sameOutput(output)
                OffsetTarget.SONG -> canAdjust && !songChanged
                OffsetTarget.GLOBAL -> true
            }
        }
        val device = settings.deviceLyricsOffsets[keyAtOpen]
        val name = output.displayName(locale)
        val current = when (target) {
            OffsetTarget.DEVICE -> device?.offsetMs ?: settings.globalLyricsOffsetMs
            OffsetTarget.GLOBAL -> settings.globalLyricsOffsetMs
            OffsetTarget.SONG -> snapshot.offsetMs
        }
        val selected = target
        val changed = selected !in targets || (selected == OffsetTarget.SONG && activeSource != editingSource)
        EmbeddedDialogLayout(modifier = Modifier.imePadding()) {
            val colors = MiuixTheme.colorScheme
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                Text(
                    name, modifier = Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MiuixTheme.textStyles.body2, color = colors.onSurfaceVariantSummary,
                )
                Text(
                    text(ModuleText.LYRICS_OFFSET_TOTAL, effectiveOffset), maxLines = 1,
                    style = MiuixTheme.textStyles.body2, color = colors.onSurfaceVariantSummary,
                )
            }
            if (changed) {
                OffsetChanged(locale, ::closeOffsetEditor)
                return@EmbeddedDialogLayout
            }
            if (targets.size > 1) {
                val isDark = colors.background.luminance() < 0.5f
                TabRowWithContour(
                    tabs = targets.map { text(it.label) },
                    selectedTabIndex = targets.indexOf(selected),
                    onTabSelected = { index ->
                        val option = targets[index]
                        if (option == OffsetTarget.SONG) editingSource = activeSource
                        target = option
                    },
                    colors = TabRowDefaults.tabRowColors(
                        backgroundColor = GlassTextFieldDefaults.textFieldColors().backgroundColor,
                        contentColor = colors.onSurfaceVariantSummary,
                        selectedBackgroundColor = if (isDark) colors.onBackground.copy(alpha = 0.16f)
                        else colors.surfaceContainer,
                        selectedContentColor = colors.onSurface,
                    ),
                    height = 42.dp,
                    cornerRadius = 11.dp,
                )
            }
            val save: (Int) -> Boolean = when (selected) {
                OffsetTarget.GLOBAL -> controller::saveGlobalLyricsOffset
                OffsetTarget.DEVICE -> {
                    val deviceName = original.displayName(locale)
                    val deviceId = keyAtOpen ?: return@EmbeddedDialogLayout
                    { value -> controller.saveDeviceLyricsOffset(deviceId, LyricsDeviceOffset(deviceName, value)) }
                }
                OffsetTarget.SONG -> {
                    val source = editingSource ?: return@EmbeddedDialogLayout
                    { value -> controls.setOffset(idAtOpen, source, value) }
                }
            }
            key(selected) {
                LyricsOffsetEditor(
                    locale = locale,
                    initial = current,
                    deviceDefault = settings.globalLyricsOffsetMs.takeIf { selected == OffsetTarget.DEVICE },
                    onDismiss = ::closeOffsetEditor,
                    remove = if (selected == OffsetTarget.DEVICE && keyAtOpen != null && device != null) {
                        { controller.saveDeviceLyricsOffset(keyAtOpen, null) }
                    } else null,
                    stillCurrent = {
                        when (selected) {
                            OffsetTarget.GLOBAL -> true
                            OffsetTarget.DEVICE -> sameOutput(LyricsAudioOutput.refresh())
                            OffsetTarget.SONG -> songs.current()?.details?.appleMusicId == idAtOpen
                        }
                    },
                    save = save,
                    failure = {
                        if (selected == OffsetTarget.SONG) controls.snapshot(idAtOpen).message else null
                    },
                    onSaved = {
                        menuSettings = readSettings()
                        refreshSnapshot()
                        closeOffsetEditor()
                    },
                )
            }
        }
    }

    val matching = show && detail == LyricsMenuDetail.MATCH && fallbackEnabled && songReady
    OverlayDialog(
        show = matching,
        title = text(ModuleText.LYRICS_MATCH_SONG),
        enableWindowDim = true,
        dimColor = GlassDialogDefaults.ScrimColor,
        motion = DialogMotion.Glass,
        surface = glassDialogSurface(backdrop = null),
        onDismissRequest = { detail = null },
        renderInRootScaffold = true,
        maxWidth = 400.dp,
    ) {
        val current = remember(appleMusicId, song?.durationMs) { songs.lyricsDetails(appleMusicId) } ?: return@OverlayDialog
        LyricsSongMatchContent(
            current, controls, locale,
            initialSource = listOfNotNull(selectedSource, activeSource).firstOrNull { it in CustomLyricsSources.FALLBACKS }
                ?: menuSettings?.activeLyricsSourceOrder?.firstOrNull { it in CustomLyricsSources.FALLBACKS }
                ?: CustomLyricsSources.QQ_MUSIC,
            active = matching,
            onBack = { detail = null },
        )
    }

    OverlayDialog(
        show = show && detail == LyricsMenuDetail.LLM && status != null,
        title = text(ModuleText.LLM_STATUS_TITLE),
        enableWindowDim = true,
        dimColor = GlassDialogDefaults.ScrimColor,
        motion = DialogMotion.Glass,
        surface = glassDialogSurface(backdrop = null),
        onDismissRequest = { detail = null },
        renderInRootScaffold = true,
        maxWidth = 380.dp,
    ) {
        EmbeddedDialogLayout(
            footer = {
                EmbeddedDialogActions(
                    dismissText = text(ModuleText.BACK),
                    onDismiss = { detail = null },
                    confirmText = text(ModuleText.LLM_MENU_SETTINGS),
                    confirmEnabled = canOpenSettings,
                    onConfirm = { openSettings(EmbeddedSettingsPage.LLM_LYRICS, ::refreshFromRuntime) },
                )
            },
        ) {
            if (status != null) LlmLyricsStatusSection(status, compact = true)
        }
    }
}

@Composable
private fun LyricsMenuButton(icon: VariableSymbol, label: String, enabled: Boolean = true, onClick: () -> Unit) {
    val foreground = MiuixTheme.colorScheme.onSurface
    IconButton(
        onClick = onClick,
        enabled = enabled,
        minHeight = 36.dp,
        minWidth = 36.dp,
        cornerRadius = 18.dp,
        backgroundColor = foreground.copy(alpha = 0.08f),
    ) {
        EmbeddedSettingsIcon(
            icon, contentDescription = label,
            modifier = Modifier.size(20.dp).graphicsLayer { rotationZ = if (icon == MiuixIcons.Symbol.More) 90f else 0f },
            tint = foreground,
        )
    }
}

@Composable
private fun LyricsSourceRow(
    snapshot: LyricsPlaybackSnapshot,
    songReady: Boolean,
    fallbackEnabled: Boolean,
    enabled: Boolean,
    locale: Locale,
    select: (String) -> Unit,
) {
    fun text(key: ModuleText, vararg args: Any?) = key.text(*args, locale = locale)
    val selected = snapshot.preferredSource
    val active = snapshot.activeSource
    val pending = snapshot.pendingSource
    val title = active?.let { sourceLabel(it, locale) } ?: text(ModuleText.LYRICS_SOURCE_SECTION)
    val summary = when {
        !songReady -> text(ModuleText.LYRICS_MENU_SONG_NOT_READY)
        pending != null -> text(ModuleText.LYRICS_SOURCE_PENDING, sourceLabel(pending, locale))
        selected == LyricsPlaybackSources.AUTOMATIC -> text(ModuleText.LYRICS_SOURCE_AUTOMATIC_SUMMARY)
        active != selected -> text(ModuleText.LYRICS_SOURCE_SELECTED, sourceLabel(selected, locale))
        else -> text(ModuleText.LYRICS_SOURCE_MANUAL_SUMMARY)
    }
    val anchor = rememberGlassPopupAnchor()
    var bounds by remember { mutableStateOf(Rect.Zero) }
    var expanded by remember { mutableStateOf(false) }
    var mounted by remember { mutableStateOf(false) }
    val haptics = LocalHapticFeedback.current
    val colors = MiuixTheme.colorScheme
    val actionColor = if (enabled) colors.primary else colors.disabledOnSecondaryVariant
    val rotation by animateFloatAsState(if (expanded) 180f else 0f, tween(200), label = "source-arrow")
    BasicComponent(
        modifier = Modifier.clip(LyricsMenuFeedbackShape).animateContentSize(tween(180)).heightIn(min = 64.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        startAction = { LyricsMenuIcon(MiuixIcons.Symbol.Music) },
        endActions = {
            Row(
                modifier = Modifier.onGloballyPositioned { bounds = it.boundsInWindow() }.glassPopupAnchorValue(anchor),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text(ModuleText.LYRICS_MENU_SWITCH),
                    style = MiuixTheme.textStyles.body2,
                    color = actionColor,
                )
                EmbeddedSettingsIcon(
                    MiuixIcons.Symbol.Next,
                    modifier = Modifier.size(12.dp, 16.dp).wrapContentSize(unbounded = true)
                        .size(22.dp).graphicsLayer { rotationZ = 90f + rotation },
                    tint = actionColor,
                )
            }
        },
        insideMargin = LyricsMenuPadding,
        enabled = enabled,
        role = Role.DropdownList,
        onClick = {
            expanded = true
            haptics.performHapticFeedback(HapticFeedbackType.ContextClick)
        },
    ) {
        LyricsMenuValue(title) {
            Text(it, style = MiuixTheme.textStyles.headline1.copy(fontWeight = FontWeight.Medium))
        }
        LyricsMenuValue(summary) {
            Text(it, style = MiuixTheme.textStyles.body2, color = colors.onSurfaceVariantSummary)
        }
    }
    val message = snapshot.message?.takeIf { songReady && pending == null && it.isNotBlank() }
    LyricsMenuValue(message.orEmpty()) {
        if (it.isNotEmpty()) {
            EmbeddedDialogText(it, Modifier.padding(start = 38.dp, end = 8.dp, bottom = 6.dp))
        }
    }
    LaunchedEffect(enabled) { if (!enabled) expanded = false }
    val show = expanded && enabled
    val dark = colors.background.luminance() < 0.5f
    val scrim by animateColorAsState(
        if (show) Color.Black.copy(alpha = if (dark) 0.36f else 0.18f) else Color.Transparent,
        tween(170),
        label = "source-scrim",
    )
    if (!show && !mounted) return
    // Keep the popup host through Miuix's own collapse, without blocking the menu underneath.
    PopupLayout(
        visible = remember { mutableStateOf(true) },
        enableWindowDim = false,
        enableBackHandler = false,
        enterTransition = EnterTransition.None,
        exitTransition = ExitTransition.None,
        renderInRootScaffold = true,
        enableTouchBlocking = show,
    ) {
        SideEffect { if (show) mounted = true }
        Box(Modifier.fillMaxSize().drawBehind { drawRect(scrim) }) {
            GlassDropdownPopup(
                show = show,
                onDismissRequest = { expanded = false },
                onDismissFinished = { if (!expanded) mounted = false },
                anchorBounds = bounds,
                anchor = anchor,
                backdrop = null,
                visuals = GlassPopupDefaults.visuals(
                    containerColor = if (dark) colors.surfaceContainerHigh else colors.surfaceContainer,
                ),
            ) {
                @Composable
                fun option(source: String) {
                    GlassPopupItem(
                        text = sourceLabel(source, locale),
                        selected = source == selected,
                        onClick = {
                            if (!expanded || !enabled) return@GlassPopupItem
                            expanded = false
                            haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                            if (selected != source || (source != LyricsPlaybackSources.AUTOMATIC && active != source)) {
                                select(source)
                            }
                        },
                    )
                }
                option(LyricsPlaybackSources.AUTOMATIC)
                option(CustomLyricsSources.AM_NATIVE)
                option(CustomLyricsSources.AMLL)
                option(CustomLyricsSources.AM_LYRICS)
                option(CustomLyricsSources.LUNABEAT)
                if (snapshot.hasManualLyrics) option(CustomLyricsSources.MANUAL)
                if (fallbackEnabled) {
                    HorizontalDivider(Modifier.padding(horizontal = 20.dp, vertical = 4.dp))
                    option(CustomLyricsSources.QQ_MUSIC)
                    option(CustomLyricsSources.NETEASE)
                }
            }
        }
    }
}

@Composable
private fun LyricsMenuValue(
    value: String,
    alignment: Alignment = Alignment.CenterStart,
    content: @Composable (String) -> Unit,
) {
    AnimatedContent(
        targetState = value,
        transitionSpec = {
            (fadeIn(tween(150, 40)) + slideInVertically(tween(190)) { it / 6 }) togetherWith fadeOut(tween(90))
        },
        contentAlignment = alignment,
        label = "lyrics-menu-value",
    ) { content(it) }
}

@Composable
private fun LyricsMenuIcon(icon: VariableSymbol) {
    EmbeddedSettingsIcon(icon, modifier = Modifier.size(22.dp))
}

@Composable
private fun LyricsMenuSwitch(
    icon: VariableSymbol,
    title: String,
    checked: Boolean,
    wrapBefore: String? = null,
    onCheckedChange: (Boolean) -> Unit,
) {
    BasicComponent(
        modifier = Modifier.clip(LyricsMenuFeedbackShape).semantics { toggleableState = ToggleableState(checked) },
        startAction = { LyricsMenuIcon(icon) },
        endActions = { Switch(checked = checked, onCheckedChange = onCheckedChange) },
        role = Role.Switch,
        insideMargin = LyricsMenuPadding,
        onClick = { onCheckedChange(!checked) },
    ) {
        // Keep each service name together when the label needs two lines.
        val split = wrapBefore?.let { title.indexOf(it) } ?: -1
        val style = MiuixTheme.textStyles.headline1.copy(fontWeight = FontWeight.Medium, lineBreak = LineBreak.Heading)
        if (split > 0) {
            FlowRow(Modifier.clearAndSetSemantics { text = AnnotatedString(title) }) {
                Text(title.take(split), style = style)
                Text(title.drop(split), style = style)
            }
        } else {
            Text(title, style = style)
        }
    }
}

@Composable
private fun LyricsMenuLink(
    icon: VariableSymbol,
    title: String,
    value: String? = null,
    valueColor: Color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    BasicComponent(
        modifier = Modifier.clip(LyricsMenuFeedbackShape).animateContentSize(tween(180)),
        startAction = { LyricsMenuIcon(icon) },
        endActions = { EmbeddedTrailingArrow(enabled = enabled) },
        enabled = enabled,
        insideMargin = LyricsMenuPadding,
        onClick = onClick,
    ) {
        // A long status can move below its label instead of truncating either one.
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                title,
                modifier = Modifier.padding(end = 8.dp),
                style = MiuixTheme.textStyles.headline1.copy(fontWeight = FontWeight.Medium),
                color = if (enabled) colors.onSurface else colors.disabledOnSecondaryVariant,
            )
            if (value != null) {
                val tint by animateColorAsState(
                    if (enabled) valueColor else colors.disabledOnSecondaryVariant,
                    tween(160),
                    label = "lyrics-menu-tint",
                )
                LyricsMenuValue(value, Alignment.CenterEnd) {
                    Text(
                        it,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        style = MiuixTheme.textStyles.body2,
                        color = tint,
                    )
                }
            }
        }
    }
}

@Composable
internal fun rememberLyricsOutput(activity: Activity): AudioOutputRoute {
    var output by remember(activity) { mutableStateOf(AudioOutputRoute(AudioOutputKind.UNKNOWN)) }
    DisposableEffect(activity) {
        val observation = LyricsAudioOutput.observe(activity) { output = it }
        onDispose { observation.close() }
    }
    return output
}

private fun signedOffsetDigits(value: Long): String = when {
    value > 0 -> "+$value"
    value < 0 -> value.toString().replace('-', '−')
    else -> "0"
}

internal fun formatLyricsOffset(value: Long, locale: Locale): String =
    ModuleText.LYRICS_OFFSET_VALUE.text(signedOffsetDigits(value), locale = locale)

@Composable
private fun OffsetChanged(locale: Locale, onDismiss: () -> Unit) {
    EmbeddedDialogText(ModuleText.LYRICS_OFFSET_CHANGED.text(locale = locale))
    EmbeddedDialogActions(ModuleText.BACK.text(locale = locale), onDismiss)
}

@Composable
internal fun LyricsOffsetEditor(
    locale: Locale,
    initial: Int,
    deviceDefault: Int?,
    onDismiss: () -> Unit,
    remove: (() -> Boolean)?,
    stillCurrent: () -> Boolean,
    save: (Int) -> Boolean,
    failure: () -> String? = { null },
    onSaved: () -> Unit,
) {
    fun text(key: ModuleText, vararg args: Any) = key.text(*args, locale = locale)
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val input = remember { TextFieldState(initial.toString()) }
    var pendingFollowText by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var changed by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val parsed = parseLyricsOffset(input.text)
    val restoreDefault = pendingFollowText != null && input.text.toString() == pendingFollowText

    fun setValue(value: Int, follow: Boolean = false) {
        val formatted = value.toString()
        input.setTextAndPlaceCursorAtEnd(formatted)
        pendingFollowText = formatted.takeIf { follow }
        message = null
    }

    fun step(earlier: Boolean) {
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        setValue(adjustedOffset(parsed ?: initial, earlier))
    }

    fun submit(write: () -> Boolean) {
        if (!stillCurrent()) {
            changed = true
            return
        }
        busy = true
        message = text(ModuleText.LYRICS_OFFSET_SAVING)
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching(write).onFailure {
                    ModernXposedRuntime.log("Lyric offset save failed", it)
                }.getOrDefault(false)
            }
            busy = false
            if (saved) onSaved() else message = failure() ?: text(ModuleText.LYRICS_OFFSET_SAVE_FAILED)
        }
    }

    if (changed) {
        OffsetChanged(locale, onDismiss)
        return
    }
    val colors = MiuixTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        @Composable
        fun StepButton(earlier: Boolean) {
            val glyph = if (earlier) "−" else "+"
            val description = text(if (earlier) ModuleText.LYRICS_OFFSET_DECREASE else ModuleText.LYRICS_OFFSET_INCREASE)
            GlassDialogButton(
                onClick = { step(earlier) },
                modifier = Modifier.width(44.dp).fillMaxHeight()
                    .semantics { contentDescription = description },
                enabled = !busy,
                cornerRadius = 14.dp,
                minWidth = 44.dp,
                minHeight = 0.dp,
                insideMargin = PaddingValues(0.dp),
            ) {
                Text(glyph, style = MiuixTheme.textStyles.title4)
            }
        }
        StepButton(earlier = true)
        GlassTextField(
            state = input,
            modifier = Modifier.weight(1f),
            insideMargin = DpSize(14.dp, 10.dp),
            cornerRadius = 14.dp,
            enabled = !busy,
            textStyle = MiuixTheme.textStyles.title4.copy(fontFeatureSettings = "tnum"),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text, imeAction = ImeAction.Done),
            lineLimits = TextFieldLineLimits.SingleLine,
            trailingIcon = {
                Text(
                    "ms",
                    modifier = Modifier.padding(end = 14.dp),
                    color = colors.onSurfaceVariantSummary,
                    style = MiuixTheme.textStyles.body2,
                )
            },
        )
        StepButton(earlier = false)
    }
    val sliderRange = -LYRICS_OFFSET_SLIDER_MAX_MS.toFloat()..LYRICS_OFFSET_SLIDER_MAX_MS.toFloat()
    val sliderValue = (parsed ?: initial)
        .coerceIn(-LYRICS_OFFSET_SLIDER_MAX_MS, LYRICS_OFFSET_SLIDER_MAX_MS)
        .toFloat()
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Slider(
            value = sliderValue,
            onValueChange = { raw ->
                val snapped = (raw / LYRICS_MENU_OFFSET_STEP_MS).roundToInt() * LYRICS_MENU_OFFSET_STEP_MS
                val clamped = snapped.coerceIn(-LYRICS_OFFSET_SLIDER_MAX_MS, LYRICS_OFFSET_SLIDER_MAX_MS)
                if (clamped != parsed) {
                    if (clamped != 0 && clamped != -LYRICS_OFFSET_SLIDER_MAX_MS && clamped != LYRICS_OFFSET_SLIDER_MAX_MS) {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    }
                    setValue(clamped)
                }
            },
            modifier = Modifier.fillMaxWidth(),
            enabled = !busy,
            valueRange = sliderRange,
            hapticEffect = SliderDefaults.SliderHapticEffect.Step,
            showKeyPoints = true,
            keyPoints = listOf(0f),
            magnetThreshold = 0.04f,
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            val style = MiuixTheme.textStyles.footnote1
            val muted = colors.onSurfaceVariantSummary
            Text(text(ModuleText.LYRICS_OFFSET_DECREASE), style = style, color = muted)
            val center = if (deviceDefault != null && (remove == null || restoreDefault)) {
                text(ModuleText.LYRICS_OFFSET_FOLLOWING, formatLyricsOffset(deviceDefault.toLong(), locale))
            } else "0 ms"
            Text(center, style = style, color = if (restoreDefault) colors.primary else muted)
            Text(text(ModuleText.LYRICS_OFFSET_INCREASE), style = style, color = muted)
        }
    }
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
    ) {
        @Composable
        fun UtilityButton(label: String, highlighted: Boolean = false, onClick: () -> Unit) {
            GlassDialogButton(
                onClick = onClick,
                enabled = !busy,
                minHeight = 36.dp,
                cornerRadius = 18.dp,
                insideMargin = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
            ) {
                Text(
                    label,
                    style = MiuixTheme.textStyles.body2,
                    color = if (highlighted) colors.primary else colors.onSurface,
                )
            }
        }
        UtilityButton(text(ModuleText.LYRICS_OFFSET_RESET)) { setValue(0) }
        if (remove != null && deviceDefault != null) {
            UtilityButton(text(ModuleText.LYRICS_OFFSET_FOLLOW), highlighted = restoreDefault) {
                setValue(deviceDefault, follow = true)
            }
        }
    }
    if (parsed == null) {
        EmbeddedDialogText(text(ModuleText.LYRICS_OFFSET_INVALID), color = MiuixTheme.colorScheme.error)
    } else {
        message?.let { EmbeddedDialogText(it) }
    }
    EmbeddedDialogActions(
        dismissText = text(ModuleText.CANCEL),
        onDismiss = onDismiss,
        confirmText = text(ModuleText.LYRICS_OFFSET_APPLY),
        confirmEnabled = !busy && parsed != null,
        dismissEnabled = !busy,
        onConfirm = {
            if (restoreDefault && remove != null) submit(remove)
            else if (parsed != null) submit { save(parsed) }
        },
    )
}

internal fun parseLyricsOffset(input: CharSequence): Int? =
    input.trim().toString().replace('−', '-').toIntOrNull()

internal fun adjustedOffset(value: Int, earlier: Boolean): Int {
    val delta = if (earlier) -LYRICS_MENU_OFFSET_STEP_MS else LYRICS_MENU_OFFSET_STEP_MS
    return (value.toLong() + delta).coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
}

private fun sourceLabel(source: String, locale: Locale): String = when (source) {
    LyricsPlaybackSources.AUTOMATIC -> ModuleText.LYRICS_SOURCE_AUTOMATIC.text(locale = locale)
    CustomLyricsSources.AM_NATIVE -> ModuleText.AM_NATIVE.text(locale = locale)
    CustomLyricsSources.AMLL -> ModuleText.LYRICS_SOURCE_AMLL.text(locale = locale)
    CustomLyricsSources.AM_LYRICS -> ModuleText.LYRICS_SOURCE_AM_LYRICS.text(locale = locale)
    CustomLyricsSources.LUNABEAT -> ModuleText.LYRICS_SOURCE_LUNABEAT.text(locale = locale)
    CustomLyricsSources.QQ_MUSIC -> ModuleText.LYRICS_SOURCE_QQ.text(locale = locale)
    CustomLyricsSources.NETEASE -> ModuleText.LYRICS_SOURCE_NETEASE.text(locale = locale)
    CustomLyricsSources.MANUAL -> ModuleText.LYRICS_SOURCE_MANUAL.text(locale = locale)
    CustomLyricsSources.AUTO_CACHE -> ModuleText.AUTO_CACHE.text(locale = locale)
    else -> source
}

internal fun formatLyricsCacheSize(bytes: Long): String {
    val safe = bytes.coerceAtLeast(0L)
    return when {
        safe == 0L -> "0 KB"
        safe < 1024L * 1024L -> String.format(Locale.ROOT, "%.1f KB", safe / 1024.0)
        safe < 1024L * 1024L * 1024L -> String.format(Locale.ROOT, "%.1f MB", safe / (1024.0 * 1024.0))
        else -> String.format(Locale.ROOT, "%.2f GB", safe / (1024.0 * 1024.0 * 1024.0))
    }
}

internal fun menuLocale(activity: Activity): Locale {
    val locales = activity.resources.configuration.locales
    return if (locales.isEmpty) Locale.getDefault() else locales[0]
}
