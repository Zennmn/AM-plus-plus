package dev.amenhancer.player

import android.content.Context
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.compose.animation.core.Animatable
import androidx.annotation.RequiresApi
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.Interaction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.regular.transitionGlass
import dev.amenhancer.module.hook.PlaybackMoreAction
import dev.amenhancer.module.i18n.ModuleText
import dev.amenhancer.player.contract.StandalonePlayerChromeGeometry
import dev.amenhancer.player.sheet.GlasmioSheetState
import dev.amenhancer.player.sheet.GlasmioSheetValue
import dev.amenhancer.player.sheet.IosSheetLayout
import dev.amenhancer.player.sheet.IosSheetMotion
import dev.amenhancer.player.sheet.IosSheetPlacement
import dev.amenhancer.player.sheet.IosSheetPresentationMotion
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

@Composable
internal fun PlayerMoreActionsSheet(
    rows: List<PlaybackMoreAction>,
    locale: Locale,
    resources: Context,
    chrome: StandalonePlayerChromeGeometry,
    backdrop: Backdrop?,
    dismissRequested: Boolean,
    onDismissRequest: () -> Unit,
    onClosed: (Int?) -> Unit,
) {
    val sheet = remember { GlasmioSheetState() }
    val scope = rememberCoroutineScope()
    val complete by rememberUpdatedState(onClosed)
    var selection by remember { mutableStateOf<Int?>(null) }
    val closing = dismissRequested || selection != null
    val acceptsGestures by rememberUpdatedState(!closing)
    val density = LocalDensity.current
    val safe = chrome.systemBars
    val cutout = chrome.cutout
    val top = maxOf(safe.top, cutout.top, 0).toFloat()
    val bottom = maxOf(safe.bottom, cutout.bottom, 0).toFloat()
    val left = maxOf(safe.left, cutout.left, 0).toFloat()
    val right = maxOf(safe.right, cutout.right, 0).toFloat()
    val title = ModuleText.PLAYER_MORE_ACTIONS.text(locale = locale)
    val goToAlbum = ModuleText.PLAYER_GO_TO_ALBUM.text(locale = locale)

    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = AbsoluteAlignment.TopLeft) {
        val layout = IosSheetLayout.page(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat(),
            top, left, bottom, right, density.density)
        val anchors = layout.anchors()
        val fullScreen = layout.placement == IosSheetPlacement.FullScreen
        val floating = layout.placement == IosSheetPlacement.Floating
        val width = layout.naturalWidth.roundToInt()
        SideEffect { sheet.updateAnchors(anchors, density.density, top) }
        LaunchedEffect(sheet) { sheet.show() }
        LaunchedEffect(sheet, closing) {
            if (closing) {
                sheet.hide()
                complete(selection)
            } else {
                snapshotFlow { sheet.isVisible }.dropWhile { !it }.first { !it }
                complete(null)
            }
        }

        val large by rememberUpdatedState(anchors.large)
        val scroll = rememberScrollState()
        val nestedScroll = remember(sheet, scroll, scope) {
            MoreSheetScrollConnection(sheet, scope, { large }, { scroll.value }, { acceptsGestures })
        }
        val interactions = remember { MoreSheetDragInteractions() }
        val drag = Modifier.draggable(
            state = rememberDraggableState { sheet.dragBy(it) },
            orientation = Orientation.Vertical,
            enabled = !closing,
            interactionSource = interactions,
            startDragImmediately = sheet.isAnimationRunning,
            onDragStarted = { sheet.beginDrag() },
            onDragStopped = { velocity ->
                if (acceptsGestures) {
                    if (interactions.cancelled) sheet.cancelDrag() else sheet.endDrag(velocity)
                }
            },
        )
        Box(Modifier.matchParentSize().graphicsLayer { alpha = sheet.presentationProgress }
            .background(Color.Black.copy(alpha = .48f))
            .clickable(interactionSource = null, indication = null) { if (!closing) onDismissRequest() }
            .clearAndSetSemantics {})

        val frame = remember(layout, anchors, sheet) {
            derivedStateOf {
                val rest = sheet.presentationDetent?.let(anchors::offsetOf)
                layout.frame(rest ?: if (sheet.hasAnchors) sheet.offset else anchors.hidden, anchors.medium ?: anchors.large)
            }
        }
        val opaqueLarge by remember(layout, anchors, sheet, fullScreen) {
            derivedStateOf {
                if (fullScreen) true
                else {
                    val medium = anchors.medium ?: return@derivedStateOf false
                    val span = medium - layout.fullTop
                    span > 0f && ((medium - (if (sheet.hasAnchors) sheet.offset else anchors.hidden)) / span) > 0.5f
                }
            }
        }
        val glass = remember(sheet) { Animatable(if (fullScreen) 0f else 1f) }
        LaunchedEffect(opaqueLarge, closing) {
            glass.animateTo(
                if (opaqueLarge && !closing) 0f else 1f,
                if (sheet.presentationDetent != null) IosSheetPresentationMotion else IosSheetMotion.springSpec(),
            )
        }
        val height by remember(frame) { derivedStateOf { frame.value.naturalHeight.roundToInt() } }
        val useTransitionGlass = backdrop != null && Build.VERSION.SDK_INT >= 33 && !fullScreen
        val shape = remember(layout.placement, frame, chrome.screenCornerRadiusPx, density) {
            derivedStateOf {
                when (layout.placement) {
                    IosSheetPlacement.FullScreen -> RectangleShape
                    IosSheetPlacement.Floating -> RoundedCornerShape(32.dp)
                    IosSheetPlacement.Bottom -> {
                        val radius = with(density) { (chrome.screenCornerRadiusPx - frame.value.sideInset).toDp() }
                            .coerceAtLeast(20.dp)
                        RoundedCornerShape(topStart = 38.dp, topEnd = 38.dp, bottomStart = radius, bottomEnd = radius)
                    }
                }
            }
        }
        if (Build.VERSION.SDK_INT >= 33 && backdrop != null && !fullScreen) {
            // Keep the 64dp Regular profile so TransitionGlass uses 1-tap pre-baked interior sampling.
            val referencePx = 64f * density.density
            val referenceSize = Size(referencePx, referencePx)
            val cornerPx = with(density) { (if (floating) 32.dp else 38.dp).toPx() }
            Box(Modifier.matchParentSize().transitionGlass(
                backdrop = backdrop,
                materialReferenceSize = referenceSize,
                diffusion = chrome.diffusion,
                clear = false,
                isDark = true,
                darkFraction = null,
                backgroundAlpha = { 1f - glass.value },
                bounds = {
                    if (!sheet.hasAnchors) Rect.Zero
                    else {
                        val geometry = frame.value
                        val translation = sheet.presentationDetent?.let { sheet.offset - anchors.offsetOf(it) } ?: 0f
                        geometry.materialBounds(width, translation)
                    }
                },
                cornerRadius = { cornerPx * frame.value.scale },
            ))
        }
        Column(
            Modifier.absoluteOffset {
                val geometry = frame.value
                val translation = sheet.presentationDetent?.let { sheet.offset - anchors.offsetOf(it) } ?: 0f
                geometry.contentOrigin(translation)
            }.width(with(density) { width.toDp() }).height(with(density) { height.toDp() })
                .graphicsLayer {
                    alpha = if (sheet.hasAnchors) 1f else 0f
                    scaleX = frame.value.scale
                    scaleY = scaleX
                    transformOrigin = TransformOrigin(0f, 0f)
                    this.shape = shape.value
                    clip = true
                }
                .drawBehind {
                    val solid = if (useTransitionGlass) 1f - glass.value else 1f
                    if (solid > 0.001f) drawRect(MoreSheetSystemBackground.copy(alpha = solid))
                }
                .pointerInput(Unit) { detectTapGestures {} }
                .semantics {
                    dialog()
                    paneTitle = title
                    dismiss { onDismissRequest(); true }
                    if (!closing && sheet.hasMediumDetent) {
                        if (sheet.currentValue == GlasmioSheetValue.Large) collapse { scope.launch { sheet.partialExpand() }; true }
                        else expand { scope.launch { sheet.expand() }; true }
                    }
                },
        ) {
            Column(Modifier.fillMaxWidth().then(drag)
                .padding(top = if (fullScreen) with(density) { top.toDp() } else 0.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.height(20.dp).padding(top = 6.dp)) {
                    Box(Modifier.size(60.dp, 4.dp).background(MoreSheetGrabberColor, CircleShape))
                }
                Box(Modifier.fillMaxWidth().height(54.dp), contentAlignment = Alignment.Center) {
                    BasicText(title, Modifier.semantics { heading() }, style = TextStyle(Color.White, 17.sp, FontWeight.SemiBold))
                }
            }
            val sidePadding = if (floating) 16.dp else with(density) { maxOf(left, right).toDp() } + 16.dp
            val handoff = if (fullScreen) Modifier else Modifier.nestedScroll(nestedScroll)
            Column(Modifier.weight(1f).fillMaxWidth().then(handoff)
                .moreSheetScrollEdge(scroll).verticalScroll(scroll)
                .padding(start = sidePadding, end = sidePadding, top = 8.dp,
                    bottom = 16.dp + with(density) { layout.safeBottom.toDp() })) {
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(26.dp)).drawBehind {
                    val vibrant = if (backdrop != null) glass.value else 0f
                    val alpha = 1f - vibrant * (1f - MoreSheetCardTranslucentAlpha)
                    drawRect(MoreSheetCardBackground.copy(alpha = alpha))
                }) {
                    rows.forEachIndexed { index, row ->
                        MoreActionRow(row, row.title ?: goToAlbum, resources, index > 0, !closing) {
                            selection = row.position
                        }
                    }
                }
            }
        }
    }
}

