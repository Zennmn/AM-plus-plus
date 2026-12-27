package dev.amenhancer.player

import android.os.Build
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.zIndex
import dev.amenhancer.module.i18n.ModuleText
import dev.amenhancer.module.i18n.ModuleText.*
import dev.amenhancer.player.contract.*
import dev.amenhancer.player.contract.RepeatMode
import kotlin.math.roundToInt
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private const val Current = "queue_current_song"
private const val Controls = "queue_upcoming_controls"
private const val History = "queue_history_section"
private val heading = TextStyle(Color.White.copy(alpha = .92f), 17.sp, FontWeight.SemiBold)
private val rowEasing = CubicBezierEasing(.34f, .52f, .07f, 1f)

@Composable
private fun QueueDeleteBackground(modifier: Modifier, swipe: QueueSwipe) {
    Canvas(modifier) {
        if (swipe.offset >= 0f) return@Canvas
        clipRect(left = size.width + swipe.offset) {
            drawRect(Color(0xE6DB3648))
            translate(size.width - 26.dp.toPx(), center.y) {
                val stroke = 1.7.dp.toPx()
                fun line(x: Int, y: Int, endX: Int, endY: Int) = drawLine(Color.White,
                    Offset(x.dp.toPx(), y.dp.toPx()), Offset(endX.dp.toPx(), endY.dp.toPx()), stroke, StrokeCap.Round)
                drawRoundRect(Color.White, Offset(-7.dp.toPx(), -6.dp.toPx()), Size(14.dp.toPx(), 16.dp.toPx()),
                    CornerRadius(2.dp.toPx()), style = Stroke(stroke))
                line(-9, -6, 9, -6)
                line(-3, -9, 3, -9)
                line(-2, -2, -2, 6)
                line(2, -2, 2, 6)
            }
        }
    }
}

@Composable
private fun PlayerUi.QueueMode(
    modifier: Modifier, glyph: Glyph, label: ModuleText, value: Boolean?, active: Boolean, click: () -> Unit,
) {
    val selected = value == true
    Box(modifier.height(36.dp).playerAdditiveBlend().clip(CircleShape)
        .background(Color.White.copy(alpha = if (selected) .45f else .1f))
        .semantics { contentDescription = text(label); this.selected = selected }
        .then(if (active) Modifier.playerClick(value != null, click) else Modifier), contentAlignment = Alignment.Center) {
        Icon(glyph, Modifier.size(22.dp),
            Color.White.copy(alpha = if (selected) 1f else if (value != null) .8f else .3f),
            if (selected) BlendMode.DstOut else BlendMode.SrcOver)
    }
}

@Composable
private fun PlayerUi.QueueHeading(tablet: Boolean, active: Boolean) {
    @Composable fun RowScope.AutomaticModes() {
        val button = if (tablet) Modifier.width(76.dp) else Modifier.weight(1f)
        QueueMode(button, Glyph.Infinity, PLAYER_AUTOPLAY, state.autoplay, active, actions::toggleAutoplay)
        QueueMode(button, Glyph.AutoMix, AUTO_MIX, state.autoMixEnabled, active, actions::toggleAutoMix)
    }
    if (!tablet) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            QueueMode(Modifier.weight(1f), Glyph.ShuffleMedium, PLAYER_SHUFFLE,
                state.shuffleEnabled.takeIf { caps.canShuffle }, active, actions::toggleShuffle)
            val one = state.repeatMode == RepeatMode.One
            QueueMode(Modifier.weight(1f), if (one) Glyph.OneMedium else Glyph.RepeatMedium,
                if (one) PLAYER_REPEAT_ONE else PLAYER_REPEAT,
                (state.repeatMode != RepeatMode.Off).takeIf { caps.canRepeat }, active, actions::cycleRepeat)
            AutomaticModes()
        }
    }
    Row(Modifier.fillMaxWidth().padding(top = 18.dp, bottom = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).playerAdditiveBlend()) {
            BasicText(text(PLAYER_CONTINUE), Modifier.semantics { heading() }, heading)
            BasicText(PLAYER_FROM.text(text(PLAYER_QUEUE), locale = locale),
                style = TextStyle(Color.White.copy(alpha = .55f), 13.sp),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (tablet) AutomaticModes()
    }
}

