package dev.amenhancer.glass

import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.drawable.Drawable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.clickable
import androidx.compose.ui.Alignment
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.FirstBaseline
import androidx.compose.ui.layout.LastBaseline
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.graphics.LayerOutsets
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberCoroutineScope
import com.kyant.backdrop.catalog.utils.InteractiveHighlight
import dev.amenhancer.glass.GlassPressGeometry.applyDragScale
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.catalog.components.LiquidBottomTab
import com.kyant.backdrop.catalog.components.LiquidBottomTabs
import com.kyant.backdrop.regular.regularGlass
import dev.amenhancer.backdrop.traceBackdrop
import kotlin.math.roundToInt

data class GlassTab(
    val id: Int,
    val title: String,
    val icon: Drawable?,
    val enabled: Boolean,
    /**
     * Marks the detachable search destination. Hosts that cannot resolve it leave this
     * false, and the bar keeps every tab inside one capsule.
     */
    val isSearch: Boolean = false,
)

enum class GlassNavigationStyle { Stacked, TabletLabels }

@Composable
fun GlassNavigation(
    tabs: List<GlassTab>,
    selectedId: Int,
    accent: Color,
    foreground: Color,
    backdrop: Backdrop,
    onSelect: (Int) -> Int,
    panelHeight: Dp = GlassPolicy.NAV_HEIGHT_DP.dp,
    diffusion: Float = GlassPolicy.DIFFUSION,
    clear: Boolean = false,
    style: GlassNavigationStyle = GlassNavigationStyle.Stacked,
    drawerIcon: Drawable? = null,
    drawerDescription: String = "",
    onDrawer: (() -> Unit)? = null,
    /**
     * AM++ scroll collapse: 0 = one capsule with every tab, 1 = withdrawn capsule + detached
     * search. **Null means this host does not support the collapse at all**, so the search tab is
     * only ever detached for hosts that opt in.
     */
    collapseProgress: (() -> Float)? = null,
    onExpandRequest: (() -> Unit)? = null,
    /**
     * Rebound amplitudes as fractions of each spring's own overshoot, shared by the capsule and the
     * detached search control. [expandReboundScale] is the return direction, towards the mini.
     */
    collapseReboundScale: Float = 1f,
    expandReboundScale: Float = 1f,
    /** Adaptive black/white foreground; false keeps the host's static foreground colors. */
    adaptiveForeground: Boolean = true,
    modifier: Modifier = Modifier,
    collapseHint: () -> Float = { 0f },
) {
    // The reference drag animation normalizes by tabsCount - 1. Keep a one-tab host native.
    if (tabs.size < 2) return
    val index = GlassPolicy.selectedIndex(tabs.map { it.id }, selectedId) ?: return
    val confirmedIndex = rememberUpdatedState(index)
    val confirmedId = rememberUpdatedState(selectedId)
    val select = rememberUpdatedState(onSelect)
    var rejectedSelection by remember { mutableIntStateOf(0) }
    fun request(tab: GlassTab) {
        if (!tab.enabled || select.value(tab.id) != tab.id) rejectedSelection++
    }
    // Only the last tab may detach: the collapsed row keeps the expanded order, so pulling a search
    // tab out of the middle would reorder the visible destinations.
    val searchTab = tabs.lastOrNull()?.takeIf {
        collapseProgress != null && it.isSearch && tabs.size > 2
    }
    // The capsule keeps **every** tab, search included: dropping it would narrow the *expanded* bar,
    // where the tab is the way to reach search. Collapsed, the row has faded out anyway, so the
    // detach is the search square fading in at the row's end.
    val inCapsule = tabs
    val progress: () -> Float = collapseProgress ?: { 0f }
    val liveProgress = rememberUpdatedState(progress)
    fun expandedInteractive() = GlassBarCollapsePolicy.expandedInteractive(liveProgress.value())
    val contrast = rememberGlassTextContrast(backdrop, isSystemInDarkTheme(), enabled = adaptiveForeground)
    // The visible and refraction rows share only the latest layout for each current tab.
    // Keep BasicText in the visible row so its semantics and font invalidation stay native.
    val labelLayouts = if (collapseProgress != null) remember(
        tabs, style, foreground, LocalConfiguration.current, LocalDensity.current,
        LocalLayoutDirection.current, LocalFontFamilyResolver.current,
    ) { HashMap<Int, Pair<Constraints, TextLayoutResult>>() } else null
    // A menu replacement must discard gestures whose indices refer to the old menu.
    key(tabs.map { it.id }, rejectedSelection) {
        val selection = remember { { confirmedIndex.value } }
        // The bar occupies only the top `panelHeight` of the host island, so the detached control
        // needs this row box to share the capsule's bottom edge instead of the island's.
        val hintLayer = if (collapseProgress != null) Modifier.graphicsLayer {
            val scale = 1f - 0.05f * collapseHint()
            scaleX = scale
            scaleY = scale
            transformOrigin = TransformOrigin(0.5f, 1f)
        } else Modifier
        Box(modifier.fillMaxSize()) {
            Box(Modifier.fillMaxWidth().height(panelHeight).align(Alignment.TopStart).then(hintLayer)) {
                val tabContent: @Composable androidx.compose.foundation.layout.RowScope.(Boolean, Int?) -> Unit = { refraction, idleAccentIndex ->
                    val sampledForeground = if (refraction) null else contrast?.foreground
                    val labelColor = sampledForeground ?: foreground
                    inCapsule.forEachIndexed { tabIndex, tab ->
                        val idleSelected = tabIndex == idleAccentIndex
                        LiquidBottomTab(
                            shape = GlassCollapseShapes.capsule(collapseProgress != null),
                            cellIndex = tabIndex,
                            onClick = if (refraction) null else { { if (expandedInteractive()) request(tab) } },
                            modifier = if (refraction) Modifier else Modifier.semantics {
                                selected = tab.id == selectedId
                                contentDescription = tab.title
                            },
                        ) {
                            if (style == GlassNavigationStyle.Stacked || tab.icon != null) {
                                NavigationIcon(tab.icon, when {
                                    idleSelected -> accent
                                    refraction -> null
                                    else -> sampledForeground
                                })
                            }
                            if (style == GlassNavigationStyle.Stacked || tab.icon == null) {
                                val textStyle = TextStyle(color = if (idleSelected) accent else labelColor,
                                    fontSize = if (style == GlassNavigationStyle.Stacked) 11.sp else 14.sp)
                                if (labelLayouts == null) BasicText(tab.title, style = textStyle,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                else NavigationLabel(tab.id, tab.title, textStyle, labelLayouts, refraction)
                            }
                        }
                    }
                }
                LiquidBottomTabs(
                    selectedTabIndex = selection,
                    // The drag path navigates too, so it takes the same gate as the tap path.
                    onTabSelected = { i ->
                        if (expandedInteractive()) inCapsule.getOrNull(i)?.let { if (it.id != confirmedId.value) request(it) }
                    },
                    onSelectedTabClick = { i -> if (expandedInteractive()) inCapsule.getOrNull(i)?.let(::request) },
                    isTabEnabled = { i -> inCapsule.getOrNull(i)?.enabled == true },
                    backdrop = backdrop,
                    tabsCount = inCapsule.size,
                    accentOverride = accent,
                    panelHeight = panelHeight,
                    diffusion = diffusion,
                    clear = clear,
                    leadingWidth = if (onDrawer == null) 0.dp else panelHeight - 8.dp,
                    leadingContent = onDrawer?.let { open -> {
                        Box(Modifier.width(panelHeight - 8.dp).fillMaxHeight()
                            .semantics { contentDescription = drawerDescription }
                            .clickable(onClick = open), contentAlignment = Alignment.Center) {
                            NavigationIcon(drawerIcon, contrast?.foreground)
                        }
                    } },
                    collapseProgress = progress,
                    optimizeCollapseRendering = collapseProgress != null,
                    // Always present: the withdrawn capsule is the only way back, so it needs a
                    // face and a tap target whether or not search could be detached.
                    compactContent = { CompactSelectionGlyph(tabs, selectedId, searchTab, accent, contrast?.foreground ?: foreground) },
                    onExpandRequest = onExpandRequest,
                    collapseReboundScale = collapseReboundScale,
                    expandReboundScale = expandReboundScale,
                    onSampleMaterial = contrast?.sampleMaterial,
                    darkFraction = contrast?.darkFraction,
                    refractionContent = {
                        if (onDrawer != null) Spacer(Modifier.width(panelHeight - 8.dp))
                        tabContent(true, null)
                    },
                ) { idleAccentIndex ->
                    tabContent(false, idleAccentIndex)
                }
                if (searchTab != null) {
                    DetachedSearchControl(
                        tab = searchTab,
                        selectedId = selectedId,
                        accent = accent,
                        backdrop = backdrop,
                        diffusion = diffusion,
                        clear = clear,
                        // The row's own height is the control's expanded cell and the box it
                        // bottom-anchors inside, so it comes from the same value the capsule uses.
                        rowHeight = panelHeight,
                        // The cell width needs the same three inputs the capsule's geometry does,
                        // so the control's expanded footprint matches the tab it stands for.
                        tabsCount = inCapsule.size,
                        leadingWidth = if (onDrawer == null) 0.dp else panelHeight - 8.dp,
                        collapseProgress = progress,
                        onSelect = { request(searchTab) },
                        collapseReboundScale = collapseReboundScale,
                        expandReboundScale = expandReboundScale,
                        adaptiveForeground = adaptiveForeground,
                    )
                }
            }
        }
    }
}

/** Reuse visible text only for the semantically hidden, separately tinted refraction row. */
@Composable
private fun NavigationLabel(
    id: Int,
    title: String,
    textStyle: TextStyle,
    layouts: MutableMap<Int, Pair<Constraints, TextLayoutResult>>,
    refraction: Boolean,
) {
    if (!refraction) {
        val measured = remember(title, textStyle) { arrayOfNulls<TextLayoutResult>(1) }
        BasicText(title, style = textStyle, maxLines = 1, overflow = TextOverflow.Ellipsis,
            onTextLayout = { measured[0] = it },
            modifier = Modifier.layout { measurable, constraints ->
                val child = measurable.measure(constraints)
                measured[0]?.let { layouts[id] = constraints to it }
                layout(child.width, child.height, mapOf(
                    FirstBaseline to child[FirstBaseline], LastBaseline to child[LastBaseline],
                )) { child.placeRelative(0, 0) }
            },
        )
        return
    }
    val fontResolver = LocalFontFamilyResolver.current
    var sharedLayout by remember { mutableStateOf<TextLayoutResult?>(null, referentialEqualityPolicy()) }
    Layout(
        content = {
            // A reused label still needs a real placed drawing node in the recorded source.
            // Skipping the Box's inner coordinator also skipped its drawWithContent path.
            Canvas(Modifier) {
                sharedLayout?.let { drawText(it, color = textStyle.color) }
            }
            BasicText(title, style = textStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
        },
    ) { measurables, constraints ->
            val candidate = layouts[id]?.takeIf { (originalConstraints, result) ->
                val input = result.layoutInput
                originalConstraints == constraints && input.text.text == title &&
                    input.style.hasSameLayoutAffectingAttributes(textStyle) &&
                    input.fontFamilyResolver === fontResolver && input.layoutDirection == layoutDirection &&
                    input.density.density == density && input.density.fontScale == fontScale &&
                    !result.multiParagraph.intrinsics.hasStaleResolvedFonts
            }?.second
            sharedLayout = candidate
            if (candidate != null) traceBackdrop("AM++/nav/labelReuse") {
                val drawing = measurables[0].measure(Constraints.fixed(candidate.size.width, candidate.size.height))
                layout(candidate.size.width, candidate.size.height, mapOf(
                    FirstBaseline to candidate.firstBaseline.roundToInt(),
                    LastBaseline to candidate.lastBaseline.roundToInt(),
                )) { drawing.placeRelative(0, 0) }
            } else traceBackdrop("AM++/nav/labelFallback") {
                // A source measured later, changed fonts, or different constraints keeps the
                // original BasicText path. Never stretch or crop a layout from another width.
                val child = measurables[1].measure(constraints)
                layout(child.width, child.height, mapOf(
                    FirstBaseline to child[FirstBaseline], LastBaseline to child[LastBaseline],
                )) { child.placeRelative(0, 0) }
            }
    }
}

/**
 * The search destination, drawn as its own capsule at the row's end edge once the main capsule
 * withdraws. It is the control the expanded bar already offers as the last tab, so both states
 * select the same destination, and it uses the same glass recipe as the main panel.
 */
@Composable
private fun BoxScope.DetachedSearchControl(
    tab: GlassTab,
    selectedId: Int,
    accent: Color,
    backdrop: Backdrop,
    diffusion: Float,
    clear: Boolean,
    rowHeight: Dp,
    tabsCount: Int,
    leadingWidth: Dp,
    collapseProgress: () -> Float,
    onSelect: () -> Unit,
    /** User-set rebound amplitudes, shared with the capsule. See [GlassNavigation]. */
    collapseReboundScale: Float = 1f,
    expandReboundScale: Float = 1f,
    adaptiveForeground: Boolean = true,
) {
    val density = LocalDensity.current
    val liveProgress = rememberUpdatedState(collapseProgress)
    val searchAlpha = remember {
        derivedStateOf { GlassBarCollapsePolicy.searchAlpha(liveProgress.value()) }
    }
    val interactive = remember {
        derivedStateOf { GlassBarCollapsePolicy.searchInteractive(liveProgress.value()) }
    }
    val hideSemantics = remember {
        // Search is only placed with accessible content at the collapsed endpoint.
        derivedStateOf { liveProgress.value() != 1f }
    }
    val isDark = isSystemInDarkTheme()
    val selected = tab.id == selectedId
    BoxWithConstraints(
        Modifier.align(Alignment.BottomEnd).fillMaxWidth().height(rowHeight),
        contentAlignment = Alignment.CenterEnd,
    ) {
        val rowWidthPx = with(density) { maxWidth.toPx() }
        val rowHeightPx = with(density) { rowHeight.toPx() }
        val leadingPx = with(density) { leadingWidth.toPx() }
        val expandedCell = GlassTabGeometry(rowWidthPx, 4f * density.density, leadingPx, tabsCount).tabWidth
        val minLayerSize = IntSize(
            (maxOf(expandedCell, GlassBarCollapsePolicy.CONTROL_DP * density.density) +
                GlassBarCollapsePolicy.GAP_DP * density.density).roundToInt(),
            rowHeightPx.roundToInt(),
        )
        val scope = rememberCoroutineScope()
        val longSizeDp = remember(density) { mutableFloatStateOf(GlassBarCollapsePolicy.CONTROL_DP.toFloat()) }
        val feedback = remember(scope, longSizeDp) {
            InteractiveHighlight(scope, flexLongSizeDp = { longSizeDp.floatValue })
        }
        val searchVisible by remember { derivedStateOf { searchAlpha.value > 0.001f } }
        val contrast = rememberGlassTextContrast(backdrop, isDark, enabled = adaptiveForeground) {
            feedback.isInteracting
        }
        val materialModifier = remember(backdrop, diffusion, clear, isDark, minLayerSize, contrast, feedback, searchVisible) {
            Modifier.regularGlass(
                backdrop = backdrop,
                minLayerSize = minLayerSize,
                shape = { GlassCollapseShapes.capsule(true) },
                diffusion = diffusion,
                clear = clear,
                isDark = isDark,
                darkFraction = contrast?.darkFraction,
                onSampleMaterial = if (searchVisible) contrast?.sampleMaterial else null,
                pressGlow = feedback.sampleGlow,
                layerBlock = { applyDragScale(feedback.pressProgress, feedback.offset) },
            )
        }
        val controls = remember(rowWidthPx, rowHeightPx, density, tabsCount, leadingPx,
            collapseReboundScale, expandReboundScale) {
            derivedStateOf {
                GlassBarCollapseLayout.controls(
                    rowWidthPx = rowWidthPx,
                    rowHeightPx = rowHeightPx,
                    density = density.density,
                    tabsCount = tabsCount,
                    progress = liveProgress.value(),
                    collapseReboundScale = collapseReboundScale,
                    expandReboundScale = expandReboundScale,
                    leadingWidthPx = leadingPx,
                )
            }
        }
        DetachedSearchButton(
            Modifier
                .align(Alignment.TopEnd)
                // The native hit test uses this same geometry. Read the spring in measurement,
                // keeping the drawable/icon composition and its material stable between frames.
                .layout { measurable, constraints ->
                    if (searchAlpha.value <= 0.001f) {
                        layout(0, 0) {}
                    } else {
                        val bounds = controls.value
                        val width = constraints.constrainWidth(bounds.searchWidth.roundToInt())
                        val height = constraints.constrainHeight(bounds.height.roundToInt())
                        val child = measurable.measure(Constraints.fixed(width, height))
                        layout(width, height) { child.placeRelative(0, 0) }
                    }
                }
                .graphicsLayer {
                    alpha = searchAlpha.value
                    translationY = if (alpha > 0.001f) controls.value.top else 0f
                    // Group alpha keeps its offscreen bounds wide enough for the exterior shadow.
                    outsets = LayerOutsets(17.dp)
                }
                .onSizeChanged { longSizeDp.floatValue = maxOf(it.width, it.height) / density.density },
            material = materialModifier.clearSemanticsWhen(hideSemantics),
            interactive = interactive,
            feedback = feedback,
            title = tab.title,
            selected = selected,
            onSelect = onSelect,
        ) {
            NavigationIcon(tab.icon, if (selected) accent else contrast?.foreground)
        }
    }
}

@Composable
private fun DetachedSearchButton(
    modifier: Modifier,
    material: Modifier,
    interactive: State<Boolean>,
    feedback: InteractiveHighlight,
    title: String,
    selected: Boolean,
    onSelect: () -> Unit,
    content: @Composable BoxScope.() -> Unit,
) {
    val acceptsInput = interactive.value
    DisposableEffect(acceptsInput, feedback) {
        onDispose { feedback.releasePress() }
    }
    Box(
        modifier
            .then(if (acceptsInput) feedback.gestureModifier else Modifier)
            .then(material)
            .then(
                if (acceptsInput) Modifier.clickable(role = Role.Button, onClick = onSelect)
                    .semantics { contentDescription = title; this.selected = selected }
                else Modifier
            ),
        contentAlignment = Alignment.Center,
        content = content,
    )
}

/**
 * The withdrawn capsule's face: the selected tab's glyph, so the user can still tell where they
 * are. Only when the selected tab is the detached search does it fall back to the first tab's glyph
 * and use the normal foreground.
 */
@Composable
private fun CompactSelectionGlyph(
    tabs: List<GlassTab>,
    selectedId: Int,
    detachedSearchTab: GlassTab?,
    accent: Color,
    foreground: Color,
) {
    val selected = tabs.firstOrNull { it.id == selectedId }
    val searchLeft = detachedSearchTab?.id == selectedId
    val glyph = if (searchLeft) tabs.firstOrNull() else selected
    NavigationIcon(glyph?.icon, if (searchLeft) foreground else accent)
}

@Composable
private fun NavigationIcon(source: Drawable?, tint: Color?) {
    val resources = LocalContext.current.resources
    val tinted = remember(source, tint, resources) {
        if (tint == null || source == null) null
        else if (source is GlassSidebarIcon) GlassSidebarIcon(tint.toArgb())
        else source.constantState?.newDrawable(resources)?.mutate()?.apply {
            state = source.state
            level = source.level
            alpha = source.alpha
            setLayoutDirection(source.layoutDirection)
            setTint(tint.toArgb())
        }
    }
    // An icon without constant state can still be colored without mutating the host drawable.
    val tintLayer = remember(source, tint, tinted) {
        if (tinted == null && source != null && tint != null) Paint().apply {
            colorFilter = PorterDuffColorFilter(tint.toArgb(), PorterDuff.Mode.SRC_IN)
        } else null
    }
    Canvas(Modifier.size(24.dp)) {
        (tinted ?: source)?.let { icon ->
            val canvas = drawContext.canvas.nativeCanvas
            val save = if (tintLayer == null) canvas.save() else
                canvas.saveLayer(0f, 0f, size.width, size.height, tintLayer)
            try {
                icon.setBounds(0, 0, size.width.toInt(), size.height.toInt())
                icon.draw(canvas)
            } finally { canvas.restoreToCount(save) }
        }
    }
}
