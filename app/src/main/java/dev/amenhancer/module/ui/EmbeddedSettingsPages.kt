package dev.amenhancer.module.ui

import android.app.Activity
import android.app.Dialog
import android.view.ViewTreeObserver
import android.widget.Toast
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.amenhancer.glass.GlassPolicy
import dev.amenhancer.module.config.TitleCorrectionMode
import dev.amenhancer.module.i18n.ModuleText
import dev.amenhancer.module.model.LyricsTypographyOverrides
import dev.amenhancer.module.model.ModuleSettings
import java.lang.ref.WeakReference
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.NavigationRail
import top.yukonga.miuix.kmp.basic.NavigationRailItem
import top.yukonga.miuix.kmp.basic.NavigationRailValue
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.SmallTopAppBar
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.basic.rememberNavigationRailState
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.basic.Close
import top.yukonga.miuix.kmp.nav.core.NavDisplay
import top.yukonga.miuix.kmp.nav.core.navBackStackOf
import top.yukonga.miuix.kmp.nav.transition.NavSwipeDirection
import top.yukonga.miuix.kmp.nav.transition.NavTransitions
import top.yukonga.miuix.kmp.preference.OverlayDropdownPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal fun EmbeddedSettingsHost.showSettingsDialog(activity: Activity) {
    if (dialogReference?.get()?.isShowing == true || activity.isFinishing || activity.isDestroyed) return
    val initial = runCatching { controller.currentSettings() }.getOrElse {
        Toast.makeText(activity, localizedText(ModuleText.SETTINGS_READ_FAILED), Toast.LENGTH_SHORT).show()
        return
    }
    val draft = EmbeddedSettingsDraft(initial, controller::saveOrdinarySettings)
    var settings by mutableStateOf(initial)
    var revision by mutableIntStateOf(0)
    val backStack = navBackStackOf()
    val pageScrollStates = mutableMapOf<EmbeddedSettingsPage, ScrollState>()
    var pluginPageSequence = 0L
    var dialog: Dialog? = null

    fun update(next: ModuleSettings) {
        val saved = draft.update(next)
        settings = draft.settings
        if (!saved) Toast.makeText(activity, localizedText(ModuleText.SETTINGS_SAVE_FAILED), Toast.LENGTH_SHORT).show()
    }

    fun applySavedChange(change: (ModuleSettings) -> ModuleSettings) {
        draft.applySavedChange(change)
        settings = draft.settings
    }

    fun back(dismiss: () -> Unit) {
        // The root overlay host gets Back first. While a modal is exiting, keep its page in place.
        if (auxiliaryDialogs.isNotEmpty()) return
        if (backStack.size > 1) {
            (backStack.removeAt(backStack.lastIndex) as? EmbeddedPluginSettingsPage)?.close()
        } else {
            dismiss()
        }
    }

    fun open(page: EmbeddedSettingsPage) {
        // NavDisplay requires unique keys. A second click during a push must not add the same route.
        if (auxiliaryDialogs.isEmpty() && page !in backStack) backStack.add(page)
    }

    fun canOpenPluginSettings(): Boolean =
        backStack.lastOrNull() == EmbeddedSettingsPage.PLUGINS && auxiliaryDialogs.isEmpty() &&
            activeSettingsDialog(activity) != null

    fun openPluginSettings(id: String, title: String) {
        if (!canOpenPluginSettings()) return
        val page = createPluginSettingsPage(activity, id, title, "plugin-settings:${++pluginPageSequence}") ?: return
        if (canOpenPluginSettings()) backStack.add(page) else page.close()
    }

    fun selectCategory(page: EmbeddedSettingsPage) {
        if (auxiliaryDialogs.isNotEmpty() || page !in EmbeddedSettingsNavigationPages) return
        val target = listOf(page)
        if (backStack.toList() == target) return
        val pluginPage = backStack.lastOrNull() as? EmbeddedPluginSettingsPage
        // A category is a destination, not another level in the previous category's history.
        Snapshot.withMutableSnapshot {
            backStack.clear()
            backStack.addAll(target)
        }
        pluginPage?.close()
    }

    fun adaptNavigationToWidth(wide: Boolean) {
        val pages = backStack.filterNot { it == EmbeddedSettingsPage.MAIN }
        val target = if (wide) {
            pages.ifEmpty { listOf(EmbeddedSettingsPage.CUSTOM_LYRICS) }
        } else {
            listOf(EmbeddedSettingsPage.MAIN) + pages
        }
        if (backStack.toList() == target) return
        // Resize only adjusts the root; the current category and its children keep their keys.
        Snapshot.withMutableSnapshot {
            backStack.clear()
            backStack.addAll(target)
        }
    }

    runCatching {
        val opened = createEmbeddedSettingsDialog(activity, onBack = ::back, onDismiss = {
            if (dialogReference?.get() === dialog) {
                dialogReference = null
                pageRefresh = null
                dismissAuxiliarySettingsDialogs()
            }
            (backStack.lastOrNull() as? EmbeddedPluginSettingsPage)?.close()
        }) { dismiss ->
            val goBack = { back(dismiss) }
            val swipeDirection = if (LocalLayoutDirection.current == LayoutDirection.Rtl) {
                NavSwipeDirection.RightToLeft
            } else {
                NavSwipeDirection.LeftToRight
            }
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val wide = maxWidth >= EMBEDDED_SETTINGS_RAIL_MIN_WIDTH_DP.dp
                // Seed before rendering from the measured window, including an initial split screen.
                val navigationStack = remember {
                    backStack.apply {
                        if (isEmpty()) add(if (wide) EmbeddedSettingsPage.CUSTOM_LYRICS else EmbeddedSettingsPage.MAIN)
                    }
                }
                val preferExpanded = maxWidth >= 1200.dp
                val railState = rememberNavigationRailState(
                    if (preferExpanded) NavigationRailValue.Expanded else NavigationRailValue.Collapsed,
                )
                val railScrollState = rememberScrollState()
                val focusManager = LocalFocusManager.current
                val keyboardController = LocalSoftwareKeyboardController.current
                val selectedCategory = when (val page = navigationStack.lastOrNull()) {
                    is EmbeddedSettingsPage -> page.navigationCategory
                    is EmbeddedPluginSettingsPage -> EmbeddedSettingsPage.PLUGINS
                    else -> EmbeddedSettingsPage.CUSTOM_LYRICS
                }
                LaunchedEffect(wide) {
                    adaptNavigationToWidth(wide)
                }
                LaunchedEffect(preferExpanded) {
                    if (preferExpanded) railState.expand() else railState.collapse()
                }
                Row(
                    Modifier.fillMaxSize().then(if (wide) Modifier.imePadding() else Modifier),
                ) {
                    if (wide) {
                        NavigationRail(
                            state = railState,
                            modifier = Modifier.fillMaxHeight(),
                            scrollState = railScrollState,
                            expandContentDescription = localizedText(ModuleText.EXPAND_SETTINGS_NAVIGATION),
                            collapseContentDescription = localizedText(ModuleText.COLLAPSE_SETTINGS_NAVIGATION),
                        ) {
                            EmbeddedSettingsNavigationPages.forEach { category ->
                                NavigationRailItem(
                                    selected = selectedCategory == category,
                                    onClick = {
                                        focusManager.clearFocus()
                                        keyboardController?.hide()
                                        selectCategory(category)
                                    },
                                    icon = EmbeddedSettingsSvgAssets.vector(category.navigationIcon),
                                    label = localizedText(category.title),
                                    enabled = auxiliaryDialogs.isEmpty(),
                                )
                            }
                        }
                    }
                    // Keep this NavDisplay stable across resize, and contain its covered pages'
                    // parallax inside the content pane rather than drawing over the rail.
                    Box(
                        Modifier.weight(1f).fillMaxSize().clipToBounds().then(
                            if (wide) Modifier
                                .consumeWindowInsets(WindowInsets.displayCutout.only(WindowInsetsSides.Start))
                                .consumeWindowInsets(WindowInsets.navigationBars.only(WindowInsetsSides.Start))
                            else Modifier,
                        ),
                    ) {
                        NavDisplay(
                            backStack = navigationStack,
                            modifier = Modifier.fillMaxSize(),
                            onBack = goBack,
                            transition = NavTransitions.MiuixDefault,
                        ) {
                            entry<EmbeddedSettingsPage>(swipeDismiss = swipeDirection) { page ->
                                val active = navigationStack.lastOrNull() == page
                                val current = settings
                                val refresh = revision
                                val scrollState = pageScrollStates.getOrPut(page) { ScrollState(0) }
                                EmbeddedSettingsScreen(activity, page, current, wide, scrollState, goBack) {
                                    when (page) {
                                        EmbeddedSettingsPage.MAIN -> EmbeddedSettingsHome(activity, current, refresh, ::open)
                                        EmbeddedSettingsPage.CUSTOM_LYRICS ->
                                            EmbeddedCustomLyricsPage(activity, current, refresh, ::update, ::open)
                                        EmbeddedSettingsPage.AUTOMATIC_LYRICS ->
                                            EmbeddedAutomaticLyricsPage(activity, current, ::applySavedChange)
                                        EmbeddedSettingsPage.CACHED_LYRICS ->
                                            EmbeddedLyricsCachePage(activity, active = active)
                                        EmbeddedSettingsPage.LLM_LYRICS ->
                                            EmbeddedLlmLyricsPage(activity, current, ::update, active = active)
                                        EmbeddedSettingsPage.PLUGINS ->
                                            EmbeddedPluginManagementPage(activity, refresh, active, ::openPluginSettings)
                                        EmbeddedSettingsPage.BOTTOM_BAR_ANIMATION ->
                                            EmbeddedAnimationSettingsPage(current) { edit -> update(edit(draft.settings)) }
                                        else -> EmbeddedSettingsCategory(
                                            activity, page, current, refresh,
                                            onEdit = { edit -> update(edit(draft.settings)) },
                                            onOpenAnimationSettings = { open(EmbeddedSettingsPage.BOTTOM_BAR_ANIMATION) },
                                        )
                                    }
                                }
                            }
                            // The route owns a View; state saving only sees its per-session string key.
                            entry<EmbeddedPluginSettingsPage>(
                                contentKey = { it.contentKey },
                                swipeDismiss = swipeDirection,
                            ) { page ->
                                val scrollBehavior = MiuixScrollBehavior()
                                val reportedScroll = page.supportsReportedScroll
                                val scrollFraction = page.reportedScrollFraction
                                val hostView = LocalView.current
                                fun applyReportedScroll() {
                                    if (!page.isClosed && page.supportsReportedScroll) {
                                        val state = scrollBehavior.state
                                        val limit = state.heightOffsetLimit
                                        if (limit.isFinite() && limit > -Float.MAX_VALUE) {
                                            val offset = limit * page.reportedScrollFraction
                                            if (state.heightOffset != offset) state.heightOffset = offset
                                        }
                                    }
                                }
                                LaunchedEffect(page, reportedScroll, scrollFraction, scrollBehavior) {
                                    applyReportedScroll()
                                }
                                DisposableEffect(page, reportedScroll, scrollBehavior, hostView) {
                                    if (!reportedScroll) {
                                        onDispose {}
                                    } else {
                                        // Miuix's measured limit is a plain field, so layout changes do not recompose us.
                                        val observer = hostView.viewTreeObserver
                                        val listener = ViewTreeObserver.OnPreDrawListener {
                                            applyReportedScroll()
                                            true
                                        }
                                        observer.addOnPreDrawListener(listener)
                                        onDispose {
                                            val current = if (observer.isAlive) observer else hostView.viewTreeObserver
                                            if (current.isAlive) current.removeOnPreDrawListener(listener)
                                        }
                                    }
                                }
                                DisposableEffect(page) {
                                    val nestedScrollingEnabled = page.view.isNestedScrollingEnabled
                                    // AndroidView forwards nested scroll only while its root View enables it.
                                    page.view.isNestedScrollingEnabled = true
                                    PluginSettingsScrollBridge.bind(page)
                                    onDispose {
                                        page.view.isNestedScrollingEnabled = nestedScrollingEnabled
                                        PluginSettingsScrollBridge.release(page)
                                    }
                                }
                                EmbeddedSettingsScaffold(
                                    title = page.title,
                                    wide = wide,
                                    navigation = {
                                        EmbeddedSettingsIconAction(EmbeddedSvgIcon.Back, localizedText(ModuleText.BACK), onClick = goBack)
                                    },
                                    scrollBehavior = scrollBehavior,
                                    largeTitle = page.largeTitle ?: page.title,
                                ) { bottomPadding ->
                                    // The plugin owns scrolling; non-cooperating Views keep a fixed title.
                                    AndroidView(
                                        factory = { page.view },
                                        modifier = Modifier.fillMaxWidth()
                                            .padding(bottom = bottomPadding)
                                            .then(
                                                if (reportedScroll) Modifier
                                                else Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
                                            ),
                                    )
                                }
                            }
                        }
                    }
                }
                EmbeddedSettingsOverlays()
            }
        }
        dialog = opened
        dialogReference = WeakReference(opened)
        pageRefresh = { if (opened.isShowing) revision++ }
        opened.show()
    }.onFailure { error ->
        dialog?.dismiss()
        if (dialogReference?.get() === dialog) {
            dialogReference = null
            pageRefresh = null
        }
        Toast.makeText(activity, localizedText(ModuleText.SETTINGS_OPEN_FAILED, error.message.orEmpty()), Toast.LENGTH_LONG).show()
    }
}

