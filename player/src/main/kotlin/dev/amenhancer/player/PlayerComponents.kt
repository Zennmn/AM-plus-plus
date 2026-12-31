package dev.amenhancer.player

import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import com.kyant.shapes.RoundedRectangle
import dev.amenhancer.module.i18n.ModuleText
import dev.amenhancer.module.i18n.ModuleText.*
import dev.amenhancer.player.background.readBitmap
import dev.amenhancer.player.contract.PlayerArtworkState
import dev.amenhancer.player.contract.PlayerDetail
import dev.amenhancer.player.contract.RepeatMode
import dev.amenhancer.player.sheet.ArtworkFrame
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal val LocalPlayerForeground = compositionLocalOf { Color.White }

@Composable
internal fun Artwork(
    art: PlayerArtworkState?, modifier: Modifier, radius: Dp, requestSize: Dp, elevation: Dp = 0.dp,
    trimBlackBars: Boolean = false, fit: Boolean = false,
) {
    val pixels = with(LocalDensity.current) { requestSize.roundToPx() }
    val initial = art?.bitmap?.takeUnless { it.isRecycled } ?: art?.peek?.invoke()?.takeUnless { it.isRecycled }
    val (bitmap, region) = key(art, pixels, trimBlackBars) {
        val cached = if (trimBlackBars) initial?.cachedArtworkContent() else null
        val ready = initial?.takeUnless { trimBlackBars && it.needsArtworkAnalysis() && cached == null }
        produceState(ready to (cached ?: WholeArtwork)) {
            val image = initial ?: if (pixels > 0) art?.readBitmap(pixels) else null
            value = image to artworkContent(image, trimBlackBars)
        }.value
    }
    val analytic = RoundedCornerShape(radius)
    val continuous = RoundedRectangle(radius)
    val cardModifier = if (fit) {
        val aspect = key(art?.queueId) { animateFloatAsState(bitmap.cardAspect(region), tween(400)) }
        modifier.layout { measurable, constraints ->
            val w = constraints.maxWidth
            val h = constraints.maxHeight
            val card = artworkCardSize(minOf(w, h).toFloat(), aspect.value)
            val cw = card.width.roundToInt().coerceAtLeast(0)
            val ch = card.height.roundToInt().coerceAtLeast(0)
            val child = measurable.measure(Constraints.fixed(cw, ch))
            layout(w, h) { child.place((w - cw) / 2, (h - ch) / 2) }
        }
    } else modifier
    ArtworkImage(bitmap, cardModifier.shadow(elevation, analytic, clip = false).clip(continuous), region)
}

internal fun ArtworkFrame.cornerRadius() = radius.coerceAtMost(bounds.size.minDimension / 2f)

