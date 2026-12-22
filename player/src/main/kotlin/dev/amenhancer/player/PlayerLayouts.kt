package dev.amenhancer.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.zIndex
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.*
import dev.amenhancer.module.hook.TabletArtworkLayoutPolicy
import dev.amenhancer.module.i18n.ModuleText.COMPACT_LYRICS
import dev.amenhancer.module.i18n.ModuleText.PLAYER_COLLAPSE
import dev.amenhancer.player.contract.PlayerDetail
import dev.amenhancer.player.contract.PlayerSheetStatus
import dev.amenhancer.player.sheet.ArtworkFrame
import dev.amenhancer.player.sheet.miniPlayerSwipeDirection
import dev.amenhancer.player.sheet.mix
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Composable
private fun PlayerUi.Handle(modifier: Modifier, width: Dp = 60.dp, height: Dp = 4.dp) {
    Box(modifier.semantics { contentDescription = text(PLAYER_COLLAPSE) }
        .playerClick(onClick = actions::requestCollapse), contentAlignment = Alignment.Center) {
        Spacer(Modifier.size(width, height).background(Color.White.copy(alpha = .6f), CircleShape))
    }
}

@Composable
internal fun detailProgress(detail: PlayerDetail?) =
    animateFloatAsState(if (detail != null) 1f else 0f, spring(1.2f, 800f, visibilityThreshold = .0001f))

private fun detailAlpha(progress: Float) = ((progress - .08f) / .82f).coerceIn(0f, 1f)

private fun controlsSpring(shown: Boolean) = spring<Float>(1f, if (shown) 405f else 105f)

internal val PlayerUi.coverGesturesEnabled get() =
    artwork.sheet.status == PlayerSheetStatus.EXPANDED && controlsActive && state.page.overlay == null

internal fun keepTabletLyricsPrepared(layout: PlayerLayout, detail: PlayerDetail?) =
    layout == PlayerLayout.Tablet && detail == PlayerDetail.Lyrics

@Composable
private fun PlayerUi.DetailPages(
    modifier: Modifier, entry: () -> Float, layout: PlayerLayout, header: Dp = 0.dp,
    controlsTop: Dp = 0.dp, shift: Float = 0f, travel: Dp = 0.dp,
    coverCenter: Float? = null, queuePosition: QueuePosition? = null, controlsHeight: Dp = 0.dp,
) {
    val fullActive = artwork.fullActive
    val prepareLyrics = keepTabletLyricsPrepared(layout, detail)
    if (!fullActive && !prepareLyrics) return
    var last by remember { mutableStateOf(detail) }
    if (detail != null) SideEffect { last = detail }
    val page = detail ?: last ?: return
    val entryVisible by remember(entry) { derivedStateOf { entry() > .08f } }
    val showPages = fullActive && entryVisible
    if (!showPages && !prepareLyrics) return
    val density = LocalDensity.current
    val tablet = layout == PlayerLayout.Tablet
    val inset = when (layout) {
        PlayerLayout.Portrait -> header - 2.dp
        PlayerLayout.Narrow -> header + 16.dp
        PlayerLayout.Tablet -> 0.dp
    }
    val transition = updateTransition(page, label = "Player detail")
    BoxWithConstraints(modifier.clipToBounds()) {
        val height = maxHeight
        for (type in PlayerDetail.entries) {
            if (!showPages && type != PlayerDetail.Lyrics) continue
            val opacity = transition.animateFloat(transitionSpec = {
                if (targetState == type) tween(250, delayMillis = 50) else tween(250)
            }) { if (it == type) 1f else 0f }
            val fading by remember(opacity) { derivedStateOf { opacity.value > 0f } }
            if (page != type && !fading) continue
            val layer = Modifier.fillMaxSize().zIndex(if (page == type) 1f else 0f).graphicsLayer {
                translationY = travel.toPx()
                alpha = detailAlpha(entry()) * opacity.value
                compositingStrategy = CompositingStrategy.ModulateAlpha
            }
            if (type == PlayerDetail.Lyrics) {
                key(lyrics.theme) {
                    LyricsPage(layer.padding(top = inset), layout, coverCenter, with(density) { controlsHeight.toPx() }) { h ->
                        with(density) { controlsFadeRange(h, shift, travel.toPx(), (controlsTop - inset).toPx()) }
                    }
                }
            } else {
                PlayerQueuePage(layer, layout, header, queuePosition,
                    queuePosition?.settled == true && detail == PlayerDetail.Queue && entry() == 1f,
                    if (tablet) null else with(density) {
                        controlsFadeRange(height.toPx(), shift, travel.toPx(), controlsTop.toPx())
                    })
            }
        }
    }
}