@Composable
private fun EmbeddedSettingsHost.EmbeddedSettingsScreen(
    activity: Activity,
    page: EmbeddedSettingsPage,
    settings: ModuleSettings,
    wide: Boolean,
    scrollState: ScrollState,
    onBack: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val title = localizedText(page.title)
    val home = page == EmbeddedSettingsPage.MAIN
    val closeSettings = home || (wide && page in EmbeddedSettingsNavigationPages)
    val contentSpacing = if (home) 16.dp else 12.dp
    val scrollBehavior = MiuixScrollBehavior()
    val navigation: @Composable () -> Unit = {
        if (closeSettings) {
            IconButton(onClick = onBack) {
                Icon(MiuixIcons.Basic.Close, contentDescription = localizedText(ModuleText.CLOSE_SETTINGS))
            }
        } else {
            EmbeddedSettingsIconAction(EmbeddedSvgIcon.Back, localizedText(ModuleText.BACK), onClick = onBack)
        }
    }
    val actions: @Composable RowScope.() -> Unit = {
        if (page == EmbeddedSettingsPage.PLUGINS) {
            EmbeddedSettingsIconAction(
                EmbeddedSvgIcon.AddCircle,
                localizedText(ModuleText.IMPORT_ZIP),
                enabled = plugins != null,
            ) {
                launchSafPicker(
                    activity, EmbeddedSafOperation.PluginZip, "*/*",
                    arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"),
                )
            }
        } else {
            EmbeddedSettingsIconAction(EmbeddedSvgIcon.Document, localizedText(ModuleText.SETTINGS_DETAILS_ACTION)) {
                showEmbeddedPageDetails(activity, page, settings)
            }
        }
    }

    EmbeddedSettingsScaffold(title, wide, navigation, actions, scrollBehavior) { bottomPadding ->
        Column(
            modifier = Modifier.fillMaxSize()
                .nestedScroll(scrollBehavior.nestedScrollConnection)
                .verticalScroll(scrollState)
                // Scroll behind the gesture area; keep only the final item clear of it.
                .padding(
                    start = if (wide) 16.dp else 12.dp,
                    top = contentSpacing,
                    end = if (wide) 16.dp else 12.dp,
                    bottom = 12.dp + bottomPadding,
                ),
            verticalArrangement = Arrangement.spacedBy(contentSpacing),
            content = content,
        )
    }
}

