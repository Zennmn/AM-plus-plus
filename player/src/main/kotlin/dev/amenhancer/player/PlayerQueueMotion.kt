package dev.amenhancer.player

import androidx.compose.animation.core.*
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.Remeasurement
import androidx.compose.ui.layout.RemeasurementModifier
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.node.*
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.nestedscroll.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.unit.*
import dev.amenhancer.player.contract.PlayerDetail
import dev.amenhancer.player.contract.PlayerQueueItem
import dev.amenhancer.player.sheet.mix
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import kotlin.math.abs

internal class QueuePosition(private val fraction: State<Float>) {
    var top by mutableFloatStateOf(0f)
    var visible by mutableFloatStateOf(1f)
    var viewport by mutableStateOf<LayoutCoordinates?>(null)
    val progress get() = fraction.value
    val settled by derivedStateOf { fraction.value == 1f }
    val headerVisible by derivedStateOf { opacity > 0f }
    val offset get() = top * fraction.value
    val opacity get() = 1f - (1f - visible) * fraction.value
}

internal fun Modifier.queueHeaderClip(queue: QueuePosition, viewportTop: Dp, entry: () -> Float) = drawWithContent {
    val viewport = queue.viewport
    val p = entry().coerceIn(0f, 1f) * queue.progress
    if (p == 0f || viewport?.isAttached != true) {
        drawContent()
    } else {
        // Use the resting viewport bounds so detail entry translation and scale never clip the flying cover.
        val topPx = viewportTop.toPx()
        val top = mix(0f, topPx, p).coerceIn(0f, size.height)
        val bottom = mix(size.height, topPx + viewport.size.height, p).coerceIn(top, size.height)
        clipRect(top = top, bottom = bottom) { this@drawWithContent.drawContent() }
    }
}

@Composable
internal fun PlayerUi.rememberQueuePosition(atCover: Boolean): QueuePosition {
    val fraction = remember { Animatable(if (detail == PlayerDetail.Queue) 1f else 0f) }
    val position = remember { QueuePosition(fraction.asState()) }
    LaunchedEffect(detail, atCover) {
        if (detail == null) return@LaunchedEffect
        val target = if (detail == PlayerDetail.Queue) 1f else 0f
        if (atCover) fraction.snapTo(target)
        else fraction.animateTo(target, spring(1.2f, 800f, visibilityThreshold = .0001f))
    }
    return position
}

internal fun playerQueueTailHeight(
    viewportHeight: Float,
    contentHeight: Float,
    rowHeight: Float,
    bottomContentPadding: Float,
    coverHeight: Float = 0f,
    keepHeaderCollapsed: Boolean = false,
): Float {
    val minimumTail = maxOf(rowHeight, bottomContentPadding)
    val hasScrollableUpcoming = contentHeight + minimumTail > viewportHeight
    val targetHeight = viewportHeight + if (hasScrollableUpcoming) coverHeight else 0f
    val tailHeight = if (contentHeight - coverHeight + rowHeight >= viewportHeight) {
        minimumTail
    } else {
        maxOf(minimumTail, targetHeight - contentHeight).coerceAtLeast(0f)
    }
    return if (keepHeaderCollapsed) maxOf(tailHeight, viewportHeight + coverHeight - contentHeight) else tailHeight
}

internal fun playerQueueSnapTarget(
    coverTop: Float,
    coverHeight: Float,
    viewportHeight: Float,
    scrollDirection: Int,
    hasHistory: Boolean,
    canPinUpcoming: Boolean,
    historyHeight: Float = viewportHeight,
    headerTextTop: Float = 0f,
): Float? {
    if (viewportHeight <= 0f || coverTop !in -coverHeight..viewportHeight) return null
    val historyLimit = historyHeight.coerceIn(0f, viewportHeight)
    if (coverTop == 0f) return 0f
    if (coverTop == historyLimit && hasHistory) return historyLimit
    if (coverTop == -coverHeight && canPinUpcoming) return -coverHeight
    if (coverTop > 0f) {
        val historyRevealThreshold = historyLimit * 0.25f
        return if (hasHistory && ((scrollDirection < 0 && coverTop >= historyRevealThreshold) ||
                (scrollDirection == 0 && coverTop >= historyLimit / 2f))) historyLimit else 0f
    }
    if (!canPinUpcoming) return 0f
    if (scrollDirection > 0) return -coverHeight
    // Both lines are visible only after their measured upper edge clears the viewport.
    return if (coverTop + headerTextTop.coerceIn(0f, coverHeight) >= 0f) 0f else -coverHeight
}

