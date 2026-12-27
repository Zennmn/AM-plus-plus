package dev.amenhancer.player

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.zIndex
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.LayerOutsets
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.*
import dev.amenhancer.module.automix.AutoMixCoverDissolve
import dev.amenhancer.module.hook.TabletArtworkLayoutPolicy
import dev.amenhancer.module.i18n.ModuleText.COMPACT_LYRICS
import dev.amenhancer.module.i18n.ModuleText.PLAYER_COLLAPSE
import dev.amenhancer.player.contract.PlayerDetail
import dev.amenhancer.player.contract.PlayerSheetStatus
import dev.amenhancer.player.sheet.ArtworkFrame
import dev.amenhancer.player.sheet.PlayerSheetState
import dev.amenhancer.player.sheet.SheetArtwork
import dev.amenhancer.player.sheet.mix
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

@Composable
private fun PlayerUi.Handle(modifier: Modifier, width: Dp = 60.dp, height: Dp = 4.dp, alpha: Float = .6f) {
    Box(modifier.semantics { contentDescription = text(PLAYER_COLLAPSE) }
        .playerClick(onClick = actions::requestCollapse), contentAlignment = Alignment.Center) {
        Spacer(Modifier.size(width, height).background(Color.White.copy(alpha = alpha), CircleShape))
    }
}

@Composable
internal fun detailProgress(detail: PlayerDetail?) =
    animateFloatAsState(if (detail != null) 1f else 0f, spring(1.2f, 800f, visibilityThreshold = .0001f))

private fun detailAlpha(progress: Float) = ((progress - .08f) / .82f).coerceIn(0f, 1f)
private fun detailScale(progress: Float) = mix(.92f, 1f, progress.coerceIn(0f, 1f))

private fun controlsSpring(shown: Boolean) = spring<Float>(1f, if (shown) 405f else 105f)

internal val PlayerUi.coverGesturesEnabled get() =
    artwork.sheet.status == PlayerSheetStatus.EXPANDED && controlsActive && state.page.overlay == null