@Composable
private fun PlayerUi.Cover(
    modifier: Modifier, pausedScale: Float = .75f, entry: State<Float>? = null,
    shiftX: Dp = 0.dp, shiftY: Dp = 0.dp, header: Dp = 0.dp, queue: QueuePosition? = null,
) {
    if (state.isVideo) {
        MusicVideoCover(modifier, entry, shiftX, shiftY, header, queue)
        return
    }
    val density = LocalDensity.current
    val visible = foreground && artwork.sheet.status != PlayerSheetStatus.COLLAPSED
    val target = if (state.isPlaying) 0f else 1f
    val paused = if (visible) animateFloatAsState(target, playerPlaybackSpec(state.isPlaying)) else null
    val change = remember { Animatable(1f) }
    val track = artwork.track
    var previous by remember { mutableStateOf(track) }
    val mixing = state.autoMix != null || mixArtwork != null
    LaunchedEffect(track, visible, mixing) {
        if (!visible || mixing) change.snapTo(1f)
        if (!visible || mixing || previous == null) previous = track
        if (previous != track) {
            previous = track
            change.snapTo(0f)
            change.animateTo(1f, tween(400))
        }
    }
    val player = editorialPlayer
    val blend = mixArtwork?.portrait
    val portrait = editorialSource?.portrait == true && blend?.target != AutoMixPortraitTarget.Square
    val squareSource = editorialSource?.takeUnless { it.portrait || mixArtwork?.holdSquareVideo == true }
    val still = mixArtwork?.squareStill
    artwork.full.Image(modifier, artwork,
        content = if (blend != null && !blend.keepDissolve) {
            {
                ArtworkImage(blend.incomingSquare, Modifier.fillMaxSize())
                if (blend.showLeadSquare) {
                    ArtworkImage(blend.leadSquare, Modifier.fillMaxSize().graphicsLayer { alpha = 1f - blend.squareReveal.value })
                }
            }
        } else null,
        overlay = if (player != null && squareSource != null) {
            { EditorialSquareArtwork(player, squareSource, playEditorialArtwork && (entry?.value ?: 0f) <= 0f, Modifier.fillMaxSize()) }
        } else if (still != null) {
            { ArtworkImage(still, Modifier.fillMaxSize().graphicsLayer { alpha = mixArtwork.squareStillAlpha.value }) }
        } else null,
    ) { base ->
        with(density) {
            val p = entry?.value ?: 0f
            val normalPlayback = 1f - (1f - pausedScale) * (paused?.value ?: target)
            val recovery = portraitRecovery?.value ?: 1f
            val playback = if (portrait) mix(normalPlayback, 1f, recovery) else normalPlayback
            val scale = mix(playback, 1f, p) * (.92f + .08f * change.value)
            val side = mix(base.width, header.toPx(), p) * scale
            val center = base.center + Offset(shiftX.toPx(), shiftY.toPx() + (queue?.offset ?: 0f)) * p
            val bounds = Rect(center - Offset(side / 2, side / 2), Size(side, side))
            val cardAlpha = blend?.squareAlpha() ?: if (portrait) mix(1f, portraitCardAlpha(p), recovery) else 1f
            ArtworkFrame(bounds, mix(12.dp.toPx(), 10.dp.toPx(), p) * scale,
                18.dp.toPx() * (1f - p) * scale, cardAlpha * change.value * mix(1f, queue?.opacity ?: 1f, p))
        }
    }
}