/** Preserve the visible current-song slot while the lazy list incorporates a new playing item. */
internal class PlayerQueueHeaderAnchor(private val list: LazyListState, private val headerKey: String) : RemeasurementModifier {
    private var playbackId: Any? = null
    private var before: LazyListLayoutInfo? = null
    private var top = 0f
    private var remeasurement: Remeasurement? = null

    override fun onRemeasurementAvailable(remeasurement: Remeasurement) {
        this.remeasurement = remeasurement
    }

    fun update(id: Any?, enabled: Boolean) {
        if (!enabled || id == null || list.isScrollInProgress) {
            cancel()
        } else if (playbackId != null && playbackId != id) {
            val layout = list.layoutInfo
            val header = layout.visibleItemsInfo.firstOrNull { it.key == headerKey }
            if (before == null && header != null && header.offset < layout.viewportEndOffset &&
                header.offset + header.size > layout.viewportStartOffset) {
                before = layout
                top = header.offset.toFloat()
            }
        }
        playbackId = id
    }

    fun cancel() { before = null }

    fun restore(layout: LazyListLayoutInfo, measuredTop: Float?) {
        val previous = before ?: return
        if (layout === previous || measuredTop == null) return
        cancel()
        if (!list.isScrollInProgress && abs(measuredTop - top) >= .5f) {
            list.dispatchRawDelta(measuredTop - top)
            remeasurement?.forceRemeasure()
        }
    }
}

internal fun queueSectionTop(
    visible: List<LazyListItemInfo>, indices: Map<Any, Int>, rowHeight: Float,
    precedingSectionHeight: (Int) -> Float = { 0f },
): Float? = visible.firstNotNullOfOrNull { row ->
    indices[row.key]?.let { index -> row.offset - index * rowHeight - precedingSectionHeight(index) }
}

internal fun commitQueueSwipe(offset: Float, width: Int, velocity: Velocity, fling: Float): Boolean =
    offset < 0f && velocity.x < fling && (offset < -width / 2f ||
        (velocity.x <= -fling && -velocity.x > abs(velocity.y)))

internal class QueueSwipe {
    var offset by mutableFloatStateOf(0f)
    var release by mutableStateOf<Boolean?>(null)
    var width = 0

    suspend fun settle(remove: () -> Unit) {
        val commit = release ?: return
        animate(offset, if (commit) -width.toFloat() else 0f,
            animationSpec = if (commit) tween(160) else spring(1f, 500f)) { x, _ -> offset = x }
        if (commit) remove() else release = null
    }
}

internal fun Modifier.queueSwipe(
    swipe: QueueSwipe, childTouch: (Boolean) -> Unit, threshold: () -> Unit,
) = pointerInput(swipe) {
    val fling = 120.dp.toPx()
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        if (swipe.release != null) return@awaitEachGesture
        val tracker = VelocityTracker().apply { addPosition(down.uptimeMillis, down.position) }
        var claimed = false
        var notified = false
        try {
            while (true) {
                val change = awaitPointerEvent().changes.singleOrNull() ?: break
                if (change.id != down.id || change.isConsumed) break
                tracker.addPosition(change.uptimeMillis, change.position)
                val delta = change.position - down.position
                if (!claimed) {
                    if (!change.pressed) break
                    when (sliderAxis(delta, viewConfiguration.touchSlop)) {
                        SliderAxis.Waiting -> continue
                        SliderAxis.Vertical -> break
                        SliderAxis.Horizontal -> if (delta.x >= 0f) break
                    }
                    claimed = true
                    childTouch(true)
                }
                change.consume()
                swipe.offset = delta.x.coerceIn(-swipe.width.toFloat(), 0f)
                if (!notified && swipe.offset < -swipe.width / 2f) {
                    notified = true
                    threshold()
                }
                if (!change.pressed) {
                    swipe.release = commitQueueSwipe(swipe.offset, swipe.width, tracker.calculateVelocity(), fling)
                    break
                }
            }
        } finally {
            if (claimed) {
                childTouch(false)
                if (swipe.release == null) swipe.release = false
            }
        }
    }
}

/** One move in host slot coordinates. A refreshed snapshot supplies the latest row metadata. */
internal class QueueReorder(val id: Long, index: Int, center: Float) {
    var slot by mutableIntStateOf(index)
    var center by mutableFloatStateOf(center)
        private set
    var moved by mutableStateOf(false)
        private set
    var released by mutableStateOf(false)
        private set
    val remaining = Animatable(1f)

