/*
 * Derived from AndroidLiquidGlass / Backdrop 2.0.1
 * (https://github.com/Kyant0/AndroidLiquidGlass), commit
 * 65ab177e90e5c1d8c62e70cf7755841982da65f6, Apache License 2.0.
 * Changed by AM++: optional host accent, tap-only native reselection, free thumb dragging with
 * multi-finger hand-over, a panel highlight pinned to the thumb's centre (the reference draws
 * the same light a row inset to the left), and a scroll-collapse progress that animates the
 * panel's width/height and swaps the tab row for a compact face. Every collapse parameter
 * defaults to the expanded bar. Collapse hosts retain material modifiers,
 * read continuous geometry during layout/drawing, reserve expanded effect-layer bounds,
 * avoid redundant offscreen clipping, suspend the unused refraction source layout, and
 * accept an optional refraction row that can reuse the visible labels' text layouts.
 * The Glasmio Regular panel exports its completed face to the native Tab lens.
 * The accent row only records its glyphs and can reuse the visible text layouts.
 * See backdrop/UPSTREAM.md and THIRD_PARTY_NOTICES.md.
 */

package com.kyant.backdrop.catalog.components

import android.os.Build
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.EaseOut
import androidx.compose.animation.core.spring
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.neverEqualPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.Matrix
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.unit.Constraints
import com.kyant.backdrop.regular.nativeTabBarIndicator
import com.kyant.backdrop.regular.tabBarIdleTint
import dev.amenhancer.glass.GlassPressGeometry
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastCoerceIn
import androidx.compose.ui.util.fastFirstOrNull
import androidx.compose.ui.util.fastRoundToInt
import androidx.compose.ui.util.lerp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.ViewBackdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberCombinedBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.catalog.utils.DampedDragAnimation
import com.kyant.backdrop.catalog.utils.InteractiveHighlight
import com.kyant.backdrop.regular.regularGlass
import dev.amenhancer.glass.GlassPolicy
import dev.amenhancer.glass.collapseSize
import dev.amenhancer.glass.collapseAlpha
import dev.amenhancer.glass.clearSemanticsWhen
import dev.amenhancer.glass.GlassCollapseShapes
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.sign