/** Reserve the controls first. Only the square and the space below it may shrink. */
internal class PortraitGeometry(screenWidth: Dp, height: Dp, bottomInset: Dp = 0.dp) {
    val width = minOf(screenWidth, 540.dp)
    val compact = height < 600.dp
    val handle = if (compact) 28.dp else 38.dp
    val inset = width * .081f
    val controls = width - inset * 2
    val title = if (compact) 46.dp else 54.dp
    val progress = 48.dp
    val transport = (height * .12f).coerceIn(64.dp, 100.dp)
    val volume = (height * .086f).coerceIn(38.dp, 70.dp)
    val toolbar = if (compact) 44.dp else 54.dp
    val bottom = bottomInset + (if (compact) 0.dp else 12.dp)
    val footer = progress + transport + volume + toolbar + bottom
    val progressTop = height - footer
    val titleTop = progressTop - title - if (compact) 4.dp else 16.dp
    val size = minOf(width * .878f, (titleTop - handle - if (compact) 8.dp else 20.dp).coerceAtLeast(0.dp))
    val artworkY = handle + (titleTop - handle - size - 46.dp).coerceAtLeast(0.dp) * .5f
    val header = minOf(68.dp, (titleTop - handle).coerceAtLeast(0.dp))
    val headerTop = if (compact) handle else 42.dp
    val detailY = headerTop + header - 2.dp
}

@Composable
internal fun PlayerUi.PortraitPlayer(
    geometry: PortraitGeometry, motion: State<Float>, topInset: Dp, leftInset: Dp, rightInset: Dp,
) {
    Box(Modifier.fillMaxSize()) {
        val openLyrics = coverGesturesEnabled && detail == null && motion.value == 0f && lyricsEnabled && !state.isVideo
        val tall = portraitArtworkVisible || mixArtwork?.portrait?.outgoing != null
        val lyricsLabel = text(COMPACT_LYRICS)
        val openLyricsClick = Modifier.semantics { contentDescription = lyricsLabel }
            .playerClick { actions.selectDetail(PlayerDetail.Lyrics) }
        if (openLyrics && tall) {
            val height = with(LocalDensity.current) {
                val title = (geometry.titleTop + topInset).toPx()
                val host = artwork.sheet.geometry.hostBounds
                minOf(title, portraitArtworkBand(host.width, host.height, title).videoHeight).coerceAtLeast(0f).toDp()
            }
            Box(Modifier.fillMaxWidth().height(height).then(openLyricsClick))
        }
        val safe = Modifier.fillMaxSize().absolutePadding(left = leftInset, top = topInset, right = rightInset)
        with(geometry) {
            val entry = motion.value
            val queue = rememberQueuePosition(entry)
            val inlineHeaderVisible = detail == PlayerDetail.Queue && entry == 1f && queue.settled
            val headerX = 28.5.dp
            val titleY = lerp(titleTop, headerTop + (header - title) / 2, entry)
            val titleX = lerp(inset, headerX + header + 12.dp, entry)
            val shown = detail != PlayerDetail.Lyrics || state.page.controlsVisible
            val shift by animateFloatAsState(if (shown) 0f else .6f, controlsSpring(shown))
            var portrait by remember { mutableStateOf<LayoutCoordinates?>(null) }
            var trackTop by remember { mutableStateOf<Float?>(null) }
            val progressY = with(LocalDensity.current) { trackTop?.toDp() ?: progressTop }
            Box(safe.wrapContentWidth().width(width).onPlaced { portrait = it }) {
                val coverTap = if (openLyrics && !tall) openLyricsClick else Modifier
                Cover(Modifier.absoluteOffset(x = (width - size) / 2, y = artworkY).size(size).then(coverTap), entry = motion,
                    shiftX = headerX + (header - width) / 2, shiftY = headerTop + (header - size) / 2 - artworkY,
                    header = header, queue = queue)
                Handle(Modifier.align(Alignment.TopCenter).size(96.dp, handle))
                DetailPages(Modifier.fillMaxSize().padding(top = headerTop), { entry }, PlayerLayout.Portrait, header,
                    progressY - headerTop, shift, (titleTop + title - detailY).coerceAtLeast(0.dp) * (1f - entry),
                    queuePosition = queue, controlsHeight = footer)
                if (coverGesturesEnabled && detail != null && entry == 1f && !inlineHeaderVisible && queue.opacity > 0f) {
                    Box(Modifier.absoluteOffset(headerX, headerTop).size(header)
                        .graphicsLayer { translationY = queue.offset }
                        .semantics { contentDescription = state.title }
                        .playerClick { actions.selectDetail(null) })
                }
                if (!inlineHeaderVisible) {
                    TitleRow(Modifier.absoluteOffset(titleX, titleY).width((width - lerp(inset, headerX, entry) - titleX).coerceAtLeast(0.dp))
                        .height(title).graphicsLayer {
                            translationY = queue.offset * entry
                            alpha = mix(1f, queue.opacity, entry)
                        },
                        if (entry > .5f) 16 else 18, 34.dp)
                }
                AnimatedVisibility(shown, Modifier.align(Alignment.BottomCenter),
                    enter = slideInVertically { it }, exit = slideOutVertically { it }) {
                    val opacity = transition.animateFloat(
                        transitionSpec = { spring(stiffness = Spring.StiffnessMediumLow) },
                    ) { if (it == EnterExitState.Visible) 1f else 0f }
                    DisposableEffect(Unit) { onDispose { trackTop = null } }
                    DisposableEffect(lyricsMenu) { onDispose { lyricsMenu?.place(null) } }
                    val gap = with(LocalDensity.current) { PortraitLyricsMenuRailGap.toPx() }
                    Column(Modifier.width(controls).padding(bottom = bottom).graphicsLayer {
                        alpha = opacity.value
                        compositingStrategy = CompositingStrategy.ModulateAlpha
                    }) {
                        Progress(Modifier.fillMaxWidth().height(progress)) { track, inset ->
                            // Express the lyric fade in page coordinates so shell scale cancels.
                            portrait?.takeIf { it.isAttached }?.let {
                                trackTop = it.localPositionOf(track, Offset.Zero).y + inset
                            }
                            lyricsMenu?.place(track, Offset(0f, inset - gap), opacity)
                        }
                        Transport(Modifier.fillMaxWidth().height(transport), 64.dp, 44.dp, 44.dp, modes = false)
                        PlayerVolumeSlider(Modifier.fillMaxWidth().height(volume))
                        Toolbar(Modifier.fillMaxWidth().height(toolbar), minOf(48.dp, toolbar))
                    }
                }
            }
        }
    }
}

