package dev.amenhancer.player.sheet

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

internal const val PlayerSheetStiffness = 300f
internal const val PlayerSheetPositionVisibilityThresholdPx = 1f
internal const val PlayerSheetMorphVisibilityThreshold = 0.001f
internal const val PlayerBackgroundHandoffEnd = 0.99f
internal const val PlayerMiniContentFadeEnd = 0.8f
internal const val PlayerPressHighlightFadeEnd = PlayerBackgroundHandoffEnd
internal const val PlayerContentAppearStart = 0.3f
internal const val PlayerContentAppearEnd = 0.9f
internal const val PlayerReleasePositionDamping = 0.9f

internal fun easeInCubic(value: Float): Float = value.coerceIn(0f, 1f).let { it * it * it }
internal fun easeOutCubic(value: Float): Float = 1f - easeInCubic(1f - value)
internal fun playerBackgroundAlpha(progress: Float) = easeInCubic(progress / PlayerBackgroundHandoffEnd)
internal fun playerPressHighlightAlpha(progress: Float) = 1f - easeOutCubic(progress / PlayerPressHighlightFadeEnd)
internal fun playerMiniContentAlpha(progress: Float) = 1f - easeOutCubic(progress / PlayerMiniContentFadeEnd)
internal fun playerContentAlpha(progress: Float) = easeInCubic(
    (progress - PlayerContentAppearStart) / (PlayerContentAppearEnd - PlayerContentAppearStart),
)
internal fun playerBackgroundActive(progress: Float) = playerBackgroundAlpha(progress) > 0f
internal fun playerMiniContentActive(progress: Float) = playerMiniContentAlpha(progress) > 0f
internal fun playerFullContentActive(progress: Float) = playerContentAlpha(progress) > 0f

/** Let the portrait page follow the finger at full width before shrinking toward the bar. */
internal fun playerPortraitMotionFrame(source: Rect, host: Rect, progress: Float): PlayerSheetMotionFrame {
    val p = progress.coerceIn(0f, 1f)
    val morph = (p / 0.8f).coerceAtMost(1f)
    val bounds = playerContainerRect(source, host, morph)
    return PlayerSheetMotionFrame(bounds.translate(Offset(0f, mix(source.top, host.top, p) - bounds.top)), morph)
}