@Composable
fun LiquidBottomTabs(
    selectedTabIndex: () -> Int,
    onTabSelected: (index: Int) -> Unit,
    backdrop: Backdrop,
    tabsCount: Int,
    modifier: Modifier = Modifier,
    accentOverride: Color = Color.Unspecified,
    onSelectedTabClick: ((Int) -> Unit)? = null,
    isTabEnabled: (Int) -> Boolean = { true },
    panelHeight: androidx.compose.ui.unit.Dp = 64f.dp,
    diffusion: Float = GlassPolicy.DIFFUSION,
    clear: Boolean = false,
    leadingWidth: androidx.compose.ui.unit.Dp = 0f.dp,
    leadingContent: (@Composable RowScope.() -> Unit)? = null,
    /** AM++ scroll collapse: 0 = expanded bar, 1 = collapsed capsule. */
    collapseProgress: () -> Float = { 0f },
    /** AM++: drawn in place of the tab row once the capsule has withdrawn. */
    compactContent: (@Composable () -> Unit)? = null,
    /** AM++: the collapsed capsule is the only way back, so it must accept the tap. */
    onExpandRequest: (() -> Unit)? = null,
    /**
     * AM++: user-set rebound amplitudes, as fractions of each spring's own overshoot. Both collapsed
     * side buttons share this pair so they cannot animate differently. [collapseReboundScale] is the
     * collapse direction (the visible Q-bounce); [expandReboundScale] is the return direction, where
     * the overshoot makes each button grow back **towards the mini player**.
     */
    collapseReboundScale: Float = 1f,
    expandReboundScale: Float = 1f,
    /** Collapse-capable hosts reserve transition backing and suspend the withdrawn source. */
    optimizeCollapseRendering: Boolean = false,
    onSampleMaterial: (DrawScope.(Long, DrawScope.() -> Unit) -> Unit)? = null,
    sampleCompactForeground: Boolean = false,
    /** Complete recording-only accent row, including any leading slot. */
    refractionContent: (@Composable RowScope.() -> Unit)? = null,
    content: @Composable RowScope.(idleAccentIndex: Int?) -> Unit
) {
    // AM++: preserve Apple's reselect action without changing drag/animation behavior.
    val selectedTabClick = androidx.compose.runtime.rememberUpdatedState(onSelectedTabClick)
    val isLightTheme = !isSystemInDarkTheme()
    // AM++: allow the host accent without changing material or animation.
    val accentColor = if (accentOverride != Color.Unspecified) accentOverride else
        if (isLightTheme) Color(0xFF0088FF)
        else Color(0xFF0091FF)
    val tabsBackdrop = rememberLayerBackdrop()
    val panelBackdrop = rememberLayerBackdrop()

    val density = LocalDensity.current
    val animationScope = rememberCoroutineScope()
    val offsetAnimation = remember { Animatable(0f) }
    val squeeze = with(density) { 4f.dp.toPx() }
    val panelInset = with(density) { 4f.dp.toPx() }

    // AM++: the squeeze nudge is read by both the panel layer and the highlight, so it lives
    // in one place and is evaluated against whichever width is being drawn.
    fun squeezeOffset(width: Float): Float {
        if (!width.isFinite() || width <= 0f) return 0f
        val fraction = (offsetAnimation.value / width).fastCoerceIn(-1f, 1f)
        return squeeze * fraction.sign * EaseOut.transform(abs(fraction))
    }

    // AM++: the light is part of the control rather than a spot beside it, so it is placed on
    // the glass thumb's centre and rides it wherever it goes. The thumb's geometry only exists
    // inside the box scope below, so the two are wired together through this coupling.
    val highlightAnchor = remember { PillCentre() }
    val freeDragBridge = remember { FreeDragBridge() }

    /**
     * AM++: whether the tab-drag gesture may exist **at all**, rather than merely being inactive.
     *
     * `freeDragBridge.modifier` is a `pointerInput` on the fillMaxWidth row box, and Compose
     * reports a pointer that lands on any pointer-input node as handled even when that node does
     * not consume it. The collapsed mini player sinks into that band, so the node has to be
     * **absent** while the row owns no drag. The gate is a `derivedStateOf` over the progress
     * lambda, so this scope recomposes when the gate flips and not on every animation frame.
     */
    val collapseProgressState = rememberUpdatedState(collapseProgress)
    val dragEnabled by remember {
        derivedStateOf {
            dev.amenhancer.glass.GlassBarCollapsePolicy.dragEnabled(collapseProgressState.value())
        }
    }

    BoxWithConstraints(
        // AM++ scroll collapse: the box is pinned to the *expanded* bar height so the panel can
        // withdraw inside it, and `constraints.maxWidth` stays the expanded row width the panel
        // interpolates away from. The alignment stays `CenterStart` as in the reference.
        //
        // AM++: the drag gesture exists only while the row owns it; its full-width hit region
        // would otherwise cover the collapsed mini player.
        modifier.then(if (dragEnabled) freeDragBridge.modifier else Modifier)
            .fillMaxWidth().height(panelHeight),
        contentAlignment = Alignment.CenterStart
    ) {
        val leadingPx = with(density) { if (leadingContent == null) 0f else leadingWidth.toPx() }
        // AM++ scroll collapse. The unclamped value drives geometry so the expand spring's
        // overshoot stays visible; the clamped value drives alpha and input gating, where a
        // value outside [0, 1] would be invalid.
        val expandedWidthPx = constraints.maxWidth.toFloat()
        val expandedPanelHeightPx = with(density) { panelHeight.toPx() }
        val controlPx = with(density) { dev.amenhancer.glass.GlassBarCollapsePolicy.CONTROL_DP.dp.toPx() }
        // The panel's width, height and bottom-anchored placement come from the shared entry point,
        // the one the host's native touch hit test calls, so the drawn capsule and the region that
        // answers for it cannot drift apart.
        fun frame(progress: Float): CollapseFrame {
            val controls = dev.amenhancer.glass.GlassBarCollapseLayout.controls(
                rowWidthPx = expandedWidthPx,
                rowHeightPx = expandedPanelHeightPx,
                density = density.density,
                tabsCount = tabsCount,
                progress = progress,
                collapseReboundScale = collapseReboundScale,
                expandReboundScale = expandReboundScale,
                leadingWidthPx = leadingPx,
            )
            // Cells follow clamped travel; the material alone carries the rebound.
            val restingWidthPx = dev.amenhancer.glass.GlassBarCollapsePolicy.lerp(
                expandedWidthPx, controlPx,
                dev.amenhancer.glass.GlassBarCollapsePolicy.progress(progress),
            )
            val collapseDropPx = controls.top - (expandedPanelHeightPx - controls.height) / 2f
            val expandedContentAlpha = dev.amenhancer.glass.GlassBarCollapsePolicy.expandedContentAlpha(progress)
            val compactContentAlpha = dev.amenhancer.glass.GlassBarCollapsePolicy.compactContentAlpha(progress)
            val geometry = dev.amenhancer.glass.GlassTabGeometry(restingWidthPx, panelInset, leadingPx, tabsCount)
            return CollapseFrame(progress, controls, restingWidthPx, geometry, collapseDropPx,
                expandedContentAlpha, compactContentAlpha)
        }
        val readFrame: () -> CollapseFrame = if (optimizeCollapseRendering) {
            val state = remember(expandedWidthPx, expandedPanelHeightPx, density, tabsCount,
                leadingPx, collapseReboundScale, expandReboundScale) {
                derivedStateOf { frame(collapseProgressState.value()) }
            }
            remember(state) { { state.value } }
        } else {
            val current = frame(collapseProgress())
            remember(current) { { current } }
        }
        val gates = remember(readFrame) {
            derivedStateOf {
                val current = readFrame()
                CollapseGates(current.expandedAlpha > 0.001f, current.compactAlpha > 0.001f)
            }
        }
        val movingSemantics = if (optimizeCollapseRendering) {
            val moving = remember {
                derivedStateOf {
                    val progress = collapseProgressState.value()
                    progress != 0f && progress != 1f
                }
            }
            Modifier.clearSemanticsWhen(moving)
        } else Modifier
        val expandedCellLayouts = remember(optimizeCollapseRendering, expandedWidthPx, expandedPanelHeightPx, density, leadingPx, tabsCount) {
            if (optimizeCollapseRendering) with(density) {
                val inset = 4.dp.roundToPx() * 2
                val rowWidth = minOf(expandedWidthPx.fastRoundToInt() - inset, (expandedWidthPx - 8.dp.toPx()).fastRoundToInt())
                val rowHeight = (expandedPanelHeightPx.fastRoundToInt() - inset).coerceAtLeast(0)
                val tabSpace = (rowWidth - leadingPx.fastRoundToInt()).coerceAtLeast(0)
                val cellWidth = (tabSpace.toFloat() / tabsCount).fastRoundToInt()
                val remainder = tabSpace - cellWidth * tabsCount
                // Match Row's even weights and pixel remainder at the expanded endpoint.
                List(tabsCount) { index ->
                    val width = cellWidth + if (index < abs(remainder)) remainder.sign else 0
                    Modifier.layout { measurable, constraints ->
                        val viewportWidth = constraints.maxWidth
                        val viewportHeight = constraints.maxHeight
                        val child = measurable.measure(Constraints.fixed(width, rowHeight))
                        // The moving cell owns clipping and input; its text keeps the expanded constraints.
                        layout(viewportWidth, viewportHeight) {
                            child.placeRelative((viewportWidth - width) / 2, (viewportHeight - rowHeight) / 2)
                        }
                    }
                }
            } else emptyList()
        }
        val panelLayerSize = if (optimizeCollapseRendering) with(density) {
            val policy = dev.amenhancer.glass.GlassBarCollapsePolicy
            // Reserve the required height of the expand rebound as well as the resting panel.
            val maxHeight = policy.capsuleHeight(expandedPanelHeightPx, controlPx, -policy.SPRING_OVERSHOOT_LIMIT)
            IntSize(
                (expandedWidthPx + policy.GAP_DP * density.density).toDp().roundToPx(),
                maxHeight.toDp().roundToPx(),
            )
        } else IntSize.Zero
        val selectionLayerSize = if (optimizeCollapseRendering) IntSize(
            dev.amenhancer.glass.GlassTabGeometry(expandedWidthPx, panelInset, leadingPx, tabsCount)
                .tabWidth.fastRoundToInt().coerceAtLeast(1),
            (expandedPanelHeightPx - 8f * density.density).fastRoundToInt().coerceAtLeast(0),
        ) else IntSize.Zero

        val panelOffsetState = remember(density, readFrame) {
            derivedStateOf { squeezeOffset(readFrame().restingWidth) }
        }
        val readPanelOffset = remember(panelOffsetState) { { panelOffsetState.value } }

        val isLtr = LocalLayoutDirection.current == LayoutDirection.Ltr
        // The first composition can be the 1px warm-up host. Gestures must use the current
        // measured slot, never the width captured when the animation object was constructed.
        val liveGeometry = rememberUpdatedState(readFrame)
        val liveIsLtr = rememberUpdatedState(isLtr)
        var currentIndex by remember(selectedTabIndex) {
            mutableIntStateOf(selectedTabIndex())
        }
        val shape = remember(optimizeCollapseRendering) { { GlassCollapseShapes.capsule(optimizeCollapseRendering) } }
        val interactiveHighlight = remember(animationScope, density, expandedWidthPx, expandedPanelHeightPx) {
            InteractiveHighlight(
                animationScope,
                position = { size, _ -> Offset(highlightAnchor.x(), size.height / 2f) },
                flexLongSizeDp = {
                    val t = collapseProgressState.value().coerceIn(0f, 1f)
                    lerp(maxOf(expandedWidthPx, expandedPanelHeightPx), controlPx, t) / density.density
                },
            )
        }
        val liveHighlight = rememberUpdatedState(interactiveHighlight)
        val tabSize = rememberUpdatedState {
            val frame = liveGeometry.value()
            Size(frame.geometry.tabWidth / density.density,
                frame.controls.height / density.density - 8f)
        }
        val dampedDragAnimation = remember(animationScope) {
            DampedDragAnimation(
                animationScope = animationScope,
                initialValue = selectedTabIndex().toFloat(),
                valueRange = 0f..(tabsCount - 1).toFloat(),
                visibilityThreshold = 0.001f,
                initialScale = 1f,
                onTap = { selectedTabClick.value?.invoke(currentIndex) },
                pressedScale = 1f,
                tabSizeDp = { tabSize.value() },
                onDragStarted = {
                    liveHighlight.value.pressAt(Offset.Zero)
                },
                onDragStopped = {
                    liveHighlight.value.releasePress()
                    val targetIndex = targetValue.fastRoundToInt().fastCoerceIn(0, tabsCount - 1)
                    currentIndex = targetIndex
                    animateToValue(targetIndex.toFloat())
                },
                onDrag = { _, dragAmount ->
                    updateValue(liveGeometry.value().geometry.draggedIndex(targetValue, dragAmount.x, liveIsLtr.value))
                    animationScope.launch {
                        offsetAnimation.snapTo(offsetAnimation.value + dragAmount.x)
                    }
                }
            )
        }
        LaunchedEffect(selectedTabIndex) {
            snapshotFlow { selectedTabIndex() }
                .collectLatest { index ->
                    currentIndex = index
                }
        }
        LaunchedEffect(dampedDragAnimation) {
            snapshotFlow { currentIndex }
                .drop(1)
                .collectLatest { index ->
                    dampedDragAnimation.animateToValue(index.toFloat())
                    onTabSelected(index)
                }
        }
        LaunchedEffect(selectedTabIndex()) {
            // Drawer/back navigation changes the native selected ID without a glass gesture.
            currentIndex = selectedTabIndex()
            if (dampedDragAnimation.targetValue != currentIndex.toFloat()) {
                dampedDragAnimation.animateToValue(currentIndex.toFloat())
            }
        }

        // AM++: hand the thumb's live geometry to the highlight built above the box scope.
        highlightAnchor.pillValue = { dampedDragAnimation.value }
        highlightAnchor.panelInset = panelInset + leadingPx
        highlightAnchor.isLtr = isLtr
        // The light must migrate to the panel's own centre as the bar withdraws. Expanded it
        // belongs on the selected tab's cell, which is what `x()` computes; collapsed the panel is a
        // 43dp circle and that cell centre lands near the circle's *left edge*, so the press glow
        // appeared offset from the button. Interpolating on the same progress the geometry uses
        // keeps the light on the glass at every point of the travel.
        highlightAnchor.frame = if (optimizeCollapseRendering) readFrame else null
        freeDragBridge.animation = dampedDragAnimation
        freeDragBridge.panelInset = panelInset + leadingPx
        freeDragBridge.frame = if (optimizeCollapseRendering) readFrame else null
        freeDragBridge.offset = if (optimizeCollapseRendering) readPanelOffset else null
        if (!optimizeCollapseRendering) {
            val current = readFrame()
            val collapseRaw = current.progress
            val restingWidthPx = current.restingWidth
            val tabWidth = current.geometry.tabWidth
            val panelOffset = readPanelOffset()
            highlightAnchor.panelWidth = restingWidthPx
            highlightAnchor.tabWidth = tabWidth
            highlightAnchor.collapse = collapseRaw
            freeDragBridge.tabWidth = tabWidth
            freeDragBridge.panelWidth = restingWidthPx
            freeDragBridge.panelOffset = panelOffset
        }
        freeDragBridge.tabsCount = tabsCount
        freeDragBridge.isLtr = isLtr
        freeDragBridge.isTabEnabled = isTabEnabled
        // A withdrawn capsule must not keep owning the row's touches.
        freeDragBridge.enabled = dragEnabled
        freeDragBridge.onCanceled = {
            interactiveHighlight.releasePress()
            animationScope.launch { offsetAnimation.animateTo(0f, spring(1f, 300f, 0.5f)) }
        }

        val tabMotion = remember(dampedDragAnimation, offsetAnimation) {
            derivedStateOf {
                dampedDragAnimation.isInMotion || offsetAnimation.isRunning || offsetAnimation.value != 0f
            }
        }
        val lensActive = tabMotion.value && gates.value.expandedVisible
        val lensDrawState = rememberUpdatedState(lensActive)
        val idleAccentIndex = if (!lensActive) dampedDragAnimation.value.fastRoundToInt() else null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && backdrop is ViewBackdrop) {
            DisposableEffect(backdrop, tabMotion, interactiveHighlight) {
                backdrop.tabMotion = { tabMotion.value || interactiveHighlight.isInteracting }
                onDispose { backdrop.tabMotion = null }
            }
        }
        val sampleMaterial: (DrawScope.(Long, DrawScope.() -> Unit) -> Unit)? = if (optimizeCollapseRendering) {
            remember(onSampleMaterial, gates, sampleCompactForeground) {
                onSampleMaterial?.let { sample ->
                    { revision, replay ->
                        val visibility = gates.value
                        if (visibility.expandedVisible || (sampleCompactForeground && visibility.compactVisible)) {
                            sample(revision, replay)
                        }
                    }
                }
            }
        } else onSampleMaterial.takeIf {
            val visibility = gates.value
            visibility.expandedVisible || (sampleCompactForeground && visibility.compactVisible)
        }
        val panelScale = remember(readFrame, density, expandedWidthPx, expandedPanelHeightPx, controlPx, interactiveHighlight) {
            {
                GlassPressGeometry.platterScale(Size(expandedWidthPx, expandedPanelHeightPx), controlPx,
                    density.density, readFrame().progress, interactiveHighlight.pressProgress)
            }
        }
        val panelPressLayer: GraphicsLayerScope.() -> Unit = remember(panelScale) {
            {
                val scale = panelScale()
                scaleX = scale
                scaleY = scale
            }
        }
        val panelMaterial = remember(backdrop, diffusion, clear, isLightTheme, shape,
            panelLayerSize, lensActive, sampleMaterial, interactiveHighlight, panelPressLayer) {
            Modifier.regularGlass(
                backdrop = backdrop,
                shape = shape,
                diffusion = diffusion,
                clear = clear,
                isDark = !isLightTheme,
                minLayerSize = panelLayerSize,
                layerBlock = panelPressLayer,
                exportedBackdrop = panelBackdrop.takeIf { lensActive },
                pressGlow = interactiveHighlight.sampleGlow,
                onSampleMaterial = sampleMaterial,
            )
        }
        var visibleCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null, neverEqualPolicy()) }
        var thumbCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null, neverEqualPolicy()) }
        val lensOffset = remember(readFrame, readPanelOffset, dampedDragAnimation, isLtr, panelScale) {
            {
                val frame = readFrame()
                val center = frame.geometry.thumbOffset(dampedDragAnimation.value.coerceIn(0f, (tabsCount - 1f)), isLtr) +
                    frame.geometry.tabWidth / 2f + panelInset
                val drift = dampedDragAnimation.flexDriftDp.coerceIn(-8f, 8f) * density.density *
                    if (isLtr) 1f else -1f
                val halfPanel = frame.controls.capsuleWidth / 2f
                val panelCenter = if (isLtr) halfPanel else frame.geometry.panelWidth - halfPanel
                center + readPanelOffset() + (center - panelCenter) * (panelScale() - 1f) + drift
            }
        }
        val visibleSelection = remember(shape, lensOffset, dampedDragAnimation, gates, isLightTheme) {
            val path = Path()
            val matrix = Matrix()
            Modifier.onPlaced { visibleCoordinates = it }.drawWithContent {
                val labels = visibleCoordinates
                val thumb = thumbCoordinates
                if (!gates.value.expandedVisible || labels?.isAttached != true || thumb?.isAttached != true) {
                    drawContent()
                } else {
                    // Observe the motion that updates the coordinator's layer matrix.
                    dampedDragAnimation.pressProgress
                    panelScale()
                    lensOffset()
                    dampedDragAnimation.scaleX
                    dampedDragAnimation.scaleY
                    matrix.reset()
                    labels.transformFrom(thumb, matrix)
                    val outlineSize = Size(thumb.size.width.toFloat(), thumb.size.height.toFloat())
                    val outline = shape().createOutline(outlineSize, layoutDirection, this)
                    if (lensDrawState.value) {
                        path.reset()
                        path.addOutline(outline)
                        path.transform(matrix)
                        clipPath(path, ClipOp.Difference) { this@drawWithContent.drawContent() }
                    } else {
                        // The same measured thumb supplies the fallback shape and placement.
                        withTransform({ transform(matrix) }) { drawOutline(outline, tabBarIdleTint(!isLightTheme)) }
                        drawContent()
                    }
                }
            }
        }
        val expandedLayout = remember(optimizeCollapseRendering, gates) {
            if (optimizeCollapseRendering) Modifier.placeWhen { gates.value.expandedVisible } else Modifier
        }
        val compactLayout = remember(optimizeCollapseRendering, gates) {
            if (optimizeCollapseRendering) Modifier.placeWhen { gates.value.compactVisible } else Modifier
        }

        Row(
            Modifier
                .graphicsLayer {
                    // The capsule is anchored to the row's start edge and only its end edge travels,
                    // so the whole expand rebound shows up on the side facing the mini player.
                    translationX = readPanelOffset()
                    translationY = readFrame().drop
                }
                .then(panelMaterial)
                // Required sizing preserves the outward rebound beyond incoming constraints.
                // The shared policy bounds it to the gap; GlassHostView provides drawing bleed.
                .collapseSize(optimizeCollapseRendering, density, required = true,
                    heightPx = { readFrame().controls.height })
                .collapseSize(optimizeCollapseRendering, density, required = true,
                    widthPx = { readFrame().controls.capsuleWidth })
                .padding(4f.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Only the cells fade, on the clamped resting width minus the panel's 4dp insets.
            // They must not stretch with the backplate's rebound.
            Row(
                Modifier.then(expandedLayout)
                    .then(movingSemantics)
                    .collapseSize(optimizeCollapseRendering, density, widthPx = { readFrame().restingWidth - 8f * density.density })
                    .fillMaxHeight()
                    .collapseAlpha(optimizeCollapseRendering) { readFrame().expandedAlpha }
                    .then(visibleSelection),
                verticalAlignment = Alignment.CenterVertically,
                content = {
                    leadingContent?.invoke(this)
                    CompositionLocalProvider(LocalLiquidBottomTabContentLayouts provides expandedCellLayouts) {
                        content(idleAccentIndex)
                    }
                }
            )
        }

        if (lensActive) CompositionLocalProvider(
            LocalLiquidBottomTabScale provides {
                lerp(1f, 1.16f, dampedDragAnimation.pressProgress)
            },
            LocalLiquidBottomTabContentLayouts provides expandedCellLayouts,
        ) {
            Row(
                Modifier
                    .then(expandedLayout)
                    .clearAndSetSemantics { hideFromAccessibility() }
                    .graphicsLayer {
                        translationX = readPanelOffset()
                        translationY = readFrame().drop
                        val scale = panelScale()
                        scaleX = scale
                        scaleY = scale
                    }
                    .layerBackdrop(tabsBackdrop, drawOnScreen = false)
                    .clip(GlassCollapseShapes.capsule(optimizeCollapseRendering))
                    // `required*` to match the backplate above: this layer is invisible but is what
                    // the droplet refracts, so a coerced size would refract a strip that no longer
                    // lines up with the glass.
                    .collapseSize(optimizeCollapseRendering, density, required = true,
                        heightPx = { readFrame().controls.height - 8f * density.density })
                    .collapseSize(optimizeCollapseRendering, density, required = true,
                        widthPx = { readFrame().controls.capsuleWidth })
                    .padding(horizontal = 4f.dp)
                    .graphicsLayer(colorFilter = ColorFilter.tint(accentColor)),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // The droplet refracts this layer, so its tabs narrow and fade with the visible row
                // and stay pinned to the resting width.
                Row(
                    Modifier.collapseSize(optimizeCollapseRendering, density,
                        widthPx = { readFrame().restingWidth - 8f * density.density })
                        .fillMaxHeight().collapseAlpha(optimizeCollapseRendering) { readFrame().expandedAlpha },
                    verticalAlignment = Alignment.CenterVertically,
                    content = refractionContent ?: {
                        leadingContent?.invoke(this)
                        content(null)
                    }
                )
            }
        }

        // The selection indicator withdraws with the tab row, including its own shadow.
        if (optimizeCollapseRendering || gates.value.expandedVisible) {
            val selectionBackdrop = rememberCombinedBackdrop(backdrop, panelBackdrop)
            val thumbMaterial = remember(selectionBackdrop, tabsBackdrop, shape, dampedDragAnimation,
                isLightTheme, selectionLayerSize, panelScale, readFrame, lensOffset) {
                Modifier.nativeTabBarIndicator(
                    backdrop = selectionBackdrop,
                    glyphs = tabsBackdrop,
                    shape = shape,
                    liftProgress = { dampedDragAnimation.pressProgress },
                    isDark = !isLightTheme,
                    active = { lensDrawState.value },
                    minLayerSize = selectionLayerSize,
                    observePlacement = {
                        lensOffset()
                        dampedDragAnimation.scaleX
                        dampedDragAnimation.scaleY
                    },
                    layerBlock = {
                        val panel = panelScale()
                        // Bound the actual shadow footprint at the phone island edges.
                        val frame = readFrame()
                        val bleed = GlassPolicy.DEFAULT_GLASS_BLEED_DP.dp.toPx()
                        val center = lensOffset()
                        val availableX = minOf(center, frame.geometry.panelWidth - center) + bleed
                        val availableY = frame.controls.height / 2f + bleed
                        val shadow = 25.dp.toPx()
                        scaleX = minOf(panel * dampedDragAnimation.scaleX, availableX / (size.width / 2f + shadow))
                        scaleY = minOf(panel * dampedDragAnimation.scaleY, availableY / (size.height / 2f + shadow))
                    },
                )
            }
            Box(
                Modifier
                    .then(expandedLayout)
                    .padding(horizontal = 4f.dp)
                    .graphicsLayer {
                        val width = readFrame().geometry.tabWidth.coerceAtLeast(density.density)
                        val leadingEdge = if (isLtr) panelInset else readFrame().geometry.panelWidth - panelInset - width
                        translationX = lensOffset() - width / 2f - leadingEdge
                        translationY = readFrame().drop
                    }
                    // The thumb's width must follow the animated panel: `fillMaxWidth(1f / tabsCount)`
                    // measures against the full box, so it would keep the droplet at its expanded
                    // width while the capsule narrowed. `tabWidth` is the same value whenever no
                    // leading action exists, because `tabWidth = (panelWidth - 2 * inset) / count`
                    // and the 4dp inset is applied on both sides here — exact at progress 0.
                    .collapseSize(optimizeCollapseRendering, density,
                        heightPx = { readFrame().controls.height - 8f * density.density })
                    .collapseSize(optimizeCollapseRendering, density,
                        widthPx = { readFrame().geometry.tabWidth.coerceAtLeast(density.density) })
                    .layout { measurable, constraints ->
                        val width = constraints.maxWidth
                        val height = constraints.maxHeight
                        val lift = (16.dp.toPx() * dampedDragAnimation.pressProgress).fastRoundToInt()
                        val child = measurable.measure(Constraints.fixed(width + lift, height + lift))
                        layout(width, height) { child.place(-lift / 2, -lift / 2) }
                    }
                    .then(thumbMaterial)
                    .onPlaced { thumbCoordinates = it }
            )
        }

        // AM++ scroll collapse: the withdrawn capsule's replacement face. It carries the
        // selected tab's glyph and is the only way back to the expanded bar, so it owns the
        // tap once it is the visible affordance. Drawn above the fading tab row.
        if (compactContent != null && (optimizeCollapseRendering || gates.value.compactVisible)) {
            // Keep the compact face concentric with the backplate and gate its capsule indication.
            val interactive = remember(readFrame) {
                derivedStateOf {
                    dev.amenhancer.glass.GlassBarCollapsePolicy.compactInteractive(readFrame().progress)
                }
            }
            CompactBottomTab(
                Modifier
                    .then(compactLayout)
                    // Share the backplate's CenterStart alignment and bottom-anchoring translation.
                    .collapseSize(optimizeCollapseRendering, density,
                        widthPx = { readFrame().controls.capsuleWidth })
                    .collapseSize(optimizeCollapseRendering, density,
                        heightPx = { readFrame().controls.height })
                    .collapseAlpha(optimizeCollapseRendering) { readFrame().compactAlpha }
                    // The same drop the glass circle gets, so the glyph stays locked to it through
                    // the shrink and the rebound.
                    .graphicsLayer { translationY = readFrame().drop }
                    // Clip before clickable so the indication shares the material's capsule.
                    .clip(GlassCollapseShapes.capsule(optimizeCollapseRendering))
                    .then(movingSemantics),
                interactive = interactive,
                highlight = interactiveHighlight,
                onExpandRequest = onExpandRequest,
                content = compactContent,
            )
        }
    }
}