internal fun coverSwipeAxis(delta: Offset, slop: Float): SliderAxis =
    if (maxOf(abs(delta.x), abs(delta.y)) <= slop) SliderAxis.Waiting else sliderAxis(delta, slop)

@Composable
private fun PlayerUi.NarrowCover(modifier: Modifier) {
    val previous = caps.canPrevious
    val next = caps.canNext
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    var offset by remember { mutableFloatStateOf(0f) }
    var rebound by remember { mutableStateOf<Job?>(null) }
    val video = state.isVideo
    val ratio = state.videoAspectRatio
    val swipe = if (!coverGesturesEnabled || !previous && !next) Modifier else
        Modifier.pointerInput(actions, previous, next, video, ratio) {
            awaitEachGesture {
                // The MV button is a child and consumes its down before this handler sees it.
                val down = awaitFirstDown()
                val card = if (video) musicVideoCardSize(Size(size.width.toFloat(), size.height.toFloat()), ratio)
                    else Size(size.width.toFloat(), size.height.toFloat())
                val origin = Offset((size.width - card.width) / 2f + offset, (size.height - card.height) / 2f)
                if (!Rect(origin, card).contains(down.position)) return@awaitEachGesture
                val tracker = VelocityTracker()
                tracker.addPointerInputChange(down)
                var dragging = false
                var distance = 0f
                val travelLimit = minOf(24.dp.toPx(), card.width / 5f)
                fun allowed(delta: Float) = if (delta < 0f) next else previous
                fun move() {
                    offset = if (allowed(distance)) (distance * .35f).coerceIn(-travelLimit, travelLimit) else 0f
                }
                try {
                    while (!dragging) {
                        val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
                        if (!change.pressed || change.isConsumed) return@awaitEachGesture
                        tracker.addPointerInputChange(change)
                        val travel = change.position - down.position
                        when (coverSwipeAxis(travel, viewConfiguration.touchSlop)) {
                            SliderAxis.Waiting -> continue
                            SliderAxis.Vertical -> return@awaitEachGesture
                            SliderAxis.Horizontal -> {
                                if (!allowed(travel.x)) return@awaitEachGesture
                                rebound?.cancel()
                                dragging = true
                                distance = travel.x
                                change.consume()
                                move()
                            }
                        }
                    }
                    val released = horizontalDrag(down.id) { change ->
                        tracker.addPointerInputChange(change)
                        distance += change.positionChange().x
                        change.consume()
                        move()
                    }
                    if (released) {
                        currentEvent.changes.firstOrNull { it.id == down.id }?.let(tracker::addPointerInputChange)
                        val direction = miniPlayerSwipeDirection(distance, card.width.roundToInt(), tracker.calculateVelocity().x)
                        if (direction == 1 && next || direction == -1 && previous) {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            if (direction == 1) actions.next() else actions.previous()
                        }
                    }
                } finally {
                    if (dragging) rebound = scope.launch {
                        animate(offset, 0f, animationSpec = spring(dampingRatio = .75f, stiffness = 550f)) { value, _ ->
                            offset = value
                        }
                    }
                }
            }
        }
    Cover(modifier.then(swipe).graphicsLayer { translationX = offset }, pausedScale = .95f)
}