@Composable
internal fun ArtworkImage(bitmap: android.graphics.Bitmap?, modifier: Modifier, region: Rect = WholeArtwork) {
    val foreground = LocalPlayerForeground.current
    val placeholder = if (foreground.luminance() > .5f) Color(0xFF48484D) else Color(0xFFD8D8DE)
    Box(modifier.background(placeholder),
        contentAlignment = Alignment.Center) {
        if (bitmap == null || bitmap.isRecycled) {
            Icon(Glyph.Note, Modifier.fillMaxSize(.52f).alpha(.55f))
        } else if (region != WholeArtwork) {
            Spacer(Modifier.fillMaxSize().drawWithCache {
                val source = Size(bitmap.width.toFloat(), bitmap.height.toFloat())
                val destination = artworkDestination(source, region, size).toAndroidRectF()
                val paint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
                onDrawBehind {
                    if (!bitmap.isRecycled) clipRect {
                        drawContext.canvas.nativeCanvas.drawBitmap(bitmap, null, destination, paint)
                    }
                }
            })
        } else {
            Image(bitmap.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        }
    }
}

@Composable
private fun MarqueeLine(
    value: String, style: TextStyle, mini: Boolean, active: Boolean,
    modifier: Modifier = if (mini) Modifier else Modifier.fillMaxWidth(),
    edge: Dp = 28.dp,
) {
    if (mini) {
        BasicText(value, modifier, style = style, maxLines = 1, overflow = TextOverflow.Ellipsis)
        return
    }
    var viewport by remember { mutableIntStateOf(0) }
    var width by remember(value) { mutableIntStateOf(0) }
    BasicText(value, modifier.layoutMarqueeInset(edge).onSizeChanged { viewport = it.width }
        .graphicsLayer {
            compositingStrategy = if (edge > 0.dp && width + edge.roundToPx() > size.width) CompositingStrategy.Offscreen else CompositingStrategy.Auto
            clip = true
        }.drawWithCache {
            val f = (edge.toPx() / size.width.coerceAtLeast(1f)).coerceAtMost(.5f)
            val mask = Brush.horizontalGradient(
                0f to Color.Transparent,
                f * .25f to Color.Black.copy(alpha = .17f),
                f * .5f to Color.Black.copy(alpha = .35f),
                f * .75f to Color.Black.copy(alpha = .7f),
                f to Color.Black, 1f - f to Color.Black,
                1f - f * .75f to Color.Black.copy(alpha = .7f),
                1f - f * .5f to Color.Black.copy(alpha = .35f),
                1f - f * .25f to Color.Black.copy(alpha = .17f),
                1f to Color.Transparent,
            )
            onDrawWithContent {
                drawContent()
                if (edge > 0.dp && width + edge.roundToPx() > size.width) drawRect(mask, blendMode = BlendMode.DstIn)
            }
        }.basicMarquee(iterations = if (active && viewport > 0) Int.MAX_VALUE else 0, repeatDelayMillis = 3000, initialDelayMillis = 3000,
            spacing = MarqueeSpacing(30.dp - edge),
            velocity = with(LocalDensity.current) { (viewport.toDp() / 13.5f).coerceAtLeast(1.dp) })
        .padding(start = edge),
        style = style, maxLines = 1, softWrap = false, onTextLayout = { width = it.size.width })
}

// The leading padding travels with the marquee. Move its viewport back by the same
// amount so short text, and the resting position of long text, keep the original origin.
private fun Modifier.layoutMarqueeInset(edge: Dp) = layout { measurable, constraints ->
    val inset = edge.roundToPx()
    val text = measurable.measure(constraints.offset(horizontal = inset))
    layout(constraints.constrainWidth(text.width - inset), text.height) {
        if (constraints.maxWidth > 0) text.placeRelative(-inset, 0)
    }
}

@Composable
internal fun RowScope.ExplicitBadge(titleSize: Int, color: Color, label: String, inverted: Boolean = false) {
    val font = (titleSize / 2).coerceIn(9, 11)
    val alignment = if (inverted) Modifier.align(Alignment.CenterVertically) else Modifier.alignByBaseline()
    BasicText("E", alignment.padding(start = if (inverted) 6.dp else 5.dp)
        .background(color.copy(alpha = if (inverted) .62f else .18f), RoundedCornerShape(2.dp))
        .padding(horizontal = 3.dp, vertical = if (inverted) 1.dp else 0.dp)
        .clearAndSetSemantics { contentDescription = label },
        style = TextStyle((if (inverted) Color.Black else color).copy(alpha = .86f),
            font.sp, FontWeight.Bold, lineHeight = (font + 2).sp),
        maxLines = 1, softWrap = false)
}

@Composable
internal fun Metadata(
    title: String, artist: String, modifier: Modifier, font: Int, secondary: Int = font - 1,
    marquee: Boolean = false, mini: Boolean = false,
    explicitLabel: String? = null,
    textSize: TextUnit = font.sp, lineHeight: TextUnit? = null, marqueeEdge: Dp = 28.dp, narrow: Boolean = false,
) {
    val foreground = LocalPlayerForeground.current
    val weight = when {
        !mini -> FontWeight.Bold
        font == 15 -> FontWeight.Medium
        else -> FontWeight.SemiBold
    }
    val height = if (mini) font + 2 else if (font == 16) 20 else maxOf(21, font + 3)
    val platformStyle = PlatformTextStyle(includeFontPadding = false)
    Column(modifier, verticalArrangement = Arrangement.Center) {
        val titleStyle = TextStyle(foreground, textSize, weight, lineHeight = lineHeight ?: height.sp, platformStyle = platformStyle)
        if (explicitLabel == null) {
            MarqueeLine(title, titleStyle, mini, marquee, edge = marqueeEdge)
        } else {
            Row(Modifier.fillMaxWidth()) {
                MarqueeLine(title, titleStyle, mini, marquee,
                    Modifier.weight(1f, fill = false).alignByBaseline(), edge = marqueeEdge)
                ExplicitBadge(font, foreground, explicitLabel, inverted = narrow)
            }
        }
        MarqueeLine(artist, TextStyle(foreground.copy(alpha = if (mini) .74f else .4f),
            if (narrow) textSize else (textSize.value + secondary - font).sp, FontWeight.Normal,
            lineHeight = lineHeight ?: (if (mini) secondary + 2 else if (font == 16) 19 else height).sp,
            platformStyle = platformStyle), mini, marquee,
            edge = marqueeEdge)
    }
}

internal fun Modifier.playerClick(enabled: Boolean = true, onClick: () -> Unit) =
    clickable(interactionSource = null, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)

@Composable
internal fun PlayerUi.Button(
    label: ModuleText, enabled: Boolean, target: Dp, onClick: () -> Unit, selected: Boolean? = null,
    pageButton: Boolean = false,
    stateLabel: String? = null,
    content: @Composable (Int) -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    var clicks by remember { mutableIntStateOf(0) }
    var flash by remember { mutableStateOf(false) }
    LaunchedEffect(clicks) {
        if (clicks > 0) {
            flash = true
            delay(40)
            flash = false
        }
    }
    val active = pressed || flash
    val wash by animateFloatAsState(if (active) .1f else 0f, tween(if (active) 40 else 300, easing = EaseOutQuad))
    val foreground = LocalPlayerForeground.current
    Box(Modifier.size(target).semantics {
        contentDescription = text(label)
        if (selected != null) this.selected = selected
        if (stateLabel != null) stateDescription = stateLabel
    }.clickable(interaction, null, enabled, role = Role.Button) {
        clicks++
        onClick()
    }.alpha(when {
        !enabled -> .3f
        pageButton && pressed && selected != true -> .6f
        else -> 1f
    }).drawBehind { if (!pageButton) drawCircle(foreground.copy(alpha = wash)) },
        contentAlignment = Alignment.Center) { content(clicks) }
}

@Composable
internal fun PlayerUi.TitleRow(
    modifier: Modifier, font: Int, target: Dp, actionGap: Dp = 12.dp,
    textSize: TextUnit = font.sp, lineHeight: TextUnit? = null, marqueeEdge: Dp = 28.dp,
    portraitEntry: State<Float>? = null, widthDelta: Dp = 0.dp, heightDelta: Dp = 0.dp,
    inlineHeaderVisible: Boolean = false, onAlbumSize: ((IntSize) -> Unit)? = null, onHeaderSize: ((IntSize) -> Unit)? = null,
    titleMenuPane: (() -> LayoutCoordinates?)? = null, symbolScale: Float = 1f,
) {
    val mix = state.autoMix
    val incoming by remember(mix) { derivedStateOf { mix != null && mix.sample.metadataProgress() >= .5f } }
    val actionsEnabled = !incoming && (mix == null || state.currentQueueId != mix.followId)
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        if (portraitEntry == null) {
            TitleMetadata(Modifier.weight(1f), font, textSize, lineHeight, marqueeEdge, controlsActive, incoming, titleMenuPane)
        } else {
            val headerActive by remember(portraitEntry) { derivedStateOf { portraitEntry.value >= .5f } }
            val active = controlsActive && !inlineHeaderVisible
            Layout(content = {
                TitleMetadata(Modifier.onSizeChanged { onAlbumSize?.invoke(it) }.drawWithContent {
                    // Clip long album text at the moving buttons without resizing its marquee.
                    val progress = portraitEntry.value
                    if (progress == 0f) drawContent() else {
                        val edge = (size.width - widthDelta.roundToPx() * progress).coerceAtLeast(0f)
                        clipRect(left = -28.dp.toPx(), right = edge) { this@drawWithContent.drawContent() }
                    }
                }, 18, 18.sp, null, 28.dp, active && !headerActive, incoming, titleMenuPane)
                TitleMetadata(Modifier.onSizeChanged { onHeaderSize?.invoke(it) },
                    16, 16.sp, null, 12.dp, active && headerActive, incoming, titleMenuPane)
            }, modifier = Modifier.weight(1f)) { slots, constraints ->
                val album = slots[0].measure(constraints)
                val header = slots[1].measure(constraints.offset(horizontal = -widthDelta.roundToPx()))
                layout(album.width, album.height) {
                    album.placeWithLayer(0, 0) {
                        alpha = 1f - portraitEntry.value
                        compositingStrategy = CompositingStrategy.ModulateAlpha
                    }
                    header.placeWithLayer(0, 0) {
                        alpha = portraitEntry.value
                        compositingStrategy = CompositingStrategy.ModulateAlpha
                    }
                }
            }
        }
        val foreground = LocalPlayerForeground.current
        val ltr = LocalLayoutDirection.current == LayoutDirection.Ltr
        val buttons = if (portraitEntry == null) Modifier else Modifier.graphicsLayer {
            val progress = portraitEntry.value
            translationX = if (ltr) -widthDelta.roundToPx() * progress else 0f
            translationY = heightDelta.toPx() * .5f * progress
        }
        Row(buttons) {
            if (caps.canFavorite) {
                FavoriteButton(actionsEnabled && controlsActive && caps.canToggleFavorite, target, foreground, symbolScale)
                Spacer(Modifier.width(actionGap))
            }
            Button(PLAYER_MORE, actionsEnabled && controlsActive && caps.canShowMore, target, actions::showMore) {
                Icon(Glyph.More, Modifier.size(target * (22f / 34f) * symbolScale), foreground.copy(alpha = .8f))
            }
        }
    }
}

