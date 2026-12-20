package dev.amenhancer.player

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

// Playback curves and sampled skip poses adapted from MeiloX AppleMusicPlaybackMotion.
internal fun playerPlaybackSpec(isPlaying: Boolean) = if (isPlaying) {
    spring(dampingRatio = 0.65f, stiffness = 150f, visibilityThreshold = 0.001f)
} else {
    tween<Float>(durationMillis = 480, easing = CubicBezierEasing(0.25f, 1f, 0.5f, 1f))
}

@Composable
internal fun PlayerUi.PlayPauseIcon(size: Dp, mini: Boolean) {
    val small = mini && size < 30.dp
    val icon = when {
        state.isBuffering -> null
        small -> if (state.isPlaying) Glyph.PauseSemi else Glyph.PlaySemi
        mini -> if (state.isPlaying) Glyph.PauseBold else Glyph.PlayBold
        else -> if (state.isPlaying) Glyph.Pause else Glyph.Play
    }
    val visible = if (mini) foreground && artwork.sheet.transitioning else controlsActive
    val motion = remember(visible, if (visible) null else icon) { PlayPauseMotion(icon) }
    LaunchedEffect(icon) { motion.animateTo(icon) }
    Box(Modifier.size(size).graphicsLayer {
        scaleX = motion.scale.value
        scaleY = scaleX
    }, contentAlignment = Alignment.Center) {
        motion.layers.forEach { layer ->
            key(layer.icon) {
                val modifier = Modifier.graphicsLayer { alpha = layer.opacity.value }
                val glyph = layer.icon
                if (glyph == null && visible) {
                    val angle by rememberInfiniteTransition().animateFloat(0f, 360f,
                        infiniteRepeatable(tween(850, easing = LinearEasing)))
                    val tint = LocalPlayerForeground.current
                    Canvas(modifier.fillMaxSize(.72f)) {
                        drawArc(tint, angle, 270f, false, style = Stroke(this.size.width * .1f, cap = StrokeCap.Round))
                    }
                } else if (glyph != null) {
                    val play = glyph == Glyph.Play || glyph == Glyph.PlaySemi || glyph == Glyph.PlayBold
                    val side = if (small) (if (play) 16.dp else 18.dp) else size
                    val shift = when {
                        !play -> 0.dp
                        small -> 1.dp
                        mini -> 2.dp
                        else -> size / 22
                    }
                    Icon(glyph, modifier.absoluteOffset(x = shift).size(side))
                }
            }
        }
    }
}

private class PlayPauseLayer(val icon: Glyph?, initialOpacity: Float) {
    val opacity = Animatable(initialOpacity)
}

private class PlayPauseMotion(initialIcon: Glyph?) {
    var layers by mutableStateOf(listOf(PlayPauseLayer(initialIcon, 1f)))
        private set
    val scale = Animatable(1f)

    suspend fun animateTo(targetIcon: Glyph?) {
        if (layers.size == 1 && layers.single().icon == targetIcon && scale.value == 1f) return
        val incoming = layers.find { it.icon == targetIcon }
            ?: PlayPauseLayer(targetIcon, 0f).also { layers = layers + it }
        // Keep both glyphs mounted: the incoming shape appears during contraction.
        // Reversals reuse each layer's current alpha and the shared current scale.
        coroutineScope {
            launch {
                scale.animateTo(0.3f, tween(60, easing = EaseOutQuad))
                scale.animateTo(1f, tween(220, easing = EaseOutQuad))
            }
            layers.forEach { layer ->
                launch {
                    if (layer === incoming) {
                        layer.opacity.animateTo(
                            maxOf(0.5f, layer.opacity.value),
                            tween(60, delayMillis = 20, easing = LinearEasing),
                        )
                        layer.opacity.animateTo(1f, tween(220, easing = LinearEasing))
                    } else {
                        layer.opacity.animateTo(0f, tween(80, easing = LinearEasing))
                    }
                }
            }
        }
        layers = listOf(incoming)
    }
}

