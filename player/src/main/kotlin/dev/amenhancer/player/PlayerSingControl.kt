package dev.amenhancer.player

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.ViewConfiguration
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.regular.regularGlass
import com.kyant.shapes.Capsule
import dev.amenhancer.glass.LiquidTranslationFallbackColor
import dev.amenhancer.module.hook.PlaybackVocalAttenuation
import dev.amenhancer.module.hook.PlaybackVocalAttenuation.Companion.MIN_LEVEL
import dev.amenhancer.module.hook.TabletLyricVisualPolicy
import dev.amenhancer.player.contract.StandalonePlayerChromeGeometry
import dev.amenhancer.player.sheet.IosSheetMotion
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.roundToInt

internal const val TabletSingToolGapDp = 13

/** The preview is local to one gesture and the callback is bound to its queue item. */
internal class PlayerSingGesture(private val sendLevel: (Float) -> Unit) {
    var pressed by mutableStateOf(false)
        private set
    var adjusting by mutableStateOf(false)
        private set
    var preview by mutableStateOf<Float?>(null)
        private set
    var awaitingLevel by mutableStateOf<Float?>(null)
        private set
    var overflow by mutableFloatStateOf(0f)
        private set

    private val handler = Handler(Looper.getMainLooper())
    private var sendPending = false
    private val sendPreview = Runnable {
        sendPending = false
        preview?.let(sendLevel)
    }
    private val clearAwaitingLevel = Runnable { awaitingLevel = null }

    fun press() { pressed = true }
    fun expand() { adjusting = true }

    fun drag(startLevel: Float, displacementY: Float, travel: Float) {
        val level = startLevel - displacementY / travel
        val bounded = level.coerceIn(MIN_LEVEL, 1f)
        val changed = bounded != preview
        preview = bounded
        overflow = (level - bounded) * travel
        if (changed && !sendPending) {
            sendPending = true
            handler.postDelayed(sendPreview, 300L)
        }
    }

    fun release() {
        val final = preview
        cancel()
        if (final != null) {
            // Keep the released fill steady while the browser refreshes its extras.
            awaitingLevel = final
            handler.postDelayed(clearAwaitingLevel, 750L)
            sendLevel(final)
        }
    }

    fun confirm(level: Float) {
        if (awaitingLevel == level) {
            handler.removeCallbacks(clearAwaitingLevel)
            awaitingLevel = null
        }
    }

    fun cancel() {
        if (sendPending) handler.removeCallbacks(sendPreview)
        if (awaitingLevel != null) handler.removeCallbacks(clearAwaitingLevel)
        sendPending = false
        pressed = false
        adjusting = false
        preview = null
        awaitingLevel = null
        overflow = 0f
    }
}

internal data class PlayerSingBounds(val visual: IntRect, val touch: IntRect, val travel: Float)

