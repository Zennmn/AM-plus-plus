package dev.amenhancer.player

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import dev.amenhancer.module.hook.TabletArtworkLayoutPolicy
import dev.amenhancer.module.i18n.ModuleText.PLAYER_COLLAPSE
import dev.amenhancer.player.contract.PlayerDetail

@Composable
private fun PlayerUi.Handle(modifier: Modifier, width: Dp = 60.dp, height: Dp = 4.dp) {
    Box(modifier.semantics { contentDescription = text(PLAYER_COLLAPSE) }
        .playerClick(onClick = actions::requestCollapse), contentAlignment = Alignment.Center) {
        Spacer(Modifier.size(width, height).background(Color.White.copy(alpha = .6f), CircleShape))
    }
}

@Composable
private fun PlayerUi.Cover(modifier: Modifier, request: Dp, progress: Float = 0f) {
    val scale by animateFloatAsState(if (state.isPlaying) 1f else .75f, tween(300))
    Artwork(state.artwork, modifier.graphicsLayer {
        scaleX = scale + (1f - scale) * progress
        scaleY = scaleX
    }, lerp(12.dp, 10.dp, progress), request, lerp(18.dp, 4.dp, progress))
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
    val transport = (height * .12f).coerceIn(54.dp, 100.dp)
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
            val entry by animateFloatAsState(if (detail != null) 1f else 0f, tween(300))
            val titleY = lerp(titleTop, handle + (header - title) / 2, entry)
            val titleX = inset + (header + 10.dp) * entry
            Box(Modifier.width(width).fillMaxHeight()) {
                Handle(Modifier.align(Alignment.TopCenter).size(96.dp, handle))
                Cover(Modifier.absoluteOffset(x = lerp((width - size) / 2, inset, entry),
                    y = lerp(artworkY, handle, entry)).size(lerp(size, header, entry)), size, entry)
                TitleRow(Modifier.absoluteOffset(titleX, titleY).width((width - inset - titleX).coerceAtLeast(0.dp))
                    .height(title), if (compact || detail != null) 16 else 20,
                    if (detail != null || compact) 36.dp else 46.dp)
                if (detail != null && entry > .7f) {
                    val pageTop = maxOf(detailY, titleY + title)
                    DetailPage(detail, Modifier.offset(y = pageTop).fillMaxWidth()
                        .height((height - footer - pageTop).coerceAtLeast(0.dp))
                        .padding(horizontal = if (detail == PlayerDetail.Queue) inset else 12.dp)
                        .graphicsLayer { alpha = ((entry - .7f) / .3f).coerceIn(0f, 1f) })
                }
                Column(Modifier.align(Alignment.BottomCenter).width(controls).padding(bottom = bottom)) {
                    Progress(Modifier.fillMaxWidth().height(progress))
                    Transport(Modifier.fillMaxWidth().height(transport), minOf(transport, 80.dp),
                        if (compact) 40.dp else 48.dp, 44.dp, modes = false)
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
        val handle = if (maxHeight < 300.dp) 22.dp else 32.dp
        val margin = minOf(maxWidth * .04f, 28.dp)
        val width = (maxWidth - margin * 3).coerceAtLeast(0.dp)
        val height = (maxHeight - handle - 8.dp).coerceAtLeast(0.dp)
        val short = height < 172.dp
        val left = if (short) width * .45f else minOf(width * .45f, height)
        val size = if (short) minOf(left, (height - 44.dp).coerceAtLeast(0.dp)) else left
        val right = minOf(width - left, 480.dp)
        val target = if (height < 200.dp) 36.dp else 44.dp
        Handle(Modifier.align(Alignment.TopCenter).size(96.dp, handle))
        Row(Modifier.align(Alignment.TopCenter).padding(top = handle).height(height),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.width(left), horizontalAlignment = Alignment.CenterHorizontally) {
                Cover(Modifier.size(size), size)
                if (short) TitleRow(Modifier.fillMaxWidth().height(44.dp), 14, target)
            }
            Spacer(Modifier.width(margin))
            Column(Modifier.width(right).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceEvenly) {
                if (detail != null) {
                    DetailPage(detail, Modifier.fillMaxWidth().weight(1f))
                } else {
                    if (!short) {
                        TitleRow(Modifier.fillMaxWidth().height(if (height < 220.dp) 42.dp else 52.dp),
                            if (height < 220.dp) 15 else 18, target)
                    }
                    Progress(Modifier.fillMaxWidth().height(48.dp))
                    val modes = right >= 290.dp
                    Transport(Modifier.fillMaxWidth().weight(1f), minOf(60.dp, right / if (modes) 5 else 3),
                        42.dp, 38.dp, modes)
                }
                Toolbar(Modifier.fillMaxWidth().height(target), target)
            }
        }
    }
}

@Composable
internal fun PlayerUi.TabletPlayerLayout() = with(LocalDensity.current) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val g = TabletArtworkLayoutPolicy.songColumn(constraints.maxWidth, constraints.maxHeight,
            nativeProgressLabelHeightPx = 24.dp.roundToPx()) ?: return@BoxWithConstraints
        val pane by animateFloatAsState(if (detail == null) 0f else 1f, tween(280))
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
        val target = minOf(width / 5, transport, 76.dp)
        Column(Modifier.absoluteOffset(x = lerp(centered, g.contentLeft.toDp(), pane))
            .width(width).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally) {
            Handle(Modifier.height(top).width(104.dp), g.thumbWidth.toDp().coerceIn(42.dp, 72.dp),
                g.thumbHeight.toDp().coerceIn(3.dp, 6.dp))
            Cover(Modifier.size(cover), cover)
            Spacer(Modifier.height((metadataTop - top - cover).coerceAtLeast(0.dp)))
            TitleRow(Modifier.fillMaxWidth().height(title),
                g.metadataFontPx.toDp().value.toInt().coerceIn(15, 23), minOf(44.dp, title))
            Progress(Modifier.fillMaxWidth().height(progress))
            Transport(Modifier.fillMaxWidth().height(transport), target,
                g.playIconSize.toDp().coerceIn(34.dp, target.coerceAtLeast(34.dp)),
                g.skipIconSize.toDp().coerceIn(30.dp, target.coerceAtLeast(30.dp)), modes = true)
            PlayerVolumeSlider(Modifier.fillMaxWidth().height(volume), tablet = true)
            Spacer(Modifier.weight(1f))
            Toolbar(Modifier.fillMaxWidth().height(footer), 44.dp)
        }
        val rightWidth = maxWidth - split
        var lastPage by remember { mutableStateOf(PlayerDetail.Lyrics) }
        LaunchedEffect(detail) { if (detail != null) lastPage = detail }
        if (pane > 0f) {
            DetailPage(detail ?: lastPage, Modifier.absoluteOffset(x = split).width(rightWidth).fillMaxHeight()
                .graphicsLayer { alpha = pane; translationX = size.width * .12f * (1f - pane) }
                .padding(horizontal = rightWidth * .08f, vertical = 24.dp), tablet = true)
        }
    }
}