    fun dragBy(dy: Float) {
        // A long press alone must not start scrolling a partially visible row.
        if (dy == 0f) return
        moved = true
        center += dy
    }

    fun display(host: List<PlayerQueueItem>, from: Int): List<PlayerQueueItem> {
        if (from == slot || from < 0 || slot !in host.indices) return host
        return host.toMutableList().apply { add(slot, removeAt(from)) }
    }

    fun release(host: List<PlayerQueueItem>): Long? {
        if (released) return null
        released = true
        // Use the host's original slot id in both directions, never the preview's displaced neighbour.
        return host.getOrNull(slot)?.queueId?.takeUnless { it == id }
    }
}

internal fun queueDragCenter(center: Float, top: Float, bottom: Float, row: Float): Float {
    if (bottom - top <= row) return (top + bottom) / 2f
    return center.coerceIn(top + row / 2f, bottom - row / 2f)
}

/** Keep the real handle in the layout until the next swap and stop at the first/last song. */
internal fun queueDragScrollDelta(
    items: List<LazyListItemInfo>, id: Long, delta: Float, top: Float, bottom: Float, first: Int, last: Int,
): Float {
    val source = items.firstOrNull { it.key == id } ?: return 0f
    return if (delta < 0f) {
        val start = items.firstOrNull { it.index == first }
        maxOf(delta, source.offset - bottom + 1f, start?.let { it.offset - top } ?: delta).coerceAtMost(0f)
    } else {
        val end = items.firstOrNull { it.index == last }
        minOf(delta, source.offset + source.size - top - 1f, end?.let { it.offset + it.size - bottom } ?: delta)
            .coerceAtLeast(0f)
    }
}

internal fun queueReorderScrollSpeed(center: Float, top: Float, bottom: Float, edge: Float, maxSpeed: Float): Float {
    val band = minOf(edge, (bottom - top) / 2f)
    if (band <= 0f) return 0f
    val up = ((top + band - center) / band).coerceIn(0f, 1f)
    val down = ((center - bottom + band) / band).coerceIn(0f, 1f)
    fun speed(depth: Float) = if (depth == 0f) 0f else .1f + .9f * depth * depth
    return (speed(down) - speed(up)) * maxSpeed
}

@Composable
internal fun PlayerQueueSnapEffect(
    listState: LazyListState,
    active: Boolean,
    canSnap: () -> Boolean,
    coverTop: () -> Float,
    onUserDrag: () -> Unit,
    snapTarget: (top: Float, travel: Float) -> Float?,
) {
    val currentCanSnap by rememberUpdatedState(canSnap)
    val currentCoverTop by rememberUpdatedState(coverTop)
    val currentOnUserDrag by rememberUpdatedState(onUserDrag)
    val currentSnapTarget by rememberUpdatedState(snapTarget)
    // Track changes must not restart gesture observation or discard a deferred snap.
    LaunchedEffect(listState, active) {
        if (!active) return@LaunchedEffect
        var snapJob: Job? = null
        var dragStart by mutableStateOf<DragInteraction.Start?>(null)
        var pendingSettle by mutableStateOf(false)
        var gestureRevision = 0
        var gestureStartCoverTop = 0f
        launch {
            listState.interactionSource.interactions.collect { interaction ->
                when (interaction) {
                    is DragInteraction.Start -> {
                        currentOnUserDrag()
                        snapJob?.cancel()
                        gestureRevision++
                        gestureStartCoverTop = currentCoverTop()
                        dragStart = interaction
                        pendingSettle = true
                    }
                    is DragInteraction.Stop -> if (dragStart === interaction.start) dragStart = null
                    is DragInteraction.Cancel -> if (dragStart === interaction.start) {
                        dragStart = null
                        pendingSettle = false
                    }
                }
            }
        }
        snapshotFlow {
            Triple(listState.isScrollInProgress || dragStart != null, currentCanSnap(), pendingSettle)
        }.collect { (scrolling, canSettle, pending) ->
            if (!canSettle) pendingSettle = false
            if (!canSettle || !pending) snapJob?.cancel()
            if (!scrolling && canSettle && pending && snapJob?.isActive != true) {
                val top = currentCoverTop()
                val target = currentSnapTarget(top, gestureStartCoverTop - top)
                val distance = target?.let { top - it }
                if (distance == null || abs(distance) < 0.5f) {
                    pendingSettle = false
                } else {
                    val revision = gestureRevision
                    // Playback may defer a user settle, but must never create one.
                    snapJob = launch {
                        listState.animateScrollBy(distance)
                        if (gestureRevision == revision) pendingSettle = false
                    }
                }
            }
        }
    }
}