internal fun playerSingBounds(
    corner: Offset, viewport: IntRect, density: Float, tablet: Boolean, translationVisible: Boolean,
    enabled: Float, lift: Float, press: Float, overflow: Float, rtl: Boolean = false,
): PlayerSingBounds? {
    val circle = (if (tablet) TabletLyricVisualPolicy.TRANSLATION_CIRCLE_DP else 37) * density
    val touchSize = (48 * density).roundToInt()
    if (viewport.width < touchSize || viewport.height < touchSize) return null
    val inset = (touchSize - circle) / 2f
    val translationReserve = if (tablet && translationVisible) {
        val translation = TabletLyricVisualPolicy
        (TabletSingToolGapDp + (translation.TRANSLATION_CIRCLE_DP + translation.TRANSLATION_TOUCH_DP) / 2f) * density
    } else 0f
    val topLimit = viewport.top + inset
    val bottomLimit = viewport.bottom - maxOf(inset, translationReserve)
    // The existing tablet corner includes the native 36dp vocal control and the tool gap.
    val y = if (tablet) corner.y - (36 + TabletSingToolGapDp) * density else corner.y
    val room = if (tablet) bottomLimit - y else y - topLimit
    if (room < circle || y !in topLimit..bottomLimit) return null

    val travel = minOf(156 * density, room)
    val stretch = IosSheetMotion.rubberBand(overflow, 18 * density)
    val squeeze = (press - lift).coerceAtLeast(0f) * 2 * density
    val rest = lerp(circle, minOf(78 * density, room), enabled)
    val height = lerp(rest, travel, lift) - squeeze
    val top = (if (tablet) y else y - height) - stretch.coerceAtLeast(0f)
    // The upward-growing capsule has at most 6dp below its anchor, above the toolbar.
    val lowerEdge = if (tablet) bottomLimit else minOf(bottomLimit, y + 6 * density)
    val bottom = (if (tablet) y + height else y) - stretch.coerceAtMost(0f)
    val visualTop = maxOf(topLimit, top).roundToInt()
    val visualBottom = minOf(lowerEdge, bottom).roundToInt()
    val width = (lerp(circle, 72 * density, lift) - squeeze - abs(stretch) * .24f)
        .roundToInt().coerceAtMost(viewport.width)
    val touchWidth = maxOf(touchSize, width)
    val touchHeight = maxOf(touchSize, visualBottom - visualTop)
    val reflected = tablet && rtl
    val x = if (reflected) viewport.left + viewport.right - corner.x else corner.x
    val touchLeft = (x - circle / 2f - touchWidth / 2f).roundToInt()
        .coerceIn(viewport.left, viewport.right - touchWidth)
    val touchTop = (visualTop - (touchHeight - (visualBottom - visualTop)) / 2)
        .coerceIn(viewport.top, viewport.bottom - touchHeight)
    val left = touchLeft + (touchWidth - width) / 2
    fun bounds(left: Int, top: Int, right: Int, bottom: Int) =
        if (reflected) IntRect(viewport.left + viewport.right - right, top, viewport.left + viewport.right - left, bottom)
        else IntRect(left, top, right, bottom)
    return PlayerSingBounds(
        bounds(left, visualTop, left + width, visualBottom),
        bounds(touchLeft, touchTop, touchLeft + touchWidth, touchTop + touchHeight),
        travel,
    )
}

@Composable
internal fun playerSingPresentation(
    corner: Offset, viewport: IntRect, tablet: Boolean, translationVisible: Boolean,
    vocal: PlaybackVocalAttenuation, gesture: PlayerSingGesture,
): PlayerSingBounds? {
    val on by animateFloatAsState(if (vocal.enabled) 1f else 0f, spring(.88f, 350f), label = "Sing mode")
    val lift by animateFloatAsState(if (gesture.adjusting) 1f else 0f, spring(.82f, 350f), label = "Sing height")
    val press by animateFloatAsState(if (gesture.pressed) 1f else 0f, spring(.68f, 450f), label = "Sing press")
    val overflow by animateFloatAsState(gesture.overflow, spring(.68f, 480f), label = "Sing stretch")
    return playerSingBounds(corner, viewport, LocalDensity.current.density, tablet, translationVisible,
        on.coerceIn(0f, 1f), lift.coerceIn(0f, 1f), press.coerceIn(0f, 1f), overflow,
        rtl = LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Rtl)
}