@Composable
private fun PlayerUi.QueueSongRow(
    track: PlayerQueueItem, tablet: Boolean, divider: Boolean, modifier: Modifier,
    normal: Modifier, additive: Modifier, handle: Modifier?, interactive: Boolean, placed: Boolean, select: (Long) -> Unit,
    remove: (() -> Unit)? = null,
) {
    val cover = if (tablet) 48.dp else 46.dp
    val swipe = if (remove != null) remember(track.queueId, state.currentQueueId, state.queue.serviceGeneration, state.shuffleEnabled) {
        QueueSwipe()
    } else null
    val gesture = if (swipe != null && remove != null) {
        val haptics = LocalHapticFeedback.current
        val label = text(DELETE)
        val submit by rememberUpdatedState(remove)
        if (swipe.release != null) LaunchedEffect(swipe) { swipe.settle { submit() } }
        Modifier.queueSwipe(swipe, onChildTouch) {
            haptics.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
        }.semantics { customActions = listOf(CustomAccessibilityAction(label) { submit(); true }) }
    } else Modifier
    val travel = if (swipe == null) Modifier else Modifier.drawWithContent {
        translate(swipe.offset) { this@drawWithContent.drawContent() }
    }
    val clip = if (swipe == null) Modifier else Modifier.clipToBounds().onSizeChanged { swipe.width = it.width }
    Box(modifier.then(clip)) {
        if (swipe != null) QueueDeleteBackground(Modifier.matchParentSize().then(normal), swipe)
        Row(Modifier.fillMaxWidth().height(56.dp).then(travel)
            .padding(horizontal = 5.dp, vertical = if (tablet) 4.dp else 5.dp),
            verticalAlignment = Alignment.CenterVertically) {
            val click = if (interactive) Modifier.playerClick(state.queue.canPlay(track) && swipe?.release != true) {
                select(requireNotNull(track.queueId))
            } else Modifier
            // The handle is a sibling. Its long press must survive enabling/disabling the swipe.
            Row(Modifier.weight(1f).then(gesture).then(click), verticalAlignment = Alignment.CenterVertically) {
                Artwork(track.artwork.takeIf { placed }, Modifier.size(cover).then(normal), 5.dp, cover,
                    trimBlackBars = artwork.trimBlackBars)
                Column(Modifier.weight(1f).padding(start = 12.dp, end = if (tablet) 0.dp else 12.dp).then(additive)) {
                    Row {
                        BasicText(track.title, Modifier.weight(1f, fill = false).alignByBaseline(),
                            style = TextStyle(Color.White.copy(alpha = .92f), 16.sp,
                                lineHeight = if (tablet) 22.sp else 20.sp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (track.explicit) ExplicitBadge(16, Color.White, text(PLAYER_EXPLICIT_CONTENT))
                    }
                    BasicText(track.artist, style = TextStyle(Color.White.copy(alpha = .5f), 13.sp,
                        lineHeight = if (tablet) 18.sp else 17.sp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (handle != null) Box(Modifier.size(32.dp, 46.dp).then(handle).then(additive),
                contentAlignment = Alignment.CenterEnd) {
                Icon(Glyph.Reorder, Modifier.size(24.dp).semantics { contentDescription = text(PLAYER_REORDER) },
                    Color.White.copy(alpha = .3f))
            }
        }
        if (tablet && divider) Spacer(Modifier.align(Alignment.BottomEnd).then(travel)
            .padding(start = 5.dp + cover + 12.dp).fillMaxWidth().height(.5.dp).then(normal)
            .background(Color.White.copy(alpha = .22f)))
    }
}

internal fun PlayerQueueSnapshot.upcoming() =
    (queued + upNext + autoplay).filter { it.queueId == null || it.queueId != currentQueueId }

internal fun queueDropTarget(
    visible: List<LazyListItemInfo>, movable: Set<Long>, center: Float, top: Float = Float.NEGATIVE_INFINITY,
): Long? =
    visible.asSequence()
        .filter { (it.key as? Long) in movable && it.offset + it.size > top }
        // In a section gap, use the closest song edge. Headers never become drop targets.
        .minByOrNull { maxOf(it.offset - center, center - (it.offset + it.size), 0f) }
        ?.key as? Long

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun PlayerUi.PlayerQueuePage(
    modifier: Modifier, layout: PlayerLayout, header: Dp, position: QueuePosition?,
    ownsTitle: Boolean, fade: ClosedFloatingPointRange<Float>?, active: Boolean, placed: Boolean = active,
) {
    val tablet = layout == PlayerLayout.Tablet
    val queue = state.queue
    val pending = remember(queue.currentQueueId, queue.serviceGeneration, queue.canRemove, active, state.shuffleEnabled) {
        mutableStateListOf<Long>()
    }
    val raw = remember(queue) { queue.upcoming() }
    val latestRaw by rememberUpdatedState(raw)
    for (id in pending) key(id) {
        LaunchedEffect(pending, id) {
            withTimeoutOrNull(2500L) { snapshotFlow { latestRaw.none { it.queueId == id } }.first { it } }
            pending.remove(id)
        }
    }
    val host = remember(raw, pending.toList()) {
        if (pending.isEmpty()) raw else raw.filterNot { it.queueId in pending }
    }
    val movable = remember(host) { host.mapNotNull { it.queueId }.toSet() }
    var reorder by remember(queue.currentQueueId, active, queue.canMove) { mutableStateOf<QueueReorder?>(null) }
    val move = reorder
    val from = remember(host, move) { if (move == null) -1 else host.indexOfFirst { it.queueId == move.id } }
    val upcoming = remember(host, move, move?.slot) { move?.display(host, from) ?: host }
    val latestHost by rememberUpdatedState(host)
    val latestActions by rememberUpdatedState(actions)
    LaunchedEffect(move, move?.released, from < 0) {
        if (move == null) return@LaunchedEffect
        if (from < 0) {
            reorder = null
        } else if (move.released) {
            val settle = launch { move.remaining.animateTo(0f, spring(1f, 500f)) }
            // Old snapshots can still arrive from a read started before the move.
            withTimeoutOrNull(2500L) {
                snapshotFlow { latestHost.getOrNull(move.slot)?.queueId }.first { it == move.id }
            }
            settle.join()
            reorder = null
        }
    }
    val history = queue.history
    fun historyKey(index: Int): Any = history[index].queueId ?: "history$index"
    fun upcomingKey(index: Int): Any = upcoming[index].queueId ?: "next$index"
    val historyIndices = remember(history) { history.indices.associate { historyKey(it) to it } }
    val upcomingIndices = remember(upcoming) { upcoming.indices.associate { upcomingKey(it) to it } }
    val currentIndex = if (history.isEmpty()) 0 else history.size + 3
    val list = rememberLazyListState(currentIndex)
    val anchor = remember(list) { PlayerQueueHeaderAnchor(list, Current) }
    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current
    val row = with(density) { 56.dp.roundToPx().toFloat() }
    val gap = if (tablet) 6.dp else 16.dp
    val slot = if (tablet) 1.dp else header + 16.dp
    val slotPx = with(density) { slot.roundToPx().toFloat() }
    val coverPx = with(density) { header.toPx().coerceAtLeast(1f) }
    val scope = rememberCoroutineScope()
    val allowPull by rememberUpdatedState(active && history.isEmpty())
    val pull = remember(list, coverPx) {
        PlayerQueueTopOverscroll(scope, if (tablet) row else coverPx,
            isAtTop = { !list.canScrollBackward }, enabled = { allowPull })
    }
    val latestPull by rememberUpdatedState(pull)
    var controlsHeight by remember { mutableIntStateOf(0) }
    var historyHeading by remember { mutableIntStateOf(0) }
    var autoHeight by remember { mutableIntStateOf(0) }
    var noticeHeight by remember { mutableIntStateOf(0) }
    var viewport by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val autoCount = queue.autoplay.count { it.queueId == null || it.queueId != queue.currentQueueId && it.queueId !in pending }
    val auto = state.autoplay == true || autoCount > 0
    val autoIndex = upcoming.size - autoCount
    val notice = queue.isTruncated || upcoming.isEmpty() && !auto
    val inset = when (layout) {
        PlayerLayout.Portrait -> 28.5.dp
        PlayerLayout.Narrow -> 28.dp
        PlayerLayout.Tablet -> 24.dp
    }
    fun visible(key: String) = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key }
    fun headerTop() = visible(Current)?.offset?.toFloat()
        ?: if (list.firstVisibleItemIndex > currentIndex) -slotPx else list.layoutInfo.viewportEndOffset.toFloat()
    var requested by remember { mutableStateOf<Long?>(null) }
    var keepCollapsed by remember { mutableStateOf(false) }
    fun select(id: Long) {
        requested = id
        keepCollapsed = visible(Controls)?.offset == 0
        actions.playQueueItem(id)
    }
    LaunchedEffect(requested, queue.currentQueueId, currentIndex, active) {
        val id = requested ?: return@LaunchedEffect
        if (!active || id != queue.currentQueueId) return@LaunchedEffect
        snapshotFlow { controlsHeight > 0 && !list.isScrollInProgress }.first { it }
        if (requested != id) return@LaunchedEffect
        list.animateScrollToItem(currentIndex, if (keepCollapsed) slotPx.roundToInt() else 0)
        if (requested == id) requested = null
    }
    val sticky = {
        list.layoutInfo.visibleItemsInfo.firstOrNull {
            (it.key == Controls || it.key == History) && it.offset <= 0
        }?.let { it.offset + it.size + pull.offset } ?: 0f
    }
    val normal = Modifier.queueViewportFade(viewport, list, controlsFadeRange = { fade }, contentTop = sticky)
    val additive = Modifier.queueViewportFade(viewport, list, additive = true,
        controlsFadeRange = { fade }, contentTop = sticky)
    fun dragTop() = visible(Controls)?.let { it.offset + it.size + pull.offset } ?: sticky()
    fun dragCenter(drag: QueueReorder) = queueDragCenter(
        drag.center, dragTop(), list.layoutInfo.viewportEndOffset.toFloat(), row,
    ) - pull.offset
    val firstSong = currentIndex + 2 // current song and controls
    fun songIndex(slot: Int) = firstSong + slot + if (auto && slot >= autoIndex) 1 else 0
    fun moveToFinger(drag: QueueReorder) {
        val items = list.layoutInfo.visibleItemsInfo
        val key = queueDropTarget(items, movable, dragCenter(drag), dragTop() - pull.offset) ?: return
        // Resolve the measured key in the displayed order, independent of history and section headers.
        val slot = upcomingIndices[key] ?: return
        if (slot == drag.slot || host.getOrNull(slot)?.queueId == null) return
        val first = list.firstVisibleItemIndex
        if (items.any { it.index == first && (it.key == key || it.key == drag.id) }) {
            list.requestScrollToItem(first, list.firstVisibleItemScrollOffset)
        }
        drag.slot = slot
        haptics.performHapticFeedback(if (Build.VERSION.SDK_INT >= 34) HapticFeedbackType.SegmentFrequentTick
            else HapticFeedbackType.TextHandleMove)
    }
    // Local function references compare equal even when their captured queue or layout changes.
    val updateSlot by rememberUpdatedState { drag: QueueReorder -> moveToFinger(drag) }
    fun scrollStep(drag: QueueReorder, seconds: Float): Float {
        val info = list.layoutInfo
        val top = dragTop()
        val bottom = info.viewportEndOffset.toFloat()
        val speed = queueReorderScrollSpeed(drag.center, top, bottom, row, with(density) { 900.dp.toPx() })
        if (speed == 0f) return 0f
        return queueDragScrollDelta(info.visibleItemsInfo, drag.id, speed * seconds,
            top - pull.offset, bottom - pull.offset, songIndex(0), songIndex(upcoming.lastIndex))
    }
    val nextScroll by rememberUpdatedState { drag: QueueReorder, seconds: Float -> scrollStep(drag, seconds) }
    SideEffect { anchor.update(state.lyricsPlaybackId, active && move == null && requested == null) }
    val dragging = move?.takeIf { it.moved && !it.released }
    LaunchedEffect(list, dragging) {
        val drag = dragging ?: return@LaunchedEffect
        var previous = withFrameNanos { it }
        while (isActive) {
            val now = withFrameNanos { it }
            if (reorder !== drag || drag.released) break
            val seconds = ((now - previous) / 1_000_000_000f).coerceIn(0f, .04f)
            previous = now
            val delta = nextScroll(drag, seconds)
            if (delta == 0f) continue
            // requestScrollToItem cancels an in-progress scroll. Finish this step before changing the anchor.
            list.scroll(MutatePriority.UserInput) { scrollBy(delta) }
            updateSlot(drag)
        }
    }
    val tabletPadding = if (tablet) Modifier.fillMaxSize().padding(top = 32.dp, bottom = 72.dp) else Modifier
    BoxWithConstraints(modifier.then(tabletPadding)) {
        val viewportHeight = constraints.maxHeight.toFloat()
        val height = fade?.endInclusive?.coerceIn(0f, viewportHeight) ?: viewportHeight
        val bottom = with(density) { (viewportHeight - height).toDp() }
        val horizontal = if (tablet) maxOf(24.dp, maxWidth * .08f) else inset
        val historyHeight = if (history.isEmpty()) 0f else
            historyHeading + history.size * row + with(density) { gap.toPx() }
        val autoPx = if (auto) autoHeight.toFloat() else 0f
        val noticePx = if (notice) noticeHeight else 0
        val songHeight = upcoming.size * row + autoPx + noticePx
        val content = slotPx + controlsHeight + songHeight
        val tail = playerQueueTailHeight(height, content, row, fade?.let { height - it.start } ?: row, slotPx,
            keepHeaderCollapsed = requested != null && keepCollapsed)
        val threshold = with(density) { 8.dp.toPx() }
        fun songSectionStart(items: List<LazyListItemInfo>): Float? =
            queueSectionTop(items, upcomingIndices, row) { index -> if (auto && index >= autoIndex) autoPx else 0f }
                ?: items.firstOrNull { it.key == "autoplay" }?.let { it.offset - autoIndex * row }
                ?: items.firstOrNull { it.key == "tail" }?.let { it.offset - songHeight }
        fun historyStart(items: List<LazyListItemInfo>) =
            queueSectionTop(items, historyIndices, row)?.minus(historyHeading)
        fun restoreHeader(layoutInfo: LazyListLayoutInfo) {
            val items = layoutInfo.visibleItemsInfo
            val headerInfo = items.firstOrNull { it.key == Current }
            if (headerInfo != null && headerInfo.index != currentIndex) return
            val measured = headerInfo?.offset?.toFloat()
                ?: historyStart(items)?.plus(historyHeight)
                ?: songSectionStart(items)?.minus(slotPx + controlsHeight)
            anchor.restore(layoutInfo, measured)
        }
        val restoreLatest by rememberUpdatedState { info: LazyListLayoutInfo -> restoreHeader(info) }
        LaunchedEffect(list, anchor) {
            snapshotFlow { list.layoutInfo }.collect { restoreLatest(it) }
        }
        LaunchedEffect(list, currentIndex, placed, position) {
            if (placed) return@LaunchedEffect
            requested = null
            anchor.cancel()
            list.scrollToItem(currentIndex, 0)
            position?.top = 0f
            position?.visible = 1f
        }
        LaunchedEffect(list, currentIndex, position, coverPx, placed) {
            if (position == null || !placed) return@LaunchedEffect
            snapshotFlow { (headerTop() + pull.offset) to list.layoutInfo.viewportEndOffset.toFloat() }.collect { (y, end) ->
                val top = y.coerceIn(-coverPx, end)
                position.top = top
                position.visible = ((minOf(top + coverPx, end) - maxOf(top, 0f)) / coverPx).coerceIn(0f, 1f)
            }
        }
        PlayerQueueSnapEffect(list, active, { reorder == null }, { headerTop() }, onUserDrag = {
            requested = null
            anchor.cancel()
        }) { top, travel ->
            playerQueueSnapTarget(top, slotPx, height,
                when { travel >= threshold -> 1; travel <= -threshold -> -1; else -> 0 },
                history.isNotEmpty(), content + tail >= height + slotPx - .5f, historyHeight,
                ((coverPx - with(density) { 40.dp.toPx() }) / 2f).coerceAtLeast(0f))
        }
        // Keep transparent rows out of hit testing under the controls. The page itself stays full height.
        Box(Modifier.fillMaxSize().padding(bottom = bottom).clipToBounds().nestedScroll(pull)
            .onGloballyPositioned {
                viewport = it
                position?.viewport = it
            }) {
            if (history.isEmpty()) {
                BasicText(text(PLAYER_HISTORY), Modifier.offset { IntOffset(0, pull.offset.roundToInt() - historyHeading) }
                    .onSizeChanged { historyHeading = it.height }.padding(horizontal = horizontal)
                    .padding(top = 4.dp, bottom = 10.dp).playerAdditiveBlend().clearAndSetSemantics {}, heading)
            }
            LazyColumn(Modifier.fillMaxSize().graphicsLayer { translationY = pull.offset }
                .then(anchor).onGloballyPositioned { restoreHeader(list.layoutInfo) }, state = list,
                userScrollEnabled = active, overscrollEffect = null,
                contentPadding = PaddingValues(horizontal = horizontal - 5.dp)) {
                if (history.isNotEmpty()) {
                    stickyHeader(key = History) {
                        val hitBlock = if (active) Modifier.pointerInput(Unit) { detectTapGestures {} } else Modifier
                        BasicText(text(PLAYER_HISTORY), Modifier.fillMaxWidth().then(hitBlock)
                            .onSizeChanged { historyHeading = it.height }
                            .padding(horizontal = 5.dp).padding(top = 4.dp, bottom = 10.dp)
                            .playerAdditiveBlend().semantics { heading() }, heading)
                    }
                    itemsIndexed(history, key = { i, _ -> historyKey(i) }) { i, track ->
                        QueueSongRow(track, tablet, i < history.lastIndex, Modifier.animateItem(
                            placementSpec = tween(400, easing = rowEasing)), normal, additive, null, active, placed, ::select)
                    }
                    item("history_gap") { Spacer(Modifier.height(gap)) }
                    stickyHeader(key = "boundary") { Spacer(Modifier.height(0.dp)) }
                }
                item(Current) {
                    Box(Modifier.height(slot).fillMaxWidth().padding(horizontal = 5.dp)) {
                        if (layout == PlayerLayout.Portrait && ownsTitle) {
                            val titleDirection = LocalLayoutDirection.current
                            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                Row(Modifier.height(header), verticalAlignment = Alignment.CenterVertically) {
                                    val coverTap = if (coverGesturesEnabled && active) {
                                        Modifier.semantics { contentDescription = state.title }
                                            .playerClick { actions.selectDetail(null) }
                                    } else Modifier
                                    Spacer(Modifier.size(header).then(coverTap))
                                    Spacer(Modifier.width(12.dp))
                                    CompositionLocalProvider(LocalLayoutDirection provides titleDirection) {
                                        TitleRow(Modifier.weight(1f).then(Modifier.queueViewportFade(viewport, list,
                                            additive = true, controlsFadeRange = { fade })), 16, 34.dp, marqueeEdge = 12.dp)
                                    }
                                }
                            }
                        }
                    }
                }
                stickyHeader(key = Controls) {
                    val hitBlock = if (active) Modifier.pointerInput(Unit) { detectTapGestures {} } else Modifier
                    Column(Modifier.fillMaxWidth().then(hitBlock)
                        .onSizeChanged { controlsHeight = it.height }
                        .padding(horizontal = 5.dp)) { QueueHeading(tablet, active) }
                }
                fun songs(start: Int, end: Int) {
                    items(end - start, key = { i -> upcomingKey(start + i) }) { i ->
                        val index = start + i
                        val track = upcoming[index]
                        val id = track.queueId
                        val pin = LocalPinnableContainer.current
                        val handle = when {
                            !queue.canMove || id == null -> null
                            !active || move?.released == true || pending.isNotEmpty() -> Modifier
                            else -> Modifier.pointerInput(id, queue.currentQueueId) {
                                var pinned: PinnableContainer.PinnedHandle? = null
                                fun finishDrag(commit: Boolean = false) {
                                    pinned?.release()
                                    pinned = null
                                    val drag = reorder?.takeIf { it.id == id && !it.released } ?: return
                                    if (!commit || !drag.moved) {
                                        reorder = null
                                        return
                                    }
                                    drag.release(latestHost)?.let { latestActions.moveQueueItem(id, it) }
                                    haptics.performHapticFeedback(HapticFeedbackType.GestureEnd)
                                }
                                try {
                                    detectDragGesturesAfterLongPress(
                                        onDragStart = {
                                            val source = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == id }
                                            if (source != null && reorder == null) {
                                                requested = null
                                                anchor.cancel()
                                                pinned = pin?.pin()
                                                reorder = QueueReorder(id, latestHost.indexOfFirst { it.queueId == id },
                                                    source.offset + source.size / 2f + latestPull.offset)
                                                haptics.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                                            }
                                        },
                                        onDragCancel = { finishDrag() },
                                        onDragEnd = { finishDrag(commit = true) },
                                    ) { change, amount ->
                                        val drag = reorder
                                        if (drag != null && drag.id == id && !drag.released) {
                                            change.consume()
                                            // Only pointer deltas move the viewport center. Scrolling moves the slot.
                                            drag.dragBy(amount.y)
                                            if (drag.moved) updateSlot(drag)
                                        }
                                    }
                                } finally {
                                    finishDrag()
                                }
                            }
                        }
                        val moving = move?.takeIf { it.id == id }
                        val placement = if (moving != null) {
                            // During a swap layoutInfo can still map the key to its previous slot.
                            // The destination slot already has the right offset, including the autoplay gap.
                            val destination = songIndex(index)
                            Modifier.zIndex(1f).graphicsLayer {
                                val slotTop = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == destination }?.offset
                                translationY = if (!moving.moved || slotTop == null) 0f else
                                    (dragCenter(moving) - row / 2f - slotTop) * moving.remaining.value
                            }
                        } else Modifier.animateItem(placementSpec = tween(400, easing = rowEasing))
                        // Layer-only motion doesn't change layoutInfo. Invalidate the moving row's
                        // masks inside both drawing layers, including the release spring.
                        val redraw = if (moving != null) Modifier.drawWithContent {
                            moving.center
                            moving.remaining.value
                            drawContent()
                        } else Modifier
                        val mix = state.autoMix
                        val remove: (() -> Unit)? = if (active && placed && move == null && queue.canRemove && id != null &&
                            id != mix?.leadId && id != mix?.followId) {
                            {
                                if (id !in pending) {
                                    pending.add(id)
                                    latestActions.removeQueueItem(id)
                                }
                            }
                        } else null
                        QueueSongRow(track, tablet, index < end - 1, placement,
                            normal.then(redraw), additive.then(redraw), handle, active, placed, ::select, remove)
                    }
                }
                songs(0, autoIndex)
                if (auto) item("autoplay") {
                    Column(additive.onSizeChanged { autoHeight = it.height }.padding(horizontal = 5.dp)
                        .padding(top = 16.dp, bottom = 12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Glyph.Infinity, Modifier.size(22.dp), Color.White.copy(alpha = .92f))
                            BasicText(text(PLAYER_AUTOPLAY), Modifier.padding(start = 4.dp), heading)
                        }
                        BasicText(text(PLAYER_AUTOPLAY_DESCRIPTION), style = TextStyle(Color.White.copy(alpha = .5f), 13.sp))
                    }
                }
                songs(autoIndex, upcoming.size)
                if (notice) item("notice") {
                    BasicText(text(if (queue.isTruncated) PLAYER_TRUNCATED else PLAYER_EMPTY_QUEUE),
                        additive.onSizeChanged { noticeHeight = it.height }.padding(horizontal = 5.dp, vertical = 24.dp),
                        TextStyle(Color.White.copy(alpha = .5f), 15.sp))
                }
                item("tail") { Spacer(Modifier.height(with(density) { tail.toDp() })) }
            }
            val before = historyHeight + slotPx + controlsHeight
            val fullList = layout != PlayerLayout.Portrait
            PlayerQueueScrollbar(active, { list.isScrollInProgress },
                { if (fullList) pull.offset else visible(Controls)?.let { it.offset + it.size + pull.offset } },
                {
                    val items = list.layoutInfo.visibleItemsInfo
                    val start = songSectionStart(items)
                    val origin = if (fullList) {
                        historyStart(items) ?: visible(Current)?.let { it.offset - historyHeight }
                            ?: start?.minus(before)
                    } else start
                    origin?.plus(pull.offset)
                }, songHeight + tail + if (fullList) before else 0f,
                if (fullList) height else (height - slotPx - controlsHeight).coerceAtLeast(0f),
                Modifier.matchParentSize())
        }
    }
}