@Composable
internal fun PlayerQueueScrollbar(
    enabled: Boolean,
    isScrolling: () -> Boolean,
    viewportTop: () -> Float?,
    contentStart: () -> Float?,
    contentHeight: Float,
    initialViewportHeight: Float,
    modifier: Modifier = Modifier,
) {
    val opacity = remember { Animatable(0f) }
    val scrollingNow by rememberUpdatedState(isScrolling)
    val viewportTopNow by rememberUpdatedState(viewportTop)
    val contentStartNow by rememberUpdatedState(contentStart)
    LaunchedEffect(enabled) {
        if (!enabled) {
            opacity.snapTo(0f)
            return@LaunchedEffect
        }
        var previousOffset: Float? = null
        snapshotFlow {
            if (!scrollingNow()) return@snapshotFlow null
            val top = viewportTopNow()?.coerceAtLeast(0f) ?: return@snapshotFlow null
            val start = contentStartNow() ?: return@snapshotFlow null
            (top - start).coerceAtLeast(0f)
        }.collectLatest { offset ->
            // Header travel and shared top pulls leave this section offset unchanged.
            val moved = offset != null && previousOffset?.let { abs(offset - it) > 0.5f } == true
            previousOffset = offset
            if (moved) opacity.snapTo(1f)
            delay(500)
            opacity.animateTo(0f, tween(250))
        }
    }
    Box(modifier.drawWithContent {
        drawContent()
        if (!enabled || opacity.value <= 0f) return@drawWithContent
        val top = viewportTop()?.coerceIn(0f, size.height) ?: return@drawWithContent
        val start = contentStart() ?: return@drawWithContent
        val viewport = size.height - top
        val inset = 1.dp.toPx()
        val width = 3.dp.toPx()
        val trackHeight = viewport - inset * 2f
        if (viewport <= 0f || contentHeight <= viewport || trackHeight <= 0f) return@drawWithContent
        // Header visibility changes the track, never the resting-position thumb length.
        val initialTrackHeight = (initialViewportHeight - inset * 2f).coerceAtLeast(0f)
        val thumbHeight = maxOf(32.dp.toPx(), initialTrackHeight * initialViewportHeight / contentHeight)
        val fraction = ((top - start) / (contentHeight - viewport)).coerceIn(0f, 1f)
        clipRect(top = top + inset, bottom = size.height - inset) {
            drawRoundRect(
                color = Color.White.copy(alpha = 0.5f * opacity.value),
                topLeft = Offset(if (layoutDirection == LayoutDirection.Rtl) inset else size.width - inset - width,
                    top + inset + (trackHeight - thumbHeight).coerceAtLeast(0f) * fraction),
                size = Size(width, thumbHeight),
                cornerRadius = CornerRadius(width / 2f),
            )
        }
    })
}

/** A small top-edge pull shared by the queue and its separately drawn cover. */
internal class PlayerQueueTopOverscroll(
    private val scope: CoroutineScope,
    private val limit: Float,
    private val isAtTop: () -> Boolean,
    private val enabled: () -> Boolean,
) : NestedScrollConnection {
    var offset by mutableFloatStateOf(0f)
        private set
    private var pull = 0f
    private var releaseJob: Job? = null

    private fun interruptRelease() {
        if (releaseJob != null) {
            releaseJob?.cancel()
            releaseJob = null
            pull = 3f * limit * offset / (limit - offset).coerceAtLeast(0.001f)
        }
    }

    private fun updateOffset() {
        offset = limit * pull / (pull + 3f * limit)
    }

    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
        if (source != NestedScrollSource.UserInput || available.y == 0f) return Offset.Zero
        // Claim the first downward delta at the boundary, before lazy scrolling
        // or a pending entry alignment can choose a different motion owner.
        if (available.y > 0f) {
            if (!enabled() || !isAtTop()) return Offset.Zero
            interruptRelease()
            pull += available.y
            updateOffset()
            return Offset(0f, available.y)
        }
        if (offset <= 0f) return Offset.Zero
        interruptRelease()
        val consumed = maxOf(available.y, -pull)
        pull += consumed
        updateOffset()
        return Offset(0f, consumed)
    }

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        if (!enabled() || !isAtTop() || source != NestedScrollSource.UserInput || available.y <= 0f) return Offset.Zero
        interruptRelease()
        pull += available.y
        updateOffset()
        return Offset(0f, available.y)
    }

    suspend fun release() {
        if (offset <= 0f) return
        releaseJob?.cancel()
        val job = scope.launch {
            Animatable(offset).animateTo(
                0f, spring(dampingRatio = 1f, stiffness = 400f, visibilityThreshold = 0.1f),
            ) { offset = value.coerceAtLeast(0f) }
            offset = 0f
            pull = 0f
        }
        releaseJob = job
        job.join()
    }

    override suspend fun onPreFling(available: Velocity): Velocity {
        if (offset <= 0f) return Velocity.Zero
        release()
        return Velocity(0f, available.y)
    }

    override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
        if (offset <= 0f) return Velocity.Zero
        release()
        return Velocity(0f, available.y)
    }
}