private const val SkipDurationMillis = 520

internal data class SkipTriangle(
    val position: Float,
    val scale: Float,
    val alpha: Float,
)

internal data class SkipFrame(
    val entering: SkipTriangle,
    val moving: SkipTriangle,
    val exiting: SkipTriangle,
)

// Positions use the resting triangle spacing: left = 0, right = 1.
// Omit the repeated 120ms sample so motion continues from 100ms to 160ms.
private val SkipSamples = listOf(
    0 to SkipFrame(
        SkipTriangle(-0.5f, 0f, 0f),
        SkipTriangle(0f, 1f, 1f),
        SkipTriangle(1f, 1f, 1f),
    ),
    20 to SkipFrame(
        SkipTriangle(-0.492f, 0.1f, 0.28f),
        SkipTriangle(0.111f, 1f, 1f),
        SkipTriangle(1.063f, 0.625f, 0.61f),
    ),
    40 to SkipFrame(
        SkipTriangle(-0.428f, 0.2f, 0.42f),
        SkipTriangle(0.196f, 0.975f, 1f),
        SkipTriangle(1.126f, 0.475f, 0.44f),
    ),
    60 to SkipFrame(
        SkipTriangle(-0.285f, 0.375f, 0.66f),
        SkipTriangle(0.393f, 0.925f, 1f),
        SkipTriangle(1.265f, 0.225f, 0.21f),
    ),
    80 to SkipFrame(
        SkipTriangle(-0.219f, 0.45f, 0.78f),
        SkipTriangle(0.478f, 0.9f, 1f),
        SkipTriangle(1.326f, 0.125f, 0.14f),
    ),
    100 to SkipFrame(
        SkipTriangle(-0.154f, 0.525f, 0.84f),
        SkipTriangle(0.561f, 0.9f, 1f),
        SkipTriangle(1.36f, 0f, 0f),
    ),
    160 to SkipFrame(
        SkipTriangle(-0.026f, 0.725f, 0.95f),
        SkipTriangle(0.771f, 0.875f, 1f),
        SkipTriangle(1.36f, 0f, 0f),
    ),
    200 to SkipFrame(
        SkipTriangle(0.049f, 0.875f, 0.99f),
        SkipTriangle(0.922f, 0.9f, 1f),
        SkipTriangle(1.36f, 0f, 0f),
    ),
    260 to SkipFrame(
        SkipTriangle(0.069f, 1f, 1f),
        SkipTriangle(1.031f, 0.95f, 1f),
        SkipTriangle(1.36f, 0f, 0f),
    ),
    320 to SkipFrame(
        SkipTriangle(0.056f, 1f, 1f),
        SkipTriangle(1.043f, 0.975f, 1f),
        SkipTriangle(1.36f, 0f, 0f),
    ),
    420 to SkipFrame(
        SkipTriangle(0.014f, 1f, 1f),
        SkipTriangle(1.028f, 1f, 1f),
        SkipTriangle(1.36f, 0f, 0f),
    ),
    SkipDurationMillis to SkipFrame(
        SkipTriangle(0f, 1f, 1f),
        SkipTriangle(1f, 1f, 1f),
        SkipTriangle(1.36f, 0f, 0f),
    ),
)

// Shape-preserving tangents smooth velocity across samples without adding extrema.
private val SkipTangents = SkipSamples.indices.map { index ->
    fun tangent(value: (SkipFrame) -> Float): Float {
        if (index == 0 || index == SkipSamples.lastIndex) return 0f
        val (previousTime, previous) = SkipSamples[index - 1]
        val (time, current) = SkipSamples[index]
        val (nextTime, next) = SkipSamples[index + 1]
        val before = (time - previousTime).toFloat()
        val after = (nextTime - time).toFloat()
        val incoming = (value(current) - value(previous)) / before
        val outgoing = (value(next) - value(current)) / after
        if (incoming * outgoing <= 0f) return 0f
        val firstWeight = 2f * after + before
        val secondWeight = after + 2f * before
        return (firstWeight + secondWeight) / (firstWeight / incoming + secondWeight / outgoing)
    }
    SkipFrame(
        SkipTriangle(tangent { it.entering.position }, tangent { it.entering.scale }, tangent { it.entering.alpha }),
        SkipTriangle(tangent { it.moving.position }, tangent { it.moving.scale }, tangent { it.moving.alpha }),
        SkipTriangle(tangent { it.exiting.position }, tangent { it.exiting.scale }, tangent { it.exiting.alpha }),
    )
}