internal fun moreSheetEdgeProgress(scrollPx: Int, rampPx: Float) = unitFraction(scrollPx / rampPx)

@Composable
private fun Modifier.moreSheetScrollEdge(scroll: ScrollState): Modifier {
    val strip = rememberGraphicsLayer()
    val api33 = remember { if (Build.VERSION.SDK_INT >= 33) lazy { MoreSheetEdgeShader() } else null }
    return drawWithCache {
        val edge = minOf(34.dp.toPx(), size.height)
        val progress = moreSheetEdgeProgress(scroll.value, 24.dp.toPx())
        val radius = 10.dp.toPx() * progress
        val fade = Brush.verticalGradient(
            0f to Color.Black.copy(alpha = 1f - progress), .35f to Color.Black.copy(alpha = 1f - progress * .55f),
            1f to Color.Black, endY = edge,
        )
        val blurMask = Brush.verticalGradient(listOf(Color.Black, Color.Transparent), endY = edge)
        val sample = IntSize(size.width.roundToInt(), ceil(minOf(size.height, edge + radius)).toInt())
        onDrawWithContent {
            if (progress <= 0f || edge <= 0f || sample.width <= 0) {
                drawContent()
                return@onDrawWithContent
            }
            val canvas = drawContext.canvas.nativeCanvas
            val checkpoint = canvas.saveLayer(0f, 0f, size.width, edge, null)
            try {
                clipRect(bottom = edge) {
                    val scope = this@onDrawWithContent
                    if (canvas.isHardwareAccelerated && Build.VERSION.SDK_INT >= 31) {
                        strip.clip = true
                        strip.renderEffect = if (Build.VERSION.SDK_INT >= 33) {
                            checkNotNull(api33).value.effect(edge, radius, sample)
                        } else {
                            RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP).asComposeRenderEffect()
                        }
                        strip.record(size = sample) { scope.drawContent() }
                        if (Build.VERSION.SDK_INT < 33) {
                            scope.drawContent()
                            val blur = canvas.saveLayer(0f, 0f, size.width, edge, null)
                            try {
                                drawLayer(strip)
                                drawRect(blurMask, size = Size(size.width, edge), blendMode = BlendMode.DstIn)
                            } finally {
                                canvas.restoreToCount(blur)
                            }
                        } else drawLayer(strip)
                    } else scope.drawContent()
                    drawRect(fade, size = Size(size.width, edge), blendMode = BlendMode.DstIn)
                }
            } finally {
                canvas.restoreToCount(checkpoint)
            }
            clipRect(top = edge) { this@onDrawWithContent.drawContent() }
        }
    }
}

