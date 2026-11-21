package dev.amenhancer.glass

import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.drawable.Drawable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.clickable
import androidx.compose.ui.Alignment
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.catalog.components.LiquidBottomTab
import com.kyant.backdrop.catalog.components.LiquidBottomTabs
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
    panelBlur: Dp = GlassPolicy.PANEL_BLUR_DP.dp,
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
    val bottomBarMaterial = style == GlassNavigationStyle.Stacked
    val searchTab = tabs.lastOrNull()?.takeIf {
        collapseProgress != null && bottomBarMaterial && it.isSearch && tabs.size > 2
    }
    val absorbingTabs = searchTab != null
    val progress: () -> Float = collapseProgress ?: { 0f }
    val liveProgress = rememberUpdatedState(progress)
    val expandedInteractive by remember {
        derivedStateOf { GlassBarCollapsePolicy.expandedInteractive(liveProgress.value()) }
    }
    val contrast = rememberGlassTextContrast(enabled = adaptiveForeground)
    val sampledForeground = contrast?.foreground
    val labelColor = sampledForeground ?: foreground
    val neutralCompactGlyph = searchTab?.id == selectedId
    val labelFade = if (collapseProgress != null && bottomBarMaterial) remember {
        Modifier.graphicsLayer { alpha = GlassBarCollapsePolicy.tabLabelAlpha(liveProgress.value()) }
    } else Modifier
    // The visible and refraction rows share only the latest layout for each current tab.
    // Keep BasicText in the visible row so its semantics and font invalidation stay native.
    val labelLayouts = if (collapseProgress != null) remember(
        tabs, style, labelColor, LocalConfiguration.current, LocalDensity.current,
        LocalLayoutDirection.current, LocalFontFamilyResolver.current,
    ) { HashMap<Int, Pair<Constraints, TextLayoutResult>>() } else null
    // A menu replacement must discard gestures whose indices refer to the old menu.
    key(tabs.map { it.id }, rejectedSelection) {
        val selection = remember { { confirmedIndex.value } }
        Box(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxWidth().height(panelHeight).align(Alignment.TopStart)) {
                val tabContent: @Composable RowScope.(Boolean, Boolean) -> Unit = { refraction, searchSeparated ->
                    tabs.forEach { tab ->
                        if (searchSeparated && tab.id == searchTab?.id) {
                            // Retain the weighted slot while the glass/icon move independently.
                            // Removing this child makes the 4-tab row jump back to 5 slots at p=0.
                            LiquidBottomTab(onClick = null) { Box(Modifier.size(1.dp)) }
                            return@forEach
                        }
                        val exposed = !refraction && expandedInteractive && !(absorbingTabs && searchSeparated)
                        LiquidBottomTab(
                            shape = GlassCollapseShapes.capsule(collapseProgress != null),
                            onClick = if (exposed && tab.enabled) { { request(tab) } } else null,
                            modifier = if (!exposed) Modifier.clearAndSetSemantics {} else Modifier.semantics {
                                selected = tab.id == selectedId
                                contentDescription = tab.title
                                if (!tab.enabled) disabled()
                            },
                        ) {
                            if (bottomBarMaterial || tab.icon != null) {
                                NavigationIcon(tab.icon, if (refraction) null else sampledForeground)
                            }
                            if (style == GlassNavigationStyle.Stacked || tab.icon == null) {
                                val textStyle = TextStyle(color = labelColor,
                                    fontSize = if (style == GlassNavigationStyle.Stacked) 11.sp else 14.sp)
                                if (labelLayouts == null) BasicText(tab.title, modifier = labelFade, style = textStyle,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                else NavigationLabel(tab.id, tab.title, textStyle, labelLayouts, refraction, labelFade)
                            }
                        }
                    }
                }
                LiquidBottomTabs(
                    selectedTabIndex = selection,
                    // The drag path navigates too, so it takes the same gate as the tap path.
                    onTabSelected = { i ->
                        if (expandedInteractive) tabs.getOrNull(i)?.let { if (it.id != confirmedId.value) request(it) }
                    },
                    onSelectedTabClick = { i -> if (expandedInteractive) tabs.getOrNull(i)?.let(::request) },
                    isTabEnabled = { i -> tabs.getOrNull(i)?.enabled == true },
                    backdrop = backdrop,
                    tabsCount = tabs.size,
                    accentOverride = accent,
                    panelHeight = panelHeight,
                    panelBlur = panelBlur,
                    leadingWidth = if (onDrawer == null) 0.dp else panelHeight - 8.dp,
                    leadingContent = onDrawer?.let { open -> {
                        Box(Modifier.width(panelHeight - 8.dp).fillMaxHeight()
                            .semantics { contentDescription = drawerDescription }
                            .clickable(onClick = open), contentAlignment = Alignment.Center) {
                            NavigationIcon(drawerIcon, sampledForeground)
                        }
                    } },
                    collapseProgress = progress,
                    optimizeCollapseRendering = collapseProgress != null,
                    // Always present: the withdrawn capsule is the only way back, so it needs a
                    // face and a tap target whether or not search could be detached.
                    compactContent = {
                        // The moving active face already survives at the compact centre. Keep
                        // this existing slot as an input target without painting a second glyph.
                        if (!absorbingTabs) CompactSelectionGlyph(tabs, selectedId, searchTab, accent, labelColor)
                    },
                    onExpandRequest = onExpandRequest,
                    collapseReboundScale = collapseReboundScale,
                    expandReboundScale = expandReboundScale,
                    onSampleMaterial = contrast?.sampleMaterial,
                    sampleCompactForeground = neutralCompactGlyph,
                    refractionContent = if (labelLayouts != null) { { separated -> tabContent.invoke(this, true, separated) } } else null,
                    bottomBarMaterial = bottomBarMaterial,
                    detachedSearchContent = searchTab?.let { tab -> { labelAlpha ->
                        MovingSearchFace(tab, selectedId == tab.id, labelColor, accent, labelAlpha) { request(tab) }
                    } },
                    collapsingTabs = if (absorbingTabs) { { controls ->
                        AbsorbingNavigationTabs(tabs, selectedId, foreground, accent, controls,
                            progress = { liveProgress.value() }, interactive = expandedInteractive,
                            onSelect = ::request)
                    } } else null,
                ) { separated ->
                    tabContent.invoke(this, false, separated)
                }
            }
        }
    }
}