@Composable
private fun EmbeddedSettingsScaffold(
    title: String,
    wide: Boolean,
    navigation: @Composable () -> Unit,
    actions: @Composable RowScope.() -> Unit = {},
    scrollBehavior: ScrollBehavior? = null,
    largeTitle: String = title,
    content: @Composable (bottomPadding: Dp) -> Unit,
) {
    Scaffold(
        modifier = Modifier.fillMaxSize(),
        topBar = {
            if (wide) {
                SmallTopAppBar(
                    title = title,
                    modifier = Modifier.fillMaxWidth(),
                    navigationIcon = navigation,
                    actions = actions,
                    scrollBehavior = scrollBehavior,
                )
            } else {
                TopAppBar(
                    title = title,
                    largeTitle = largeTitle,
                    navigationIcon = navigation,
                    actions = actions,
                    scrollBehavior = scrollBehavior,
                )
            }
        },
    ) { padding ->
        val direction = LocalLayoutDirection.current
        val viewportPadding = PaddingValues(
            start = padding.calculateStartPadding(direction),
            top = padding.calculateTopPadding(),
            end = padding.calculateEndPadding(direction),
        )
        Box(
            Modifier.fillMaxSize().padding(viewportPadding).consumeWindowInsets(padding).imePadding(),
        ) {
            content(padding.calculateBottomPadding())
        }
    }
}

private const val EMBEDDED_SETTINGS_RAIL_MIN_WIDTH_DP = 600

private val EmbeddedSettingsNavigationPages = listOf(
    EmbeddedSettingsPage.CUSTOM_LYRICS,
    EmbeddedSettingsPage.LYRICS_EFFECTS,
    EmbeddedSettingsPage.INTERFACE,
    EmbeddedSettingsPage.TITLE_REGION,
    EmbeddedSettingsPage.ADVANCED,
    EmbeddedSettingsPage.PLUGINS,
)

private val EmbeddedSettingsPage.navigationCategory: EmbeddedSettingsPage
    get() = when (this) {
        EmbeddedSettingsPage.MAIN,
        EmbeddedSettingsPage.AUTOMATIC_LYRICS,
        EmbeddedSettingsPage.CACHED_LYRICS,
        EmbeddedSettingsPage.LLM_LYRICS ->
            EmbeddedSettingsPage.CUSTOM_LYRICS
        EmbeddedSettingsPage.BOTTOM_BAR_ANIMATION -> EmbeddedSettingsPage.INTERFACE
        else -> this
    }

