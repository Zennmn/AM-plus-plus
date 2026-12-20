package dev.amenhancer.player

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.amenhancer.glass.GlassPolicy
import dev.amenhancer.player.sheet.miniPlayerTrackSwipe

internal data class PortraitMiniLayout(
    val startPaddingDp: Float,
    val endPaddingDp: Float,
    val textPaddingDp: Float,
    val transportDp: Float,
    val transportIconDp: Float,
    val fontSize: Int,
)

internal fun portraitMiniLayout(collapseHorizontal: Float, collapseContent: Float): PortraitMiniLayout {
    val compact = maxOf(unitFraction(collapseHorizontal), unitFraction(collapseContent))
    return PortraitMiniLayout(
        startPaddingDp = 6f - 3f * compact,
        endPaddingDp = 10f - 5f * compact,
        textPaddingDp = 8f - 4f * compact,
        transportDp = 32f - 4f * compact,
        transportIconDp = 23f - 3f * compact,
        fontSize = if (compact >= .5f) 12 else 13,
    )
}

// The sheet places this slot in miniContentBounds and paints the single material behind it.
@Composable
internal fun PlayerUi.PortraitMiniPlayer(collapseHorizontal: Float = 0f, collapseContent: Float = 0f) {
    val layout = portraitMiniLayout(collapseHorizontal, collapseContent)
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Row(Modifier.fillMaxWidth().height(GlassPolicy.MINI_HEIGHT_DP.dp)
            .padding(start = layout.startPaddingDp.dp, end = layout.endPaddingDp.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Track(Modifier.weight(1f), wide = false, layout.textPaddingDp.dp, layout.fontSize)
            Transport(Modifier, layout.transportDp.dp, layout.transportIconDp.dp, layout.transportIconDp.dp,
                modes = false, mini = true, previous = false)
        }
    }
}

@Composable
internal fun PlayerUi.LandscapeMiniPlayer() {
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val width = minOf(720.dp, maxWidth)
        val padding = if (width >= 520.dp) 16.dp else 8.dp
        val modes = width >= 428.dp
        val count = 3 + listOf(modes && caps.canShuffle, modes && caps.canRepeat, caps.canShowMore,
            lyricsEnabled, queueEnabled).count { it }
        val target = ((width - padding * 2 - 114.dp) / count).coerceIn(36.dp, 44.dp)
        Row(Modifier.width(width).height(64.dp).padding(horizontal = padding),
            verticalAlignment = Alignment.CenterVertically) {
            Transport(Modifier, target, 32.dp, 30.dp, modes, mini = true)
            Track(Modifier.weight(1f).padding(start = 8.dp), wide = true, 8.dp, 15)
            Toolbar(Modifier, if (width >= 540.dp) 48.dp else target, mini = true)
        }
    }
}

@Composable
private fun PlayerUi.Track(modifier: Modifier, wide: Boolean, textPadding: Dp, fontSize: Int) {
    var offset by remember { mutableFloatStateOf(0f) }
    val size = if (wide) 46.dp else 32.dp
    Box(modifier.clipToBounds().miniPlayerTrackSwipe(
        previous = if (caps.canPrevious) actions::previous else null,
        next = if (caps.canNext) actions::next else null,
        onOffset = { offset = it },
    )) {
        Row(Modifier.fillMaxSize().graphicsLayer { translationX = offset },
            verticalAlignment = Alignment.CenterVertically) {
            Artwork(state.artwork, Modifier.size(size), if (wide) 6.dp else 5.dp, size)
            Metadata(state.title, state.artist, Modifier.weight(1f).padding(horizontal = textPadding), fontSize)
        }
    }
}