@Composable
private fun PlayerUi.TitleMetadata(
    modifier: Modifier, font: Int, textSize: TextUnit, lineHeight: TextUnit?, edge: Dp,
    interactive: Boolean, incoming: Boolean, titleMenuPane: (() -> LayoutCoordinates?)?,
) {
    val pages = trackSwipe.captured
    val narrow = artwork.sheet.geometry.playerLayout() == PlayerLayout.Narrow
    val inset = with(LocalDensity.current) { edge.roundToPx() }
    val swipe = if (interactive) {
        modifier.trackSwipeGesture(this, coverGesturesEnabled) { size, _ -> size.width + inset }
    } else modifier
    Box(swipe, propagateMinConstraints = true) {
        // The live title keeps its measurement, marquee and AutoMix layers throughout the drag.
        val live = if (pages == null) Modifier else Modifier.alpha(0f).clearAndSetSemantics { }
        LiveTitleMetadata(live, font, textSize, lineHeight, edge, interactive, incoming, titleMenuPane, narrow)
        if (pages != null) {
            val explicitLabel = text(PLAYER_EXPLICIT_CONTENT)
            Box(Modifier.matchParentSize().wrapContentHeight(unbounded = true).layoutMarqueeInset(edge)
                .graphicsLayer { clip = true; compositingStrategy = CompositingStrategy.Offscreen }
                .drawWithCache {
                    val fade = (edge.toPx() / size.width.coerceAtLeast(1f)).coerceAtMost(.5f)
                    val mask = Brush.horizontalGradient(
                        0f to Color.Transparent, fade to Color.Black,
                        1f - fade to Color.Black, 1f to Color.Transparent,
                    )
                    onDrawWithContent {
                        drawContent()
                        if (fade > 0f) drawRect(mask, blendMode = BlendMode.DstIn)
                    }
                }.clearAndSetSemantics { }, contentAlignment = Alignment.CenterStart) {
                pages.forEachIndexed { page, track ->
                    if (track != null) Metadata(track.title, track.artist,
                        Modifier.fillMaxWidth().graphicsLayer { translationX = trackSwipe.offset(page, size.width) }
                            .padding(start = edge), font, explicitLabel = explicitLabel.takeIf { track.explicit },
                        textSize = textSize, lineHeight = lineHeight, marqueeEdge = 0.dp, narrow = narrow)
                }
            }
        }
    }
}