@Composable
private fun PlayerUi.DetailPages(
    modifier: Modifier, entry: () -> Float, layout: PlayerLayout, header: Dp = 0.dp,
    controlsTop: () -> Dp = { 0.dp }, shift: () -> Float = { 0f }, travel: () -> Dp = { 0.dp },
    coverCenter: Float? = null, queuePosition: QueuePosition? = null, controlsHeight: Dp = 0.dp,
    lyricInset: Dp = 0.dp, queueControlsTop: Dp = 0.dp,
) {
    var visited by remember { mutableStateOf(setOfNotNull(detail)) }
    var last by remember { mutableStateOf(detail) }
    if (detail != null && detail != last) SideEffect {
        last = detail
        visited = visited + detail
    }
    val atCover by remember(entry) { derivedStateOf { entry() == 0f } }
    val idle = layout == PlayerLayout.Portrait && detail == null && atCover && coverGesturesEnabled
    LaunchedEffect(idle, lyricsEnabled, queueEnabled) {
        if (!idle) return@LaunchedEffect
        delay(750)
        for (type in PlayerDetail.entries) {
            val enabled = if (type == PlayerDetail.Lyrics) lyricsEnabled else queueEnabled
            if (!enabled || type in visited) continue
            withFrameNanos { }
            visited = visited + type
        }
    }
    val page = detail ?: last
    if (page == null && visited.isEmpty()) return
    val tablet = layout == PlayerLayout.Tablet
    val entryThreshold = if (tablet) 0f else .08f
    val entered by remember(entry, entryThreshold) { derivedStateOf { entry() > entryThreshold } }
    val settled by remember(entry) { derivedStateOf { entry() == 1f } }
    val showPages = entered && (tablet || artwork.fullActive)
    val density = LocalDensity.current
    val inset = when (layout) {
        PlayerLayout.Portrait -> header - 2.dp
        PlayerLayout.Narrow -> header + 16.dp
        PlayerLayout.Tablet -> 0.dp
    }
    val transition = page?.let { updateTransition(it, label = "Player detail") }
    BoxWithConstraints(modifier.clipToBounds()) {
        val height = maxHeight
        val mounted = PlayerDetail.entries.filter { it == page || it in visited }
        for (type in mounted) key(type) {
            val opacity = transition?.animateFloat(transitionSpec = {
                if (targetState == type) tween(250, delayMillis = 50) else tween(250)
            }) { if (it == type) 1f else 0f } ?: remember { mutableFloatStateOf(0f) }
            val visible by remember(opacity) { derivedStateOf { opacity.value > 0f } }
            val placed = showPages && visible
            val selected = placed && detail == type
            val interactive = selected && artwork.fullActive
            val layer = Modifier.fillMaxSize().zIndex(if (page == type) 1f else 0f)
                .then(if (interactive) Modifier else Modifier.clearAndSetSemantics {})
                .layout { measurable, constraints ->
                    val child = measurable.measure(constraints)
                    layout(child.width, child.height) {
                        if (placed) child.place(0, 0)
                    }
                }.graphicsLayer {
                    translationY = travel().toPx()
                    val pageAlpha = opacity.value
                    // Scale follows page-to-page opacity, matching MeiloX's Lyrics <-> Queue switch.
                    scaleX = detailScale(pageAlpha)
                    scaleY = scaleX
                    alpha = detailAlpha(entry()) * pageAlpha
                    compositingStrategy = CompositingStrategy.ModulateAlpha
                }
            if (type == PlayerDetail.Lyrics) {
                key(lyrics.theme) {
                    LyricsPage(layer.padding(top = inset), layout, coverCenter, with(density) { controlsHeight.toPx() },
                        selected = selected, lyricInset = lyricInset) { h ->
                        with(density) {
                            controlsFadeRange(h, shift(), travel().toPx(), (controlsTop() - inset).toPx())
                        }
                    }
                }
            } else {
                PlayerQueuePage(layer, layout, header, queuePosition,
                    interactive && settled && queuePosition?.settled == true,
                    if (tablet) null else with(density) {
                        controlsFadeRange(height.toPx(), 0f, 0f, queueControlsTop.toPx())
                    }, active = interactive, placed = placed)
            }
        }
    }
}

internal fun SheetArtwork.coverTargetAspect(
    portrait: Boolean, outgoing: OutgoingArtwork?, cardVideoReady: Boolean,
): Float = when {
    portrait && outgoing?.portrait == false -> outgoing.image.cardAspect(outgoing.content)
    // The tall video and its poster both shrink towards the square detail header.
    portrait -> 1f
    else -> heldAspect ?: if (cardVideoReady) 1f else displayedBitmap.cardAspect(region)
}