@RequiresApi(33)
private class MoreSheetEdgeShader {
    private val shader = RuntimeShader("""
        uniform shader content;
        uniform float edge;
        uniform float radius;
        uniform float2 extent;

        half4 sampleAt(float2 p) {
            return content.eval(clamp(p, float2(0.5), extent - float2(0.5)));
        }

        half4 main(float2 p) {
            float r = radius * (1.0 - smoothstep(0.0, edge, p.y));
            float2 dx = float2(r, 0.0);
            float2 dy = float2(0.0, r);
            float2 a = (dx + dy) * 0.7;
            float2 b = (dx - dy) * 0.7;
            return sampleAt(p) * 0.24
                + (sampleAt(p + dx) + sampleAt(p - dx) + sampleAt(p + dy) + sampleAt(p - dy)) * 0.12
                + (sampleAt(p + a) + sampleAt(p - a) + sampleAt(p + b) + sampleAt(p - b)) * 0.07;
        }
    """.trimIndent())
    private var effect: androidx.compose.ui.graphics.RenderEffect? = null
    private var previousEdge = 0f
    private var previousRadius = 0f
    private var previousSize = IntSize.Zero

    fun effect(edge: Float, radius: Float, size: IntSize): androidx.compose.ui.graphics.RenderEffect {
        val cached = effect
        if (cached != null && previousEdge == edge && previousRadius == radius && previousSize == size) return cached
        previousEdge = edge
        previousRadius = radius
        previousSize = size
        shader.setFloatUniform("edge", edge)
        shader.setFloatUniform("radius", radius)
        shader.setFloatUniform("extent", size.width.toFloat(), size.height.toFloat())
        return RenderEffect.createRuntimeShaderEffect(shader, "content").asComposeRenderEffect().also { effect = it }
    }
}