@Composable
private fun PlayerUi.LiveTitleMetadata(
    modifier: Modifier, font: Int, textSize: TextUnit, lineHeight: TextUnit?, edge: Dp,
    interactive: Boolean, incoming: Boolean, titleMenuPane: (() -> LayoutCoordinates?)?, narrow: Boolean,
) {
    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val explicitLabel = text(PLAYER_EXPLICIT_CONTENT)
    val mix = state.autoMix
    val next = mix?.incoming
    // The row can become clickable before the next layout when host metadata arrives.
    val positioned = modifier.fillMaxWidth().onPlaced { coordinates = it }
    fun Modifier.titleClick(displayedQueueId: Long?): Modifier {
        val id = state.titleNavigationTarget(displayedQueueId)
        return when {
            !interactive -> clearAndSetSemantics {}
            id != null -> playerClick {
                if (trackSwipe.captured != null || trackSwipe.dragging) return@playerClick
                val title = coordinates?.takeIf { it.isAttached }?.boundsInWindow() ?: return@playerClick
                val pane = titleMenuPane?.let { measure ->
                    measure()?.takeIf { it.isAttached }?.boundsInWindow() ?: return@playerClick
                }
                if (!title.isEmpty) onTitleNavigation(id, PlayerTitleMenuAnchor(title, pane))
            }
            else -> this
        }
    }
    val crossfading = mix != null && next != null && !(mix.outgoing == null && state.currentQueueId == mix.followId)
    val outgoing = mix?.outgoing
    val hide = Modifier.clearAndSetSemantics {}
    val displayedQueueId = when {
        !crossfading -> state.currentQueueId
        incoming -> next!!.queueId
        else -> outgoing?.queueId ?: state.currentQueueId
    }
    Box(positioned.titleClick(displayedQueueId), contentAlignment = Alignment.CenterStart) {
        val primaryModifier = if (crossfading) {
            Modifier.fillMaxWidth().graphicsLayer {
                alpha = 1f - mix!!.sample.metadataProgress()
                compositingStrategy = CompositingStrategy.ModulateAlpha
            }.then(if (incoming) hide else Modifier)
        } else {
            Modifier.fillMaxWidth()
        }
        Metadata(
            if (crossfading) outgoing?.title ?: state.title else state.title,
            if (crossfading) outgoing?.artist ?: state.artist else state.artist,
            primaryModifier, font, marquee = interactive && !(crossfading && incoming),
            explicitLabel = explicitLabel.takeIf { if (crossfading) outgoing?.explicit ?: state.explicit else state.explicit },
            textSize = textSize, lineHeight = lineHeight, marqueeEdge = edge, narrow = narrow,
        )
        if (crossfading) {
            Metadata(
                next!!.title, next.artist,
                Modifier.fillMaxWidth().graphicsLayer {
                    alpha = mix!!.sample.metadataProgress()
                    compositingStrategy = CompositingStrategy.ModulateAlpha
                }.then(if (incoming) Modifier else hide),
                font, marquee = false, explicitLabel = explicitLabel.takeIf { next.explicit }, narrow = narrow,
                textSize = textSize, lineHeight = lineHeight, marqueeEdge = edge,
            )
        }
    }
}