@Composable
private fun PlayerUi.Cover(
    modifier: Modifier, pausedScale: Float = .75f, entry: State<Float>? = null,
    shiftX: Dp = 0.dp, shiftY: Dp = 0.dp, header: Dp = 0.dp, queue: QueuePosition? = null,
    captured: Boolean = false, immersive: Boolean = portraitArtworkVisible,
) {
    if (state.isVideo) {
        MusicVideoCover(modifier, entry, shiftX, shiftY, header, queue)
        return
    }
    val density = LocalDensity.current
    val visible = foreground && artwork.sheet.status != PlayerSheetStatus.COLLAPSED
    val target = if (state.isPlaying) 0f else 1f
    val paused = if (visible) animateFloatAsState(target, playerPlaybackSpec(state.isPlaying)) else null
    val staticSwap = visible && !captured && !artwork.sharing && state.autoMix == null && mixArtwork == null &&
        artwork.cover == null && editorialSource == null
    val outgoing = mixArtwork?.outgoing
    val region = artwork.region
    val targetAspect = artwork.coverTargetAspect(immersive, outgoing, editorialSource != null && editorialReady)
    val duration = when {
        mixArtwork != null -> AutoMixCoverDissolve.dissolveMs.toInt()
        editorialSource != null && editorialReady -> 300
        else -> 400
    }
    val aspect = if (captured) rememberUpdatedState(targetAspect)
        else animateFloatAsState(targetAspect, tween(duration), label = "Album aspect")
    artwork.full.Image(modifier, artwork,
        content = when {
            outgoing != null && !outgoing.portrait && immersive -> {
                { ArtworkImage(outgoing.image, Modifier.fillMaxSize(), outgoing.content) }
            }
            staticSwap -> { { StaticCoverDissolve(artwork.track, artwork.displayedBitmap, region) } }
            else -> null
        },
        aspect = { aspect.value },
    ) { base ->
        with(density) {
            val p = entry?.value ?: 0f
            val normalPlayback = 1f - (1f - pausedScale) * (paused?.value ?: target)
            val playback = if (immersive) 1f else normalPlayback
            val scale = mix(playback, 1f, p)
            val side = mix(base.width, header.toPx(), p) * scale
            val center = base.center + Offset(shiftX.toPx(), shiftY.toPx() + (queue?.offset ?: 0f)) * p
            val card = artworkCardSize(side, aspect.value)
            val bounds = Rect(center - Offset(card.width / 2, card.height / 2), card)
            val cardAlpha = if (outgoing != null) mixArtwork.cardAlpha(immersive)
                else if (immersive) portraitCardAlpha(p) else 1f
            ArtworkFrame(bounds, mix(12.dp.toPx(), 10.dp.toPx(), p) * scale,
                18.dp.toPx() * (1f - p) * scale,
                cardAlpha * if (artwork.sheet.transitioning) mix(1f, queue?.opacity ?: 1f, p) else 1f)
        }
    }
}

@Composable
private fun StaticCoverDissolve(track: Pair<Long?, String?>?, bitmap: android.graphics.Bitmap?, region: Rect) {
    AnimatedContent(Triple(track, bitmap, region), Modifier.fillMaxSize(), transitionSpec = {
        val exit = if (initialState.second?.isRecycled == false) fadeOut(tween(400)) else ExitTransition.None
        (fadeIn(tween(400)) + scaleIn(initialScale = .92f, animationSpec = tween(400)) togetherWith exit).using(null)
    }, contentKey = { it.first }, label = "Album artwork") { (_, image, content) ->
        ArtworkImage(image, Modifier.fillMaxSize().drawWithContent {
            if (image?.isRecycled != true) drawContent()
        }, content)
    }
}

internal class PortraitMeasurements {
    var titlePx by mutableIntStateOf(0)
    var headerPx by mutableIntStateOf(0)
}

