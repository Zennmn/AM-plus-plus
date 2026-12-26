package dev.amenhancer.player

import android.os.SystemClock
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.*
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.amenhancer.module.automix.AutoMixProgressMorph.Phase
import dev.amenhancer.module.hook.AutoMixVisualSample
import dev.amenhancer.module.i18n.ModuleText.*
import dev.amenhancer.player.contract.PlayerAutoMix
import kotlinx.coroutines.delay

private val backgroundEasing = CubicBezierEasing(0f, 0f, .30f, 1f)

// Fit both MeiloX windows into the second half of the actual overlap, including short plans.
private fun AutoMixVisualSample.afterPivot(windowMs: Float): Float {
    if (durationMs <= 0) return 0f
    return ((progress - .5f) * durationMs / minOf(windowMs, durationMs * .5f)).coerceIn(0f, 1f)
}

internal fun AutoMixVisualSample.metadataProgress() = EaseInOut.transform(afterPivot(300f))
internal fun AutoMixVisualSample.backgroundProgress() = backgroundEasing.transform(afterPivot(6_000f))

internal fun AutoMixVisualSample.railTime(): Pair<Long, Long> {
    val incoming = metadataProgress() >= .5f
    val duration = if (incoming) followDurationMs else leadDurationMs
    return ((if (incoming) follow else lead) * duration).toLong() to duration
}

internal fun showMixRail(pressed: Boolean, preview: Float?, pending: Long?) =
    !pressed && preview == null && pending == null

internal const val AutoMixIndicatorFadeMs = 650
internal const val AutoMixQualityBadgeFadeMs = 250
internal val AutoMixIndicatorFadeEasing = CubicBezierEasing(0.33f, 0f, 0.67f, 1f)
private const val ShimmerHalfCycleMs = 1_300
private const val ShimmerRestMs = 100
private val AutoMixSheenExitEasing = CubicBezierEasing(0.33f, 0f, 0.83f, 1f)
private val labelColor = Color.White.copy(alpha = 0.45f)

internal fun mixBadgeHold(phase: Phase, elapsedMs: Long): Long {
    val firstCycle = AutoMixQualityBadgeFadeMs + AutoMixIndicatorFadeMs + ShimmerHalfCycleMs * 2
    return if (phase == Phase.Complete) (firstCycle - elapsedMs).coerceAtLeast(0L) else 0L
}

@Composable
internal fun PlayerUi.ProgressBadge(active: Boolean, style: TextStyle, quality: @Composable () -> Unit) {
    if (!active) {
        quality()
        return
    }
    val mix = state.autoMix?.takeUnless { it.sample.fallback }
    var label by remember { mutableStateOf<PlayerAutoMix?>(null) }
    var mixedAt by remember { mutableLongStateOf(0L) }
    LaunchedEffect(mix) {
        if (mix != null) {
            if (label?.serial != mix.serial) mixedAt = SystemClock.uptimeMillis()
        } else {
            // Keep only the static label on short completed mixes. Abort never holds the badge.
            label?.let { delay(mixBadgeHold(it.sample.stamp.phase, SystemClock.uptimeMillis() - mixedAt)) }
        }
        label = mix
    }
    AnimatedContent(
        targetState = label != null,
        transitionSpec = {
            val enter = if (targetState) {
                tween<Float>(AutoMixIndicatorFadeMs, AutoMixQualityBadgeFadeMs, AutoMixIndicatorFadeEasing)
            } else tween(AutoMixQualityBadgeFadeMs, AutoMixIndicatorFadeMs)
            val exit = if (targetState) tween<Float>(AutoMixQualityBadgeFadeMs)
                else tween(AutoMixIndicatorFadeMs, easing = AutoMixIndicatorFadeEasing)
            (fadeIn(enter) togetherWith fadeOut(exit)) using null
        },
        contentAlignment = Alignment.Center,
        label = "Player progress badge",
    ) { showMix ->
        if (showMix) AutoMixProgressBadge(label?.incoming?.title, mix != null, style) else quality()
    }
}

@Composable
private fun PlayerUi.AutoMixProgressBadge(title: String?, running: Boolean, style: TextStyle) {
    val label = title?.takeIf { it.isNotBlank() }?.let { PLAYER_MIX_NEXT.text(it, locale = locale) }
        ?: text(PLAYER_MIX_ACTIVE)
    val shimmer = if (running) {
        rememberInfiniteTransition(label = "AutoMix label sheen").animateFloat(
            initialValue = 0f,
            targetValue = (ShimmerHalfCycleMs * 2 + ShimmerRestMs).toFloat(),
            animationSpec = infiniteRepeatable(
                tween(
                    durationMillis = ShimmerHalfCycleMs * 2 + ShimmerRestMs,
                    easing = LinearEasing,
                ),
                initialStartOffset = StartOffset(AutoMixQualityBadgeFadeMs + AutoMixIndicatorFadeMs),
            ),
            label = "AutoMix sheen time",
        )
    } else null
    BasicText(
        text = text(PLAYER_MIXING),
        modifier = (if (shimmer == null) Modifier else Modifier.autoMixTextSheen(shimmer))
            .clearAndSetSemantics { contentDescription = label },
        style = style.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium,
            color = if (shimmer == null) labelColor else Color.White),
        maxLines = 1,
        softWrap = false,
    )
}

private fun Modifier.autoMixTextSheen(time: State<Float>) = graphicsLayer {
    compositingStrategy = CompositingStrategy.Offscreen
}.drawWithCache {
    val width = size.width + 43.dp.toPx()
    val feather = (24.dp.toPx() / width).coerceAtMost(0.5f)
    val brush = Brush.horizontalGradient(
        0f to labelColor,
        feather to Color.White,
        (1f - feather) to Color.White,
        1f to labelColor,
        endX = width,
    )
    onDrawWithContent {
        drawContent()
        val elapsed = time.value
        val middle = -24.dp.toPx()
        val left = if (elapsed < ShimmerHalfCycleMs) {
            val progress = AutoMixIndicatorFadeEasing.transform(elapsed / ShimmerHalfCycleMs)
            -width + (middle + width) * progress
        } else {
            val progress = AutoMixSheenExitEasing.transform(((elapsed - ShimmerHalfCycleMs) / ShimmerHalfCycleMs).coerceAtMost(1f))
            middle + (width - middle) * progress
        }
        translate(left = left) {
            drawRect(brush, topLeft = Offset(-left, 0f), size = size, blendMode = BlendMode.DstIn)
        }
    }
}