@Composable
private fun PlayerUi.FavoriteButton(enabled: Boolean, target: Dp, foreground: Color, symbolScale: Float) {
    val selected = state.isFavorite == true
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val scale = remember(state.lyricsPlaybackId) { Animatable(1f) }
    var motion by remember(scale) { mutableStateOf<Job?>(null) }
    DisposableEffect(scale) {
        onDispose { motion?.cancel() }
    }
    val restore = { spring<Float>(dampingRatio = .6f, stiffness = 300f) }
    Button(PLAYER_FAVORITE, enabled, target, onClick = {
        haptics.performHapticFeedback(if (selected) HapticFeedbackType.ToggleOff else HapticFeedbackType.ToggleOn)
        motion?.cancel()
        motion = scope.launch {
            if (!selected) scale.animateTo(1.3f, tween(200))
            scale.animateTo(1f, restore())
        }
        actions.toggleFavorite()
    }, selected = state.isFavorite) {
        Box(Modifier.size(target * (24f / 34f) * symbolScale).graphicsLayer { scaleX = scale.value; scaleY = scaleX }) {
            if (selected) Icon(Glyph.StarFill,
                Modifier.fillMaxSize().blur(2.dp, BlurredEdgeTreatment.Unbounded), foreground.copy(alpha = .28f))
            Icon(if (selected) Glyph.StarFill else Glyph.Star, Modifier.fillMaxSize(), foreground.copy(alpha = .8f))
        }
    }
}

@Composable
private fun SymbolBadge(glyph: Glyph, icon: Dp, selected: Boolean, badge: Dp = 36.dp, mode: Boolean = false) {
    if (!selected) {
        Icon(glyph, Modifier.size(icon), Color.White.copy(alpha = if (mode) .88f else 1f))
        return
    }
    Box(Modifier.size(badge).graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
        .background(Color.White, if (mode) RoundedRectangle(badge * .24f) else CircleShape),
        contentAlignment = Alignment.Center) {
        Icon(glyph, Modifier.size(icon), Color.White, BlendMode.DstOut)
    }
}

