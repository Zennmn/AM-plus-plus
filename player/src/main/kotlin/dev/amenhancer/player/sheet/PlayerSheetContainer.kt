package dev.amenhancer.player.sheet

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitVerticalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.verticalDrag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import dev.amenhancer.player.contract.PlayerSheetStatus
import kotlin.math.roundToInt

/** Mount at the fixed layer origin. Slots are measured at their settled sizes. */
@Composable
fun PlayerSheetContainer(
    state: PlayerSheetState,
    modifier: Modifier = Modifier,
    materialColor: Color = Color(0xFF242426),
    screenCornerRadiusPx: Float = 0f,
    onExpandRequest: () -> Unit = state::expand,
    mini: @Composable () -> Unit,
    background: @Composable () -> Unit,
    full: @Composable () -> Unit,
) {
    PlayerSheetContainer(state, modifier, materialColor, screenCornerRadiusPx, onExpandRequest,
        { true }, mini, background, full, overlay = null)
}

@Composable
internal fun PlayerSheetContainer(
    state: PlayerSheetState,
    modifier: Modifier,
    materialColor: Color,
    screenCornerRadiusPx: Float,
    onExpandRequest: () -> Unit,
    verticalDragEnabled: () -> Boolean,
    mini: @Composable () -> Unit,
    background: @Composable () -> Unit,
    full: @Composable () -> Unit,
    overlay: (@Composable (Backdrop?) -> Unit)? = null,
) {
    val status = state.status
    if (status == PlayerSheetStatus.HIDDEN) return
    val chrome = state.geometry
    val host = chrome.hostBounds
    val source = chrome.miniMaterialBounds
    val collapsed = status == PlayerSheetStatus.COLLAPSED
    val expanded = status == PlayerSheetStatus.EXPANDED
    val touch = if (collapsed) chrome.miniTouchBounds.intersect(host) else host
    val scope = rememberCoroutineScope()
    val light = remember(state) { PlayerPressLight(scope) }
    val shape = {
        val radius = if (state.closing && state.transitioning) {
            playerClosingCornerRadius(source.height / 2f, screenCornerRadiusPx, state.morphProgress)
        } else playerContainerCornerRadius(source.height / 2f, screenCornerRadiusPx, state.morphProgress)
        RoundedCornerShape(radius)
    }
    val backdrop = chrome.backdrop
    val material = if (chrome.glassEnabled && backdrop != null && !expanded) {
        Modifier.drawBackdrop(
            backdrop = backdrop,
            shape = shape,
            effects = {
                blur(12.dp.toPx())
                lens(8.dp.toPx(), 16.dp.toPx())
            },
            shadow = null,
            onDrawSurface = { drawRect(materialColor.copy(alpha = 0.34f)) },
        )
    } else Modifier.background(materialColor)

    Box(modifier.fillMaxSize().clipToBounds()) {
        // No pointer modifier on the full-size root or the visual material.
        Box(Modifier.inBounds { state.frame.bounds }
            .graphicsLayer { this.shape = shape(); clip = true }
            .then(material)
            .drawWithContent {
                drawContent()
                light.draw(this, source, state.morphProgress)
            })

        // Prevent Compose's automatic minimum target expansion outside the mini.
        val config = LocalViewConfiguration.current
        val exact = remember(config) {
            object : ViewConfiguration by config {
                override val minimumTouchTargetSize = DpSize.Zero
            }
        }
        CompositionLocalProvider(LocalViewConfiguration provides exact) {
            val miniClickInteraction = remember { MutableInteractionSource() }
            Box(Modifier.inBounds { touch }.clipToBounds()
                .sheetGestures(state, light, touch.topLeft - source.topLeft, verticalDragEnabled)
                .clickable(
                    interactionSource = miniClickInteraction,
                    indication = null,
                    enabled = collapsed,
                    onClick = onExpandRequest,
                )) {
                Box(Modifier.inBounds { state.frame.bounds.translate(-touch.topLeft) }
                    .graphicsLayer { this.shape = shape(); clip = true }) {
                    if (!collapsed) {
                        Box(Modifier.inBounds { Rect(Offset.Zero, host.size) }
                            .graphicsLayer {
                                val scale = playerFullContentRect(state.frame.bounds, host).width / host.width
                                transformOrigin = TransformOrigin(0f, 0f)
                                scaleX = scale
                                scaleY = scale
                            }) {
                            val recordOverlayBackdrop = overlay != null && chrome.glassEnabled && Build.VERSION.SDK_INT >= 33
                            val overlayBackdrop = if (recordOverlayBackdrop) rememberLayerBackdrop() else null
                            Box(if (overlayBackdrop != null) Modifier.fillMaxSize().layerBackdrop(overlayBackdrop) else Modifier.fillMaxSize()) {
                                Box(Modifier.fillMaxSize().graphicsLayer {
                                    alpha = playerBackgroundAlpha(state.morphProgress)
                                }) { background() }
                                Box(Modifier.fillMaxSize().graphicsLayer {
                                    alpha = playerContentAlpha(state.morphProgress)
                                }) {
                                    CompositionLocalProvider(LocalViewConfiguration provides config) { full() }
                                }
                            }
                            if (overlay != null) {
                                CompositionLocalProvider(LocalViewConfiguration provides config) {
                                    overlay(overlayBackdrop)
                                }
                            }
                        }
                    }
                    if (!expanded) {
                        val content = chrome.miniContentBounds
                        Box(Modifier.inBounds {
                            Rect(playerMiniContentOrigin(content, source, Rect(Offset.Zero, source.size)), content.size)
                        }.graphicsLayer { alpha = playerMiniContentAlpha(state.morphProgress) }
                            .then(captureMini(state.transitioning))) { mini() }
                    }
                }
            }
        }
    }
}