private val EmbeddedSettingsPage.navigationIcon: EmbeddedSvgIcon
    get() = when (navigationCategory) {
        EmbeddedSettingsPage.CUSTOM_LYRICS -> EmbeddedSvgIcon.CustomLyrics
        EmbeddedSettingsPage.LYRICS_EFFECTS -> EmbeddedSvgIcon.LyricEffects
        EmbeddedSettingsPage.INTERFACE -> EmbeddedSvgIcon.TabletDualPane
        EmbeddedSettingsPage.TITLE_REGION -> EmbeddedSvgIcon.TitleMode
        EmbeddedSettingsPage.PLUGINS -> EmbeddedSvgIcon.Plugins
        else -> EmbeddedSvgIcon.Settings
    }

private val EmbeddedSettingsPage.title: ModuleText
    get() = when (this) {
        EmbeddedSettingsPage.MAIN -> ModuleText.MODULE_SETTINGS
        EmbeddedSettingsPage.CUSTOM_LYRICS -> ModuleText.CATEGORY_LYRICS_MANAGEMENT
        EmbeddedSettingsPage.AUTOMATIC_LYRICS -> ModuleText.AUTO_LYRICS
        EmbeddedSettingsPage.CACHED_LYRICS -> ModuleText.LYRICS_CACHE_MANAGEMENT
        EmbeddedSettingsPage.LYRICS_EFFECTS -> ModuleText.CATEGORY_LYRICS_EFFECTS
        EmbeddedSettingsPage.INTERFACE -> ModuleText.CATEGORY_INTERFACE
        EmbeddedSettingsPage.TITLE_REGION -> ModuleText.CATEGORY_TITLE_REGION
        EmbeddedSettingsPage.ADVANCED -> ModuleText.ADVANCED_SETTINGS
        EmbeddedSettingsPage.PLUGINS -> ModuleText.PLUGINS
        EmbeddedSettingsPage.LLM_LYRICS -> ModuleText.LLM_LYRICS_FALLBACK
        EmbeddedSettingsPage.BOTTOM_BAR_ANIMATION -> ModuleText.BOTTOM_BAR_ANIMATION_SETTINGS
    }

@Composable
private fun EmbeddedSettingsHost.EmbeddedSettingsHome(
    activity: Activity,
    settings: ModuleSettings,
    revision: Int,
    onOpen: (EmbeddedSettingsPage) -> Unit,
) {
    val lyricsCount = remember(revision) { runCatching { controller.lyricsEntries().size }.getOrDefault(0) }
    val font = remember(revision) { runCatching { controller.currentSettings().fontManifest }.getOrDefault(settings.fontManifest) }
    val fontName = if (font.enabled) font.displayName else localizedText(ModuleText.ORIGINAL_FONT)
    val usesLegacyLyrics = nativeBridge.usesLegacyLyrics(activity)
    val hasLyricsComponent = nativeBridge.supportsLyricsComponent(activity)
    val effectCount = listOf(
        settings.futureBlurEnabled,
        hasLyricsComponent && settings.lyricsLightweightMode,
        usesLegacyLyrics && settings.cjkKaraokeAnimationEnabled,
        usesLegacyLyrics && settings.lyricEffectsOptimizationEnabled,
    ).count { it }
    val lyricsEffectsSummary = if (usesLegacyLyrics || hasLyricsComponent) {
        localizedText(ModuleText.SUMMARY_LYRICS_EFFECTS, effectCount, fontName)
    } else localizedText(ModuleText.LYRICS_COMPONENT_UNAVAILABLE)
    val dpi = if (settings.appleMusicDpiOverrideDpi == ModuleSettings.FOLLOW_SYSTEM_APPLE_MUSIC_DPI) {
        localizedText(ModuleText.SUMMARY_DPI_SYSTEM)
    } else settings.appleMusicDpiOverrideDpi.toString()

    fun state(enabled: Boolean) = localizedText(if (enabled) ModuleText.STATE_ON else ModuleText.STATE_OFF)

    EmbeddedSettingsGroup {
        EmbeddedSettingLink(
            localizedText(ModuleText.CATEGORY_LYRICS_MANAGEMENT),
            localizedText(ModuleText.SUMMARY_LYRICS_MANAGEMENT, state(settings.customLyricsEnabled), lyricsCount),
            EmbeddedSvgIcon.CustomLyrics,
        ) { onOpen(EmbeddedSettingsPage.CUSTOM_LYRICS) }
        EmbeddedSettingLink(
            localizedText(ModuleText.CATEGORY_LYRICS_EFFECTS),
            lyricsEffectsSummary,
            EmbeddedSvgIcon.LyricEffects,
        ) { onOpen(EmbeddedSettingsPage.LYRICS_EFFECTS) }
        EmbeddedSettingLink(
            localizedText(ModuleText.CATEGORY_INTERFACE),
            localizedText(ModuleText.SUMMARY_INTERFACE, state(settings.dualPaneEnabled), state(settings.phoneLiquidGlassEnabled)),
            EmbeddedSvgIcon.TabletDualPane,
        ) { onOpen(EmbeddedSettingsPage.INTERFACE) }
        EmbeddedSettingLink(
            localizedText(ModuleText.CATEGORY_TITLE_REGION),
            localizedText(ModuleText.SUMMARY_TITLE_REGION, state(settings.titleCorrectionEnabled),
                localizedText(settings.titleCorrectionMode.displayText)),
            EmbeddedSvgIcon.TitleMode,
        ) { onOpen(EmbeddedSettingsPage.TITLE_REGION) }
    }
    EmbeddedSettingsGroup {
        EmbeddedSettingLink(
            localizedText(ModuleText.ADVANCED_SETTINGS),
            if (nativeBridge.supportsStartupPagePrewarm(activity)) {
                localizedText(ModuleText.SUMMARY_ADVANCED, dpi, state(settings.startupPagePrewarmEnabled))
            } else "DPI · $dpi",
            EmbeddedSvgIcon.Settings,
        ) { onOpen(EmbeddedSettingsPage.ADVANCED) }
        EmbeddedSettingLink(
            localizedText(ModuleText.PLUGINS),
            localizedText(if (plugins == null) ModuleText.PLUGIN_RUNTIME_UNAVAILABLE else ModuleText.SUMMARY_PLUGINS),
            EmbeddedSvgIcon.Plugins,
        ) { onOpen(EmbeddedSettingsPage.PLUGINS) }
    }
}