/** Keep Glasmio's scroll ownership until release, including the delta that reaches the top. */
internal class MoreSheetScrollConnection(
    private val sheet: GlasmioSheetState,
    private val scope: CoroutineScope,
    private val large: () -> Float,
    private val scrollPosition: () -> Int,
    private val enabled: () -> Boolean,
) : NestedScrollConnection {
    private var contentScrolledDuringDrag = false
    private var sheetOwnsScrollDrag = false
    private val contentOwnsDrag get() = contentScrolledDuringDrag && !sheetOwnsScrollDrag

    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
        val y = available.y
        if (!enabled() || source != NestedScrollSource.UserInput || y == 0f || contentOwnsDrag) return Offset.Zero
        if (y > 0f) {
            if (contentScrolledDuringDrag) return Offset.Zero
            if (!sheetOwnsScrollDrag && scrollPosition() > 0) {
                contentScrolledDuringDrag = true
                return Offset.Zero
            }
        } else if (sheet.offset <= large()) return Offset.Zero
        return drag(y)
    }

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        if (!enabled() || source != NestedScrollSource.UserInput) return Offset.Zero
        if (consumed.y != 0f) contentScrolledDuringDrag = true
        val y = available.y
        if (contentOwnsDrag || y == 0f || y < 0f && sheet.offset <= large()) return Offset.Zero
        return drag(y)
    }

    private fun drag(y: Float): Offset {
        val travel = sheet.dragBy(y, allowOverdrag = y > 0f)
        sheetOwnsScrollDrag = sheet.isDragging
        return Offset(0f, if (y > 0f && sheetOwnsScrollDrag) y else travel)
    }

    override suspend fun onPreFling(available: Velocity): Velocity {
        val owned = sheetOwnsScrollDrag
        contentScrolledDuringDrag = false
        sheetOwnsScrollDrag = false
        if (!owned || !enabled() || !sheet.isDragging) return Velocity.Zero
        val passesIntoContent = sheet.offset <= large() && (available.y < 0f || scrollPosition() > 0)
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            sheet.endDrag(if (passesIntoContent) 0f else available.y)
        }
        return if (passesIntoContent) Velocity.Zero else Velocity(0f, available.y)
    }
}