/** Place in absolute pixels without converting back through dp or mirroring for RTL. */
private fun Modifier.inBounds(rect: () -> Rect) = layout { measurable, constraints ->
    val bounds = rect()
    val child = measurable.measure(
        Constraints.fixed(bounds.width.roundToInt().coerceAtLeast(0), bounds.height.roundToInt().coerceAtLeast(0)),
    )
    layout(constraints.maxWidth, constraints.maxHeight) {
        child.place(bounds.left.roundToInt(), bounds.top.roundToInt())
    }
}

@Composable
private fun Modifier.sheetGestures(
    state: PlayerSheetState, light: PlayerPressLight, origin: Offset, verticalDragEnabled: () -> Boolean,
): Modifier {
    val canDrag by rememberUpdatedState(verticalDragEnabled)
    val localOrigin by rememberUpdatedState(origin)
    return pointerInput(state) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            if (!canDrag()) return@awaitEachGesture
            if (state.status == PlayerSheetStatus.COLLAPSED) light.capture(down.position + localOrigin)
            val tracker = VelocityTracker()
            tracker.addPointerInputChange(down)
            var active = false
            try {
                val start = awaitVerticalTouchSlopOrCancellation(down.id) { change, over ->
                    if (!canDrag()) return@awaitVerticalTouchSlopOrCancellation
                    change.consume()
                    state.beginDrag()
                    active = true
                    state.dragBy(over)
                } ?: return@awaitEachGesture
                tracker.addPointerInputChange(start)
                val released = verticalDrag(start.id) { change ->
                    tracker.addPointerInputChange(change)
                    light.move(change.position + localOrigin)
                    state.dragBy(change.positionChange().y)
                    change.consume()
                }
                if (released) {
                    tracker.addPointerInputChange(currentEvent.changes.first())
                    state.endDrag(tracker.calculateVelocity().y)
                    active = false
                }
            } finally {
                if (active) state.endDrag(0f, cancelled = true)
                light.release()
            }
        }
    }
}