@Composable
private fun EmbeddedSettingsHost.EmbeddedSettingsCategory(
    activity: Activity,
    page: EmbeddedSettingsPage,
    settings: ModuleSettings,
    revision: Int,
    onEdit: ((ModuleSettings) -> ModuleSettings) -> Unit,
    onOpenAnimationSettings: () -> Unit,
) {
    when (page) {
        EmbeddedSettingsPage.LYRICS_EFFECTS -> {
            val usesLegacyLyrics = nativeBridge.usesLegacyLyrics(activity)
            if (!usesLegacyLyrics && !nativeBridge.supportsLyricsComponent(activity)) {
                EmbeddedSettingsNotice(localizedText(ModuleText.LYRICS_COMPONENT_UNAVAILABLE))
                return
            }
            EmbeddedSettingsGroup {
                val blurSummary = if (usesLegacyLyrics) ModuleText.NATIVE_LYRIC_BLUR_SUMMARY else ModuleText.BIDIRECTIONAL_LYRIC_BLUR_SUMMARY
                Setting(ModuleText.BIDIRECTIONAL_LYRIC_BLUR, blurSummary,
                    settings.futureBlurEnabled, EmbeddedSvgIcon.LyricsBlur) { value -> onEdit { it.copy(futureBlurEnabled = value) } }
                if (usesLegacyLyrics) {
                    Setting(ModuleText.CJK_KARAOKE_ANIMATION, ModuleText.CJK_KARAOKE_ANIMATION_SUMMARY,
                        settings.cjkKaraokeAnimationEnabled, EmbeddedSvgIcon.Karaoke) { value ->
                        onEdit { it.copy(cjkKaraokeAnimationEnabled = value) }
                    }
                    Setting(ModuleText.LYRIC_EFFECTS_OPTIMIZATION, ModuleText.LYRIC_EFFECTS_OPTIMIZATION_SUMMARY,
                        settings.lyricEffectsOptimizationEnabled, EmbeddedSvgIcon.LyricEffects) { value ->
                        onEdit { it.copy(lyricEffectsOptimizationEnabled = value) }
                    }
                } else {
                    Setting(ModuleText.LYRICS_LIGHTWEIGHT_MODE, ModuleText.LYRICS_LIGHTWEIGHT_MODE_SUMMARY,
                        settings.lyricsLightweightMode, EmbeddedSvgIcon.LyricEffects) { value ->
                        onEdit { it.copy(lyricsLightweightMode = value) }
                    }
                }
                EmbeddedSettingRange(
                    title = localizedText(ModuleText.LYRIC_BLUR_OFFSET),
                    value = settings.lyricBlurRadiusOffsetPx,
                    range = ModuleSettings.MIN_LYRIC_BLUR_RADIUS_OFFSET_PX..ModuleSettings.MAX_LYRIC_BLUR_RADIUS_OFFSET_PX,
                    unit = " px",
                ) { value -> onEdit { it.copy(lyricBlurRadiusOffsetPx = value) } }
            }
            if (!usesLegacyLyrics) {
                EmbeddedLyricsTypographySettings(settings.lyricsTypography) { change ->
                    onEdit { it.copy(lyricsTypography = change(it.lyricsTypography)) }
                }
            }
            val font = remember(revision) { runCatching { controller.currentSettings().fontManifest }.getOrDefault(settings.fontManifest) }
            EmbeddedSettingsSection(
                localizedText(ModuleText.LYRICS_FONT),
                localizedText(if (font.enabled) ModuleText.LYRICS_FONT_ENABLED_SUMMARY else ModuleText.LYRICS_FONT_IMPORT_SUMMARY),
            )
            EmbeddedSettingsGroup {
                EmbeddedSettingLink(localizedText(ModuleText.CHOOSE_FONT),
                    if (font.enabled) font.displayName else localizedText(ModuleText.ORIGINAL_FONT), EmbeddedSvgIcon.Document) {
                    launchSafPicker(activity, EmbeddedSafOperation.Font, "*/*", EMBEDDED_FONT_MIME_TYPES)
                }
                EmbeddedSettingLink(localizedText(ModuleText.RESTORE_FONT), icon = EmbeddedSvgIcon.RestoreDefault,
                    enabled = font.enabled) {
                    runAsync(activity, controller::clearFont)
                }
            }
        }
        EmbeddedSettingsPage.INTERFACE -> {
            EmbeddedSettingsGroup {
                Setting(ModuleText.TABLET_DUAL_PANE, ModuleText.TABLET_DUAL_PANE_SUMMARY,
                    settings.dualPaneEnabled, EmbeddedSvgIcon.TabletDualPane) { value -> onEdit { it.copy(dualPaneEnabled = value) } }
                if (settings.dualPaneEnabled) Setting(
                    ModuleText.TABLET_DUAL_PANE_HIDE_STATUS_BAR, ModuleText.SHORT_DUAL_PANE_STATUS_SUMMARY,
                    settings.dualPaneHideStatusBarEnabled, EmbeddedSvgIcon.HideStatusBar,
                ) { value -> onEdit { it.copy(dualPaneHideStatusBarEnabled = value) } }
                Setting(ModuleText.LIQUID_GLASS_NAVIGATION, ModuleText.SHORT_GLASS_SUMMARY,
                    settings.phoneLiquidGlassEnabled, EmbeddedSvgIcon.Glass) { value -> onEdit { it.copy(phoneLiquidGlassEnabled = value) } }
                if (!settings.phoneLiquidGlassEnabled) {
                    Setting(ModuleText.TABLET_BOTTOM_BAR_FIX, ModuleText.TABLET_BOTTOM_BAR_FIX_SUMMARY,
                        settings.navigationCompensationEnabled, EmbeddedSvgIcon.NavigationFix) {
                        value -> onEdit { it.copy(navigationCompensationEnabled = value) }
                    }
                } else if (nativeBridge.supportsGlassScrollCollapse(activity)) {
                    Setting(ModuleText.BOTTOM_BAR_COLLAPSE, ModuleText.BOTTOM_BAR_COLLAPSE_SUMMARY,
                        settings.phoneLiquidGlassCollapseEnabled, EmbeddedSvgIcon.BarCollapse) {
                        value -> onEdit { it.copy(phoneLiquidGlassCollapseEnabled = value) }
                    }
                    if (settings.phoneLiquidGlassCollapseEnabled) EmbeddedSettingLink(
                        localizedText(ModuleText.BOTTOM_BAR_ANIMATION_SETTINGS),
                        localizedText(ModuleText.BOTTOM_BAR_ANIMATION_SETTINGS_SUMMARY),
                        EmbeddedSvgIcon.BarAnimation,
                        onClick = onOpenAnimationSettings,
                    )
                }
            }
            if (settings.phoneLiquidGlassEnabled) EmbeddedSettingsGroup {
                Setting(ModuleText.GLASS_ADAPTIVE_FOREGROUND, ModuleText.GLASS_ADAPTIVE_FOREGROUND_SUMMARY,
                    settings.glassAdaptiveForegroundEnabled, EmbeddedSvgIcon.Glass) { value ->
                    onEdit { it.copy(glassAdaptiveForegroundEnabled = value) }
                }
                EmbeddedSettingRange(
                    title = localizedText(ModuleText.BOTTOM_BAR_HEIGHT),
                    value = settings.phoneLiquidGlassBottomGapDp,
                    range = ModuleSettings.MIN_PHONE_LIQUID_GLASS_BOTTOM_GAP_DP..ModuleSettings.MAX_PHONE_LIQUID_GLASS_BOTTOM_GAP_DP,
                    unit = " dp",
                    summary = localizedText(ModuleText.BOTTOM_BAR_HEIGHT_SUMMARY),
                    defaultValue = GlassPolicy.BOTTOM_DP,
                ) { value -> onEdit { it.copy(phoneLiquidGlassBottomGapDp = value) } }
                EmbeddedSettingRange(
                    title = localizedText(ModuleText.BOTTOM_BAR_BLUR),
                    value = settings.phoneLiquidGlassPanelBlurDp,
                    range = ModuleSettings.MIN_PHONE_LIQUID_GLASS_PANEL_BLUR_DP..ModuleSettings.MAX_PHONE_LIQUID_GLASS_PANEL_BLUR_DP,
                    unit = " dp",
                    summary = localizedText(ModuleText.BOTTOM_BAR_BLUR_SUMMARY),
                    defaultValue = GlassPolicy.PANEL_BLUR_DP.toInt(),
                ) { value -> onEdit { it.copy(phoneLiquidGlassPanelBlurDp = value) } }
            }
        }
        EmbeddedSettingsPage.TITLE_REGION -> EmbeddedSettingsGroup {
            Setting(ModuleText.TITLE_CORRECTION, ModuleText.TITLE_CORRECTION_SUMMARY,
                settings.titleCorrectionEnabled, EmbeddedSvgIcon.TitleCorrection) { value -> onEdit { it.copy(titleCorrectionEnabled = value) } }
            val modes = TitleCorrectionMode.entries
            OverlayDropdownPreference(
                items = modes.map { localizedText(it.displayText) },
                selectedIndex = modes.indexOf(settings.titleCorrectionMode),
                title = localizedText(ModuleText.TITLE_CORRECTION_MODE),
                summary = localizedText(ModuleText.VALUE_RESTART_REQUIRED, localizedText(settings.titleCorrectionMode.displayText)),
                startAction = { EmbeddedSettingsIcon(EmbeddedSvgIcon.TitleMode, modifier = Modifier.size(22.dp)) },
                insideMargin = EmbeddedPreferencePadding,
                showValue = false,
                onSelectedIndexChange = { index -> onEdit { it.copy(titleCorrectionMode = modes[index]) } },
            )
        }
        EmbeddedSettingsPage.ADVANCED -> EmbeddedSettingsGroup {
            if (nativeBridge.supportsStartupPagePrewarm(activity)) Setting(
                ModuleText.STARTUP_PAGE_PREWARM, ModuleText.STARTUP_PAGE_PREWARM_SUMMARY,
                settings.startupPagePrewarmEnabled, EmbeddedSvgIcon.StartupPrewarm,
            ) { value -> onEdit { it.copy(startupPagePrewarmEnabled = value) } }
            Setting(ModuleText.CELLULAR_SETTINGS, ModuleText.CELLULAR_SETTINGS_SUMMARY,
                settings.forceCellularDataEntryEnabled, EmbeddedSvgIcon.Cellular) { value -> onEdit { it.copy(forceCellularDataEntryEnabled = value) } }
            val dpi = settings.appleMusicDpiOverrideDpi
            EmbeddedSettingLink(
                localizedText(ModuleText.MUSIC_DPI),
                if (dpi == ModuleSettings.FOLLOW_SYSTEM_APPLE_MUSIC_DPI) {
                    localizedText(ModuleText.MUSIC_DPI_DEFAULT_SUMMARY).substringBefore(" ·")
                } else localizedText(ModuleText.MUSIC_DPI_VALUE_SUMMARY, dpi).substringBefore(" ·"),
                EmbeddedSvgIcon.DisplayDpi,
            ) {
                showEmbeddedDpiDialog(activity, dpi) { value -> onEdit { it.copy(appleMusicDpiOverrideDpi = value) } }
            }
        }
        else -> Unit
    }
}