@Composable
internal fun PlayerUi.Transport(
    modifier: Modifier, target: Dp, play: Dp, skip: Dp, modes: Boolean, mini: Boolean = false,
    previous: Boolean = true, modeSize: Dp = 32.dp, nextVisibility: Float = 1f,
    equalSlots: Boolean = !mini && !modes,
) {
    Row(modifier, horizontalArrangement = if (mini) Arrangement.Center else Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically) {
        @Composable fun Slot(content: @Composable () -> Unit) {
            Box(if (equalSlots) Modifier.weight(1f) else Modifier, contentAlignment = Alignment.Center) { content() }
        }
        @Composable fun Mode(glyph: Glyph, selected: Boolean) {
            if (mini) Icon(glyph, Modifier.size(20.dp).alpha(if (selected) 1f else .6f))
            else SymbolBadge(glyph, modeSize * .62f, selected, modeSize * .90f, mode = true)
        }
        if (equalSlots) Spacer(Modifier.weight(.4f))
        if (modes && (!mini || caps.canShuffle)) {
            Button(PLAYER_SHUFFLE, caps.canShuffle, target, actions::toggleShuffle, state.shuffleEnabled) {
                Mode(if (mini) Glyph.ShuffleSemi else Glyph.Shuffle, state.shuffleEnabled)
            }
        }
        if (previous) Slot {
            Button(PLAYER_PREVIOUS, caps.canPrevious, target, actions::previous) { SkipIcon(false, it, skip, mini) }
        }
        Slot {
            Button(if (state.isPlaying) PLAYER_PAUSE else PLAYER_PLAY, caps.canPlayPause, target, actions::togglePlayPause,
                stateLabel = text(PLAYER_BUFFERING).takeIf { state.isBuffering }) {
                PlayPauseIcon(play, mini)
            }
        }
        if (nextVisibility > 0f) Slot {
            Box(if (nextVisibility == 1f) Modifier else Modifier.width(target * nextVisibility).clipToBounds()
                .graphicsLayer { alpha = nextVisibility; scaleX = .82f + .18f * nextVisibility; scaleY = scaleX }
                .wrapContentWidth(Alignment.Start, unbounded = true)) {
                Button(PLAYER_NEXT, caps.canNext, target, actions::next) { SkipIcon(true, it, skip, mini) }
            }
        }
        if (modes && (!mini || caps.canRepeat)) {
            val one = state.repeatMode == RepeatMode.One
            val enabled = state.repeatMode != RepeatMode.Off
            Button(if (one) PLAYER_REPEAT_ONE else PLAYER_REPEAT, caps.canRepeat, target, actions::cycleRepeat, enabled) {
                Mode(if (mini) (if (one) Glyph.OneSemi else Glyph.RepeatSemi) else (if (one) Glyph.One else Glyph.Repeat), enabled)
            }
        }
        if (equalSlots) Spacer(Modifier.weight(.4f))
    }
}

@Composable
internal fun PlayerUi.OutputButton(target: Dp, tablet: Boolean, modeSize: Dp = target) {
    Button(PLAYER_OUTPUT, caps.canSelectOutput, target, actions::selectOutput) {
        Icon(Glyph.Output, Modifier.size(if (tablet) modeSize * .68f else 22.dp),
            Color.White.copy(alpha = if (tablet) .45f else 1f))
    }
}

