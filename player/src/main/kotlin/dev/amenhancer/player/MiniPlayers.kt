package dev.amenhancer.player

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.amenhancer.glass.GlassPolicy
import dev.amenhancer.player.contract.PlayerQueueSnapshot
import dev.amenhancer.player.sheet.ArtworkFrame
import dev.amenhancer.player.sheet.miniPlayerTrackSwipe
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal fun ArtworkFrame.fitMiniArtwork(aspect: Float): ArtworkFrame {
    if (aspect == 1f) return this
    val card = artworkCardSize(bounds.size.minDimension, aspect)
    val origin = bounds.center - Offset(card.width / 2f, card.height / 2f)
    return copy(bounds = Rect(origin, card), radius = minOf(radius, card.minDimension / 2f))
}

internal data class PortraitMiniLayout(
    val startPaddingDp: Float,
    val endPaddingDp: Float,
    val textPaddingDp: Float,
    val transportDp: Float,
    val nextVisibility: Float,
    val fontSize: Int,
)

internal fun portraitMiniLayout(collapseHorizontal: Float, collapseContent: Float): PortraitMiniLayout {
    val compact = maxOf(unitFraction(collapseHorizontal), unitFraction(collapseContent))
    return PortraitMiniLayout(
        startPaddingDp = 14f - 6f * compact,
        endPaddingDp = 8f - 4f * compact,
        textPaddingDp = 8f - 4f * compact,
        transportDp = 40f - 12f * compact,
        nextVisibility = 1f - compact,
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
            Transport(Modifier, layout.transportDp.dp, 22.dp, 26.dp,
                modes = false, mini = true, previous = false, nextVisibility = layout.nextVisibility)
        }
    }
}

@Composable
internal fun PlayerUi.LandscapeMiniPlayer() {
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val width = minOf(720.dp, maxWidth)
        val modes = width >= 480.dp
        val buttons = listOf(caps.canShowMore, lyricsEnabled, queueEnabled).count { it }
        val controls = 3 + listOf(modes && caps.canShuffle, modes && caps.canRepeat).count { it }
        val fit = ((width - 32.dp - 92.dp) / (44.dp * controls + 48.dp * buttons)).coerceIn(.75f, 1f)
        val target = 44.dp * fit
        Row(Modifier.width(width).height(64.dp).padding(start = 12.dp, end = 20.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Transport(Modifier, target, 32.dp, 30.dp, modes, mini = true)
            Track(Modifier.weight(1f).padding(start = 8.dp), wide = true, 8.dp, 15)
            Toolbar(Modifier, 48.dp * fit, mini = true)
        }
    }
}

internal fun PlayerQueueSnapshot.miniSkip(
    forward: Boolean, skip: (Long, Long, Boolean) -> Unit,
): (() -> Unit)? {
    val from = currentQueueId ?: return null
    val to = (if (forward) next else previous)?.queueId ?: return null
    return if (canSkipToQueueItem && to != from) ({ skip(from, to, forward) }) else null
}

@Composable
private fun PlayerUi.Track(modifier: Modifier, wide: Boolean, textPadding: Dp, fontSize: Int) {
    var offset by remember { mutableFloatStateOf(0f) }
    val size = if (wide) 46.dp else 28.dp
    val radius = with(LocalDensity.current) { (if (wide) 6.dp else 5.dp).toPx() }
    val scope = rememberCoroutineScope()
    var returning by remember { mutableStateOf<Job?>(null) }
    val haptics = LocalHapticFeedback.current
    Box(modifier.clipToBounds().miniPlayerTrackSwipe(
        previous = state.queue.miniSkip(false, actions::swipeTrack),
        next = state.queue.miniSkip(true, actions::swipeTrack),
        onThreshold = { haptics.performHapticFeedback(HapticFeedbackType.LongPress) },
        onOffset = {
            returning?.cancel()
            offset = it
        },
        onRelease = {
            returning = scope.launch { animate(offset, 0f, animationSpec = tween(180)) { value, _ -> offset = value } }
        },
    )) {
        Row(Modifier.fillMaxSize().graphicsLayer { translationX = offset },
            verticalAlignment = Alignment.CenterVertically) {
            artwork.mini.Image(Modifier.size(size), artwork, aspect = { artwork.miniAspect }) {
                ArtworkFrame(it, radius).fitMiniArtwork(artwork.miniAspect)
            }
            Metadata(state.title, state.artist, Modifier.weight(1f).padding(start = textPadding, end = if (wide) 8.dp else 6.dp),
                fontSize, if (wide) 14 else 11, mini = true)
        }
    }
}