@Composable
private fun EmbeddedSettingsHost.Setting(
    title: ModuleText,
    summary: ModuleText,
    checked: Boolean,
    icon: EmbeddedSvgIcon,
    onCheckedChange: (Boolean) -> Unit,
) = EmbeddedSettingSwitch(localizedText(title), localizedText(summary), checked, icon = icon, onCheckedChange = onCheckedChange)

private fun EmbeddedSettingsHost.showEmbeddedDpiDialog(activity: Activity, current: Int, onSelected: (Int) -> Unit) {
    showEmbeddedMiuixDialog(activity, localizedText(ModuleText.MUSIC_DPI), maxWidth = 420.dp) { dismiss ->
        var input by remember { mutableStateOf(current.toString()) }
        var invalid by remember { mutableStateOf(false) }
        Text(localizedText(ModuleText.MUSIC_DPI_NOTICE), style = MiuixTheme.textStyles.body2)
        TextField(
            value = input,
            onValueChange = { input = it; invalid = false },
            modifier = Modifier.fillMaxWidth(),
            label = localizedText(ModuleText.MUSIC_DPI_INPUT_HINT),
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        )
        if (invalid) Text(localizedText(ModuleText.MUSIC_DPI_INVALID), color = MiuixTheme.colorScheme.error)
        EmbeddedDialogActions(localizedText(ModuleText.CANCEL), dismiss, localizedText(ModuleText.SAVE)) {
            val parsed = input.trim().toIntOrNull()
            if (parsed == null || !ModuleSettings.isValidAppleMusicDpi(parsed)) {
                invalid = true
            } else {
                onSelected(parsed)
                dismiss()
            }
        }
    }
}