@Composable
private fun CompactBottomTab(
    modifier: Modifier,
    interactive: State<Boolean>,
    highlight: InteractiveHighlight,
    onExpandRequest: (() -> Unit)?,
    content: @Composable () -> Unit,
) {
    val input = if (onExpandRequest != null && interactive.value) {
        highlight.gestureModifier.clickable(onClick = onExpandRequest)
    } else Modifier
    Box(
        modifier.then(input),
        contentAlignment = Alignment.Center,
    ) { content() }
}

private fun Modifier.placeWhen(visible: () -> Boolean): Modifier = layout { measurable, constraints ->
    if (visible()) {
        val child = measurable.measure(constraints)
        layout(child.width, child.height) { child.placeRelative(0, 0) }
    } else layout(0, 0) {}
}

private data class CollapseFrame(
    val progress: Float,
    val controls: dev.amenhancer.glass.GlassBarControls,
    val restingWidth: Float,
    val geometry: dev.amenhancer.glass.GlassTabGeometry,
    val drop: Float,
    val expandedAlpha: Float,
    val compactAlpha: Float,
)

private data class CollapseGates(
    val expandedVisible: Boolean,
    val compactVisible: Boolean,
)

/** The pressed light reads the same current frame as the panel and its selected thumb. */
private class PillCentre {
    var frame: (() -> CollapseFrame)? = null
    var pillValue: () -> Float = { 0f }
    var panelWidth: Float = 0f
    var panelInset: Float = 0f
    var tabWidth: Float = 0f
    var isLtr: Boolean = true