/** Ordinary faces keep their own trajectories and are revealed/covered by the moving active face. */
@Composable
private fun AbsorbingNavigationTabs(
    tabs: List<GlassTab>,
    selectedId: Int,
    foreground: Color,
    accent: Color,
    controls: () -> GlassBarControls,
    progress: () -> Float,
    interactive: Boolean,
    onSelect: (GlassTab) -> Unit,
) {
    val faces = remember(tabs) { tabs.dropLast(1) }
    // When search owns selection, retain the same unaccented first destination as the compact bar.
    val active = faces.indexOfFirst { it.id == selectedId }.coerceAtLeast(0)
    val labelAlpha = remember(progress) { { GlassBarCollapsePolicy.tabLabelAlpha(progress()) } }
    Layout(
        modifier = Modifier.fillMaxSize(),
        content = {
            faces.forEachIndexed { index, tab ->
                key(tab.id) {
                    MovingSearchFace(tab, selectedId == tab.id, foreground, accent, labelAlpha,
                        modifier = Modifier.tabOcclusion(index, active, tabs.size, controls, progress),
                        interactive = interactive, horizontalPadding = 0.dp, onSelect = { onSelect(tab) })
                }
            }
        },
    ) { measurables, constraints ->
        val frame = controls()
        val cell = GlassTabGeometry(constraints.maxWidth.toFloat(), 4.dp.toPx(), 0f, tabs.size).tabWidth
        val faceWidth = minOf(cell, frame.capsuleWidth).roundToInt().coerceAtLeast(1)
        val faceHeight = frame.height.roundToInt().coerceAtLeast(1)
        val placeables = measurables.map { it.measure(Constraints.fixed(faceWidth, faceHeight)) }
        val motion = GlassTabAbsorption.motions(frame, density, tabs.size, active, progress())
        layout(constraints.maxWidth, constraints.maxHeight) {
            placeables.forEachIndexed { index, face ->
                val item = motion[index]
                face.placeRelative((item.centerX - face.width / 2f).roundToInt(),
                    frame.top.roundToInt(), zIndex = if (index == active) 1f else 0f)
            }
        }
    }
}

/** Apply coverage to drawing and hit testing without moving, scaling or fading the ordinary face. */
private fun Modifier.tabOcclusion(
    index: Int,
    active: Int,
    tabsCount: Int,
    controls: () -> GlassBarControls,
    progress: () -> Float,
): Modifier = graphicsLayer {
    if (size.width > 0f && size.height > 0f) {
        val frame = controls()
        val motion = GlassTabAbsorption.motions(frame, density, tabsCount, active, progress())
        shape = TabOcclusionShape(
            sourceLeft = (motion[index].centerX - size.width / 2f).roundToInt().toFloat(),
            activeLeft = (motion[active].centerX - size.width / 2f).roundToInt().toFloat(),
            capsuleWidth = frame.capsuleWidth,
            capsuleHeight = frame.height,
            capsuleTop = frame.top - frame.top.roundToInt(),
            side = index.compareTo(active),
        )
        clip = true
    } else {
        shape = RectangleShape
        clip = false
    }
}