@Composable
private fun EmbeddedSettingsHost.EmbeddedLyricsTypographySettings(
    typography: LyricsTypographyOverrides,
    onChanged: ((LyricsTypographyOverrides) -> LyricsTypographyOverrides) -> Unit,
) {
    val defaultLabel = localizedText(ModuleText.LYRICS_TYPOGRAPHY_DEFAULT)

    @Composable
    fun TextSize(title: ModuleText, value: Int, update: LyricsTypographyOverrides.(Int) -> LyricsTypographyOverrides) {
        EmbeddedSettingRange(
            title = localizedText(title),
            value = value,
            range = LyricsTypographyOverrides.TEXT_SIZE_RANGE,
            unit = " sp",
            defaultValue = 0,
            defaultValueLabel = defaultLabel,
        ) { size -> onChanged { it.update(size) } }
    }

    EmbeddedSettingsSection(localizedText(ModuleText.LYRICS_TYPOGRAPHY), localizedText(ModuleText.LYRICS_TYPOGRAPHY_SUMMARY))
    EmbeddedSettingsGroup {
        TextSize(ModuleText.LYRICS_MAIN_SIZE, typography.mainSizeSp) { copy(mainSizeSp = it) }
        TextSize(ModuleText.LYRICS_BACKGROUND_SIZE, typography.backgroundSizeSp) { copy(backgroundSizeSp = it) }
        TextSize(ModuleText.LYRICS_TRANSLATION_SIZE, typography.translationSizeSp) { copy(translationSizeSp = it) }
        TextSize(ModuleText.LYRICS_PRONUNCIATION_SIZE, typography.pronunciationSizeSp) { copy(pronunciationSizeSp = it) }
        TextSize(ModuleText.LYRICS_BACKGROUND_TRANSLATION_SIZE, typography.backgroundTranslationSizeSp) {
            copy(backgroundTranslationSizeSp = it)
        }
        TextSize(ModuleText.LYRICS_BACKGROUND_PRONUNCIATION_SIZE, typography.backgroundPronunciationSizeSp) {
            copy(backgroundPronunciationSizeSp = it)
        }
        EmbeddedSettingRange(
            title = localizedText(ModuleText.LYRICS_LINE_SPACING),
            value = typography.lineSpacingDp,
            range = LyricsTypographyOverrides.LINE_SPACING_RANGE,
            unit = " dp",
            defaultValue = LyricsTypographyOverrides.DEFAULT_LINE_SPACING,
            defaultValueLabel = defaultLabel,
        ) { spacing -> onChanged { it.copy(lineSpacingDp = spacing) } }
        EmbeddedSettingRange(
            title = localizedText(ModuleText.LYRICS_FONT_WEIGHT),
            value = typography.fontWeight,
            range = LyricsTypographyOverrides.FONT_WEIGHT_RANGE,
            unit = "",
            defaultValue = 0,
            defaultValueLabel = defaultLabel,
            steps = 9,
        ) { weight -> onChanged { it.copy(fontWeight = weight) } }
    }
}

