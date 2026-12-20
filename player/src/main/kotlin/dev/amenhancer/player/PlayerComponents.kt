package dev.amenhancer.player

import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import com.kyant.shapes.RoundedRectangle
import dev.amenhancer.module.i18n.ModuleText
import dev.amenhancer.module.i18n.ModuleText.*
import dev.amenhancer.player.contract.*
import dev.amenhancer.player.background.readBitmap

internal val LocalPlayerForeground = compositionLocalOf { Color.White }

@Composable
internal fun Artwork(art: PlayerArtworkState?, modifier: Modifier, radius: Dp, requestSize: Dp, elevation: Dp = 0.dp) {
    val pixels = with(LocalDensity.current) { requestSize.roundToPx() }
    val bitmap = key(art, pixels) {
        produceState(art?.bitmap?.takeUnless { it.isRecycled }) {
            if (value == null && pixels > 0) value = art?.readBitmap(pixels)
        }.value
    }
    val foreground = LocalPlayerForeground.current
    val placeholder = if (foreground.luminance() > .5f) Color(0xFF48484D) else Color(0xFFD8D8DE)
    val shape = RoundedRectangle(radius)
    Box(modifier.shadow(elevation, shape, clip = false).clip(shape).background(placeholder),
        contentAlignment = Alignment.Center) {
        if (bitmap == null || bitmap.isRecycled) {
            Icon(Glyph.Note, Modifier.fillMaxSize(.52f).alpha(.55f))
        } else {
            Image(bitmap.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        }
    }
}

@Composable
internal fun Metadata(title: String, artist: String, modifier: Modifier, font: Int, secondary: Int = font - 1) {
    val foreground = LocalPlayerForeground.current
    Column(modifier, verticalArrangement = Arrangement.Center) {
        var overflow by remember(title) { mutableStateOf(false) }
        BasicText(title, Modifier.fillMaxWidth().graphicsLayer {
            compositingStrategy = if (overflow) CompositingStrategy.Offscreen else CompositingStrategy.Auto
        }.drawWithContent {
            drawContent()
            if (overflow) drawRect(Brush.horizontalGradient(listOf(foreground, Color.Transparent),
                startX = (size.width - 18.dp.toPx()).coerceAtLeast(0f)), blendMode = BlendMode.DstIn)
        }, style = TextStyle(foreground, font.sp, FontWeight.SemiBold),
            maxLines = 1, softWrap = false, onTextLayout = { overflow = it.didOverflowWidth })
        BasicText(artist, style = TextStyle(foreground.copy(alpha = .74f), secondary.sp),
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

internal fun Modifier.playerClick(enabled: Boolean = true, onClick: () -> Unit) =
    clickable(interactionSource = null, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)

@Composable
internal fun PlayerUi.Button(
    glyph: Glyph, label: ModuleText, enabled: Boolean, target: Dp, icon: Dp,
    selected: Boolean? = null, mirror: Boolean = false, onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val foreground = LocalPlayerForeground.current
    Box(Modifier.size(target).semantics {
        contentDescription = text(label)
        if (selected != null) this.selected = selected
    }.clickable(interaction, null, enabled, role = Role.Button, onClick = onClick)
        .alpha(if (enabled) 1f else .28f), contentAlignment = Alignment.Center) {
        val highlight = selected == true && glyph != Glyph.Star
        if (pressed || highlight) {
            Box(Modifier.size(target * .88f).background(foreground.copy(alpha = if (pressed) .28f else .19f), CircleShape))
        }
        Icon(glyph, Modifier.size(icon).graphicsLayer { if (mirror) scaleX = -1f },
            filled = glyph == Glyph.Star && selected == true)
    }
}

@Composable
internal fun PlayerUi.TitleRow(modifier: Modifier, font: Int, target: Dp) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Metadata(state.title, state.artist, Modifier.weight(1f), font)
        Button(Glyph.Star, PLAYER_FAVORITE, caps.canFavorite, target, target * .58f,
            state.isFavorite, onClick = actions::toggleFavorite)
        Button(Glyph.More, PLAYER_MORE, caps.canShowMore, target, target * .52f, onClick = actions::showMore)
    }
}

@Composable
internal fun PlayerUi.Transport(
    modifier: Modifier, target: Dp, play: Dp, skip: Dp, modes: Boolean, mini: Boolean = false, previous: Boolean = true,
) {
    Row(modifier, horizontalArrangement = if (mini) Arrangement.Center else Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically) {
        if (modes && (!mini || caps.canShuffle)) {
            Button(Glyph.Shuffle, PLAYER_SHUFFLE, caps.canShuffle, target, minOf(24.dp, target * .46f),
                state.shuffleEnabled, onClick = actions::toggleShuffle)
        }
        if (previous) {
            Button(Glyph.Next, PLAYER_PREVIOUS, caps.canPrevious, target, skip, mirror = true, onClick = actions::previous)
        }
        Button(if (state.isPlaying) Glyph.Pause else Glyph.Play, if (state.isPlaying) PLAYER_PAUSE else PLAYER_PLAY,
            caps.canPlayPause, target, play, onClick = actions::togglePlayPause)
        Button(Glyph.Next, PLAYER_NEXT, caps.canNext, target, skip, onClick = actions::next)
        if (modes && (!mini || caps.canRepeat)) {
            val one = state.repeatMode == RepeatMode.One
            Button(if (one) Glyph.One else Glyph.Repeat, if (one) PLAYER_REPEAT_ONE else PLAYER_REPEAT,
                caps.canRepeat, target, minOf(24.dp, target * .46f), state.repeatMode != RepeatMode.Off,
                onClick = actions::cycleRepeat)
        }
    }
}

@Composable
internal fun PlayerUi.Toolbar(modifier: Modifier, target: Dp, mini: Boolean = false) {
    fun select(value: PlayerDetail) {
        actions.selectDetail(if (!mini && detail == value) null else value)
        if (mini) actions.requestExpand()
    }
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        val icon = minOf(24.dp, target * .58f)
        @Composable fun Cell(content: @Composable () -> Unit) {
            Box(if (mini) Modifier else Modifier.weight(1f), contentAlignment = Alignment.Center) { content() }
        }
        if (mini && caps.canShowMore) {
            Button(Glyph.More, PLAYER_MORE, true, target, icon, onClick = actions::showMore)
        }
        if (!mini || lyricsEnabled) Cell {
            Button(Glyph.Lyrics, COMPACT_LYRICS, lyricsEnabled, target, icon, detail == PlayerDetail.Lyrics) {
                select(PlayerDetail.Lyrics)
            }
        }
        if (!mini) Cell {
            Button(Glyph.Output, PLAYER_OUTPUT, caps.canSelectOutput, target, icon, onClick = actions::selectOutput)
        }
        if (!mini || queueEnabled) Cell {
            Button(Glyph.Queue, PLAYER_QUEUE, queueEnabled, target, icon, detail == PlayerDetail.Queue) {
                select(PlayerDetail.Queue)
            }
        }
    }
}