@Composable
private fun MoreActionRow(row: PlaybackMoreAction, title: String, resources: Context, separator: Boolean,
                          selectable: Boolean, onClick: () -> Unit) {
    val icon = remember(resources, row.iconResourceId, row.isAlbum) {
        if (row.isAlbum || row.iconResourceId == 0) null else resources.getDrawable(row.iconResourceId)?.mutate()?.apply {
            setTint(MoreActionAccentBlue.toArgb())
        }
    }
    val alpha = if (row.enabled) 1f else .4f
    Row(Modifier.fillMaxWidth().height(52.dp).playerClick(row.enabled && selectable, onClick)
        .padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
        Canvas(Modifier.size(23.dp).graphicsLayer { this.alpha = alpha }) {
            if (row.isAlbum) {
                drawAlbumDiscIcon(MoreActionAccentBlue)
            } else {
                icon?.let {
                    it.setBounds(0, 0, size.width.roundToInt(), size.height.roundToInt())
                    it.draw(drawContext.canvas.nativeCanvas)
                }
            }
        }
        Spacer(Modifier.width(12.dp))
        Row(Modifier.weight(1f).fillMaxHeight().drawBehind {
            if (separator) {
                val stroke = 1.dp.toPx()
                drawLine(MoreSheetSeparatorColor, Offset(0f, stroke / 2f), Offset(size.width, stroke / 2f), stroke)
            }
        }, verticalAlignment = Alignment.CenterVertically) {
            BasicText(title, Modifier.weight(1f).padding(end = 12.dp), style = TextStyle(Color.White.copy(alpha = alpha), 17.sp),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Canvas(Modifier.size(width = 7.dp, height = 12.dp)) {
                val stroke = 1.6.dp.toPx()
                val color = MoreSheetChevronColor.copy(alpha = MoreSheetChevronColor.alpha * alpha)
                val start = if (layoutDirection == LayoutDirection.Ltr) stroke / 2f else size.width - stroke / 2f
                val end = size.width - start
                val point = Offset(end, center.y)
                drawLine(color, Offset(start, stroke / 2f), point, stroke, StrokeCap.Round)
                drawLine(color, point, Offset(start, size.height - stroke / 2f), stroke, StrokeCap.Round)
            }
        }
    }
}

/** Glasmio distinguishes cancelled drags from releases with zero velocity. */
private class MoreSheetDragInteractions : MutableInteractionSource {
    private val delegate = MutableInteractionSource()
    var cancelled = false
        private set
    override val interactions: Flow<Interaction> get() = delegate.interactions

    private fun track(interaction: Interaction) {
        if (interaction is DragInteraction.Start) cancelled = false
        if (interaction is DragInteraction.Cancel) cancelled = true
    }

    override suspend fun emit(interaction: Interaction) {
        track(interaction)
        delegate.emit(interaction)
    }

    override fun tryEmit(interaction: Interaction): Boolean {
        track(interaction)
        return delegate.tryEmit(interaction)
    }
}

private fun DrawScope.drawAlbumDiscIcon(color: Color) {
    val unit = size.minDimension / 24f
    val c = center
    drawCircle(color, radius = 9.25f * unit, center = c, style = Stroke(width = 1.75f * unit))
    drawCircle(color, radius = 2.85f * unit, center = c, style = Stroke(width = 1.65f * unit))
    val grooveRadius = 6.1f * unit
    val grooveSize = Size(grooveRadius * 2f, grooveRadius * 2f)
    val grooveTopLeft = Offset(c.x - grooveRadius, c.y - grooveRadius)
    val grooveStroke = Stroke(width = 1.45f * unit, cap = StrokeCap.Round)
    drawArc(color, startAngle = 205f, sweepAngle = 40f, useCenter = false,
        topLeft = grooveTopLeft, size = grooveSize, style = grooveStroke)
    drawArc(color, startAngle = 25f, sweepAngle = 40f, useCenter = false,
        topLeft = grooveTopLeft, size = grooveSize, style = grooveStroke)
}

private val MoreActionAccentBlue = Color(0xFF0A84FF)
private val MoreSheetSystemBackground = Color(0xFF1C1C1E)
private val MoreSheetCardBackground = Color(0xFF2C2C2E)
private val MoreSheetSeparatorColor = Color(0x80545458)
private val MoreSheetChevronColor = Color(0x4DEBEBF5)
private val MoreSheetGrabberColor = Color(0x6BEBEBF5)
private const val MoreSheetCardTranslucentAlpha = 0.55f