internal fun Modifier.queueViewportFade(
    viewportCoordinates: LayoutCoordinates?,
    listState: LazyListState,
    additive: Boolean = false,
    controlsFadeRange: (Float) -> ClosedFloatingPointRange<Float>? = { null },
    contentTop: () -> Float = { 0f },
): Modifier {
    val base = if (additive) playerAdditiveBlend() else this
    return base then QueueViewportFadeElement(
        viewportCoordinates = viewportCoordinates,
        listState = listState,
        isolatedByOuterLayer = additive,
        controlsFadeRange = controlsFadeRange,
        contentTop = contentTop,
    )
}

private data class QueueViewportFadeElement(
    val viewportCoordinates: LayoutCoordinates?,
    val listState: LazyListState,
    val isolatedByOuterLayer: Boolean,
    val controlsFadeRange: (Float) -> ClosedFloatingPointRange<Float>?,
    val contentTop: () -> Float,
) : ModifierNodeElement<QueueViewportFadeNode>() {
    override fun create() = QueueViewportFadeNode(
        viewportCoordinates = viewportCoordinates,
        listState = listState,
        isolatedByOuterLayer = isolatedByOuterLayer,
        controlsFadeRange = controlsFadeRange,
        contentTop = contentTop,
    )

    override fun update(node: QueueViewportFadeNode) {
        node.update(
            viewportCoordinates = viewportCoordinates,
            listState = listState,
            isolatedByOuterLayer = isolatedByOuterLayer,
            controlsFadeRange = controlsFadeRange,
            contentTop = contentTop,
        )
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "queueViewportFade"
    }
}