internal fun playerPortraitReveal(progress: Float): Float {
    val t = ((progress - 0.02f) / 0.16f).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

internal fun playerPortraitCardTarget(portrait: Rect, card: Rect, opacity: Float, progress: Float): Rect {
    val square = Rect(portrait.topLeft, Size(portrait.width, portrait.width))
    return if (opacity <= 0f) square else playerContainerRect(square, card, playerPortraitReveal(progress))
}

internal fun playerPortraitCornerRadius(mini: Float, expanded: Float, progress: Float, distance: Float): Float {
    val radius = mix(mini, expanded, progress.coerceIn(0f, 1f))
    return minOf(radius, distance.coerceAtLeast(0f))
}

/** Keep the page rigid until the user releases the drag. */
internal fun playerClosingDragFrame(host: Rect, progress: Float, travel: Float) = PlayerSheetMotionFrame(
    host.translate(Offset(0f, (1f - progress.coerceIn(0f, 1f)) * travel)), 1f,
)

internal fun playerReleaseFrame(
    start: PlayerSheetMotionFrame,
    target: Rect,
    returning: Boolean,
    remaining: Float,
    top: Float,
): PlayerSheetMotionFrame {
    val fraction = remaining.coerceIn(0f, 1f)
    val bounds = playerContainerRect(target, start.bounds, fraction)
    return PlayerSheetMotionFrame(
        bounds.translate(Offset(0f, top - bounds.top)),
        mix(if (returning) 1f else 0f, start.morphProgress, fraction),
    )
}

/** Size settles independently while the entire shell retains the finger's vertical velocity. */
internal class PlayerSheetRelease {
    private val morph = Animatable(1f)
    private val top = Animatable(0f)
    private var start by mutableStateOf<PlayerSheetMotionFrame?>(null)
    private var target = Rect.Zero
    private var returning = false
    var isRunning by mutableStateOf(false)
        private set
    val frame: PlayerSheetMotionFrame? get() = start?.let {
        playerReleaseFrame(it, target, returning, morph.value, top.value)
    }

    suspend fun settle(start: PlayerSheetMotionFrame, target: Rect, returning: Boolean, velocityY: Float) {
        this.target = target
        this.returning = returning
        morph.snapTo(1f)
        top.snapTo(start.bounds.top)
        this.start = start
        isRunning = true
        try {
            coroutineScope {
                launch {
                    morph.animateTo(0f, spring(
                        dampingRatio = Spring.DampingRatioNoBouncy,
                        stiffness = PlayerSheetStiffness,
                        visibilityThreshold = PlayerSheetMorphVisibilityThreshold,
                    ))
                }
                launch {
                    top.animateTo(target.top, spring(
                        dampingRatio = if (returning) Spring.DampingRatioNoBouncy else PlayerReleasePositionDamping,
                        stiffness = PlayerSheetStiffness,
                        visibilityThreshold = PlayerSheetPositionVisibilityThresholdPx,
                    ), initialVelocity = velocityY)
                }
            }
        } finally {
            isRunning = false
        }
    }
}

internal fun playerContainerRect(source: Rect, target: Rect, progress: Float): Rect {
    val p = progress.coerceIn(0f, 1f)
    return Rect(
        mix(source.left, target.left, p), mix(source.top, target.top, p),
        mix(source.right, target.right, p), mix(source.bottom, target.bottom, p),
    )
}

/** Landscape pages retain their layout size while the shell reveals or crops them. */
internal fun playerFullContentRect(container: Rect, host: Rect): Rect {
    val scale = if (host.width > host.height) 1f else container.width / host.width.coerceAtLeast(1f)
    return Rect(container.topLeft, Size(host.width * scale, host.height * scale))
}

internal data class PlayerSheetMotionFrame(val bounds: Rect, val morphProgress: Float)

/** Preserve the measured leading and top insets as the container moves. */
internal fun playerMiniContentOrigin(
    content: Rect,
    sourceContainer: Rect,
    container: Rect,
): Offset = Offset(
    content.left + container.left - sourceContainer.left,
    content.top + container.top - sourceContainer.top,
)

internal fun playerContainerCornerRadius(source: Float, target: Float, progress: Float): Float =
    if (progress >= 1f) 0f else mix(source, target, if (progress.isFinite()) progress.coerceAtLeast(0f) else 0f)

internal fun playerDragOpens(velocityY: Float, lastDeltaY: Float, originOpen: Boolean): Boolean = when {
    velocityY < 0f -> true
    velocityY > 0f -> false
    lastDeltaY < 0f -> true
    lastDeltaY > 0f -> false
    else -> originOpen
}

internal fun Rect.isUsable() = isFinite && width > 0f && height > 0f

internal fun mix(start: Float, end: Float, progress: Float) = start + (end - start) * progress

/** Both endpoints are in the fixed host layer. Include rigid drag and release displacement. */
internal fun playerArtworkRect(source: Rect, target: Rect, mini: Rect, host: Rect, frame: PlayerSheetMotionFrame): Rect {
    val p = frame.morphProgress.coerceIn(0f, 1f)
    val offset = frame.bounds.topLeft - playerContainerRect(mini, host, p).topLeft
    return playerContainerRect(source, target, p).translate(offset)
}

/** Track the measured Mini insets, using the same width and origin for the card and portrait. */
internal fun playerContainerAnchoredArtworkRect(
    source: Rect, target: Rect, sourceContainer: Rect, targetContainer: Rect, progress: Float,
): Rect {
    val p = progress.coerceIn(0f, 1f)
    val width = source.width * mix(1f, target.width / source.width.coerceAtLeast(1f), p)
    val height = mix(source.height, target.height, p)
    val container = playerContainerRect(sourceContainer, targetContainer, p)
    val left = container.left + mix(source.left - sourceContainer.left, target.left - targetContainer.left, p)
    val top = container.top + mix(source.top - sourceContainer.top, target.top - targetContainer.top, p)
    return Rect(left, top, left + width, top + height)
}

internal fun playerArtworkOpacity(targetOpacity: Float, progress: Float): Float =
    mix(1f, targetOpacity.coerceIn(0f, 1f), progress.coerceIn(0f, 1f))