@Composable
internal fun PlayerUi.NarrowLandscapePlayer(bottom: Dp) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val entry by detailProgress(detail)
        val available = (maxHeight - bottom).coerceAtLeast(1.dp)
        val side = minOf(available, (maxWidth - 32.dp).coerceAtLeast(0.dp) * .46f)
        val short = available < 228.dp
        val target = if (short) 40.dp else 48.dp
        val titleHeight = with(LocalDensity.current) { maxOf(42.sp.toDp(), 34.dp) }
        val top = if (short) 0.dp else lerp(32.dp, 8.dp, entry)
        val bodyTop = top + titleHeight + if (short) 0.dp else 16.dp
        val bodyHeight = (available - bodyTop - target).coerceAtLeast(0.dp)
        val coverTop = if (state.isVideo) (available - side) / 2 else 0.dp
        NarrowCover(Modifier.offset(y = coverTop).size(side))
        Handle(Modifier.align(Alignment.TopCenter).offset(y = (-36).dp).size(96.dp, 32.dp))
        BoxWithConstraints(Modifier.fillMaxSize().padding(start = side + 32.dp)) {
            val queue = rememberQueuePosition(entry)
            val shown = detail != PlayerDetail.Lyrics || state.page.controlsVisible
            val visibility = animateFloatAsState(if (shown) 1f else 0f, controlsSpring(shown))
            val body = Modifier.offset(y = bodyTop).height(bodyHeight).fillMaxWidth()
            if (entry < .9f) {
                val width = maxWidth
                Column(body.graphicsLayer { alpha = 1f - detailAlpha(entry) },
                    verticalArrangement = Arrangement.SpaceEvenly) {
                    Progress(Modifier.fillMaxWidth().height(48.dp))
                    val modes = width >= 290.dp
                    Transport(Modifier.fillMaxWidth().heightIn(max = 64.dp), minOf(64.dp, width / if (modes) 5 else 3),
                        44.dp, 44.dp, modes)
                }
            }
            DetailPages(Modifier.fillMaxSize().padding(top = top).layout { measurable, constraints ->
                val inset = 28.dp.roundToPx()
                val child = measurable.measure(constraints.offset(horizontal = inset * 2))
                layout(constraints.maxWidth, child.height) { child.placeRelative(-inset, 0) }
            }, { entry }, PlayerLayout.Narrow, titleHeight,
                available - top - target, .6f * (1f - visibility.value), bodyHeight * (1f - entry),
                queuePosition = queue, controlsHeight = target + bottom)
            if (queue.opacity > 0f || entry < 1f) {
                TitleRow(Modifier.offset(y = top).height(titleHeight).fillMaxWidth().graphicsLayer {
                    translationY = queue.offset * entry
                    alpha = mix(1f, queue.opacity, entry)
                }, 18, 34.dp)
            }
            if (visibility.value > 0f) Toolbar(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(target)
                .graphicsLayer {
                    alpha = visibility.value
                    translationY = size.height - (bottom.toPx() + size.height) * visibility.value
                    compositingStrategy = CompositingStrategy.ModulateAlpha
                }, target)
            if (lyricsMenu != null) {
                DisposableEffect(lyricsMenu) { onDispose { lyricsMenu.place(null) } }
                Spacer(Modifier.align(AbsoluteAlignment.BottomLeft)
                    .fillMaxWidth()
                    .absoluteOffset(y = -(bottom + target + 8.dp))
                    .onGloballyPositioned { lyricsMenu.place(it, visibility = visibility) })
            }
        }
    }
}