private class QueueViewportFadeNode(
    private var viewportCoordinates: LayoutCoordinates?,
    private var listState: LazyListState,
    private var isolatedByOuterLayer: Boolean,
    private var controlsFadeRange: (Float) -> ClosedFloatingPointRange<Float>?,
    private var contentTop: () -> Float,
) : Modifier.Node(), GlobalPositionAwareModifierNode, DrawModifierNode {
    private var contentCoordinates: LayoutCoordinates? = null
    private var lastPositionInRoot: Offset = Offset.Unspecified
    private var viewportBrush: Brush? = null
    private var cachedFadeTop = Float.NaN
    private var cachedHeight = Float.NaN
    private var cachedTopFade = Float.NaN
    private var cachedBottomFade = Float.NaN
    private var controlsBrush: Brush? = null
    private var cachedControlsStart = Float.NaN
    private var cachedControlsEnd = Float.NaN

    fun update(
        viewportCoordinates: LayoutCoordinates?,
        listState: LazyListState,
        isolatedByOuterLayer: Boolean,
        controlsFadeRange: (Float) -> ClosedFloatingPointRange<Float>?,
        contentTop: () -> Float,
    ) {
        val changed = this.viewportCoordinates !== viewportCoordinates ||
            this.listState !== listState ||
            this.isolatedByOuterLayer != isolatedByOuterLayer ||
            this.controlsFadeRange !== controlsFadeRange ||
            this.contentTop !== contentTop
        this.viewportCoordinates = viewportCoordinates
        this.listState = listState
        this.isolatedByOuterLayer = isolatedByOuterLayer
        this.controlsFadeRange = controlsFadeRange
        this.contentTop = contentTop
        if (changed) invalidateDraw()
    }

    override fun onGloballyPositioned(coordinates: LayoutCoordinates) {
        contentCoordinates = coordinates
        // LayoutCoordinates is reused while animateItem moves the row. Track its root position
        // directly on the node so moving rows redraw without per-row SnapshotState churn.
        val pos = coordinates.positionInRoot()
        if (pos != lastPositionInRoot) {
            lastPositionInRoot = pos
            invalidateDraw()
        }
    }

    override fun ContentDrawScope.draw() {
        val maskLeft = 0f
        val maskWidth = size.width
        val maskSize = Size(maskWidth, size.height)
        val layout = listState.layoutInfo
        val viewport = viewportCoordinates
        val content = contentCoordinates
        val top = if (viewport?.isAttached == true && content?.isAttached == true) {
            viewport.localPositionOf(content, Offset.Zero).y
        } else null
        val visibleTop = contentTop().coerceAtLeast(0f)
        val clipTop = if (top != null) (visibleTop - top).coerceIn(0f, size.height) else 0f

        if (top == null) {
            clipRect(left = maskLeft, top = clipTop, right = maskLeft + maskWidth) { this@draw.drawContent() }
            return
        }
        val height = (layout.viewportEndOffset - layout.viewportStartOffset).toFloat()
        if (height <= 0f) {
            clipRect(left = maskLeft, top = clipTop, right = maskLeft + maskWidth) { this@draw.drawContent() }
            return
        }

        val topFadeHeight = 8.dp.toPx()
        val bottomFadeHeight = 60.dp.toPx()
        val controlsRange = controlsFadeRange(height)
        val fadeTop = visibleTop.coerceAtMost(height)
        val fadeSpan = height - fadeTop
        val fadeHeight = fadeSpan.coerceAtLeast(1f)
        val topFade = if (listState.canScrollBackward) (topFadeHeight / fadeHeight).coerceIn(0f, 0.5f) else 0f
        val bottomFade = if (controlsRange == null && listState.canScrollForward) {
            (bottomFadeHeight / fadeHeight).coerceIn(0f, 0.5f)
        } else 0f
        val needsViewportMask = (topFade > 0f && top < fadeTop + fadeSpan * topFade) ||
            (bottomFade > 0f && top + size.height > height - fadeSpan * bottomFade)
        val controlsStart = controlsRange?.start ?: 0f
        val controlsEnd = controlsRange?.endInclusive ?: 0f
        val needsControlsMask = controlsEnd > controlsStart && top + size.height > controlsStart

        if (!needsViewportMask && !needsControlsMask) {
            // Skip offscreen FBO isolation completely for rows outside the edge fade zones.
            clipRect(left = maskLeft, top = clipTop, right = maskLeft + maskWidth) { this@draw.drawContent() }
            return
        }

        // Keep shaders in viewport coordinates; scrolling only translates their draw.
        if (needsViewportMask && (viewportBrush == null || cachedFadeTop != fadeTop ||
                cachedHeight != height || cachedTopFade != topFade || cachedBottomFade != bottomFade)
        ) {
            viewportBrush = Brush.verticalGradient(
                0f to if (topFade > 0f) Color.Transparent else Color.Black,
                topFade to Color.Black,
                1f - bottomFade to Color.Black,
                1f to if (bottomFade > 0f) Color.Transparent else Color.Black,
                startY = fadeTop,
                endY = height,
            )
            cachedFadeTop = fadeTop
            cachedHeight = height
            cachedTopFade = topFade
            cachedBottomFade = bottomFade
        }
        if (needsControlsMask && (controlsBrush == null || cachedControlsStart != controlsStart || cachedControlsEnd != controlsEnd)) {
            controlsBrush = Brush.verticalGradient(
                colors = listOf(Color.Black, Color.Transparent),
                startY = controlsStart,
                endY = controlsEnd,
            )
            cachedControlsStart = controlsStart
            cachedControlsEnd = controlsEnd
        }

        val native = if (!isolatedByOuterLayer) drawContext.canvas.nativeCanvas else null
        val checkpoint = native?.saveLayer(maskLeft, 0f, maskLeft + maskWidth, size.height, null)
        try {
            clipRect(left = maskLeft, top = clipTop, right = maskLeft + maskWidth) { this@draw.drawContent() }
            translate(top = -top) {
                if (needsViewportMask) {
                    drawRect(
                        brush = checkNotNull(viewportBrush),
                        topLeft = Offset(maskLeft, top),
                        size = maskSize,
                        blendMode = BlendMode.DstIn,
                    )
                }
                if (needsControlsMask) {
                    drawRect(
                        brush = checkNotNull(controlsBrush),
                        topLeft = Offset(maskLeft, top),
                        size = maskSize,
                        blendMode = BlendMode.DstIn,
                    )
                }
            }
        } finally {
            if (native != null && checkpoint != null) {
                native.restoreToCount(checkpoint)
            }
        }
    }
}
