package dev.amenhancer.player

import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.*
import dev.amenhancer.module.hook.TabletArtworkLayoutPolicy
import dev.amenhancer.module.i18n.ModuleText.PLAYER_COLLAPSE
import dev.amenhancer.player.contract.PlayerDetail
import dev.amenhancer.player.sheet.ArtworkFrame
import dev.amenhancer.player.sheet.mix

@Composable
private fun PlayerUi.Handle(modifier: Modifier, width: Dp = 60.dp, height: Dp = 4.dp) {
    Box(modifier.semantics { contentDescription = text(PLAYER_COLLAPSE) }
        .playerClick(onClick = actions::requestCollapse), contentAlignment = Alignment.Center) {
        Spacer(Modifier.size(width, height).background(Color.White.copy(alpha = .6f), CircleShape))
    }
}

@Composable
private fun PlayerUi.detailProgress() = animateFloatAsState(if (detail != null) 1f else 0f, spring(1.2f, 800f, visibilityThreshold = .0001f))

private fun detailAlpha(progress: Float) = ((progress - .08f) / .82f).coerceIn(0f, 1f)

@Composable
private fun PlayerUi.FadingDetail(modifier: Modifier, progress: Float, tablet: Boolean = false) {
    var last by remember { mutableStateOf(detail) }
    if (detail != null) SideEffect { last = detail }
    val page = detail ?: last ?: return
    if (progress > .08f) DetailPage(page, modifier.graphicsLayer { alpha = detailAlpha(progress) }, tablet)
}

@Composable
private fun PlayerUi.Cover(
    modifier: Modifier, pausedScale: Float = .75f, entry: State<Float>? = null,
    shiftX: Dp = 0.dp, shiftY: Dp = 0.dp, header: Dp = 0.dp,
) {
    val density = LocalDensity.current
    val paused by animateFloatAsState(if (state.isPlaying) 0f else 1f, playerPlaybackSpec(state.isPlaying))
    val change = remember { Animatable(1f) }
    val track = artwork.track
    var previous by remember { mutableStateOf(track) }
    LaunchedEffect(track) {
        if (previous == null) previous = track
        if (previous != track) {
            previous = track
            change.snapTo(0f)
            change.animateTo(1f, tween(400))
        }
    }
    artwork.full.Image(modifier, artwork) { base ->
        with(density) {
            val p = entry?.value ?: 0f
            val playback = 1f - (1f - pausedScale) * paused
            val scale = mix(playback, 1f, p) * (.92f + .08f * change.value)
            val side = mix(base.width, header.toPx(), p) * scale
            val center = base.center + Offset(shiftX.toPx(), shiftY.toPx()) * p
            val bounds = Rect(center - Offset(side / 2, side / 2), Size(side, side))
            ArtworkFrame(bounds, mix(12.dp.toPx(), 10.dp.toPx(), p) * scale,
                18.dp.toPx() * (1f - p) * scale, change.value)
        }
    }
}

/** Reserve the controls first. Only the square and the space below it may shrink. */
internal class PortraitGeometry(screenWidth: Dp, height: Dp) {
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
    val bottom = if (compact) 0.dp else 12.dp
    val footer = progress + transport + volume + toolbar + bottom
    val titleTop = height - footer - title - if (compact) 4.dp else 16.dp
    val size = minOf(width * .878f, (titleTop - handle - if (compact) 8.dp else 20.dp).coerceAtLeast(0.dp))
    val artworkY = handle + (titleTop - handle - size - 46.dp).coerceAtLeast(0.dp) * .5f
    val header = minOf(68.dp, (titleTop - handle).coerceAtLeast(0.dp))
    val detailY = handle + header + 8.dp
}

