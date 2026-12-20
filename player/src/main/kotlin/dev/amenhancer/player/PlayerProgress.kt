package dev.amenhancer.player

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import dev.amenhancer.module.i18n.ModuleText.PLAYER_POSITION
import dev.amenhancer.player.contract.PlayerAudioQualityState.Variant
import kotlinx.coroutines.delay
import kotlin.math.roundToLong

/** Keep the raw x fraction for volume overshoot. A cancelled seek never commits. */
@Composable
internal fun Modifier.playerSlider(
    label: String, enabled: Boolean, value: Float, steps: Int = 0,
    start: Float = 0f, end: Float = 0f, dragThreshold: Float = 0f,
    preview: (Float?) -> Unit, commit: (Float) -> Unit,
): Modifier {
    val update by rememberUpdatedState(preview)
    val finish by rememberUpdatedState(commit)
    val semantics = semantics {
        contentDescription = label
        progressBarRangeInfo = ProgressBarRangeInfo(unitFraction(value), 0f..1f, steps)
        if (!enabled) disabled() else setProgress { finish(unitFraction(it)); true }
    }
    if (!enabled) return semantics
    return semantics.pointerInput(start, end, dragThreshold) {
        awaitEachGesture {
            val down = awaitFirstDown()
            val span = size.width - start - end
            if (span <= 0f) return@awaitEachGesture
            down.consume()
            try {
                var dragging = dragThreshold == 0f
                if (dragging) update((down.position.x - start) / span)
                while (true) {
                    val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                    if (change.isConsumed) break
                    change.consume()
                    val raw = (change.position.x - start) / span
                    if (!change.pressed) {
                        finish(unitFraction(raw))
                        break
                    }
                    if (!dragging && (change.position - down.position).getDistance() > dragThreshold) dragging = true
                    if (dragging) update(raw)
                }
            } finally {
                update(null)
            }
        }
    }
}

internal fun DrawScope.capsuleRail(left: Float, right: Float, thickness: Float, fraction: Float, alpha: Float) {
    if (right <= left) return
    val radius = CornerRadius(thickness / 2f)
    val origin = Offset(left, center.y - radius.y)
    val bounds = Size(right - left, thickness)
    drawRoundRect(Color.White.copy(alpha = .24f), origin, bounds, radius)
    clipRect(left, 0f, left + bounds.width * unitFraction(fraction), size.height) {
        drawRoundRect(Color.White.copy(alpha = alpha), origin, bounds, radius)
    }
}

@Composable
internal fun PlayerUi.Progress(modifier: Modifier) {
    key(clock, state.currentQueueId, state.mediaId) {
        var position by remember { mutableLongStateOf(clock.positionMs()) }
        var duration by remember { mutableStateOf(clock.durationMs()) }
        LaunchedEffect(state.isPlaying) {
            while (true) {
                position = clock.positionMs()
                duration = clock.durationMs()
                delay(if (state.isPlaying) 200L else 500L)
            }
        }
        val total = duration?.coerceAtLeast(0) ?: 0L
        var preview by remember { mutableStateOf<Float?>(null) }
        val fraction = preview ?: if (total > 0) unitFraction(position.toFloat() / total) else 0f
        val elapsed = if (preview == null) position.coerceIn(0, total) else (fraction * total.toDouble()).roundToLong()
        val thickness by animateDpAsState(if (preview == null) 7.dp else 12.dp)
        Column(modifier, verticalArrangement = Arrangement.Center) {
            Canvas(Modifier.fillMaxWidth().height(23.dp).playerSlider(text(PLAYER_POSITION),
                caps.canSeek && total > 0, fraction, preview = { preview = it?.let(::unitFraction) }) {
                position = (it * total.toDouble()).roundToLong()
                actions.seekTo(position)
            }) {
                capsuleRail(0f, size.width, thickness.toPx(), fraction, .9f)
            }
            Box(Modifier.fillMaxWidth().height(24.dp), contentAlignment = Alignment.Center) {
                val style = TextStyle(Color.White.copy(alpha = .63f), 12.sp, FontWeight.Medium)
                BasicText(elapsedText(elapsed, locale), Modifier.align(Alignment.CenterStart), style, maxLines = 1)
                BasicText(remainingText(elapsed, duration, locale), Modifier.align(Alignment.CenterEnd), style, maxLines = 1)
                state.audioQuality.variant?.let { variant ->
                    Row(Modifier.fillMaxWidth(.60f).wrapContentWidth()
                        .playerClick(caps.canShowQualityDetails, actions::showQualityDetails)
                        .background(Color.White.copy(alpha = .15f), RoundedCornerShape(6.dp))
                        .padding(horizontal = 7.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (variant == Variant.Lossless || variant == Variant.HiResLossless) {
                            Icon(Glyph.Wave, Modifier.size(15.dp))
                            Spacer(Modifier.width(4.dp))
                        }
                        BasicText(variant.label(locale), style = style.copy(color = Color.White, fontSize = 11.sp), maxLines = 1)
                    }
                }
            }
        }
    }
}