/** Reserve the controls first. Only the square and the space below it may shrink. */
internal class PortraitGeometry(
    screenWidth: Dp, height: Dp, bottomInset: Dp = 0.dp,
    measuredTitle: Dp = 0.dp, measuredHeader: Dp = 0.dp,
) {
    val width = minOf(screenWidth, 540.dp)
    val compact = height < 600.dp
    val handle = if (compact) 28.dp else 38.dp
    val inset = width * .081f
    val controls = width - inset * 2
    val title = if (measuredTitle > 0.dp) maxOf(34.dp, measuredTitle) else if (compact) 46.dp else 54.dp
    val headerTitle = if (measuredHeader > 0.dp) maxOf(34.dp, measuredHeader) else 39.dp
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
    geometry: PortraitGeometry, measurements: PortraitMeasurements, motion: State<Float>, topInset: Dp, leftInset: Dp, rightInset: Dp,
) {
    Box(Modifier.fillMaxSize()) {
        val atCover by remember(motion) { derivedStateOf { motion.value == 0f } }
        val atHeader by remember(motion) { derivedStateOf { motion.value == 1f } }
        val openLyrics = coverGesturesEnabled && detail == null && atCover && lyricsEnabled && !state.isVideo
        val tall = portraitArtworkVisible || mixArtwork?.outgoing?.portrait == true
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
            val queue = rememberQueuePosition(atCover)
            val inlineHeaderVisible = detail == PlayerDetail.Queue && atHeader && queue.settled
            val headerX = 28.5.dp
            val titleY = headerTop + (header - headerTitle) / 2
            val titleX = headerX + header + 12.dp
            val headerWidth = (width - headerX - titleX).coerceAtLeast(0.dp)
            val shown = detail != PlayerDetail.Lyrics || state.page.controlsVisible
            val shift by animateFloatAsState(if (shown) 0f else .6f, controlsSpring(shown))
            var portrait by remember { mutableStateOf<LayoutCoordinates?>(null) }
            var railOrigin by remember { mutableStateOf<Float?>(null) }
            var railInset by remember { mutableStateOf<(() -> Float)?>(null) }
            val density = LocalDensity.current
            Box(safe.wrapContentWidth().width(width).onPlaced { portrait = it }) {
                Box(Modifier.matchParentSize().queueHeaderClip(queue, headerTop) { motion.value }) {
                    val coverTap = if (openLyrics && !tall) openLyricsClick else Modifier
                    Cover(Modifier.absoluteOffset(x = (width - size) / 2, y = artworkY).size(size).then(coverTap), entry = motion,
                        shiftX = headerX + (header - width) / 2, shiftY = headerTop + (header - size) / 2 - artworkY,
                        header = header, queue = queue)
                }
                Handle(Modifier.align(Alignment.TopCenter).size(96.dp, handle))
                DetailPages(Modifier.fillMaxSize().padding(top = headerTop), { motion.value }, PlayerLayout.Portrait, header,
                    {
                        val origin = railOrigin
                        val inset = railInset
                        val top = if (origin != null && inset != null) with(density) { (origin + inset()).toDp() } else progressTop
                        top - headerTop
                    }, { shift }, { (titleTop + title - detailY).coerceAtLeast(0.dp) * (1f - motion.value) },
                    queuePosition = queue, controlsHeight = footer, queueControlsTop = progressTop - headerTop)
                if (coverGesturesEnabled && detail != null && atHeader && !inlineHeaderVisible && queue.headerVisible) {
                    Box(Modifier.matchParentSize().queueHeaderClip(queue, headerTop) { motion.value }) {
                        Box(Modifier.absoluteOffset(headerX, headerTop).size(header)
                            .graphicsLayer { translationY = queue.offset }
                            .semantics { contentDescription = state.title }
                            .playerClick { actions.selectDetail(null) })
                    }
                }
                Box(Modifier.matchParentSize().queueHeaderClip(queue, headerTop) { motion.value }
                    .layout { measurable, constraints ->
                        val child = measurable.measure(constraints)
                        layout(child.width, child.height) { if (!inlineHeaderVisible) child.place(0, 0) }
                    }) {
                    TitleRow(Modifier.absoluteOffset(inset, titleTop).width(controls)
                        .graphicsLayer {
                            val progress = motion.value
                            translationX = (titleX.roundToPx() - inset.roundToPx()) * progress
                            translationY = (titleY.roundToPx() - titleTop.roundToPx() + queue.offset) * progress
                        }.playerAdditiveLayer { LayerOutsets(28.dp, 4.dp, 28.dp, 4.dp) },
                        18, 34.dp, portraitEntry = motion, widthDelta = controls - headerWidth,
                        heightDelta = headerTitle - title, inlineHeaderVisible = inlineHeaderVisible,
                        onAlbumSize = { measurements.titlePx = it.height },
                        onHeaderSize = { measurements.headerPx = it.height })
                }
                AnimatedVisibility(shown, Modifier.align(Alignment.BottomCenter),
                    enter = slideInVertically { it }, exit = slideOutVertically { it }) {
                    val opacity = transition.animateFloat(
                        transitionSpec = { spring(stiffness = Spring.StiffnessMediumLow) },
                    ) { if (it == EnterExitState.Visible) 1f else 0f }
                    DisposableEffect(Unit) {
                        onDispose {
                            railOrigin = null
                            railInset = null
                        }
                    }
                    DisposableEffect(lyricsMenu) { onDispose { lyricsMenu?.place(null) } }
                    val gap = with(LocalDensity.current) { PortraitLyricsMenuRailGap.toPx() }
                    Column(Modifier.width(controls).padding(bottom = bottom).graphicsLayer {
                        alpha = opacity.value
                        compositingStrategy = CompositingStrategy.ModulateAlpha
                    }) {
                        Progress(Modifier.fillMaxWidth().height(progress)) { track, inset, actual ->
                            // Express the lyric fade in page coordinates so shell scale cancels.
                            portrait?.takeIf { it.isAttached }?.let {
                                railOrigin = it.localPositionOf(track, Offset.Zero).y
                                railInset = actual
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

@Composable
private fun PlayerUi.NarrowCover(modifier: Modifier, side: Dp, video: Boolean) {
    val pages = trackSwipe.captured
    val ratio = if (pages == null) state.videoAspectRatio else remember(pages) { state.videoAspectRatio }
    val swipe = modifier.trackSwipeGesture(this, coverGesturesEnabled, requireUnconsumedDown = true) { size, down ->
        val viewport = Size(size.width.toFloat(), size.height.toFloat())
        val card = if (state.isVideo) musicVideoCardSize(viewport, state.videoAspectRatio) else viewport
        val origin = Offset((viewport.width - card.width) / 2f, (viewport.height - card.height) / 2f)
        if (Rect(origin, card).contains(down)) card.width.roundToInt() else 0
    }
    Box(swipe) {
        // Keep the native video and the sheet's artwork anchor mounted while the captured pages move.
        val live = if (pages == null) Modifier else Modifier.graphicsLayer { alpha = 0f }.clearAndSetSemantics { }
        Cover(Modifier.matchParentSize().then(live), pausedScale = .95f, captured = pages != null)
        if (pages != null) {
            val density = LocalDensity.current
            val sidePx = with(density) { side.roundToPx().toFloat() }
            val viewport = Size(sidePx, sidePx)
            val card = if (video) musicVideoCardSize(viewport, ratio) else viewport
            val width = with(density) { card.width.roundToInt().toDp() }
            val height = with(density) { card.height.roundToInt().toDp() }
            val scale = remember(pages) {
                val frame = artwork.full.frame?.bounds
                val baseWidth = artwork.full.baseSize?.width
                if (video || frame == null || baseWidth == null) 1f else frame.size.maxDimension / baseWidth
            }
            Box(Modifier.align(Alignment.Center).size(width, height).clipToBounds()) {
                pages.forEachIndexed { page, track ->
                    if (track != null) Artwork(track.artwork, Modifier.matchParentSize().graphicsLayer {
                        translationX = trackSwipe.offset(page, size.width)
                        scaleX = scale
                        scaleY = scale
                    }, 12.dp, width, 18.dp, trimBlackBars = artwork.trimBlackBars, fit = !video)
                }
            }
        }
    }
}

@Composable
internal fun PlayerUi.NarrowLandscapePlayer(topInset: Dp, bottom: Dp, left: Dp, right: Dp) {
    BoxWithConstraints(Modifier.fillMaxSize().padding(top = topInset)) {
        val entry by detailProgress(detail)
        val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
        val start = maxOf(64.dp, if (rtl) right else left)
        val safeEnd = if (rtl) left else right
        val end = maxOf(64.dp, safeEnd)
        val screenHeight = maxHeight + topInset
        val available = (maxHeight - bottom).coerceAtLeast(1.dp)
        val side = minOf(available, (maxWidth - start - end - 32.dp).coerceAtLeast(0.dp) * .46f)
        val target = if (available < 228.dp) 40.dp else 48.dp
        val controls = available - target
        // Scale the two metadata lines and symbols together, independently of the lyric typography.
        val headerScale = (screenHeight / 430.dp).coerceIn(.8f, 1f)
        val font = 20f * headerScale
        val density = LocalDensity.current
        // Preserve two 48dp touch rows before allowing large text to fill a short window.
        val line = with(density) { (24f * headerScale).sp.toDp() }
            .coerceAtMost(((controls - 96.dp) / 2).coerceAtLeast(17.dp))
        val titleHeight = maxOf(line * 2, 34.dp)
        val textSize = with(density) { minOf(font.sp.toDp(), line * .86f).toSp() }
        // The resting rail is 12dp into Progress. Reserve 16dp below the volume rail
        // and space the three centers equally without overlapping the time / quality row.
        val pitch = minOf(maxOf(58.dp, controls * .212f), (controls - titleHeight - 28.dp) / 2)
        val volume = pitch >= 54.dp
        val progressTop = maxOf(titleHeight, if (volume) minOf(controls * .375f - 2.dp, controls - pitch * 2 - 28.dp)
            else (controls - 112.dp + titleHeight) / 2)
        val albumTop = (screenHeight * .245f - topInset - titleHeight / 2).coerceIn(0.dp, progressTop - titleHeight)
        val detailTop = (screenHeight * .174f - topInset - titleHeight / 2).coerceIn(0.dp, albumTop)
        val top = lerp(albumTop, detailTop, entry)
        val bodyHeight = (controls - top - titleHeight - 16.dp).coerceAtLeast(0.dp)
        val pages = trackSwipe.captured
        val video = if (pages == null) state.isVideo else remember(pages) { state.isVideo }
        val coverTop = if (video) (available - side) / 2 else 0.dp
        NarrowCover(Modifier.offset(start, coverTop).size(side), side, video)
        Handle(Modifier.align(Alignment.TopCenter).offset((start - end) / 2, (-39).dp).size(96.dp, 32.dp), alpha = .32f)
        var titleMenuPane by remember { mutableStateOf<LayoutCoordinates?>(null) }
        val paneStart = start + side + 32.dp
        val paneWidth = (maxWidth - paneStart - end).coerceAtLeast(0.dp)
        val contentInset = minOf(10.dp, paneWidth * .03f)
        val queue = rememberQueuePosition(entry == 0f)
        Box(Modifier.fillMaxSize().padding(start = paneStart, end = end)
            .onGloballyPositioned { titleMenuPane = it }) {
            val shown = detail != PlayerDetail.Lyrics || state.page.controlsVisible
            val visibility = animateFloatAsState(if (shown) 1f else 0f, controlsSpring(shown))
            if (entry < .9f) {
                val button = minOf(64.dp, (paneWidth - contentInset) / 3)
                val height = (controls - progressTop).coerceAtLeast(0.dp)
                Box(Modifier.offset(y = progressTop).fillMaxWidth().height(height).padding(start = contentInset)
                    .graphicsLayer { alpha = 1f - detailAlpha(entry) }) {
                    Progress(Modifier.fillMaxWidth().height(48.dp))
                    val playHeight = if (volume) minOf(button, (pitch - 36.dp) * 2)
                        else (height - 48.dp).coerceIn(0.dp, button)
                    val playTop = if (volume) 12.dp + pitch - playHeight / 2 else 48.dp
                    Transport(Modifier.align(Alignment.TopCenter).offset(y = playTop)
                        .width(214.dp + button).height(playHeight), button, 45.dp, 42.dp,
                        modes = false, equalSlots = false)
                    if (volume) {
                        val center = 12.dp + pitch * 2
                        val half = minOf(24.dp, height - center)
                        PlayerVolumeSlider(Modifier.offset(y = center - half).fillMaxWidth().height(half * 2))
                    }
                }
            }
            DetailPages(Modifier.fillMaxSize().padding(start = contentInset, top = top).layout { measurable, constraints ->
                val inset = 28.dp.roundToPx()
                val child = measurable.measure(constraints.offset(horizontal = inset * 2))
                layout(constraints.maxWidth, child.height) { child.placeRelative(-inset, 0) }
            }, { entry }, PlayerLayout.Narrow, titleHeight,
                { available - top - target }, { .6f * (1f - visibility.value) }, { bodyHeight * (1f - entry) },
                queuePosition = queue, controlsHeight = target + bottom,
                lyricInset = (available / 2 - detailTop - titleHeight - 16.dp).coerceAtLeast(0.dp),
                queueControlsTop = available - top - target)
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
        if (queue.opacity > 0f || entry < 1f) {
            // Only the header reaches into the trailing margin. Keep its entire hit area inside the safe bounds.
            val headerEnd = maxOf(safeEnd, (maxWidth * .081f - 17.dp).coerceIn(40.dp, 64.dp))
            Box(Modifier.matchParentSize().padding(start = paneStart, end = headerEnd).queueHeaderClip(queue, top) { entry }) {
                TitleRow(Modifier.offset(y = top).heightIn(min = titleHeight).fillMaxWidth().padding(start = contentInset)
                    .graphicsLayer { translationY = queue.offset * entry }
                    .playerAdditiveLayer { LayerOutsets(28.dp, 4.dp, 28.dp, 4.dp) },
                    font.roundToInt(), 34.dp, actionGap = 48.dp * headerScale - 34.dp, textSize = textSize,
                    lineHeight = with(density) { line.toSp() }, titleMenuPane = { titleMenuPane },
                    symbolScale = headerScale)
            }
        }
    }
}

internal val tabletPaneEasing = Easing { ((1 - cos(PI * it)) / 2).toFloat() }

@Composable
internal fun rememberTabletPane(sheet: PlayerSheetState, detail: PlayerDetail?): State<Float> {
    val targetPane = if (detail == null) 0f else 1f
    val pane = remember { Animatable(targetPane) }
    val status = sheet.status
    LaunchedEffect(targetPane, status, sheet.transitioning) {
        when {
            status == PlayerSheetStatus.COLLAPSED || (sheet.transitioning && targetPane == 1f && pane.value == 0f) ->
                pane.snapTo(targetPane)
            status == PlayerSheetStatus.EXPANDED && !sheet.transitioning ->
                pane.animateTo(targetPane, tween(280, easing = tabletPaneEasing))
        }
    }
    return pane.asState()
}

@Composable
internal fun PlayerUi.TabletPlayerLayout(pane: State<Float>) = with(LocalDensity.current) {
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val labelHeight = 24.dp.roundToPx()
        val g = remember(constraints, labelHeight) {
            TabletArtworkLayoutPolicy.songColumn(constraints.maxWidth, constraints.maxHeight,
                nativeProgressLabelHeightPx = labelHeight)
        } ?: return@BoxWithConstraints
        val split = (constraints.maxWidth * TabletArtworkLayoutPolicy.SONG_WIDTH_FRACTION).toInt().toDp()
        val width = g.contentWidth.toDp()
        val centered = (maxWidth - width) / 2
        val cover = g.coverSize.toDp()
        val title = (g.lineHeight * 2).toDp()
        val volume = g.volumeHeight.toDp()
        // The smallest viewports can leave the policy's flexible transport row empty.
        // Use the spare lower track for controls in that case and keep the cover slot intact.
        val mediaTop = g.mediaTop.toDp()
        val transport = maxOf(g.mediaHeight.toDp(), minOf(44.dp, (maxHeight - mediaTop - volume - g.outputSize.toDp()).coerceAtLeast(0.dp)))
        val volumeTop = maxOf(g.volumeTop.toDp(), mediaTop + transport)
        val button = if (g.mediaHeight.toDp() >= 44.dp) g.mediaButtonSize.toDp() else 44.dp
        val target = minOf(width / 5, transport, button)
        val style = TabletProgressStyle(g.progressTrackHeight.toDp(),
            (8f * TabletArtworkLayoutPolicy.REFERENCE_PIXEL_SCALE).toDp(), g.progressLabelGap.toDp(),
            (g.progressHeight - g.progressTrackHeight - g.progressLabelGap).toDp(), g.labelFontPx.toDp().toSp())
        var titleMenuPane by remember { mutableStateOf<LayoutCoordinates?>(null) }
        Box(Modifier.offset { IntOffset(lerp(centered, g.contentLeft.toDp(), pane.value).roundToPx(), 0) }
            .width(width).fillMaxHeight().onGloballyPositioned { titleMenuPane = it }) {
            val handleTarget = 40.dp
            Handle(Modifier.align(Alignment.TopCenter)
                .offset(y = g.thumbCenterY.toDp() - handleTarget / 2).size(104.dp, handleTarget),
                g.thumbWidth.toDp(), g.thumbHeight.toDp())
            Cover(Modifier.offset(y = g.coverTop.toDp()).size(cover), immersive = editorialSource != null)
            TitleRow(Modifier.offset(y = g.metadataTop.toDp()).fillMaxWidth().heightIn(min = title)
                .playerAdditiveLayer { LayerOutsets(28.dp, 4.dp, 28.dp, 4.dp) },
                g.metadataFontPx.toDp().toSp().value.roundToInt(), minOf(g.menuSize.toDp(), title),
                actionGap = (8f * TabletArtworkLayoutPolicy.REFERENCE_PIXEL_SCALE).toDp(),
                textSize = g.metadataFontPx.toDp().toSp(), lineHeight = g.lineHeight.toDp().toSp(),
                titleMenuPane = { titleMenuPane })
            Progress(Modifier.offset(y = g.progressTop.toDp()).fillMaxWidth().height(g.progressHeight.toDp()), tablet = style)
            Transport(Modifier.offset(y = mediaTop).fillMaxWidth().height(transport), target,
                minOf(g.playIconSize.toDp(), target),
                (g.skipIconSize.toDp() * (80f / 134f) / (39f / 40f)).coerceAtMost(target), modes = true,
                modeSize = g.modeIconSize.toDp())
            PlayerVolumeSlider(Modifier.offset(y = volumeTop).fillMaxWidth().height(volume), tablet = true)
        }
        val detailWidth = maxWidth - split
        DetailPages(Modifier.offset(x = split).width(detailWidth).fillMaxHeight()
            .graphicsLayer { translationX = size.width * (if (rtl) -.12f else .12f) * (1f - pane.value) },
            { pane.value }, PlayerLayout.Tablet, coverCenter = (g.coverTop.toDp() + cover / 2).toPx())
        if (lyricsMenu != null) {
            DisposableEffect(lyricsMenu) { onDispose { lyricsMenu.place(null) } }
            Spacer(Modifier.align(Alignment.TopEnd)
                .offset(x = -TabletLyricsMenuEndInset, y = TabletLyricsMenuTopInset)
                .onGloballyPositioned { lyricsMenu.place(it, visibility = pane) })
        }
        val outputSize = maxOf(g.outputSize, g.modeIconSize).toDp()
        val offset = (g.outputSize.toDp() - outputSize) / 2
        val outputTop = maxOf(g.outputTop.toDp(), volumeTop + volume + g.gap.toDp())
        Box(Modifier.offset(g.outputLeft.toDp() + offset, outputTop + offset)) {
            OutputButton(outputSize, tablet = true, modeSize = g.modeIconSize.toDp())
        }
        val toolEnd = (maxWidth - centered - width - 16.dp - 96.dp).coerceIn(0.dp, 44.dp)
        Toolbar(Modifier.align(Alignment.BottomEnd).padding(end = toolEnd, bottom = 12.dp), 44.dp, tablet = true)
    }
}
