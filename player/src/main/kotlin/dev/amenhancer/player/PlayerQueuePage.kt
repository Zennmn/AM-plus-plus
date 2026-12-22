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
import androidx.compose.ui.graphics.*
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
import dev.amenhancer.module.i18n.ModuleText
import dev.amenhancer.module.i18n.ModuleText.*
import dev.amenhancer.player.contract.*
import dev.amenhancer.player.contract.RepeatMode
import kotlin.math.roundToInt
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.first

private const val Current = "queue_current_song"
private const val Controls = "queue_upcoming_controls"
private const val History = "queue_history_section"
private val heading = TextStyle(Color.White.copy(alpha = .92f), 17.sp, FontWeight.SemiBold)
private val rowEasing = CubicBezierEasing(.34f, .52f, .07f, 1f)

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
) {
    val cover = if (tablet) 48.dp else 46.dp
    Box(modifier) {
        Row(Modifier.fillMaxWidth().height(56.dp)
            .padding(horizontal = 5.dp, vertical = if (tablet) 4.dp else 5.dp),
            verticalAlignment = Alignment.CenterVertically) {
            val click = if (interactive) Modifier.playerClick(state.queue.canPlay(track)) {
                select(requireNotNull(track.queueId))
            } else Modifier
            Row(Modifier.weight(1f).then(click), verticalAlignment = Alignment.CenterVertically) {
                Artwork(track.artwork.takeIf { placed }, Modifier.size(cover).then(normal), 5.dp, cover)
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
        if (tablet && divider) Spacer(Modifier.align(Alignment.BottomEnd)
            .padding(start = 5.dp + cover + 12.dp).fillMaxWidth().height(.5.dp).then(normal)
            .background(Color.White.copy(alpha = .22f)))
    }
}

internal fun PlayerQueueSnapshot.upcoming() =
    (queued + upNext + autoplay).filter { it.queueId == null || it.queueId != currentQueueId }

internal fun queueDropTarget(visible: List<LazyListItemInfo>, movable: Set<Long>, center: Float): Long? =
    visible.asSequence()
        .filter { (it.key as? Long) in movable }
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
    val upcoming = remember(queue) { queue.upcoming() }
    val movable = remember(upcoming) { upcoming.mapNotNull { it.queueId }.toSet() }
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
    var controlsHeight by remember { mutableIntStateOf(0) }
    var historyHeading by remember { mutableIntStateOf(0) }
    var autoHeight by remember { mutableIntStateOf(0) }
    var noticeHeight by remember { mutableIntStateOf(0) }
    var viewport by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val auto = state.autoplay == true || queue.autoplay.any { it.queueId != queue.currentQueueId }
    val autoIndex = upcoming.size - queue.autoplay.count { it.queueId == null || it.queueId != queue.currentQueueId }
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
    var dragging by remember(queue) { mutableStateOf<Long?>(null) }
    var dragCenter by remember(queue) { mutableFloatStateOf(0f) }
    var lastTarget by remember(queue) { mutableStateOf<Long?>(null) }
    fun visibleDestination() = queueDropTarget(list.layoutInfo.visibleItemsInfo, movable, dragCenter - pull.offset)
    val dragId = dragging
    val from = dragId?.let { upcomingIndices[it] } ?: -1
    val to = if (from >= 0) (visibleDestination() ?: lastTarget)?.let { upcomingIndices[it] } ?: from else from
    SideEffect { anchor.update(state.lyricsPlaybackId, active && dragId == null && requested == null) }
    LaunchedEffect(list, queue, dragId, active) {
        if (!active || dragId == null) return@LaunchedEffect
        val edge = with(density) { 56.dp.toPx() }
        val maxSpeed = with(density) { 900.dp.toPx() }
        list.scroll(MutatePriority.UserInput) {
            var previous = withFrameNanos { it }
            while (isActive && dragging == dragId) {
                val now = withFrameNanos { it }
                if (dragging != dragId) break
                val layoutInfo = list.layoutInfo
                val speed = queueReorderScrollSpeed(dragCenter, maxOf(layoutInfo.viewportStartOffset.toFloat(), sticky()),
                    layoutInfo.viewportEndOffset.toFloat(), edge, maxSpeed)
                val seconds = ((now - previous) / 1_000_000_000f).coerceIn(0f, .04f)
                if (speed != 0f) scrollBy(speed * seconds)
                previous = now
            }
        }
    }
    LaunchedEffect(list, queue, dragId, active) {
        if (!active || dragId == null) return@LaunchedEffect
        snapshotFlow { visibleDestination().takeIf { dragging == dragId } }.collect { target ->
            if (target != null && target != lastTarget) {
                lastTarget = target
                haptics.performHapticFeedback(if (Build.VERSION.SDK_INT >= 34) HapticFeedbackType.SegmentFrequentTick
                    else HapticFeedbackType.TextHandleMove)
            }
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
        val restoreLatest by rememberUpdatedState(::restoreHeader)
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
        PlayerQueueSnapEffect(list, active, { dragging == null }, ::headerTop, onUserDrag = {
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
                        val moving = id != null && id == dragging
                        val shift by animateFloatAsState(when {
                            index > from && index <= to -> -row
                            index < from && index >= to -> row
                            else -> 0f
                        }, spring(1f, 400f))
                        val pin = LocalPinnableContainer.current
                        val handle = when {
                            !queue.canMove || id == null -> null
                            !active -> Modifier
                            else -> Modifier.pointerInput(queue, id, pin, actions) {
                                var pinned: PinnableContainer.PinnedHandle? = null
                                fun finishDrag() {
                                    if (dragging == id) dragging = null
                                    pinned?.release()
                                    pinned = null
                                }
                                try {
                                    detectDragGesturesAfterLongPress(
                                        onDragStart = {
                                            val source = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == id }
                                            if (source != null) {
                                                requested = null
                                                anchor.cancel()
                                                pinned = pin?.pin()
                                                dragCenter = source.offset + source.size / 2f + pull.offset
                                                lastTarget = id
                                                dragging = id
                                                haptics.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                                            }
                                        },
                                        onDragCancel = ::finishDrag,
                                        onDragEnd = {
                                            val target = if (dragging == id) visibleDestination() ?: lastTarget else null
                                            finishDrag()
                                            if (target != null && target != id) actions.moveQueueItem(id, target)
                                            haptics.performHapticFeedback(HapticFeedbackType.GestureEnd)
                                        },
                                    ) { change, amount ->
                                        if (dragging == id) {
                                            change.consume()
                                            dragCenter += amount.y
                                        }
                                    }
                                } finally {
                                    finishDrag()
                                }
                            }
                        }
                        QueueSongRow(track, tablet, index < end - 1,
                            Modifier.animateItem(placementSpec = tween(400, easing = rowEasing))
                                .graphicsLayer { translationY = shift; alpha = if (moving) 0f else 1f }
                                .then(if (moving) Modifier.clearAndSetSemantics {} else Modifier),
                            normal, additive, handle, active, placed, ::select)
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
            if (from >= 0) {
                QueueSongRow(upcoming[from], tablet, divider = false,
                    Modifier.fillMaxWidth().padding(horizontal = horizontal - 5.dp)
                        .offset { IntOffset(0, (dragCenter - row / 2f).roundToInt()) }
                        .clearAndSetSemantics {},
                    normal, additive, Modifier, interactive = false, placed = placed, select = {})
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