/** The active pill's curved leading edge also covers its swept trail; expansion unwinds the trail. */
private class TabOcclusionShape(
    val sourceLeft: Float,
    val activeLeft: Float,
    val capsuleWidth: Float,
    val capsuleHeight: Float,
    val capsuleTop: Float,
    val side: Int,
) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val rtl = layoutDirection == LayoutDirection.Rtl
        fun localLeft(left: Float, right: Float): Float =
            if (rtl) sourceLeft + size.width - right else left - sourceLeft
        val bodyLeft = localLeft(0f, capsuleWidth)
        val bodyRadius = CornerRadius(minOf(capsuleWidth, capsuleHeight) / 2f)
        val body = Path().apply {
            addRoundRect(RoundRect(bodyLeft, capsuleTop, bodyLeft + capsuleWidth,
                capsuleTop + capsuleHeight, topLeftCornerRadius = bodyRadius,
                topRightCornerRadius = bodyRadius, bottomRightCornerRadius = bodyRadius,
                bottomLeftCornerRadius = bodyRadius))
        }
        val face = Path().apply { addRect(Rect(0f, 0f, size.width, size.height)) }
        val visible = Path.combine(PathOperation.Intersect, face, body)
        if (side == 0) return Outline.Generic(visible)

        // Left neighbours are covered from their right; right neighbours are covered from
        // their left as the glass's own contraction brings their cells back. Their centres
        // never interpolate towards active, and no ordinary icon acquires a fade or scale.
        val left = if (side < 0) activeLeft else minOf(0f, activeLeft)
        val right = if (side < 0) maxOf(capsuleWidth, activeLeft + size.width) else activeLeft + size.width
        val coverLeft = localLeft(left, right)
        val roundedLeft = (side < 0) != rtl
        val radius = CornerRadius(size.minDimension / 2f)
        val cover = Path().apply {
            addRoundRect(RoundRect(coverLeft, 0f, coverLeft + right - left, size.height,
                topLeftCornerRadius = if (roundedLeft) radius else CornerRadius.Zero,
                topRightCornerRadius = if (roundedLeft) CornerRadius.Zero else radius,
                bottomRightCornerRadius = if (roundedLeft) CornerRadius.Zero else radius,
                bottomLeftCornerRadius = if (roundedLeft) radius else CornerRadius.Zero))
        }
        return Outline.Generic(Path.combine(PathOperation.Difference, visible, cover))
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
    modifier: Modifier = Modifier,
) {
    if (!refraction) {
        val measured = remember(title, textStyle) { arrayOfNulls<TextLayoutResult>(1) }
        BasicText(title, style = textStyle, maxLines = 1, overflow = TextOverflow.Ellipsis,
            onTextLayout = { measured[0] = it },
            modifier = modifier.layout { measurable, constraints ->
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
        modifier = modifier,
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

@Composable
private fun MovingSearchFace(
    tab: GlassTab,
    selected: Boolean,
    foreground: Color,
    accent: Color,
    labelAlpha: () -> Float,
    modifier: Modifier = Modifier,
    interactive: Boolean = true,
    horizontalPadding: Dp = 4.dp,
    onSelect: () -> Unit,
) {
    val resources = LocalContext.current.resources
    val icon = remember(tab.icon, selected, accent) {
        val source = tab.icon
        if (!selected) source
        else {
            val copy = source?.constantState?.newDrawable(resources)?.mutate()
            copy?.setTint(accent.toArgb())
            copy ?: source
        }
    }
    Layout(
        modifier = modifier.fillMaxSize()
            .clip(GlassCollapseShapes.capsule(true))
            .then(if (interactive) Modifier
                .clickable(enabled = tab.enabled, role = Role.Tab, onClick = onSelect)
                .semantics { contentDescription = tab.title; this.selected = selected }
            else Modifier.clearAndSetSemantics {})
            .drawBehind {
                val shadeAlpha = if (selected) labelAlpha() * 0.1f else 0f
                val inset = 4.dp.toPx()
                if (shadeAlpha > 0f && size.minDimension > 2f * inset) {
                    // The moving face already occupies the tab's full weighted width. Its initial
                    // selection must match the original thumb, which only has a vertical inset.
                    val inner = Size(size.width, size.height - 2f * inset)
                    drawRoundRect(foreground.copy(alpha = shadeAlpha), Offset(0f, inset), inner,
                        CornerRadius(inner.minDimension / 2f))
                }
            }
            .padding(horizontal = horizontalPadding),
        content = {
            NavigationIcon(icon, if (selected) accent else foreground)
            BasicText(tab.title,
                Modifier.clearAndSetSemantics {}.graphicsLayer { alpha = labelAlpha() },
                TextStyle(color = if (selected) accent else foreground, fontSize = 11.sp),
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        },
    ) { measurables, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val glyph = measurables[0].measure(loose)
        val reveal = labelAlpha()
        val label = if (reveal > 0f) measurables[1].measure(loose) else null
        val gap = 2.dp.roundToPx()
        val glyphY = ((constraints.maxHeight - glyph.height - (label?.let { it.height + gap } ?: 0) * reveal) / 2f)
            .roundToInt().coerceAtLeast(0)
        layout(constraints.maxWidth, constraints.maxHeight) {
            glyph.placeRelative((constraints.maxWidth - glyph.width) / 2, glyphY)
            label?.let {
                it.placeRelative((constraints.maxWidth - it.width) / 2, glyphY + glyph.height + gap)
            }
        }
    }
}

/**
 * The withdrawn capsule's face: the selected tab's glyph, so the user can still tell where they
 * are. Only when the selected tab is the detached search does it fall back to the first tab's glyph
 * and drop the accent. The glyph is **copied** before it is tinted, since a `Drawable`'s
 * tint belongs to the drawable and would repaint the expanded tab row.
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