@Composable
internal fun PlayerUi.PortraitPlayer() {
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val height = maxHeight
        with(PortraitGeometry(maxWidth, height)) {
            val motion = detailProgress()
            val entry = motion.value
            val titleY = lerp(titleTop, handle + (header - title) / 2, entry)
            val titleX = inset + (header + 10.dp) * entry
            Box(Modifier.width(width).fillMaxHeight()) {
                Cover(Modifier.absoluteOffset(x = (width - size) / 2, y = artworkY).size(size), entry = motion,
                    shiftX = inset + (header - width) / 2, shiftY = handle + (header - size) / 2 - artworkY, header = header)
                if (!artwork.fullActive) return@Box
                Handle(Modifier.align(Alignment.TopCenter).size(96.dp, handle))
                TitleRow(Modifier.absoluteOffset(titleX, titleY).width((width - inset - titleX).coerceAtLeast(0.dp))
                    .height(title), if (entry > .5f) 16 else 18, 34.dp)
                Box(Modifier.offset(y = detailY).fillMaxWidth()
                    .height((height - footer - detailY).coerceAtLeast(0.dp)).clipToBounds()) {
                    FadingDetail(Modifier.fillMaxSize().graphicsLayer {
                        translationY = (1f - entry) * (titleTop + title - detailY).toPx().coerceAtLeast(0f)
                    }.padding(horizontal = if (detail == PlayerDetail.Queue) inset else 12.dp), entry)
                }
                Column(Modifier.align(Alignment.BottomCenter).width(controls).padding(bottom = bottom)) {
                    Progress(Modifier.fillMaxWidth().height(progress))
                    Transport(Modifier.fillMaxWidth().height(transport), 64.dp,
                        44.dp, 44.dp, modes = false)
                    PlayerVolumeSlider(Modifier.fillMaxWidth().height(volume))
                    Toolbar(Modifier.fillMaxWidth().height(toolbar), minOf(48.dp, toolbar))
                }
            }
        }
    }
}

@Composable
internal fun PlayerUi.NarrowLandscapePlayer() {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val entry by detailProgress()
        val side = minOf(maxHeight, (maxWidth - 32.dp).coerceAtLeast(0.dp) * .46f)
        val short = maxHeight < 228.dp
        val target = if (short) 40.dp else 48.dp
        val titleHeight = 42.dp
        val top = if (short) 0.dp else lerp(32.dp, 8.dp, entry)
        val bodyTop = top + titleHeight + if (short) 0.dp else 16.dp
        val bodyHeight = (maxHeight - bodyTop - target).coerceAtLeast(0.dp)
        Cover(Modifier.size(side), pausedScale = .95f)
        if (!artwork.fullActive) return@BoxWithConstraints
        Handle(Modifier.align(Alignment.TopCenter).offset(y = (-36).dp).size(96.dp, 32.dp))
        BoxWithConstraints(Modifier.fillMaxSize().padding(start = side + 32.dp)) {
            TitleRow(Modifier.offset(y = top).height(titleHeight).fillMaxWidth(), 18, 34.dp)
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
            FadingDetail(body, entry)
            Toolbar(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(target), target)
        }
    }
}

@Composable
internal fun PlayerUi.TabletPlayerLayout() = with(LocalDensity.current) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val g = TabletArtworkLayoutPolicy.songColumn(constraints.maxWidth, constraints.maxHeight,
            nativeProgressLabelHeightPx = 24.dp.roundToPx()) ?: return@BoxWithConstraints
        val pane by detailProgress()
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
        Column(Modifier.absoluteOffset(x = lerp(centered, g.contentLeft.toDp(), pane))
            .width(width).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally) {
            Handle(Modifier.height(top).width(104.dp), g.thumbWidth.toDp().coerceIn(42.dp, 72.dp),
                g.thumbHeight.toDp().coerceIn(3.dp, 6.dp))
            Cover(Modifier.size(cover))
            if (!artwork.fullActive) return@Column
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
        if (!artwork.fullActive) return@BoxWithConstraints
        val rightWidth = maxWidth - split
        FadingDetail(Modifier.absoluteOffset(x = split).width(rightWidth).fillMaxHeight()
            .graphicsLayer { translationX = size.width * .12f * (1f - pane) }
            .padding(horizontal = rightWidth * .08f).padding(top = 24.dp, bottom = 72.dp), pane, tablet = true)
        val outputSize = maxOf(g.outputSize, g.modeIconSize).toDp()
        val offset = (g.outputSize.toDp() - outputSize) / 2
        Box(Modifier.absoluteOffset(g.outputLeft.toDp() + offset, g.outputTop.toDp() + offset)) {
            OutputButton(outputSize, tablet = true, modeSize = g.modeIconSize.toDp())
        }
        val toolEnd = (maxWidth - centered - width - 16.dp - 96.dp).coerceIn(0.dp, 44.dp)
        Toolbar(Modifier.align(Alignment.BottomEnd).padding(end = toolEnd, bottom = 12.dp), 44.dp, tablet = true)
    }
}
