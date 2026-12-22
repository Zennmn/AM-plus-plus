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
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.LayerOutsets
import androidx.compose.ui.graphics.nativeCanvas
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
    start: Float = 0f, end: Float = 0f, dragThreshold: Float = 0f, session: Any? = null,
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
    return semantics.pointerInput(start, end, dragThreshold, rtl, session) {
        awaitEachGesture {
            val down = awaitFirstDown()
            val span = size.width - start - end
            if (span <= 0f) return@awaitEachGesture
            val volume = dragThreshold > 0f
            val slop = if (volume) dragThreshold else viewConfiguration.touchSlop
            val reportPress = pressed
            try {
                reportPress(true)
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
                reportPress(false)
                update(null)
            }
        }
    }
}

internal fun DrawScope.capsuleRail(left: Float, right: Float, thickness: Float, fraction: Float, alpha: Float, base: Float = .24f) {
    if (right <= left) return
    val radius = CornerRadius(thickness / 2f)
    val origin = Offset(left, center.y - radius.y)
    val bounds = Size(right - left, thickness)
    drawRoundRect(Color.White.copy(alpha = base), origin, bounds, radius)
    clipRect(left, 0f, left + bounds.width * unitFraction(fraction), size.height) {
        drawRoundRect(Color.White.copy(alpha = alpha), origin, bounds, radius)
    }
}

@Composable
internal fun PlayerUi.Progress(modifier: Modifier, onTrackPositioned: ((LayoutCoordinates, Float) -> Unit)? = null) {
    val active = controlsActive
    val mix = state.autoMix.takeIf { active }
    val glow = if (active) animateFloatAsState(if (mix != null) 1f else 0f,
        tween(AutoMixIndicatorFadeMs, easing = AutoMixIndicatorFadeEasing), label = "AutoMix rail glow")
    else remember { mutableFloatStateOf(0f) }
    val density = androidx.compose.ui.platform.LocalDensity.current
    val glowPaint = remember(density) {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.WHITE
            setShadowLayer(with(density) { 4.dp.toPx() }, 0f, 0f, android.graphics.Color.WHITE)
        }
    }
    val incoming by remember(mix) { derivedStateOf { mix != null && mix.sample.metadataProgress() >= .5f } }
    // Cancel a gesture when its target deck changes. Keep the rail and badge mounted across promotion.
    val canSeek = caps.canSeek && !incoming && (mix == null || state.currentQueueId != mix.followId)
    val session = remember(clock, state.currentQueueId, state.mediaId, canSeek) { Any() }
    val latestSession by rememberUpdatedState(session)
    var position by remember(clock, state.currentQueueId) { mutableLongStateOf(0L) }
    var duration by remember(clock, state.currentQueueId) { mutableStateOf<Long?>(null) }
    var pending by remember(session) { mutableStateOf<PendingSeek?>(null) }
    LaunchedEffect(session, active, state.isPlaying, pending) {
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
    var preview by remember(session) { mutableStateOf<Float?>(null) }
    var pressed by remember(session) { mutableStateOf(false) }
    val reportPress by rememberUpdatedState(onProgressPress)
    DisposableEffect(session) {
        onDispose { reportPress(false) }
    }
    val allowMix = showMixRail(pressed, preview, pending?.target)
    val rail = mix?.takeIf { allowMix }?.sample?.railTime()
    val total = rail?.second ?: duration?.coerceAtLeast(0) ?: 0L
    val elapsed = preview?.let { (it * total.toDouble()).roundToLong() }
        ?: (pending?.target ?: rail?.first ?: position).coerceIn(0, total)
    val fraction = if (total > 0) unitFraction(elapsed.toFloat() / total) else 0f
    val railHeight = with(density) { 7.dp.toPx() }
    val scale by animateFloatAsState(if (pressed) 1.05f else 1f, spring(.6f, 200f))
    val opacity by animateFloatAsState(if (pressed) .62f else .45f, spring(.6f, 200f))
    val trackOpacity by animateFloatAsState(if (pressed) .8f else .6f, spring(.6f, 200f))
    val thickness by animateDpAsState(if (pressed) 12.dp else 7.dp, spring(.6f, 200f))
    val trackPosition = if (onTrackPositioned == null) Modifier else Modifier.onGloballyPositioned {
        onTrackPositioned(it, (it.size.height - railHeight) / 2f)
    }
    Column(modifier, verticalArrangement = Arrangement.Center) {
        Canvas(Modifier.fillMaxWidth().height(23.dp).then(trackPosition).graphicsLayer {
            scaleX = scale
            scaleY = scale
            alpha = trackOpacity
            outsets = if (allowMix && glow.value > 0f) LayerOutsets(8.dp, 8.dp, 8.dp, 8.dp) else LayerOutsets.Zero
        }.playerSlider(text(PLAYER_POSITION),
            active && canSeek && total > 0, fraction, session = session, press = {
                pressed = it
                reportPress(it)
            }, preview = {
                if (it != null) pending = null
                preview = it?.let(::unitFraction)
            }) {
            if (session !== latestSession || (mix != null && mix.sample.metadataProgress() >= .5f)) return@playerSlider
            val target = (it * total.toDouble()).roundToLong()
            pending = PendingSeek(target, android.os.SystemClock.uptimeMillis())
            actions.seekTo(target)
        }) {
            scale(if (layoutDirection == LayoutDirection.Rtl) -1f else 1f, 1f) {
                val height = thickness.toPx().coerceIn(0f, size.height)
                val radius = height / 2f
                val width = size.width * fraction
                if (allowMix && glow.value > 0f && width > 0f) {
                    glowPaint.alpha = (glow.value * .45f * 255).toInt()
                    drawContext.canvas.nativeCanvas.drawRoundRect(0f, center.y - radius, width,
                        center.y + radius, radius, radius, glowPaint)
                }
                capsuleRail(0f, size.width, height, fraction, 1f, .5f)
            }
        }
        Box(Modifier.fillMaxWidth().height(24.dp), contentAlignment = Alignment.Center) {
            val style = TextStyle(Color.White, 11.sp, FontWeight.Bold)
            Box(Modifier.fillMaxWidth().padding(horizontal = 1.dp).graphicsLayer {
                scaleX = scale
                scaleY = scale
                alpha = opacity
            }) {
                BasicText(elapsedText(elapsed, locale), Modifier.align(Alignment.CenterStart), style, maxLines = 1)
                BasicText(remainingText(elapsed, rail?.second ?: duration, locale),
                    Modifier.align(Alignment.CenterEnd), style, maxLines = 1)
            }
            ProgressBadge(active, style) {
                state.audioQuality.variant?.let { variant ->
                    val fade = remember(variant) { Animatable(if (active) 0f else 1f) }
                    LaunchedEffect(fade, active) {
                        if (active && fade.value < 1f) fade.animateTo(1f, tween(160))
                    }
                    val tint = Color.White.copy(alpha = .45f)
                    Row(Modifier.fillMaxWidth(.60f).wrapContentWidth().graphicsLayer { alpha = fade.value }
                        .playerClick(mix == null && caps.canShowQualityDetails, actions::showQualityDetails)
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