    /** AM++: 0 = the light sits on the selected tab's cell, 1 = on the panel's own centre. */
    var collapse: Float = 0f

    /**
     * The light's x within the panel.
     *
     * Expanded this is the selected tab's cell centre, which is where the glass thumb is and where
     * the reference draws the light. Collapsed the panel is the 43dp circle and the tab row has
     * faded away entirely, so there is no cell to sit on — and the cell centre would land near the
     * circle's left edge, which is what made the pressed glow look offset from the button. Both
     * ends are blended on the collapse progress so the light tracks the glass through the travel.
     *
     * The result is clamped into the panel, so a stale `tabWidth` during a menu swap cannot push the
     * light outside the glass it belongs to.
     */
    fun x(): Float {
        val current = frame?.invoke()
        val panelWidth = current?.restingWidth ?: this.panelWidth
        val tabWidth = current?.geometry?.tabWidth ?: this.tabWidth
        val t = (current?.progress ?: collapse).coerceIn(0f, 1f)
        val onTab = panelInset + (pillValue() + 0.5f) * tabWidth
        val fromStart = if (isLtr) onTab else panelWidth - onTab
        val centred = panelWidth / 2f
        val blended = fromStart + (centred - fromStart) * t
        return if (panelWidth > 0f) blended.coerceIn(0f, panelWidth) else blended
    }
}

