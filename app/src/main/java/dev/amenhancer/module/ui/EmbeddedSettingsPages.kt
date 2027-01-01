package dev.amenhancer.module.ui

import android.app.Activity
import android.app.Dialog
import android.view.ViewTreeObserver
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import androidx.compose.ui.viewinterop.AndroidView
import dev.amenhancer.glass.GlassPolicy
import dev.amenhancer.module.config.TitleCorrectionMode
import dev.amenhancer.module.ModuleConstants
import dev.amenhancer.module.i18n.ModuleText
import dev.amenhancer.plugin.runtime.PluginRunState
import dev.amenhancer.module.model.AutoMixAlgorithm
import dev.amenhancer.module.model.EnhancementDefaults
import dev.amenhancer.module.model.GlassMaterialStyle
import dev.amenhancer.module.model.ModuleSettings
import dev.amenhancer.player.supportsLyricHdr
import java.lang.ref.WeakReference
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.glass.GlassDropdownPreference
import top.yukonga.miuix.kmp.glass.GlassNavigationBar
import top.yukonga.miuix.kmp.glass.GlassNavigationItem
import top.yukonga.miuix.kmp.glass.GlassNavigationRail
import top.yukonga.miuix.kmp.glass.GlassNavigationRailDefaults
import top.yukonga.miuix.kmp.glass.GlassNavigationRailState
import top.yukonga.miuix.kmp.glass.GlassTextField
import top.yukonga.miuix.kmp.glass.GlassTopAppBar
import top.yukonga.miuix.kmp.glass.GlassTopAppBarDefaults
import top.yukonga.miuix.kmp.glass.rememberGlassNavigationRailState
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.AddCircle
import top.yukonga.miuix.kmp.icon.symbol.Back
import top.yukonga.miuix.kmp.icon.symbol.Close
import top.yukonga.miuix.kmp.icon.symbol.Document
import top.yukonga.miuix.kmp.icon.symbol.EditSubtitle
import top.yukonga.miuix.kmp.icon.symbol.Info
import top.yukonga.miuix.kmp.icon.symbol.Layers
import top.yukonga.miuix.kmp.icon.symbol.Settings
import top.yukonga.miuix.kmp.icon.symbol.Sidebar
import top.yukonga.miuix.kmp.icon.symbol.SoundWave
import top.yukonga.miuix.kmp.icon.symbol.Translate
import top.yukonga.miuix.kmp.nav.core.NavDisplay
import top.yukonga.miuix.kmp.nav.core.navBackStackOf
import top.yukonga.miuix.kmp.nav.transition.NavSwipeDirection
import top.yukonga.miuix.kmp.nav.transition.NavTransitionCorners
import top.yukonga.miuix.kmp.nav.transition.NavTransitions
import top.yukonga.miuix.kmp.nav.transition.navTransitionSource
import top.yukonga.miuix.kmp.symbol.SymbolWeights
import top.yukonga.miuix.kmp.symbol.VariableSymbol
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal fun EmbeddedSettingsHost.showSettingsDialog(
    activity: Activity,
    initialPage: EmbeddedSettingsPage? = null,
    onClosed: (() -> Unit)? = null,
) {
    if (!registered || dialogReference?.get()?.isShowing == true || activity.isFinishing || activity.isDestroyed) return
    val initial = runCatching { controller.currentSettings() }.getOrElse {
        Toast.makeText(activity, localizedText(ModuleText.SETTINGS_READ_FAILED), Toast.LENGTH_SHORT).show()
        return
    }
    val draft = EmbeddedSettingsDraft(initial, controller::saveOrdinarySettings)
    var settings by mutableStateOf(initial)
    var revision by mutableIntStateOf(0)
    val backStack = navBackStackOf().apply { if (initialPage != null) add(initialPage) }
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

    fun openPluginSettings(id: String, title: String) {
        val source = backStack.lastOrNull()
        if (source != EmbeddedSettingsPage.PLUGINS && source != EmbeddedSettingsPage.ADVANCED) return
        fun canOpenPluginSettings() = backStack.lastOrNull() == source && auxiliaryDialogs.isEmpty() &&
            activeSettingsDialog(activity) != null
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

    var phoneTab by mutableIntStateOf(0)

    fun adaptNavigationToWidth(wide: Boolean) {
        // A page launched from the player returns directly to the menu, even after a resize.
        if (initialPage != null && backStack.firstOrNull() == initialPage) return
        val pages = backStack.filterNot { it == EmbeddedSettingsPage.MAIN }
        val target = if (wide) {
            pages.ifEmpty {
                listOf(if (phoneTab == 1) EmbeddedSettingsPage.ABOUT else EmbeddedSettingsPage.CUSTOM_LYRICS)
            }
        } else if (pages == listOf(EmbeddedSettingsPage.ABOUT)) {
            phoneTab = 1
            listOf(EmbeddedSettingsPage.MAIN)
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
                onClosed?.invoke()
            }
            (backStack.lastOrNull() as? EmbeddedPluginSettingsPage)?.close()
        }) { dismiss ->
            val goBack = { back(dismiss) }
            val swipeDirection = if (LocalLayoutDirection.current == LayoutDirection.Rtl) {
                NavSwipeDirection.RightToLeft
            } else {
                NavSwipeDirection.LeftToRight
            }
            val surface = MiuixTheme.colorScheme.surface
            val windowBackdrop = LocalEmbeddedWindowBackdrop.current
            BoxWithConstraints(
                Modifier.fillMaxSize()
                    .then(windowBackdrop?.let { Modifier.layerBackdrop(it) } ?: Modifier)
                    .background(surface)
                    .windowInsetsPadding(
                        WindowInsets.systemBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Horizontal),
                    ),
            ) {
                val wide = maxWidth >= EMBEDDED_SETTINGS_RAIL_MIN_WIDTH_DP.dp
                // Seed before rendering from the measured window, including an initial split screen.
                val navigationStack = remember {
                    backStack.apply {
                        if (isEmpty()) add(if (wide) EmbeddedSettingsPage.CUSTOM_LYRICS else EmbeddedSettingsPage.MAIN)
                    }
                }
                val railLabels = if (wide) EmbeddedSettingsNavigationPages.map { localizedText(it.title) } else emptyList()
                val compactRailLabels = if (wide) {
                    EmbeddedSettingsNavigationPages.map { localizedText(it.compactTitle) }
                } else emptyList()
                val railLabelStyle = MiuixTheme.textStyles.body1
                val canCollapse = if (wide && maxWidth >= 960.dp) {
                    val density = LocalDensity.current
                    val textMeasurer = rememberTextMeasurer()
                    val labelWidth = remember(compactRailLabels, railLabelStyle, density, textMeasurer) {
                        val pixels = compactRailLabels.sumOf {
                            textMeasurer.measure(it, railLabelStyle).size.width
                        }
                        with(density) { pixels.toDp() }
                    }
                    // Allow for the toggle, capsule padding and the selection area around every label.
                    labelWidth + 56.dp + 36.dp * compactRailLabels.size + EmbeddedRailSideClearance * 2 <= maxWidth
                } else false
                val railState = if (wide) {
                    key(canCollapse) { rememberGlassNavigationRailState(initialExpanded = true) }
                } else null
                val navigationBackdrop = rememberEmbeddedBackdrop()
                val expandedWidth = if (maxWidth < 960.dp) 220.dp else GlassNavigationRailDefaults.ExpandedWidth
                // Only the home rows bind sources. Entries without one use Miuix's slide transition.
                val expansion = if (wide) null else remember(surface) {
                    NavTransitions.expansion(containerColor = surface)
                }
                val focusManager = LocalFocusManager.current
                val keyboardController = LocalSoftwareKeyboardController.current
                val pagerScope = rememberCoroutineScope()
                val phonePagerState = rememberPagerState(initialPage = phoneTab) { 2 }
                val parent = navigationStack.lastOrNull { it is EmbeddedSettingsPage } as? EmbeddedSettingsPage
                val selectedCategory = parent?.navigationCategory ?: EmbeddedSettingsPage.CUSTOM_LYRICS
                LaunchedEffect(wide) {
                    adaptNavigationToWidth(wide)
                    if (!wide && phonePagerState.currentPage != phoneTab) {
                        phonePagerState.scrollToPage(phoneTab)
                    }
                }
                // The navigation container records the full pane. Only the page foreground yields to the panel.
                Box(
                    Modifier.fillMaxSize()
                        .then(navigationBackdrop?.let { Modifier.layerBackdrop(it).background(surface) } ?: Modifier),
                ) {
                    NavDisplay(
                        backStack = navigationStack,
                        modifier = Modifier.fillMaxSize().then(
                            if (railState == null) Modifier else Modifier.layout { measurable, constraints ->
                                val inset = ((GlassNavigationRailDefaults.Margin + expandedWidth).toPx() *
                                    railState.progress).roundToInt()
                                val placeable = measurable.measure(constraints.offset(horizontal = -inset))
                                layout(constraints.maxWidth, placeable.height) {
                                    placeable.placeRelative(inset, 0)
                                }
                            }.clipToBounds(),
                        ),
                        onBack = goBack,
                        transition = NavTransitions.MiuixDefault,
                    ) {
                        entry<EmbeddedSettingsPage>(
                            transition = expansion,
                            swipeDismiss = swipeDirection,
                        ) { page ->
                            val active = navigationStack.lastOrNull() == page
                            val current = settings
                            val refresh = revision
                            val scrollState = pageScrollStates.getOrPut(page) { ScrollState(0) }
                            if (page == EmbeddedSettingsPage.MAIN && !wide) {
                                val aboutScrollState = pageScrollStates.getOrPut(EmbeddedSettingsPage.ABOUT) { ScrollState(0) }
                                HorizontalPager(
                                    state = phonePagerState,
                                    modifier = Modifier.fillMaxSize(),
                                    userScrollEnabled = false,
                                    beyondViewportPageCount = 1,
                                ) { tabIndex ->
                                    if (tabIndex == 0) {
                                        EmbeddedSettingsScreen(activity, EmbeddedSettingsPage.MAIN, current, null, scrollState, goBack) {
                                            EmbeddedSettingsHome(activity, current, refresh, true, ::open)
                                        }
                                    } else {
                                        EmbeddedAboutPage(activity, null, aboutScrollState, goBack)
                                    }
                                }
                            } else if (page == EmbeddedSettingsPage.ABOUT) {
                                EmbeddedAboutPage(activity, railState, scrollState, goBack)
                            } else EmbeddedSettingsScreen(activity, page, current, railState, scrollState, goBack) {
                                when (page) {
                                    EmbeddedSettingsPage.MAIN ->
                                        EmbeddedSettingsHome(activity, current, refresh, !wide, ::open)
                                    EmbeddedSettingsPage.CUSTOM_LYRICS ->
                                        EmbeddedCustomLyricsPage(activity, current, refresh, ::update, ::open)
                                    EmbeddedSettingsPage.AUTOMATIC_LYRICS ->
                                        EmbeddedAutomaticLyricsPage(activity, current, ::applySavedChange)
                                    EmbeddedSettingsPage.LYRICS_OFFSET ->
                                        LyricsOffsetSettings(activity)
                                    EmbeddedSettingsPage.CACHED_LYRICS ->
                                        EmbeddedLyricsCachePage(activity, active = active)
                                    EmbeddedSettingsPage.LLM_LYRICS ->
                                        EmbeddedLlmLyricsPage(activity, current, ::update, active = active)
                                    EmbeddedSettingsPage.PLUGINS ->
                                        EmbeddedPluginManagementPage(activity, refresh, active, ::openPluginSettings)
                                    EmbeddedSettingsPage.BOTTOM_BAR_ANIMATION ->
                                        EmbeddedAnimationSettingsPage(current, activity) { edit -> update(edit(draft.settings)) }
                                    else -> EmbeddedSettingsCategory(
                                        activity, page, current, refresh,
                                        onEdit = { edit -> update(edit(draft.settings)) },
                                        onOpenPlugin = { id, title ->
                                            if (plugins?.state(id) == PluginRunState.ACTIVE) openPluginSettings(id, title)
                                            else open(EmbeddedSettingsPage.PLUGINS)
                                        },
                                        onOpen = ::open,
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
                                        val fraction = page.reportedScrollFraction
                                        val offset = limit * fraction
                                        if (state.heightOffset != offset) state.heightOffset = offset
                                        state.contentOffset = if (fraction > 0f) minOf(offset, -2f) else 0f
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
                                railState = railState,
                                navigation = {
                                    EmbeddedSettingsIconAction(MiuixIcons.Symbol.Back, localizedText(ModuleText.BACK), onClick = goBack)
                                },
                                scrollBehavior = scrollBehavior,
                                largeTitle = page.largeTitle ?: page.title,
                            ) { padding ->
                                // The plugin owns scrolling; non-cooperating Views keep a fixed title.
                                AndroidView(
                                    factory = { page.view },
                                    modifier = Modifier.fillMaxWidth()
                                        .padding(padding)
                                        .then(
                                            if (reportedScroll) Modifier
                                            else Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
                                        ),
                                )
                            }
                        }
                    }
                }
                if (railState != null) {
                    val collapsedLabels = !railState.expanded
                    val items = remember(railLabels, compactRailLabels, collapsedLabels) {
                        EmbeddedSettingsNavigationPages.mapIndexed { index, category ->
                            GlassNavigationItem(
                                icon = category.navigationIcon.toImageVector(weight = SymbolWeights.Regular),
                                label = if (collapsedLabels) compactRailLabels[index] else railLabels[index],
                                contentDescription = railLabels[index],
                            )
                        }
                    }
                    GlassNavigationRail(
                        items = items,
                        selectedIndex = EmbeddedSettingsNavigationPages.indexOf(selectedCategory),
                        onSelect = { index ->
                            if (auxiliaryDialogs.isEmpty()) {
                                focusManager.clearFocus()
                                keyboardController?.hide()
                                selectCategory(EmbeddedSettingsNavigationPages[index])
                            }
                        },
                        backdrop = navigationBackdrop,
                        modifier = Modifier.imePadding(),
                        state = railState,
                        expandedWidth = expandedWidth,
                        showToggle = canCollapse,
                        labelStyle = railLabelStyle,
                        expandContentDescription = localizedText(ModuleText.EXPAND_SETTINGS_NAVIGATION),
                        collapseContentDescription = localizedText(ModuleText.COLLAPSE_SETTINGS_NAVIGATION),
                    )
                } else {
                    val settingsTabLabel = localizedText(ModuleText.TAB_SETTINGS)
                    val aboutTabLabel = localizedText(ModuleText.ABOUT)
                    val phoneTabItems = remember(settingsTabLabel, aboutTabLabel) {
                        listOf(
                            GlassNavigationItem(
                                icon = MiuixIcons.Symbol.Settings.toImageVector(weight = SymbolWeights.Regular),
                                label = settingsTabLabel,
                                contentDescription = settingsTabLabel,
                            ),
                            GlassNavigationItem(
                                icon = MiuixIcons.Symbol.Info.toImageVector(weight = SymbolWeights.Regular),
                                label = aboutTabLabel,
                                contentDescription = aboutTabLabel,
                            ),
                        )
                    }
                    val isPhoneRoot = navigationStack.size == 1 && navigationStack[0] == EmbeddedSettingsPage.MAIN
                    GlassNavigationBar(
                        items = phoneTabItems,
                        selectedIndex = phonePagerState.targetPage,
                        onSelect = { index ->
                            if (auxiliaryDialogs.isEmpty()) {
                                focusManager.clearFocus()
                                keyboardController?.hide()
                                phoneTab = index
                                pagerScope.launch {
                                    phonePagerState.animateScrollToPage(
                                        page = index,
                                        animationSpec = spring(dampingRatio = 0.92f, stiffness = 420f),
                                    )
                                }
                            }
                        },
                        backdrop = navigationBackdrop,
                        visible = isPhoneRoot,
                        modifier = Modifier.align(Alignment.BottomCenter)
                            .imePadding()
                            .padding(horizontal = 24.dp)
                            .widthIn(min = 188.dp, max = 228.dp)
                            .fillMaxWidth(),
                    )
                }
            }
            EmbeddedSettingsOverlays()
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
    railState: GlassNavigationRailState?,
    scrollState: ScrollState,
    onBack: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val title = localizedText(page.title)
    val wide = railState != null
    val home = page == EmbeddedSettingsPage.MAIN
    val closeSettings = home || (wide && page in EmbeddedSettingsNavigationPages)
    val pageMargin = 12.dp
    val scrollBehavior = if (wide) MiuixScrollBehavior() else null
    val navigation: @Composable () -> Unit = {
        if (closeSettings) {
            EmbeddedSettingsIconAction(MiuixIcons.Symbol.Close, localizedText(ModuleText.CLOSE_SETTINGS), onClick = onBack)
        } else {
            EmbeddedSettingsIconAction(MiuixIcons.Symbol.Back, localizedText(ModuleText.BACK), onClick = onBack)
        }
    }
    val actions: @Composable RowScope.() -> Unit = {
        if (page == EmbeddedSettingsPage.PLUGINS) {
            EmbeddedSettingsIconAction(
                MiuixIcons.Symbol.AddCircle,
                localizedText(ModuleText.IMPORT_ZIP),
                enabled = plugins != null,
            ) {
                launchSafPicker(
                    activity, EmbeddedSafOperation.PluginZip, "*/*",
                    arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"),
                )
            }
        } else {
            EmbeddedSettingsIconAction(MiuixIcons.Symbol.Document, localizedText(ModuleText.SETTINGS_DETAILS_ACTION)) {
                showEmbeddedPageDetails(activity, page, settings)
            }
        }
    }

    EmbeddedSettingsScaffold(
        title = title,
        railState = railState,
        navigation = navigation,
        actions = actions,
        scrollBehavior = scrollBehavior,
        scrollState = scrollState,
        inlineLargeTitle = !wide,
    ) { padding ->
        Column(
            modifier = Modifier.fillMaxSize()
                .then(if (scrollBehavior != null) Modifier.nestedScroll(scrollBehavior.nestedScrollConnection) else Modifier)
                .verticalScroll(scrollState)
                // The top and bottom insets belong to the scroll content so the bars can sample it.
                .padding(
                    start = pageMargin,
                    top = (if (!wide) 4.dp else 12.dp) + padding.calculateTopPadding(),
                    end = pageMargin,
                    bottom = (if (home && !wide) 96.dp else 12.dp) + padding.calculateBottomPadding(),
                ),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (!wide) {
                Text(
                    text = title,
                    modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 4.dp),
                    style = MiuixTheme.textStyles.title1.copy(fontWeight = FontWeight.Bold),
                    color = MiuixTheme.colorScheme.onBackground,
                )
            }
            content()
        }
    }
}

@Composable
internal fun EmbeddedSettingsScaffold(
    title: String,
    railState: GlassNavigationRailState?,
    navigation: @Composable () -> Unit,
    actions: @Composable RowScope.() -> Unit = {},
    scrollBehavior: ScrollBehavior? = null,
    scrollState: ScrollState? = null,
    largeTitle: String = title,
    inlineLargeTitle: Boolean = false,
    inlineTitleThreshold: Dp = 44.dp,
    content: @Composable (PaddingValues) -> Unit,
) {
    val pageBackdrop = rememberEmbeddedBackdrop()
    val density = LocalDensity.current
    val inlineTitleThresholdPx = remember(density, inlineTitleThreshold) { with(density) { inlineTitleThreshold.toPx() } }
    val inlineTitleCollapsed by remember(inlineLargeTitle, scrollState, inlineTitleThresholdPx) {
        derivedStateOf { inlineLargeTitle && (scrollState?.value ?: 0) > inlineTitleThresholdPx }
    }
    val inlineSmallTitleAlpha by animateFloatAsState(
        targetValue = if (inlineTitleCollapsed) 1f else 0f,
        animationSpec = tween(160),
        label = "embeddedHomeSmallTitleAlpha",
    )
    val titleAlpha: () -> Float = {
        when {
            inlineLargeTitle -> inlineSmallTitleAlpha
            railState != null -> ((railState.progress - 0.9f) / 0.1f).coerceIn(0f, 1f)
            else -> 1f
        }
    }
    val barNavigation: @Composable () -> Unit = if (railState == null) navigation else {
        {
            // The leading control crosses the rail's path as the capsule moves to the start edge.
            val settled by remember(railState) {
                derivedStateOf { railState.progress == 0f || railState.progress == 1f }
            }
            Box(Modifier.size(GlassTopAppBarDefaults.ButtonSize)) {
                AnimatedVisibility(visible = settled, enter = fadeIn(tween(100)), exit = ExitTransition.None) {
                    navigation()
                }
            }
        }
    }
    val scrolled by remember(scrollState, scrollBehavior) {
        derivedStateOf {
            scrollState?.let { it.value > 0 }
                ?: scrollBehavior?.state?.let { it.contentOffset < -1f || it.overscrollOffset < -1f }
                ?: false
        }
    }
    val bandAlpha by animateFloatAsState(
        targetValue = if (scrolled) 1f else 0f,
        animationSpec = tween(180),
        label = "embeddedTopBarBandAlpha",
    )
    Scaffold(
        modifier = Modifier.fillMaxSize(),
        popupHost = {},
        topBar = {
            GlassTopAppBar(
                title = title,
                isContentScrolled = true,
                largeTitle = largeTitle,
                expandable = railState == null && !inlineLargeTitle,
                backdrop = pageBackdrop,
                progressiveBlur = pageBackdrop != null,
                scrollBehavior = if (inlineLargeTitle) null else scrollBehavior,
                titleAlpha = titleAlpha,
                backgroundAlpha = { bandAlpha },
                navigationIcon = barNavigation,
                actions = actions,
            )
        },
    ) { padding ->
        Box(
            Modifier.fillMaxSize()
                .then(pageBackdrop?.let { Modifier.layerBackdrop(it) } ?: Modifier)
                .background(MiuixTheme.colorScheme.surface)
                .consumeWindowInsets(padding)
                .imePadding(),
        ) {
            CompositionLocalProvider(LocalEmbeddedPageBackdrop provides pageBackdrop) {
                content(padding)
            }
        }
    }
}

private const val EMBEDDED_SETTINGS_RAIL_MIN_WIDTH_DP = 600
// Miuix reserves this on each side of the collapsed capsule for the top bar controls.
private val EmbeddedRailSideClearance = 81.dp

private val EmbeddedSettingsNavigationPages = listOf(
    EmbeddedSettingsPage.CUSTOM_LYRICS,
    EmbeddedSettingsPage.LYRICS_EFFECTS,
    EmbeddedSettingsPage.INTERFACE,
    EmbeddedSettingsPage.TITLE_REGION,
    EmbeddedSettingsPage.ADVANCED,
    EmbeddedSettingsPage.PLUGINS,
    EmbeddedSettingsPage.ABOUT,
)

private val EmbeddedSettingsPage.navigationCategory: EmbeddedSettingsPage
    get() = when (this) {
        EmbeddedSettingsPage.MAIN,
        EmbeddedSettingsPage.AUTOMATIC_LYRICS,
        EmbeddedSettingsPage.CACHED_LYRICS,
        EmbeddedSettingsPage.LLM_LYRICS ->
            EmbeddedSettingsPage.CUSTOM_LYRICS
        EmbeddedSettingsPage.LYRICS_OFFSET -> EmbeddedSettingsPage.LYRICS_EFFECTS
        EmbeddedSettingsPage.BOTTOM_BAR_ANIMATION -> EmbeddedSettingsPage.INTERFACE
        else -> this
    }

private val EmbeddedSettingsPage.navigationIcon: VariableSymbol
    get() = when (navigationCategory) {
        EmbeddedSettingsPage.CUSTOM_LYRICS -> MiuixIcons.Symbol.EditSubtitle
        EmbeddedSettingsPage.LYRICS_EFFECTS -> MiuixIcons.Symbol.SoundWave
        EmbeddedSettingsPage.INTERFACE -> MiuixIcons.Symbol.Sidebar
        EmbeddedSettingsPage.TITLE_REGION -> MiuixIcons.Symbol.Translate
        EmbeddedSettingsPage.PLUGINS -> MiuixIcons.Symbol.Layers
        EmbeddedSettingsPage.ABOUT -> MiuixIcons.Symbol.Info
        else -> MiuixIcons.Symbol.Settings
    }

private val EmbeddedSettingsPage.compactTitle: ModuleText
    get() = when (this) {
        EmbeddedSettingsPage.CUSTOM_LYRICS -> ModuleText.COMPACT_LYRICS
        EmbeddedSettingsPage.LYRICS_EFFECTS -> ModuleText.COMPACT_EFFECTS
        EmbeddedSettingsPage.INTERFACE -> ModuleText.COMPACT_INTERFACE
        EmbeddedSettingsPage.TITLE_REGION -> ModuleText.COMPACT_TITLES
        EmbeddedSettingsPage.ADVANCED -> ModuleText.COMPACT_ADVANCED
        else -> title
    }

private val EmbeddedSettingsPage.title: ModuleText
    get() = when (this) {
        EmbeddedSettingsPage.MAIN -> ModuleText.SETTINGS_HOME_TITLE
        EmbeddedSettingsPage.CUSTOM_LYRICS -> ModuleText.CATEGORY_LYRICS_MANAGEMENT
        EmbeddedSettingsPage.AUTOMATIC_LYRICS -> ModuleText.AUTO_LYRICS
        EmbeddedSettingsPage.CACHED_LYRICS -> ModuleText.LYRICS_CACHE_MANAGEMENT
        EmbeddedSettingsPage.LYRICS_EFFECTS -> ModuleText.CATEGORY_LYRICS_EFFECTS
        EmbeddedSettingsPage.LYRICS_OFFSET -> ModuleText.LYRICS_OFFSET_TITLE
        EmbeddedSettingsPage.INTERFACE -> ModuleText.CATEGORY_INTERFACE
        EmbeddedSettingsPage.TITLE_REGION -> ModuleText.CATEGORY_TITLE_REGION
        EmbeddedSettingsPage.ADVANCED -> ModuleText.ADVANCED_SETTINGS
        EmbeddedSettingsPage.PLUGINS -> ModuleText.PLUGINS
        EmbeddedSettingsPage.ABOUT -> ModuleText.ABOUT
        EmbeddedSettingsPage.LLM_LYRICS -> ModuleText.LLM_LYRICS_FALLBACK
        EmbeddedSettingsPage.BOTTOM_BAR_ANIMATION -> ModuleText.BOTTOM_BAR_ANIMATION_SETTINGS
    }

@Composable
private fun EmbeddedSettingsHost.EmbeddedSettingsHome(
    activity: Activity,
    settings: ModuleSettings,
    revision: Int,
    enableExpansion: Boolean,
    onOpen: (EmbeddedSettingsPage) -> Unit,
) {
    val lyricsCount = remember(revision) { runCatching { controller.lyricsEntries().size }.getOrDefault(0) }
    val font = remember(revision) { runCatching { controller.currentSettings().fontManifest }.getOrDefault(settings.fontManifest) }
    val fontLabel = localizedText(if (font.enabled) ModuleText.REPLACED_FONT else ModuleText.ORIGINAL_FONT)
    val hasLyricsEffects = nativeBridge.supportsLyricsEffects(activity)
    val effectCount = listOf(
        settings.futureBlurEnabled && hasLyricsEffects && !settings.lyricsLightweightMode,
        hasLyricsEffects && settings.lyricsLightweightMode,
        hasLyricsEffects && settings.lyricsHdrGlow && !settings.lyricsLightweightMode &&
            supportsLyricHdr(activity.window.decorView.display),
    ).count { it }
    val lyricsEffectsSummary = if (hasLyricsEffects) {
        localizedText(ModuleText.SUMMARY_LYRICS_EFFECTS, effectCount, fontLabel)
    } else localizedText(ModuleText.LYRICS_COMPONENT_UNAVAILABLE)
    val interfaceSummary = buildList {
        if (settings.trimArtworkBlackBarsEnabled) add(localizedText(ModuleText.TRIM_ARTWORK_BLACK_BARS))
        if (settings.dualPaneHideStatusBarEnabled) add(localizedText(ModuleText.TABLET_HIDE_STATUS_BAR))
        if (settings.phoneLiquidGlassEnabled) add(localizedText(ModuleText.SUMMARY_GLASS_BAR))
    }.ifEmpty { listOf(localizedText(ModuleText.STATE_OFF)) }.joinToString(" · ")
    val titleRegionSummary = if (settings.titleCorrectionEnabled) {
        localizedText(settings.titleCorrectionMode.displayText)
    } else localizedText(ModuleText.STATE_OFF)
    val dpi = if (settings.appleMusicDpiOverrideDpi == ModuleSettings.FOLLOW_SYSTEM_APPLE_MUSIC_DPI) {
        localizedText(ModuleText.SUMMARY_DPI_SYSTEM)
    } else settings.appleMusicDpiOverrideDpi.toString()
    val advancedSummary = buildList {
        add("DPI $dpi")
        if (nativeBridge.supportsStartupPagePrewarm(activity) && settings.startupPagePrewarmEnabled &&
            plugins?.replacement(ModuleConstants.FEATURE_STARTUP_PAGE_PREWARM) == null) {
            add(localizedText(ModuleText.SUMMARY_PREWARM))
        }
    }.joinToString(" · ")

    fun state(enabled: Boolean) = localizedText(if (enabled) ModuleText.STATE_ON else ModuleText.STATE_OFF)

    val cardColor = MiuixTheme.colorScheme.surfaceContainer
    val radius = CardDefaults.CornerRadius
    val topCorners = NavTransitionCorners(radius, radius, 0.dp, 0.dp)
    val middleCorners = NavTransitionCorners(0.dp)
    val bottomCorners = NavTransitionCorners(0.dp, 0.dp, radius, radius)
    fun source(page: EmbeddedSettingsPage, corners: NavTransitionCorners): Modifier =
        if (enableExpansion) {
            Modifier.navTransitionSource(page, containerColor = cardColor, corners = corners, sourceKey = page.name)
        } else Modifier

    EmbeddedSettingsGroup {
        EmbeddedSettingLink(
            localizedText(ModuleText.CATEGORY_LYRICS_MANAGEMENT),
            localizedText(ModuleText.SUMMARY_LYRICS_MANAGEMENT, state(settings.customLyricsEnabled), lyricsCount),
            EmbeddedSettingsPage.CUSTOM_LYRICS.navigationIcon,
            modifier = source(EmbeddedSettingsPage.CUSTOM_LYRICS, topCorners),
        ) { onOpen(EmbeddedSettingsPage.CUSTOM_LYRICS) }
        EmbeddedSettingLink(
            localizedText(ModuleText.CATEGORY_LYRICS_EFFECTS),
            lyricsEffectsSummary,
            EmbeddedSettingsPage.LYRICS_EFFECTS.navigationIcon,
            modifier = source(EmbeddedSettingsPage.LYRICS_EFFECTS, middleCorners),
        ) { onOpen(EmbeddedSettingsPage.LYRICS_EFFECTS) }
        EmbeddedSettingLink(
            localizedText(ModuleText.CATEGORY_INTERFACE),
            interfaceSummary,
            EmbeddedSettingsPage.INTERFACE.navigationIcon,
            modifier = source(EmbeddedSettingsPage.INTERFACE, middleCorners),
        ) { onOpen(EmbeddedSettingsPage.INTERFACE) }
        EmbeddedSettingLink(
            localizedText(ModuleText.CATEGORY_TITLE_REGION),
            titleRegionSummary,
            EmbeddedSettingsPage.TITLE_REGION.navigationIcon,
            modifier = source(EmbeddedSettingsPage.TITLE_REGION, bottomCorners),
        ) { onOpen(EmbeddedSettingsPage.TITLE_REGION) }
    }
    EmbeddedSettingsGroup {
        EmbeddedSettingLink(
            localizedText(ModuleText.ADVANCED_SETTINGS),
            advancedSummary,
            EmbeddedSettingsPage.ADVANCED.navigationIcon,
            modifier = source(EmbeddedSettingsPage.ADVANCED, topCorners),
        ) { onOpen(EmbeddedSettingsPage.ADVANCED) }
        EmbeddedSettingLink(
            localizedText(ModuleText.PLUGINS),
            localizedText(if (plugins == null) ModuleText.PLUGIN_RUNTIME_UNAVAILABLE else ModuleText.SUMMARY_PLUGINS),
            EmbeddedSettingsPage.PLUGINS.navigationIcon,
            modifier = source(EmbeddedSettingsPage.PLUGINS, bottomCorners),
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
    onOpenPlugin: (String, String) -> Unit,
    onOpen: (EmbeddedSettingsPage) -> Unit,
) {
    when (page) {
        EmbeddedSettingsPage.LYRICS_EFFECTS ->
            EmbeddedLyricsEffectsPage(activity, settings, revision, onEdit) { onOpen(EmbeddedSettingsPage.LYRICS_OFFSET) }
        EmbeddedSettingsPage.INTERFACE -> {
            EmbeddedSettingsGroup {
                Setting(
                    ModuleText.LIQUID_GLASS_NAVIGATION,
                    ModuleText.SHORT_GLASS_SUMMARY,
                    settings.phoneLiquidGlassEnabled,
                ) { value -> onEdit { it.copy(phoneLiquidGlassEnabled = value) } }
                EmbeddedSettingVisibility(
                    visible = settings.phoneLiquidGlassEnabled && nativeBridge.supportsGlassScrollCollapse(activity),
                ) {
                    Setting(
                        ModuleText.BOTTOM_BAR_COLLAPSE,
                        ModuleText.BOTTOM_BAR_COLLAPSE_SUMMARY,
                        settings.phoneLiquidGlassCollapseEnabled,
                    ) { value -> onEdit { it.copy(phoneLiquidGlassCollapseEnabled = value) } }
                    EmbeddedSettingVisibility(visible = settings.phoneLiquidGlassCollapseEnabled) {
                        EmbeddedSettingLink(
                            localizedText(ModuleText.BOTTOM_BAR_ANIMATION_SETTINGS),
                            localizedText(ModuleText.BOTTOM_BAR_ANIMATION_SETTINGS_SUMMARY),
                            enabled = settings.phoneLiquidGlassEnabled && settings.phoneLiquidGlassCollapseEnabled,
                            onClick = { onOpen(EmbeddedSettingsPage.BOTTOM_BAR_ANIMATION) },
                        )
                    }
                }
            }
            EmbeddedSettingVisibility(visible = settings.phoneLiquidGlassEnabled) {
                val defaults = remember { ModuleSettings() }
                val modified = settings.glassAdaptiveForegroundEnabled != defaults.glassAdaptiveForegroundEnabled ||
                    settings.phoneLiquidGlassMaterialStyle != defaults.phoneLiquidGlassMaterialStyle ||
                    settings.phoneLiquidGlassBottomGapDp != defaults.phoneLiquidGlassBottomGapDp ||
                    settings.phoneLiquidGlassDiffusionPercent != defaults.phoneLiquidGlassDiffusionPercent
                EmbeddedSettingsSection(
                    title = localizedText(ModuleText.GLASS_APPEARANCE),
                    endAction = if (modified) {
                        {
                            EmbeddedSettingsResetAction(localizedText(ModuleText.RESET_DEFAULT)) {
                                onEdit {
                                    it.copy(
                                        glassAdaptiveForegroundEnabled = defaults.glassAdaptiveForegroundEnabled,
                                        phoneLiquidGlassMaterialStyle = defaults.phoneLiquidGlassMaterialStyle,
                                        phoneLiquidGlassBottomGapDp = defaults.phoneLiquidGlassBottomGapDp,
                                        phoneLiquidGlassDiffusionPercent = defaults.phoneLiquidGlassDiffusionPercent,
                                    )
                                }
                            }
                        }
                    } else null,
                ) {
                    EmbeddedSettingsGroup {
                        val styles = GlassMaterialStyle.entries
                        GlassDropdownPreference(
                            backdrop = LocalEmbeddedPageBackdrop.current,
                            enabled = settings.phoneLiquidGlassEnabled,
                            items = styles.map { localizedText(it.displayText) },
                            selectedIndex = styles.indexOf(settings.phoneLiquidGlassMaterialStyle),
                            title = localizedText(ModuleText.GLASS_MATERIAL_STYLE),
                            insideMargin = EmbeddedPreferencePadding,
                            onSelectedIndexChange = { index -> onEdit { it.copy(phoneLiquidGlassMaterialStyle = styles[index]) } },
                        )
                        HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                        EmbeddedSettingRange(
                            activity = activity,
                            title = localizedText(ModuleText.GLASS_DIFFUSION),
                            value = settings.phoneLiquidGlassDiffusionPercent,
                            range = ModuleSettings.MIN_PHONE_LIQUID_GLASS_DIFFUSION_PERCENT..ModuleSettings.MAX_PHONE_LIQUID_GLASS_DIFFUSION_PERCENT,
                            unit = "%",
                            summary = localizedText(ModuleText.GLASS_DIFFUSION_SUMMARY),
                            defaultValue = EnhancementDefaults.GLASS_DIFFUSION_PERCENT,
                            step = 5,
                        ) { value -> onEdit { it.copy(phoneLiquidGlassDiffusionPercent = value) } }
                        HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                        Setting(
                            ModuleText.GLASS_ADAPTIVE_FOREGROUND,
                            ModuleText.GLASS_ADAPTIVE_FOREGROUND_SUMMARY,
                            settings.glassAdaptiveForegroundEnabled,
                        ) { value -> onEdit { it.copy(glassAdaptiveForegroundEnabled = value) } }
                        HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                        EmbeddedSettingRange(
                            activity = activity,
                            title = localizedText(ModuleText.BOTTOM_BAR_HEIGHT),
                            value = settings.phoneLiquidGlassBottomGapDp,
                            range = ModuleSettings.MIN_PHONE_LIQUID_GLASS_BOTTOM_GAP_DP..ModuleSettings.MAX_PHONE_LIQUID_GLASS_BOTTOM_GAP_DP,
                            unit = " dp",
                            summary = localizedText(ModuleText.BOTTOM_BAR_HEIGHT_SUMMARY),
                            defaultValue = GlassPolicy.BOTTOM_DP,
                        ) { value -> onEdit { it.copy(phoneLiquidGlassBottomGapDp = value) } }
                    }
                }
            }
            EmbeddedSettingsSection(title = localizedText(ModuleText.PLAYER)) {
                EmbeddedSettingsGroup {
                    Setting(
                        ModuleText.IMMERSIVE_LANDSCAPE_ARTWORK,
                        ModuleText.IMMERSIVE_LANDSCAPE_ARTWORK_SUMMARY,
                        settings.immersiveLandscapeArtworkEnabled,
                    ) { value -> onEdit { it.copy(immersiveLandscapeArtworkEnabled = value) } }
                    HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                    Setting(
                        ModuleText.TRIM_ARTWORK_BLACK_BARS,
                        ModuleText.TRIM_ARTWORK_BLACK_BARS_SUMMARY,
                        settings.trimArtworkBlackBarsEnabled,
                    ) { value -> onEdit { it.copy(trimArtworkBlackBarsEnabled = value) } }
                    HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                    Setting(
                        ModuleText.TABLET_HIDE_STATUS_BAR,
                        ModuleText.TABLET_HIDE_STATUS_BAR_SUMMARY,
                        settings.dualPaneHideStatusBarEnabled,
                    ) { value -> onEdit { it.copy(dualPaneHideStatusBarEnabled = value) } }
                }
            }
        }
        EmbeddedSettingsPage.TITLE_REGION -> EmbeddedSettingsGroup {
            Setting(ModuleText.TITLE_CORRECTION, ModuleText.TITLE_CORRECTION_SUMMARY,
                settings.titleCorrectionEnabled) { value -> onEdit { it.copy(titleCorrectionEnabled = value) } }
            val modes = TitleCorrectionMode.entries
            GlassDropdownPreference(
                backdrop = LocalEmbeddedPageBackdrop.current,
                items = modes.map { localizedText(it.displayText) },
                selectedIndex = modes.indexOf(settings.titleCorrectionMode),
                title = localizedText(ModuleText.TITLE_CORRECTION_MODE),
                summary = localizedText(settings.titleCorrectionMode.displayText),
                insideMargin = EmbeddedPreferencePadding,
                showValue = false,
                onSelectedIndexChange = { index -> onEdit { it.copy(titleCorrectionMode = modes[index]) } },
            )
        }
        EmbeddedSettingsPage.ADVANCED -> EmbeddedSettingsGroup {
            @Composable
            fun feature(id: String, summary: ModuleText, checked: Boolean, change: (Boolean) -> Unit) {
                val manager = plugins
                val owner = manager?.replacement(id)
                val title = replacementTitle(id)
                if (owner == null) {
                    Setting(title, summary, checked, change)
                    return
                }
                var state by remember(owner) { mutableStateOf(manager.state(owner.id)) }
                LaunchedEffect(owner) {
                    while (state == PluginRunState.ACTIVE || state == PluginRunState.LOADING) {
                        kotlinx.coroutines.delay(1_500)
                        state = manager.state(owner.id)
                    }
                }
                EmbeddedSettingLink(
                    title = localizedText(title),
                    summary = if (state == PluginRunState.ACTIVE) localizedText(ModuleText.PLUGIN_OWNER, owner.name)
                        else localizedText(ModuleText.PLUGIN_OWNER_INACTIVE, owner.name, pluginStatusLabel(state)),
                ) { onOpenPlugin(owner.id, owner.name) }
            }
            feature(ModuleConstants.FEATURE_AUTO_MIX, ModuleText.AUTO_MIX_SUMMARY, settings.autoMixEnabled) { value ->
                onEdit { it.copy(autoMixEnabled = value) }
            }
            if (plugins?.replacement(ModuleConstants.FEATURE_AUTO_MIX) == null) {
                val algorithms = AutoMixAlgorithm.entries
                GlassDropdownPreference(
                    backdrop = LocalEmbeddedPageBackdrop.current,
                    items = algorithms.map { localizedText(it.displayText) },
                    selectedIndex = algorithms.indexOf(settings.autoMixAlgorithm),
                    title = localizedText(ModuleText.AUTO_MIX_ALGORITHM),
                    summary = localizedText(ModuleText.AUTO_MIX_ALGORITHM_SUMMARY),
                    insideMargin = EmbeddedPreferencePadding,
                    onSelectedIndexChange = { index -> onEdit { it.copy(autoMixAlgorithm = algorithms[index]) } },
                )
            }
            if (nativeBridge.supportsStartupPagePrewarm(activity) ||
                plugins?.replacement(ModuleConstants.FEATURE_STARTUP_PAGE_PREWARM) != null) feature(
                ModuleConstants.FEATURE_STARTUP_PAGE_PREWARM, ModuleText.STARTUP_PAGE_PREWARM_SUMMARY,
                settings.startupPagePrewarmEnabled,
            ) { value -> onEdit { it.copy(startupPagePrewarmEnabled = value) } }
            feature(ModuleConstants.FEATURE_CELLULAR_DATA_ENTRY, ModuleText.CELLULAR_SETTINGS_SUMMARY,
                settings.forceCellularDataEntryEnabled) { value -> onEdit { it.copy(forceCellularDataEntryEnabled = value) } }
            val dpi = settings.appleMusicDpiOverrideDpi
            EmbeddedSettingLink(
                localizedText(ModuleText.MUSIC_DPI),
                if (dpi == ModuleSettings.FOLLOW_SYSTEM_APPLE_MUSIC_DPI) {
                    localizedText(ModuleText.MUSIC_DPI_DEFAULT_SUMMARY)
                } else localizedText(ModuleText.MUSIC_DPI_VALUE_SUMMARY, dpi),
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
    onCheckedChange: (Boolean) -> Unit,
) = EmbeddedSettingSwitch(localizedText(title), localizedText(summary), checked, onCheckedChange = onCheckedChange)

private fun EmbeddedSettingsHost.showEmbeddedDpiDialog(activity: Activity, current: Int, onSelected: (Int) -> Unit) {
    showEmbeddedMiuixDialog(activity, localizedText(ModuleText.MUSIC_DPI), maxWidth = 420.dp) { dismiss ->
        var input by remember { mutableStateOf(current.toString()) }
        var invalid by remember { mutableStateOf(false) }
        EmbeddedDialogText(localizedText(ModuleText.MUSIC_DPI_NOTICE))
        GlassTextField(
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
            ModuleText.LYRICS_CACHE_MANAGEMENT to ModuleText.LYRICS_CACHE_MANAGEMENT_SUMMARY,
            ModuleText.LLM_LYRICS_FALLBACK to ModuleText.SHORT_LLM_LYRICS_SUMMARY,
        )
        EmbeddedSettingsPage.AUTOMATIC_LYRICS -> listOf(
            ModuleText.AUTO_LYRICS_ENABLED to ModuleText.AUTO_LYRICS_SUMMARY,
            ModuleText.FALLBACK_LYRICS to ModuleText.FALLBACK_LYRICS_SUMMARY,
            ModuleText.AUTO_LYRICS_SOURCE_ORDER to ModuleText.AUTO_LYRICS_SOURCE_ORDER_ALL,
        )
        EmbeddedSettingsPage.CACHED_LYRICS -> listOf(
            ModuleText.LYRICS_CACHE_MANAGEMENT to ModuleText.LYRICS_CACHE_MANAGEMENT_SUMMARY,
            ModuleText.LYRICS_CACHE_SEARCH to ModuleText.LYRICS_CACHE_SEARCH_SUMMARY,
            ModuleText.LYRICS_CACHE_DELETE_ALL to ModuleText.LYRICS_CACHE_DELETE_ALL_SUMMARY,
        )
        EmbeddedSettingsPage.LYRICS_OFFSET -> listOf(
            ModuleText.LYRICS_OFFSET_TITLE to ModuleText.LYRICS_OFFSET_HELP,
            ModuleText.LYRICS_OFFSET_SAVED to ModuleText.LYRICS_OFFSET_SAVED_HELP,
        )
        EmbeddedSettingsPage.LYRICS_EFFECTS -> when {
            nativeBridge.supportsLyricsEffects(activity) -> listOf(
                ModuleText.BIDIRECTIONAL_LYRIC_BLUR to ModuleText.BIDIRECTIONAL_LYRIC_BLUR_SUMMARY,
                ModuleText.LYRICS_LIGHTWEIGHT_MODE to ModuleText.LYRICS_LIGHTWEIGHT_MODE_SUMMARY,
                ModuleText.LYRICS_HDR_GLOW to ModuleText.LYRICS_HDR_GLOW_SUMMARY,
                ModuleText.HIDE_CHINESE_PRONUNCIATION to ModuleText.HIDE_CHINESE_PRONUNCIATION_SUMMARY,
                ModuleText.LYRICS_TYPOGRAPHY to ModuleText.LYRICS_TYPOGRAPHY_SUMMARY,
                ModuleText.LYRICS_OFFSET_TITLE to ModuleText.LYRICS_OFFSET_HELP,
                ModuleText.LYRICS_FONT to ModuleText.LYRICS_FONT_IMPORT_SUMMARY,
            )
            else -> emptyList()
        }
        EmbeddedSettingsPage.INTERFACE -> buildList {
            add(ModuleText.LIQUID_GLASS_NAVIGATION to ModuleText.LIQUID_GLASS_NAVIGATION_SUMMARY)
            add(ModuleText.BOTTOM_BAR_COLLAPSE to ModuleText.BOTTOM_BAR_COLLAPSE_SUMMARY)
            add(ModuleText.BOTTOM_BAR_ANIMATION_SETTINGS to ModuleText.BOTTOM_BAR_ANIMATION_SETTINGS_SUMMARY)
            add(ModuleText.GLASS_APPEARANCE to ModuleText.GLASS_APPEARANCE_SUMMARY)
            add(ModuleText.IMMERSIVE_LANDSCAPE_ARTWORK to ModuleText.IMMERSIVE_LANDSCAPE_ARTWORK_SUMMARY)
            add(ModuleText.TABLET_HIDE_STATUS_BAR to ModuleText.TABLET_HIDE_STATUS_BAR_SUMMARY)
            add(ModuleText.TRIM_ARTWORK_BLACK_BARS to ModuleText.TRIM_ARTWORK_BLACK_BARS_SUMMARY)
        }
        EmbeddedSettingsPage.TITLE_REGION -> listOf(
            ModuleText.TITLE_CORRECTION to ModuleText.TITLE_CORRECTION_SUMMARY,
            ModuleText.TITLE_CORRECTION_MODE to ModuleText.TITLE_CORRECTION_MODE_SUMMARY,
        )
        EmbeddedSettingsPage.ADVANCED -> listOf(
            ModuleText.AUTO_MIX to ModuleText.AUTO_MIX_SUMMARY,
            ModuleText.AUTO_MIX_ALGORITHM to ModuleText.AUTO_MIX_ALGORITHM_SUMMARY,
            ModuleText.STARTUP_PAGE_PREWARM to ModuleText.STARTUP_PAGE_PREWARM_SUMMARY,
            ModuleText.CELLULAR_SETTINGS to ModuleText.CELLULAR_SETTINGS_SUMMARY,
            ModuleText.MUSIC_DPI to ModuleText.MUSIC_DPI_NOTICE,
        )
        EmbeddedSettingsPage.PLUGINS -> listOf(ModuleText.PLUGINS to ModuleText.PLUGIN_RESTART_NOTICE)
        EmbeddedSettingsPage.ABOUT -> emptyList()
        EmbeddedSettingsPage.LLM_LYRICS -> listOf(
            ModuleText.LLM_LYRICS_ENABLED to ModuleText.LLM_LYRICS_ENABLED_SUMMARY,
            ModuleText.LLM_LYRICS_TRANSLITERATION_ENABLED to
                ModuleText.LLM_LYRICS_TRANSLITERATION_ENABLED_SUMMARY,
            ModuleText.LLM_LYRICS_BASE_URL to ModuleText.LLM_LYRICS_BASE_URL_SUMMARY,
            ModuleText.LLM_LYRICS_API_KEY to ModuleText.LLM_LYRICS_API_KEY_SUMMARY,
            ModuleText.LLM_LYRICS_MODEL to ModuleText.LLM_LYRICS_MODEL_SUMMARY,
            ModuleText.LLM_LYRICS_CUSTOM_HEADERS to ModuleText.LLM_LYRICS_CUSTOM_HEADERS_SUMMARY,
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
        footer = { dismiss -> EmbeddedDialogActions(localizedText(ModuleText.GOT_IT), dismiss) },
    ) {
        if (page == EmbeddedSettingsPage.MAIN) {
            listOf(
                ModuleText.PRIVATE_STORAGE_NOTICE,
                ModuleText.RESTART_NOTICE,
                ModuleText.LSPOSED_HELP_SCOPE,
            ).forEach {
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
            if (page == EmbeddedSettingsPage.LYRICS_EFFECTS ||
                page == EmbeddedSettingsPage.INTERFACE ||
                page == EmbeddedSettingsPage.ADVANCED
            ) {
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
}