@Composable
internal fun PlayerSingControl(
    vocal: PlaybackVocalAttenuation, gesture: PlayerSingGesture, bounds: PlayerSingBounds,
    backdrop: Backdrop?, chrome: StandalonePlayerChromeGeometry, interactive: Boolean,
    label: String, toggleLabel: String, opacity: () -> Float,
    onStart: () -> Unit, onToggle: () -> Unit, onSetLevel: (Float) -> Unit,
) {
    val density = LocalDensity.current
    val holdMs = ViewConfiguration.getTapTimeout().toLong()
    val currentVocal by rememberUpdatedState(vocal)
    val startInteraction by rememberUpdatedState(onStart)
    val toggle by rememberUpdatedState(onToggle)
    LaunchedEffect(gesture, vocal.enabled, vocal.level) {
        if (vocal.enabled) gesture.confirm(vocal.level) else gesture.cancel()
    }
    LaunchedEffect(gesture, gesture.pressed, vocal.enabled) {
        if (gesture.pressed && vocal.enabled) {
            delay(holdMs)
            if (gesture.pressed) gesture.expand()
        }
    }

    val input = if (!interactive) Modifier else Modifier.pointerInput(gesture, bounds.travel, vocal.enabled) {
        awaitEachGesture {
            val down = awaitFirstDown()
            down.consume()
            val initial = currentVocal
            val initialLevel = gesture.awaitingLevel ?: initial.level
            val travel = bounds.travel
            // Use deltas so changing the capsule's origin during expansion never moves the value.
            var delta = Offset.Zero
            startInteraction()
            gesture.press()
            try {
                while (gesture.pressed) {
                    val event = awaitPointerEvent()
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    if (!gesture.pressed || change.isConsumed) break
                    val movement = change.positionChange()
                    delta += movement
                    if (change.changedToUp()) {
                        change.consume()
                        if (gesture.adjusting) {
                            if (movement.y != 0f) gesture.drag(initialLevel, delta.y, travel)
                            gesture.release()
                        } else if (delta.getDistance() <= viewConfiguration.touchSlop &&
                            (!initial.enabled || change.uptimeMillis - down.uptimeMillis < holdMs)) {
                            toggle()
                        }
                        break
                    }
                    if (!gesture.adjusting && delta.getDistance() > viewConfiguration.touchSlop) {
                        if (!initial.enabled || abs(delta.x) >= abs(delta.y)) break
                        gesture.expand()
                    }
                    change.consume()
                    if (gesture.adjusting && movement.y != 0f) gesture.drag(initialLevel, delta.y, travel)
                }
            } finally {
                if (gesture.pressed) gesture.cancel()
            }
        }
    }

    val glass = backdrop.takeIf { Build.VERSION.SDK_INT >= 33 }
    val capsule = remember { Capsule() }
    val dark = isSystemInDarkTheme()
    val material = remember(glass, capsule, dark, chrome.diffusion, chrome.regular) {
        if (glass == null) Modifier.clip(capsule).background(LiquidTranslationFallbackColor)
        else Modifier.regularGlass(glass, shape = { capsule }, isDark = dark,
            diffusion = chrome.diffusion, clear = !chrome.regular)
    }
    val foreground = if (glass == null || dark) Color.White else Color.Black
    val level = gesture.preview ?: gesture.awaitingLevel ?: vocal.level
    val fillAmount by animateFloatAsState(if (vocal.enabled) 1f else 0f, spring(.9f, 350f), label = "Sing fill")
    val visual = bounds.visual
    val touch = bounds.touch
    with(density) {
        Box(Modifier.absoluteOffset { IntOffset(touch.left, touch.top) }
            .size(touch.width.toDp(), touch.height.toDp())
            .graphicsLayer {
                alpha = opacity().coerceIn(0f, 1f)
                compositingStrategy = CompositingStrategy.ModulateAlpha
            }
            .semantics {
                contentDescription = label
                role = Role.Button
                selected = vocal.enabled
                if (interactive) {
                    onClick(label = toggleLabel) {
                        onStart()
                        onToggle()
                        true
                    }
                    if (vocal.enabled) {
                        progressBarRangeInfo = ProgressBarRangeInfo(level.coerceIn(MIN_LEVEL, 1f), MIN_LEVEL..1f)
                        setProgress { requested ->
                            gesture.cancel()
                            onStart()
                            onSetLevel(requested.coerceIn(MIN_LEVEL, 1f))
                            true
                        }
                    }
                } else disabled()
            }.then(input), contentAlignment = AbsoluteAlignment.TopLeft) {
            Box(Modifier.absoluteOffset {
                IntOffset(visual.left - touch.left, visual.top - touch.top)
            }.size(visual.width.toDp(), visual.height.toDp()).then(material).drawBehind {
                val fill = size.height * level
                drawRect(Color.White.copy(alpha = .30f * fillAmount.coerceIn(0f, 1f)),
                    topLeft = Offset(0f, size.height - fill), size = Size(size.width, fill))
                if (gesture.pressed) drawRect(Color.White.copy(alpha = .09f))
            }) {
                Icon(Glyph.Sing, Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp).size(21.dp), foreground)
            }
        }
    }
}
