package dev.amenhancer.player

import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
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
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import com.kyant.shapes.RoundedRectangle
import dev.amenhancer.module.i18n.ModuleText.PLAYER_POSITION
import dev.amenhancer.player.contract.PlayerAudioQualityState.Variant
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlinx.coroutines.delay

internal enum class SliderAxis { Waiting, Horizontal, Vertical }

internal fun sliderAxis(delta: Offset, threshold: Float): SliderAxis = when {
    maxOf(abs(delta.x), abs(delta.y)) < threshold -> SliderAxis.Waiting
    abs(delta.x) > abs(delta.y) -> SliderAxis.Horizontal
    else -> SliderAxis.Vertical
}

internal fun sliderFraction(x: Float, width: Int, start: Float, end: Float, rtl: Boolean, offset: Float = 0f): Float =
    ((if (rtl) width - x else x) - start - offset) / (width - start - end)

internal fun sliderKeyTarget(key: Key, value: Float, step: Float, rtl: Boolean, endpoints: Boolean): Float? {
    val forward = if (rtl) -step else step
    return when (key) {
        Key.DirectionLeft -> unitFraction(value - forward)
        Key.DirectionRight -> unitFraction(value + forward)
        Key.MoveHome -> 0f.takeIf { endpoints }
        Key.MoveEnd -> 1f.takeIf { endpoints }
        else -> null
    }
}

internal const val SeekHoldMillis = 1000L
private const val BufferedSeekHoldMillis = 10_000L
private const val SeekPollMillis = 100L

internal class PendingSeek(
    val railTime: Pair<Long, Long>, private val origin: Long, private val started: Long,
    private val previousTarget: Long? = null,
) {
    private var holdMillis = SeekHoldMillis

    fun remainingWaitMillis(position: Long, duration: Long?, buffering: Boolean, canSeek: Boolean, now: Long): Long {
        val target = railTime.first
        // The host can report zero when its position is unavailable.
        val clockReady = !buffering && duration != null && (position != 0L || target == 0L)
        if (!clockReady || !canSeek) holdMillis = BufferedSeekHoldMillis
        val elapsed = now - started
        val error = abs(target - position)
        // A superseded seek can still publish its own target or leave the clock at the origin.
        val latest = previousTarget == null || error < abs(previousTarget - position) &&
            (target != origin || elapsed >= SeekPollMillis)
        if (clockReady && latest && error <= 1000L && (error == 0L || error < abs(origin - position))) return 0L
        return (holdMillis - elapsed).coerceAtLeast(0L)
    }
}