/**
 * AM++: owns every touch on the bar. A pointer that starts on another tab takes the thumb over
 * immediately and drags it freely across the whole bar, while one that starts on the thumb's own
 * tab holds it in place. A second finger landing mid-drag is ignored outright and only inherits
 * the drag when it is still held as the finger in charge lifts.
 */
private class FreeDragBridge {
    var frame: (() -> CollapseFrame)? = null
    var offset: (() -> Float)? = null
    var animation: DampedDragAnimation? = null
    var tabWidth: Float = 0f
    var panelWidth: Float = 0f
    var panelInset: Float = 0f
    var panelOffset: Float = 0f
    var tabsCount: Int = 0
    var isLtr: Boolean = true
    /** AM++: false once the capsule has withdrawn, so it cannot keep owning the row. */
    var enabled: Boolean = true
    var isTabEnabled: (Int) -> Boolean = { true }
    var onCanceled: () -> Unit = {}

    val modifier: Modifier = Modifier.pointerInput(this) {
        awaitEachGesture {
            val down = awaitFirstDown(
                requireUnconsumed = false,
                pass = PointerEventPass.Initial
            )
            if (!enabled) return@awaitEachGesture
            val targetIndex = tabIndexAt(down.position.x)
            val damped = animation
            val originalIndex = damped?.targetValue
                ?.fastRoundToInt()
                ?.fastCoerceIn(0, tabsCount - 1)

            if (
                damped != null &&
                targetIndex != null &&
                originalIndex != null &&
                isTabEnabled(targetIndex)
            ) {
                // A press on the tab the thumb already occupies is a plain hold, so the thumb stays
                // where it is and only follows the finger's motion. A press on any other tab is
                // taken over, and the thumb rides across to that finger instead.
                val grabsInPlace = targetIndex == originalIndex
                // Take ownership at the initial pass so the tab's ordinary clickable cannot
                // finish this sequence before the thumb's own gesture does.
                down.consume()
                damped.onDragStarted.invoke(damped, down.position)
                damped.press()
                if (!grabsInPlace) {
                    damped.updateValue(valueAt(down.position.x))
                }

                var ownerId = down.id
                var ownerPosition = down.position
                var traveled = 0f
                // Handing the drag over moves the thumb, so only a pointer that never changed hands
                // may still count as a plain tap on the tab it started on.
                var handedOff = false
                // Other fingers that land during this drag, oldest first. They are swallowed while
                // the owner holds, and the newest one still held inherits the drag when it lifts.
                val held = mutableListOf<Pair<PointerId, Offset>>()
                var canceled = true
                try {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)

                        for (change in event.changes) {
                            if (change.id == ownerId) continue
                            if (!change.pressed && !change.previousPressed) continue
                            change.consume()
                            when {
                                !change.previousPressed -> {
                                    // A press that lands mid-drag is only a hand-over candidate, and
                                    // only when it targets a tab that may be selected.
                                    if (tabIndexAt(change.position.x)?.let { isTabEnabled(it) } == true) {
                                        held.removeAll { it.first == change.id }
                                        held.add(change.id to change.position)
                                    }
                                }

                                change.pressed -> {
                                    val index = held.indexOfFirst { it.first == change.id }
                                    if (index >= 0) {
                                        held[index] = change.id to change.position
                                    }
                                }

                                else -> held.removeAll { it.first == change.id }
                            }
                        }

                        val change = event.changes.fastFirstOrNull { it.id == ownerId }
                            ?: break
                        change.consume()
                        if (change.changedToUpIgnoreConsumed()) {
                            // Hand the drag over to the newest finger still down. One that already
                            // lifted leaves nothing behind, so the drag simply ends where it is.
                            val next = held.lastOrNull()
                            if (next == null) {
                                canceled = false
                                break
                            }
                            held.removeAt(held.lastIndex)
                            ownerId = next.first
                            ownerPosition = next.second
                            handedOff = true
                            damped.updateValue(valueAt(ownerPosition.x))
                            continue
                        }
                        val dragAmount = change.position - ownerPosition
                        if (dragAmount != Offset.Zero) {
                            if (!handedOff) {
                                traveled += dragAmount.getDistance()
                            }
                            damped.onDrag.invoke(damped, IntSize.Zero, dragAmount)
                        }
                        ownerPosition = change.position
                    }

                    if (!canceled) {
                        val isTap = !handedOff && traveled <= viewConfiguration.touchSlop
                        if (isTap && damped.targetValue.fastRoundToInt().fastCoerceIn(0, tabsCount - 1) != targetIndex) {
                            damped.updateValue(targetIndex.toFloat())
                        }
                        damped.onDragStopped.invoke(damped)
                        // The thumb's own gesture reports a tap the same way: a hold that never moved
                        // beyond the touch slop is the finger pressing and lifting in place.
                        if (grabsInPlace && isTap) {
                            damped.onTap?.invoke()
                        }
                    }
                } finally {
                    // Pointer cancellation and menu disposal must not leave a held lens behind.
                    if (canceled) damped.animateToValue(originalIndex.toFloat())
                    onCanceled()
                    damped.release()
                }
            }
        }
    }

    private fun tabIndexAt(x: Float): Int? {
        val tabWidth = frame?.invoke()?.geometry?.tabWidth ?: this.tabWidth
        if (tabWidth <= 0f) return null
        val contentX = logicalX(x)
        if (contentX < 0f || contentX >= tabWidth * tabsCount) return null
        val visualIndex = (contentX / tabWidth).toInt().fastCoerceIn(0, tabsCount - 1)
        return visualIndex
    }

    private fun valueAt(x: Float): Float =
        ((logicalX(x) / (frame?.invoke()?.geometry?.tabWidth ?: tabWidth)) - 0.5f)
            .fastCoerceIn(0f, (tabsCount - 1).toFloat())

    private fun logicalX(x: Float): Float {
        val panelWidth = frame?.invoke()?.restingWidth ?: this.panelWidth
        val panelOffset = offset?.invoke() ?: this.panelOffset
        return if (isLtr) {
            x - panelOffset - panelInset
        } else {
            panelWidth - x + panelOffset - panelInset
        }
    }
}