@Composable
internal fun PlayerUi.TabletPlayerLayout() = with(LocalDensity.current) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val g = TabletArtworkLayoutPolicy.songColumn(constraints.maxWidth, constraints.maxHeight,
            nativeProgressLabelHeightPx = 24.dp.roundToPx()) ?: return@BoxWithConstraints
        val pane = detailProgress(detail)
        val split = maxWidth * TabletArtworkLayoutPolicy.SONG_WIDTH_FRACTION
        val width = g.contentWidth.toDp()
        val centered = (maxWidth - width) / 2
        val top = g.coverTop.toDp().coerceAtLeast(30.dp)
        val title = (g.lineHeight * 2).toDp().coerceIn(44.dp, 68.dp)
        val progress = maxOf(48.dp, g.progressHeight.toDp())
        val volume = g.volumeHeight.toDp().coerceIn(32.dp, 60.dp)
        val transport = g.mediaHeight.toDp().coerceIn(44.dp, 110.dp)
        val footer = 56.dp
        val controls = title + progress + transport + volume
        // Reserve touch targets even when the CSS media track collapses at low density.
        val metadataTop = minOf(g.metadataTop.toDp(), maxHeight - controls - footer)
        val cover = minOf(width, (metadataTop - top - 6.dp).coerceAtLeast(0.dp))
        val target = minOf(width / 5, transport, g.mediaButtonSize.toDp().coerceAtLeast(36.dp))
        Column(Modifier.absoluteOffset { IntOffset(lerp(centered, g.contentLeft.toDp(), pane.value).roundToPx(), 0) }
            .width(width).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally) {
            Handle(Modifier.height(top).width(104.dp), g.thumbWidth.toDp().coerceIn(42.dp, 72.dp),
                g.thumbHeight.toDp().coerceIn(3.dp, 6.dp))
            Cover(Modifier.size(cover))
            Spacer(Modifier.height((metadataTop - top - cover).coerceAtLeast(0.dp)))
            TitleRow(Modifier.fillMaxWidth().height(title),
                g.metadataFontPx.toDp().value.toInt().coerceIn(15, 23), minOf(g.menuSize.toDp(), title),
                actionGap = (8f * TabletArtworkLayoutPolicy.REFERENCE_PIXEL_SCALE).toDp())
            Progress(Modifier.fillMaxWidth().height(progress))
            Transport(Modifier.fillMaxWidth().height(transport), target,
                minOf(g.playIconSize.toDp(), target),
                (g.skipIconSize.toDp() * (80f / 134f) / (39f / 40f)).coerceAtMost(target), modes = true,
                modeSize = g.modeIconSize.toDp())
            PlayerVolumeSlider(Modifier.fillMaxWidth().height(volume), tablet = true)
        }
        val rightWidth = maxWidth - split
        DetailPages(Modifier.absoluteOffset(x = split).width(rightWidth).fillMaxHeight()
            .graphicsLayer { translationX = size.width * .12f * (1f - pane.value) },
            { pane.value }, PlayerLayout.Tablet, coverCenter = (top + cover / 2).toPx())
        if (lyricsMenu != null) {
            DisposableEffect(lyricsMenu) { onDispose { lyricsMenu.place(null) } }
            Spacer(Modifier.align(AbsoluteAlignment.TopRight)
                .absoluteOffset(x = -TabletLyricsMenuEndInset, y = TabletLyricsMenuTopInset)
                .onGloballyPositioned { lyricsMenu.place(it, visibility = pane) })
        }
        val outputSize = maxOf(g.outputSize, g.modeIconSize).toDp()
        val offset = (g.outputSize.toDp() - outputSize) / 2
        Box(Modifier.absoluteOffset(g.outputLeft.toDp() + offset, g.outputTop.toDp() + offset)) {
            OutputButton(outputSize, tablet = true, modeSize = g.modeIconSize.toDp())
        }
        val toolEnd = (maxWidth - centered - width - 16.dp - 96.dp).coerceIn(0.dp, 44.dp)
        Toolbar(Modifier.align(Alignment.BottomEnd).padding(end = toolEnd, bottom = 12.dp), 44.dp, tablet = true)
    }
}