@Composable
internal fun PlayerUi.Toolbar(modifier: Modifier, target: Dp, mini: Boolean = false, tablet: Boolean = false) {
    val distributed = !mini && !tablet
    Row(if (mini) modifier else modifier.playerAdditiveBlend().alpha(.5f), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (tablet) 8.dp else 0.dp)) {
        @Composable fun DetailButton(value: PlayerDetail, label: ModuleText, enabled: Boolean, glyph: Glyph) {
            val active = detail == value
            Box(if (distributed) Modifier.weight(1f) else Modifier, contentAlignment = Alignment.Center) {
                Button(label, enabled, target, {
                    actions.selectDetail(if (!mini && active) null else value)
                    if (mini) actions.requestExpand()
                }, active, pageButton = !mini) {
                    if (mini) Icon(glyph, Modifier.size(24.dp))
                    else SymbolBadge(glyph, if (tablet || value == PlayerDetail.Queue) 22.dp else 24.dp, active)
                }
            }
        }
        if (mini && caps.canShowMore) Button(PLAYER_MORE, true, target, actions::showMore) {
            Icon(Glyph.MoreSemi, Modifier.size(24.dp))
        }
        if (!mini || lyricsEnabled) DetailButton(PlayerDetail.Lyrics, COMPACT_LYRICS, lyricsEnabled,
            if (mini) Glyph.LyricsSemi else if (detail == PlayerDetail.Lyrics) Glyph.LyricsFill else Glyph.Lyrics)
        if (distributed) Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { OutputButton(target, false) }
        if (!mini || queueEnabled) DetailButton(PlayerDetail.Queue, PLAYER_QUEUE, queueEnabled,
            Glyph.QueueSemi)
    }
}

internal fun Modifier.playerAdditiveBlend(): Modifier = playerAdditiveLayer()

internal fun Modifier.playerAdditiveLayer(
    lyricHighlights: Boolean = false,
    layerOutsets: (Density.(Size) -> LayerOutsets)? = null,
): Modifier = composed {
    val window = LocalView.current.rootView.layoutParams as? android.view.WindowManager.LayoutParams
    // The window attributes can lag the composition that requests HDR by one traversal.
    if (android.os.Build.VERSION.SDK_INT >= 36 &&
        (LocalLyricHdr.current != null || window?.colorMode == android.content.pm.ActivityInfo.COLOR_MODE_HDR)) {
        drawWithCache {
            val paint = android.graphics.Paint().apply {
                xfermode = if (lyricHighlights) PlayerBlendApi36.lyricXfermode else PlayerBlendApi36.additiveXfermode
            }
            val outsets = layerOutsets?.invoke(this, size) ?: LayerOutsets.Zero
            val left = -outsets.left.toPx()
            val top = -outsets.top.toPx()
            val right = size.width + outsets.right.toPx()
            val bottom = size.height + outsets.bottom.toPx()
            onDrawWithContent {
                val canvas = drawContext.canvas.nativeCanvas
                val checkpoint = canvas.save()
                try {
                    canvas.clipRect(left, top, right, bottom)
                    canvas.saveLayer(left, top, right, bottom, paint)
                    drawContent()
                } finally {
                    canvas.restoreToCount(checkpoint)
                }
            }
        }
    } else graphicsLayer {
        compositingStrategy = CompositingStrategy.Offscreen
        blendMode = BlendMode.Plus
        outsets = layerOutsets?.invoke(this, size) ?: LayerOutsets.Zero
    }
}

// Preserve only light already above premultiplied SDR white in the source. A bright
// background added to an ordinary white lyric must never create HDR on its own.
internal const val LyricHdrBlend = """
    half4 lyricBlend(half4 source, half4 destination) {
        half alpha = min(source.a + destination.a, 1.0);
        half3 white = fromLinearSrgb(half3(1.0));
        half3 delta = source.rgb - white * source.a;
        // Ignore one code value of rounding in normalized 8-bit layers.
        half excess = max(0.0, min(delta.r, min(delta.g, delta.b)) - 1.0 / 255.0);
        half3 ceiling = max(destination.rgb, white * alpha + excess);
        return half4(min(source.rgb + destination.rgb, ceiling), alpha);
    }
"""

@android.annotation.TargetApi(36)
private object PlayerBlendApi36 {
    val lyricXfermode by lazy {
        try {
            android.graphics.RuntimeXfermode(
                LyricHdrBlend + "half4 main(half4 s, half4 d) { return lyricBlend(s, d); }",
            )
        } catch (_: IllegalArgumentException) {
            additiveXfermode
        }
    }

    val additiveXfermode = android.graphics.RuntimeXfermode(
        """
        half4 main(half4 source, half4 destination) {
            half alpha = min(source.a + destination.a, 1.0);
            // Android can scale SDR white below 1 in a normalized HDR destination.
            half3 white = fromLinearSrgb(half3(1.0));
            half3 ceiling = max(destination.rgb, white * alpha);
            return half4(min(source.rgb + destination.rgb, ceiling), alpha);
        }
        """.trimIndent(),
    )
}