private fun EmbeddedSettingsHost.showEmbeddedPageDetails(
    activity: Activity,
    page: EmbeddedSettingsPage,
    settings: ModuleSettings,
) {
    val entries = when (page) {
        EmbeddedSettingsPage.MAIN -> emptyList()
        EmbeddedSettingsPage.CUSTOM_LYRICS -> listOf(
            ModuleText.CUSTOM_LYRICS_REPLACEMENT to ModuleText.CUSTOM_LYRICS_REPLACEMENT_SUMMARY,
            ModuleText.AUTO_LYRICS to ModuleText.AUTO_LYRICS_SUMMARY,
            ModuleText.LLM_LYRICS_FALLBACK to ModuleText.SHORT_LLM_LYRICS_SUMMARY,
        )
        EmbeddedSettingsPage.AUTOMATIC_LYRICS -> listOf(
            ModuleText.AUTO_LYRICS_ENABLED to ModuleText.AUTO_LYRICS_SUMMARY,
            ModuleText.AUTO_LYRICS_SOURCE_ORDER to ModuleText.AUTO_LYRICS_SOURCE_ORDER_ALL,
        )
        EmbeddedSettingsPage.CACHED_LYRICS -> listOf(
            ModuleText.LYRICS_CACHE_MANAGEMENT to ModuleText.LYRICS_CACHE_MANAGEMENT_SUMMARY,
            ModuleText.LYRICS_CACHE_SEARCH to ModuleText.LYRICS_CACHE_SEARCH_SUMMARY,
            ModuleText.LYRICS_CACHE_DELETE_ALL to ModuleText.LYRICS_CACHE_DELETE_ALL_SUMMARY,
        )
        EmbeddedSettingsPage.LYRICS_EFFECTS -> when {
            nativeBridge.usesLegacyLyrics(activity) -> listOf(
                ModuleText.BIDIRECTIONAL_LYRIC_BLUR to ModuleText.NATIVE_LYRIC_BLUR_SUMMARY,
                ModuleText.CJK_KARAOKE_ANIMATION to ModuleText.CJK_KARAOKE_ANIMATION_SUMMARY,
                ModuleText.LYRIC_EFFECTS_OPTIMIZATION to ModuleText.LYRIC_EFFECTS_OPTIMIZATION_SUMMARY,
                ModuleText.LYRICS_FONT to ModuleText.LYRICS_FONT_IMPORT_SUMMARY,
            )
            nativeBridge.supportsLyricsComponent(activity) -> listOf(
                ModuleText.BIDIRECTIONAL_LYRIC_BLUR to ModuleText.BIDIRECTIONAL_LYRIC_BLUR_SUMMARY,
                ModuleText.LYRICS_LIGHTWEIGHT_MODE to ModuleText.LYRICS_LIGHTWEIGHT_MODE_SUMMARY,
                ModuleText.LYRICS_TYPOGRAPHY to ModuleText.LYRICS_TYPOGRAPHY_SUMMARY,
                ModuleText.LYRICS_FONT to ModuleText.LYRICS_FONT_IMPORT_SUMMARY,
            )
            else -> emptyList()
        }
        EmbeddedSettingsPage.INTERFACE -> listOf(
            ModuleText.TABLET_DUAL_PANE to ModuleText.TABLET_DUAL_PANE_SUMMARY,
            ModuleText.TABLET_DUAL_PANE_HIDE_STATUS_BAR to ModuleText.TABLET_DUAL_PANE_HIDE_STATUS_BAR_SUMMARY,
            ModuleText.LIQUID_GLASS_NAVIGATION to ModuleText.LIQUID_GLASS_NAVIGATION_SUMMARY,
            ModuleText.TABLET_BOTTOM_BAR_FIX to ModuleText.TABLET_BOTTOM_BAR_FIX_SUMMARY,
            ModuleText.BOTTOM_BAR_COLLAPSE to ModuleText.BOTTOM_BAR_COLLAPSE_SUMMARY,
            ModuleText.BOTTOM_BAR_ANIMATION_SETTINGS to ModuleText.BOTTOM_BAR_ANIMATION_SETTINGS_SUMMARY,
        )
        EmbeddedSettingsPage.TITLE_REGION -> listOf(ModuleText.TITLE_CORRECTION to ModuleText.TITLE_CORRECTION_SUMMARY)
        EmbeddedSettingsPage.ADVANCED -> listOf(
            ModuleText.STARTUP_PAGE_PREWARM to ModuleText.STARTUP_PAGE_PREWARM_SUMMARY,
            ModuleText.CELLULAR_SETTINGS to ModuleText.CELLULAR_SETTINGS_SUMMARY,
            ModuleText.MUSIC_DPI to ModuleText.MUSIC_DPI_NOTICE,
        )
        EmbeddedSettingsPage.PLUGINS -> listOf(ModuleText.PLUGINS to ModuleText.PLUGIN_RESTART_NOTICE)
        EmbeddedSettingsPage.LLM_LYRICS -> listOf(
            ModuleText.LLM_LYRICS_ENABLED to ModuleText.LLM_LYRICS_ENABLED_SUMMARY,
            ModuleText.LLM_LYRICS_TRANSLITERATION_ENABLED to
                ModuleText.LLM_LYRICS_TRANSLITERATION_ENABLED_SUMMARY,
            ModuleText.LLM_LYRICS_BASE_URL to ModuleText.LLM_LYRICS_BASE_URL_SUMMARY,
            ModuleText.LLM_LYRICS_API_KEY to ModuleText.LLM_LYRICS_API_KEY_SUMMARY,
            ModuleText.LLM_LYRICS_MODEL to ModuleText.LLM_LYRICS_MODEL_SUMMARY,
            ModuleText.LLM_LYRICS_THINKING_FORMAT to ModuleText.LLM_LYRICS_THINKING_FORMAT_SUMMARY,
            ModuleText.LLM_LYRICS_THINKING to ModuleText.LLM_LYRICS_THINKING_SUMMARY,
            ModuleText.LLM_LYRICS_THINKING_EFFORT to ModuleText.LLM_LYRICS_THINKING_EFFORT_SUMMARY,
        )
        EmbeddedSettingsPage.BOTTOM_BAR_ANIMATION -> listOf(
            ModuleText.BOTTOM_BAR_COLLAPSE_REBOUND to ModuleText.BOTTOM_BAR_COLLAPSE_REBOUND_SUMMARY,
            ModuleText.BOTTOM_BAR_MINI_REBOUND to ModuleText.BOTTOM_BAR_MINI_REBOUND_SUMMARY,
            ModuleText.BOTTOM_BAR_MINI_SINK_BOUNCE to ModuleText.BOTTOM_BAR_MINI_SINK_BOUNCE_SUMMARY,
            ModuleText.BOTTOM_BAR_EXPAND_REBOUND to ModuleText.BOTTOM_BAR_EXPAND_REBOUND_SUMMARY,
        )
    }
    val heading = if (page == EmbeddedSettingsPage.MAIN) ModuleText.SETTINGS_HELP else ModuleText.SETTINGS_DETAILS
    showEmbeddedMiuixDialog(
        activity = activity,
        title = localizedText(heading),
        footer = { dismiss ->
            Column(Modifier.fillMaxWidth().padding(top = 16.dp)) {
                EmbeddedDialogActions(localizedText(ModuleText.GOT_IT), dismiss)
            }
        },
    ) {
        if (page == EmbeddedSettingsPage.MAIN) {
            listOf(ModuleText.PRIVATE_STORAGE_NOTICE, ModuleText.RESTART_NOTICE,
                ModuleText.LSPOSED_HELP_SCOPE, ModuleText.LSPOSED_HELP_RESTART).forEach {
                Text(
                    text = localizedText(it),
                    modifier = Modifier.fillMaxWidth(),
                    style = MiuixTheme.textStyles.body1,
                    color = MiuixTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Start,
                )
            }
        } else {
            // SmallTitle is a page-group label with its own margins and subdued colours.
            // Reading content uses the dialog's single inset and normal foreground instead.
            entries.forEach { (title, summary) ->
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = localizedText(title),
                        modifier = Modifier.fillMaxWidth(),
                        style = MiuixTheme.textStyles.body1.copy(fontWeight = FontWeight.SemiBold),
                        color = MiuixTheme.colorScheme.onSurface,
                        textAlign = TextAlign.Start,
                    )
                    Text(
                        text = localizedText(summary),
                        modifier = Modifier.fillMaxWidth(),
                        style = MiuixTheme.textStyles.body1,
                        color = MiuixTheme.colorScheme.onSurface,
                        textAlign = TextAlign.Start,
                    )
                }
            }
            HorizontalDivider(Modifier.fillMaxWidth().padding(vertical = 4.dp))
            Text(
                text = localizedText(ModuleText.RESTART_NOTICE),
                modifier = Modifier.fillMaxWidth(),
                style = MiuixTheme.textStyles.body1,
                color = MiuixTheme.colorScheme.onSurface,
                textAlign = TextAlign.Start,
            )
        }
    }
}