/** Keep the raw x fraction for volume overshoot. A cancelled seek never commits. */
@Composable
internal fun Modifier.playerSlider(
    label: String, enabled: Boolean, value: Float, steps: Int = 0,
    start: Float = 0f, end: Float = 0f, dragThreshold: Float = 0f, session: Any? = null,
    keyboardStep: Float? = null, keyboardValue: Float = value, keyboardEndpoints: Boolean = false,
    trackOffset: () -> Float = { 0f },
    press: (Boolean) -> Unit = {}, preview: (Float?) -> Unit, commit: (Float) -> Unit,
): Modifier {
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val haptics = LocalHapticFeedback.current
    val pressed by rememberUpdatedState(press)
    val update by rememberUpdatedState(preview)
    val finish by rememberUpdatedState(commit)
    val readTrackOffset by rememberUpdatedState(trackOffset)
    val semantics = semantics {
        contentDescription = label
        progressBarRangeInfo = ProgressBarRangeInfo(unitFraction(value), 0f..1f, steps)
        if (!enabled) disabled() else setProgress { finish(unitFraction(it)); true }
    }
    if (!enabled) return semantics
    val keyboard = if (keyboardStep == null) Modifier else Modifier.onKeyEvent { event ->
        if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
        val target = sliderKeyTarget(event.key, keyboardValue, keyboardStep, rtl, keyboardEndpoints)
            ?: return@onKeyEvent false
        finish(target)
        true
    }.focusable()
    return semantics.then(keyboard).pointerInput(start, end, dragThreshold, rtl, session) {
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
                var offset = 0f
                while (true) {
                    val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                    if (change.isConsumed) break
                    if (!change.pressed) {
                        if (dragging || volume) {
                            change.consume()
                            finish(unitFraction(sliderFraction(change.position.x, size.width, start, end, rtl, offset)))
                            if (!volume) haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        }
                        break
                    }
                    if (!dragging) when (sliderAxis(change.position - down.position, slop)) {
                        SliderAxis.Waiting -> continue
                        SliderAxis.Vertical -> break
                        SliderAxis.Horizontal -> {
                            // Freeze the moving rail's origin before the drag sets its next spring target.
                            offset = readTrackOffset()
                            dragging = true
                        }
                    }
                    change.consume()
                    update(sliderFraction(change.position.x, size.width, start, end, rtl, offset))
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

internal data class TabletProgressStyle(
    val trackHeight: Dp, val thickness: Dp, val labelGap: Dp, val labelHeight: Dp, val font: TextUnit,
)

internal fun progressRailTop(height: Float, thickness: Float, scale: Float): Float =
    (height - thickness.coerceIn(0f, height) * scale) / 2f

@Composable
internal fun PlayerUi.Progress(
    modifier: Modifier, tablet: TabletProgressStyle? = null,
    onTrackPositioned: ((LayoutCoordinates, Float, () -> Float) -> Unit)? = null,
) {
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
    val track = remember(clock, state.currentQueueId, state.mediaId) { Any() }
    val session = remember(track, canSeek, lyricSeek) { Any() }
    val latestSession by rememberUpdatedState(session)
    var position by remember(track) { mutableLongStateOf(0L) }
    var duration by remember(track) { mutableStateOf<Long?>(null) }
    val pending = lyricSeek.pendingRail
    DisposableEffect(track, incoming, lyricSeek) {
        onDispose { lyricSeek.pendingRail = null }
    }
    LaunchedEffect(track, active, state.isPlaying, state.isBuffering, caps.canSeek, lyricSeek, pending) {
        if (!active) return@LaunchedEffect
        val seek = pending
        while (lyricSeek.pendingRail === seek) {
            position = clock.positionMs()
            duration = clock.durationMs()
            if (seek == null) {
                delay(if (state.isPlaying) 200L else 500L)
                continue
            }
            val wait = seek.remainingWaitMillis(position, duration, state.isBuffering, caps.canSeek,
                android.os.SystemClock.uptimeMillis())
            if (wait == 0L) {
                lyricSeek.pendingRail = null
                break
            }
            delay(minOf(SeekPollMillis, wait))
        }
    }
    var preview by remember(session) { mutableStateOf<Float?>(null) }
    var pressedTime by remember(session) { mutableStateOf<Pair<Long, Long>?>(null) }
    val pressed = pressedTime != null
    val reportPress by rememberUpdatedState(onProgressPress)
    DisposableEffect(session) {
        onDispose {
            lyricSeek.dragPositionMs = null
            reportPress(false)
        }
    }
    val allowMix = showMixRail(pressed, preview, pending?.railTime?.first)
    val rail = pressedTime ?: pending?.railTime ?: mix?.sample?.railTime()
    val total = rail?.second ?: duration?.coerceAtLeast(0) ?: 0L
    val elapsed = preview?.let { (it * total.toDouble()).roundToLong() }
        ?: (rail?.first ?: position).coerceIn(0, total)
    val fraction = if (total > 0) unitFraction(elapsed.toFloat() / total) else 0f
    val rest = tablet?.thickness ?: 7.dp
    val railHeight = with(density) { rest.toPx() }
    val scale by animateFloatAsState(if (pressed) 1.05f else 1f, spring(.6f, 200f))
    val opacity by animateFloatAsState(if (pressed) .62f else .45f, spring(.6f, 200f))
    val trackOpacity by animateFloatAsState(if (pressed) .8f else .6f, spring(.6f, 200f))
    val pressedThickness = if (tablet == null) 12.dp else rest * 1.5f
    val thickness by animateDpAsState(if (pressed) pressedThickness else rest, spring(.6f, 200f))
    val trackPosition = if (onTrackPositioned == null) Modifier else Modifier.onGloballyPositioned { coordinates ->
        val height = coordinates.size.height.toFloat()
        onTrackPositioned(coordinates, progressRailTop(height, railHeight, 1f)) {
            progressRailTop(height, with(density) { thickness.toPx() }, scale)
        }
    }
    Column(modifier.playerAdditiveLayer { size ->
        val horizontal = (size.width * .05f).toDp()
        LayerOutsets(horizontal, 8.dp, horizontal, 8.dp)
    }, verticalArrangement = Arrangement.Center) {
        Box(Modifier.fillMaxWidth().height(tablet?.trackHeight ?: 23.dp).then(trackPosition)
            .playerSlider(text(PLAYER_POSITION), active && canSeek && total > 0, fraction, session = session,
                keyboardStep = .05f, keyboardEndpoints = true, press = {
                    // Keep the touched timeline from pointer down through the first move.
                    pressedTime = if (it) elapsed to total else null
                    reportPress(it)
                }, preview = {
                    preview = it?.let(::unitFraction)
                    lyricSeek.dragPositionMs = preview?.let { value -> (value * total.toDouble()).roundToLong() }
                }, commit = {
                    if (session !== latestSession || (mix != null && mix.sample.metadataProgress() >= .5f)) return@playerSlider
                    val target = (it * total.toDouble()).roundToLong()
                    val now = android.os.SystemClock.uptimeMillis()
                    val origin = clock.positionMs()
                    val previousTarget = pending?.railTime?.first?.takeUnless { it == target }
                    lyricSeek.request(target, origin, now, PendingSeek(target to total, origin, now, previousTarget))
                })) {
            // The parent is the measured anchor and hit target. Only the ink scales on press.
            Canvas(Modifier.matchParentSize().graphicsLayer {
                scaleX = scale
                scaleY = scale
                alpha = trackOpacity
                outsets = if (allowMix && glow.value > 0f) LayerOutsets(8.dp, 8.dp, 8.dp, 8.dp) else LayerOutsets.Zero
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
        }
        if (tablet != null) Spacer(Modifier.height(tablet.labelGap))
        val labels = if (tablet == null) Modifier.heightIn(min = 24.dp) else Modifier.height(tablet.labelHeight)
        Box(Modifier.fillMaxWidth().then(labels), contentAlignment = Alignment.Center) {
            val style = TextStyle(Color.White, tablet?.font ?: 11.sp, FontWeight.Bold)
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
                    val label = variant.label(locale)
                    val interaction = remember { MutableInteractionSource() }
                    val pressed by interaction.collectIsPressedAsState()
                    val openDetails = Modifier.clickable(
                        interactionSource = interaction, indication = null,
                        enabled = (mix == null || mix.sample.fallback) && caps.canShowQualityDetails,
                        role = Role.Button, onClick = actions::showQualityDetails,
                    )
                    val container = Modifier.fillMaxWidth(.60f).wrapContentWidth()
                        .graphicsLayer { alpha = fade.value }.heightIn(min = 24.dp)
                    val tint = Color(if (pressed) 0x33FFFFFF else 0x73FFFFFF)
                    when (variant) {
                        Variant.Lossless, Variant.HiResLossless -> Box(
                            container.then(openDetails), contentAlignment = Alignment.Center,
                        ) {
                            Row(Modifier.background(
                                Color(if (pressed) 0x0DFFFFFF else 0x14FFFFFF),
                                RoundedRectangle(5.dp),
                            ).padding(horizontal = 7.dp, vertical = 3.5.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                val glyph = variant.progressAudioQualityVector()
                                AudioQualityVectorIcon(glyph, Modifier.size(glyph.width, glyph.height), tint)
                                Spacer(Modifier.width(5.dp))
                                BasicText(label, style = style.copy(
                                    color = tint, fontWeight = FontWeight.Medium,
                                ), maxLines = 1)
                            }
                        }
                        Variant.DolbyAtmos, Variant.DolbyAudio -> Box(
                            container.then(openDetails).semantics { contentDescription = label },
                            contentAlignment = Alignment.Center,
                        ) {
                            val glyph = variant.progressAudioQualityVector()
                            AudioQualityVectorIcon(glyph, Modifier.size(glyph.width, glyph.height), tint)
                        }
                    }
                }
            }
        }
    }
}