internal fun playerSkipFrame(fraction: Float): SkipFrame {
    val millis = fraction.coerceIn(0f, 1f) * SkipDurationMillis
    val next = SkipSamples.indexOfFirst { it.first >= millis }
    if (next == 0) return SkipSamples.first().second
    val (startTime, start) = SkipSamples[next - 1]
    val (endTime, end) = SkipSamples[next]
    val duration = (endTime - startTime).toFloat()
    val t = (millis - startTime) / duration
    val t2 = t * t
    val t3 = t2 * t
    fun value(a: Float, b: Float, startSlope: Float, endSlope: Float): Float = (
        (2f * t3 - 3f * t2 + 1f) * a + (-2f * t3 + 3f * t2) * b +
            (t3 - 2f * t2 + t) * duration * startSlope + (t3 - t2) * duration * endSlope
        ).coerceIn(minOf(a, b), maxOf(a, b))
    fun interpolate(
        a: SkipTriangle,
        b: SkipTriangle,
        startSlope: SkipTriangle,
        endSlope: SkipTriangle,
    ) = SkipTriangle(
        position = value(a.position, b.position, startSlope.position, endSlope.position),
        scale = value(a.scale, b.scale, startSlope.scale, endSlope.scale),
        alpha = value(a.alpha, b.alpha, startSlope.alpha, endSlope.alpha),
    )
    val startSlope = SkipTangents[next - 1]
    val endSlope = SkipTangents[next]
    return SkipFrame(
        interpolate(start.entering, end.entering, startSlope.entering, endSlope.entering),
        interpolate(start.moving, end.moving, startSlope.moving, endSlope.moving),
        interpolate(start.exiting, end.exiting, startSlope.exiting, endSlope.exiting),
    )
}

private class SkipMotion(initialClickCount: Int = 0) {
    val travel = Animatable(initialClickCount.toFloat())

    suspend fun animateTo(clickCount: Int) {
        val remaining = clickCount.toFloat() - travel.value
        if (remaining <= 0f) return
        // Each exchange keeps the same speed when another click extends the target.
        val duration = (remaining * SkipDurationMillis).roundToInt().coerceAtLeast(1)
        travel.animateTo(clickCount.toFloat(), tween(duration, easing = LinearEasing))
    }
}

@Composable
internal fun SkipIcon(
    forward: Boolean,
    clickCount: Int,
    size: Dp = 44.dp,
    mini: Boolean,
) {
    val motion = remember { SkipMotion(clickCount) }
    val frame = remember { derivedStateOf { playerSkipFrame(motion.travel.value % 1f) } }
    LaunchedEffect(clickCount) { motion.animateTo(clickCount) }
    Box(Modifier.size(size).graphicsLayer { scaleX = if (forward) 1f else -1f }) {
        repeat(3) { triangle ->
            // Use whole SF triangles: clipping a double glyph cuts through its tips.
            Icon(
                if (mini) Glyph.PlaySemi else Glyph.Play,
                Modifier.size(size * (24.75f / 44f))
                    .align(Alignment.Center)
                    .graphicsLayer {
                        val pose = when (triangle) {
                            0 -> frame.value.entering
                            1 -> frame.value.moving
                            else -> frame.value.exiting
                        }
                        scaleX = pose.scale
                        scaleY = pose.scale
                        alpha = pose.alpha
                        translationX = (pose.position - 0.5f) * (size * (19.32f / 44f)).toPx()
                    },
            )
        }
    }
}
