package dev.amenhancer.player

import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import com.kyant.shapes.RoundedRectangle
import dev.amenhancer.module.i18n.ModuleText.PLAYER_POSITION
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlinx.coroutines.delay

internal enum class SliderAxis { Waiting, Horizontal, Vertical }

internal fun sliderAxis(delta: Offset, threshold: Float): SliderAxis = when {
    maxOf(abs(delta.x), abs(delta.y)) < threshold -> SliderAxis.Waiting
    abs(delta.x) > abs(delta.y) -> SliderAxis.Horizontal
    else -> SliderAxis.Vertical
}

internal fun sliderFraction(x: Float, width: Int, start: Float, end: Float, rtl: Boolean): Float =
    ((if (rtl) width - x else x) - start) / (width - start - end)

internal const val SeekHoldMillis = 1000L
private data class PendingSeek(val target: Long, val started: Long)

internal fun holdSeek(target: Long, position: Long, elapsed: Long) =
    elapsed < SeekHoldMillis && abs(target - position) > 1000L

/** Keep the raw x fraction for volume overshoot. A cancelled seek never commits. */
@Composable
internal fun Modifier.playerSlider(
    label: String, enabled: Boolean, value: Float, steps: Int = 0,
    start: Float = 0f, end: Float = 0f, dragThreshold: Float = 0f,
    press: (Boolean) -> Unit = {}, preview: (Float?) -> Unit, commit: (Float) -> Unit,
): Modifier {
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val haptics = LocalHapticFeedback.current
    val pressed by rememberUpdatedState(press)
    val update by rememberUpdatedState(preview)
    val finish by rememberUpdatedState(commit)
    val semantics = semantics {
        contentDescription = label
        progressBarRangeInfo = ProgressBarRangeInfo(unitFraction(value), 0f..1f, steps)
        if (!enabled) disabled() else setProgress { finish(unitFraction(it)); true }
    }
    if (!enabled) return semantics
    return semantics.pointerInput(start, end, dragThreshold, rtl) {
        awaitEachGesture {
            val down = awaitFirstDown()
            val span = size.width - start - end
            if (span <= 0f) return@awaitEachGesture
            val volume = dragThreshold > 0f
            val slop = if (volume) dragThreshold else viewConfiguration.touchSlop
            pressed(true)
            try {
                var dragging = false
                while (true) {
                    val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                    if (change.isConsumed) break
                    val raw = sliderFraction(change.position.x, size.width, start, end, rtl)
                    if (!change.pressed) {
                        if (dragging || volume) {
                            change.consume()
                            finish(unitFraction(raw))
                            if (!volume) haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        }
                        break
                    }
                    if (!dragging) when (sliderAxis(change.position - down.position, slop)) {
                        SliderAxis.Waiting -> continue
                        SliderAxis.Vertical -> break
                        SliderAxis.Horizontal -> dragging = true
                    }
                    change.consume()
                    update(raw)
                }
            } finally {
                pressed(false)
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
internal fun PlayerUi.Progress(modifier: Modifier, onTrackTop: ((Float) -> Unit)? = null) {
    key(clock, state.currentQueueId, state.mediaId) {
        val active = controlsActive
        var position by remember { mutableLongStateOf(0L) }
        var duration by remember { mutableStateOf<Long?>(null) }
        var pending by remember { mutableStateOf<PendingSeek?>(null) }
        LaunchedEffect(active, state.isPlaying, pending) {
            if (!active) return@LaunchedEffect
            val target = pending
            while (true) {
                position = clock.positionMs()
                duration = clock.durationMs()
                if (target == null) {
                    delay(if (state.isPlaying) 200L else 500L)
                    continue
                }
                val elapsed = android.os.SystemClock.uptimeMillis() - target.started
                if (!holdSeek(target.target, position, elapsed)) {
                    pending = null
                    break
                }
                delay(minOf(100L, SeekHoldMillis - elapsed))
            }
        }
        val total = duration?.coerceAtLeast(0) ?: 0L
        var preview by remember { mutableStateOf<Float?>(null) }
        var pressed by remember { mutableStateOf(false) }
        val elapsed = preview?.let { (it * total.toDouble()).roundToLong() } ?: (pending?.target ?: position).coerceIn(0, total)
        val fraction = if (total > 0) unitFraction(elapsed.toFloat() / total) else 0f
        val railHeight = with(androidx.compose.ui.platform.LocalDensity.current) { 7.dp.toPx() }
        val amount by animateFloatAsState(if (pressed) 1f else 0f, spring(.6f, 200f))
        Column(modifier.graphicsLayer { scaleX = 1f + .05f * amount; scaleY = scaleX },
            verticalArrangement = Arrangement.Center) {
            Canvas(Modifier.fillMaxWidth().height(23.dp).onGloballyPositioned {
                onTrackTop?.invoke(it.positionInRoot().y + (it.size.height - railHeight) / 2f)
            }.playerSlider(text(PLAYER_POSITION),
                caps.canSeek && total > 0, fraction, press = { pressed = it }, preview = {
                    if (it != null) pending = null
                    preview = it?.let(::unitFraction)
                }) {
                val target = (it * total.toDouble()).roundToLong()
                pending = PendingSeek(target, android.os.SystemClock.uptimeMillis())
                actions.seekTo(target)
            }) {
                scale(if (layoutDirection == LayoutDirection.Rtl) -1f else 1f, 1f) {
                    capsuleRail(0f, size.width, (7f + 5f * amount).dp.toPx(), fraction, .6f + .2f * amount)
                }
            }
            Box(Modifier.fillMaxWidth().height(24.dp), contentAlignment = Alignment.Center) {
                val style = TextStyle(Color.White.copy(alpha = .45f + .17f * amount), 11.sp, FontWeight.Bold)
                BasicText(elapsedText(elapsed, locale), Modifier.align(Alignment.CenterStart), style, maxLines = 1)
                BasicText(remainingText(elapsed, duration, locale), Modifier.align(Alignment.CenterEnd), style, maxLines = 1)
                state.audioQuality.variant?.let { variant ->
                    val fade = remember(variant) { Animatable(if (active) 0f else 1f) }
                    LaunchedEffect(fade, active) {
                        if (active && fade.value < 1f) fade.animateTo(1f, tween(160))
                    }
                    val tint = Color.White.copy(alpha = .45f)
                    Row(Modifier.fillMaxWidth(.60f).wrapContentWidth().graphicsLayer { alpha = fade.value }
                        .playerClick(caps.canShowQualityDetails, actions::showQualityDetails)
                        .background(Color(0x14FFFFFF), RoundedRectangle(5.dp))
                        .padding(horizontal = 8.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Glyph.Wave, Modifier.size(10.dp), tint)
                        Spacer(Modifier.width(4.dp))
                        BasicText(variant.label(locale), style = TextStyle(tint, 11.sp), maxLines = 1)
                    }
                }
            }
        }
    }
}
