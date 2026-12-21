package dev.amenhancer.player.sheet

import android.os.Build
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitVerticalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.verticalDrag
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import com.kyant.shapes.RoundedRectangle
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.regular.regularGlass
import com.kyant.backdrop.regular.transitionGlass
import dev.amenhancer.glass.rememberGlassTextContrast
import dev.amenhancer.player.LocalPlayerForeground
import dev.amenhancer.player.contract.PlayerSheetStatus
import dev.amenhancer.player.playerFallbackMaterialColor
import dev.amenhancer.player.playerMiniForeground
import kotlin.math.roundToInt

internal val PlayerSheetState.materialReferenceSize get() = geometry.miniMaterialBounds.size

internal fun PlayerSheetState.materialMinLayerSize(): IntSize {
    val chrome = geometry
    val collapsible = chrome.collapseHorizontal != 0f || chrome.collapseVertical != 0f || chrome.collapseContent != 0f
    if (!collapsible || status != PlayerSheetStatus.COLLAPSED) return IntSize.Zero
    return IntSize(
        maxOf(chrome.miniMaterialBounds.width, chrome.hostBounds.width).roundToInt(),
        maxOf(chrome.miniMaterialBounds.height, chrome.collapsedMiniBounds.height).roundToInt(),
    )
}

/** Mount at the fixed layer origin. Slots are measured at their settled sizes. */
@Composable
fun PlayerSheetContainer(
    state: PlayerSheetState,
    modifier: Modifier = Modifier,
    onExpandRequest: () -> Unit = state::expand,
    mini: @Composable () -> Unit,
    background: @Composable () -> Unit,
    full: @Composable () -> Unit,
) {
    PlayerSheetContainer(
        state, modifier, onExpandRequest, { true }, mini,
        background = { opacity -> Box(Modifier.fillMaxSize().graphicsLayer { alpha = opacity() }) { background() } },
        full = full,
    )
}

@Composable
internal fun PlayerSheetContainer(
    state: PlayerSheetState,
    modifier: Modifier,
    onExpandRequest: () -> Unit,
    verticalDragEnabled: () -> Boolean,
    mini: @Composable () -> Unit,
    background: @Composable (opacity: () -> Float) -> Unit,
    full: @Composable () -> Unit,
    overlay: (@Composable (Backdrop?) -> Unit)? = null,
    artwork: SheetArtwork? = null,
    portraitBackground: (@Composable () -> Unit)? = null,
    keepPrepared: Boolean = false,
    fullContentCompositing: CompositingStrategy = CompositingStrategy.Auto,
) {
    val status = state.status
    if (status == PlayerSheetStatus.HIDDEN) return
    val chrome = state.geometry
    val host = chrome.hostBounds
    val source = chrome.miniMaterialBounds
    val collapsed = status == PlayerSheetStatus.COLLAPSED
    val expanded = status == PlayerSheetStatus.EXPANDED
    val transitioning = state.transitioning
    val portraitTransition by remember(state) { derivedStateOf { state.portraitTransition } }
    val scope = rememberCoroutineScope()
    val light = remember(state) { PlayerPressLight(scope) }
    val density = LocalDensity.current
    val shape = remember(state, density) { { RoundedRectangle(with(density) { state.shellCornerRadiusPx().toDp() }) } }
    val backdrop = chrome.backdrop
    val sampling by remember(state) { derivedStateOf { state.needsGlass } }
    val backgroundActive by remember(state) { derivedStateOf { playerBackgroundActive(state.morphProgress) } }
    val backgroundOpacity = remember(state) { { if (state.portraitTransition) 1f else playerBackgroundAlpha(state.morphProgress) } }
    val glassAvailable = chrome.glassEnabled && backdrop != null && Build.VERSION.SDK_INT >= 33
    val glass = glassAvailable && (transitioning || sampling)
    val contrast = rememberGlassTextContrast(
        backdrop = backdrop,
        isDark = chrome.isDark,
        enabled = chrome.adaptiveForeground,
        paused = { state.transitioning },
    )
    val nativeDarkFraction = chrome.miniDarkFraction.takeIf { chrome.adaptiveForeground }
    val foreground = playerMiniForeground(
        if (glass) contrast?.foreground else null,
        if (glass && nativeDarkFraction != null) nativeDarkFraction >= .5f else chrome.isDark,
    )
    val darkFraction = nativeDarkFraction?.let { native -> { native } } ?: contrast?.darkFraction
    val fullActive by remember(state) { derivedStateOf { playerFullContentActive(state.morphProgress) } }
    val miniActive by remember(state) { derivedStateOf { playerMiniContentActive(state.morphProgress) } }

    val fixedShell = !collapsed
    val measuringArtwork = artwork != null && transitioning
    Box(modifier.fillMaxSize().clipToBounds()) {
        // Paint the morph in viewport coordinates, outside the clipped content layer.
        if (transitioning && !portraitTransition && glassAvailable) {
            Box(Modifier.fillMaxSize().transitionGlass(
                backdrop = backdrop,
                materialReferenceSize = state.materialReferenceSize,
                diffusion = chrome.diffusion,
                clear = !chrome.regular,
                isDark = chrome.isDark,
                darkFraction = darkFraction,
                backgroundAlpha = backgroundOpacity,
                bounds = { state.frame.bounds },
                cornerRadius = state::shellCornerRadiusPx,
            ))
        } else if (transitioning && !portraitTransition) {
            if (sampling) Box(Modifier.fillMaxSize().fallbackMaterial(state, chrome.isDark) { state.frame.bounds.pixelBounds() })
        } else {
            val miniShape = { RoundedRectangle(with(density) { (state.miniMaterial.height / 2f).toDp() }) }
            val material = if (glass) {
                Modifier.regularGlass(
                    backdrop = backdrop,
                    shape = if (portraitTransition) miniShape else shape,
                    isDark = chrome.isDark,
                    diffusion = chrome.diffusion,
                    clear = !chrome.regular,
                    darkFraction = darkFraction,
                    exteriorShadow = true,
                    minLayerSize = state.materialMinLayerSize(),
                    clipContent = false,
                    onSampleMaterial = contrast?.sampleMaterial,
                    materialEnabled = { state.needsGlass },
                )
            } else if (sampling) Modifier.fallbackMaterial(state, chrome.isDark, miniBar = portraitTransition) else Modifier
            Box(Modifier.inBounds { if (portraitTransition) state.miniMaterial else state.frame.bounds }
                .then(if (portraitTransition) Modifier.graphicsLayer {
                    translationY = state.portraitBarTranslationY
                    alpha = 1f - playerPortraitReveal(state.morphProgress)
                } else Modifier).then(material))
        }

        // Prevent Compose's automatic minimum target expansion outside the shell.
        val config = LocalViewConfiguration.current
        val exact = remember(config) {
            object : ViewConfiguration by config {
                override val minimumTouchTargetSize = DpSize.Zero
            }
        }
        CompositionLocalProvider(LocalViewConfiguration provides exact) {
            val miniClickInteraction = remember { MutableInteractionSource() }
            // Keep the gesture surface fixed to the host while the visual shell moves, so drag
            // positions and velocity sampling stay in one coordinate space.
            Box(Modifier.inBounds { host }
                .clipToBounds()
                .playerInputFilter(state) { host.topLeft }
                .sheetGestures(
                    state, light,
                    { host.topLeft - source.topLeft },
                    { host.topLeft },
                    verticalDragEnabled,
                )) {
                val shellOffset = { if (fixedShell) state.shellDrawBounds(host).topLeft else Offset.Zero }
                val miniContent: @Composable (Modifier) -> Unit = { placement ->
                    val recording = chrome.miniRecording.takeIf { measuringArtwork }
                    if (recording != null) {
                        Box(placement.nativeMini(recording))
                    } else {
                        CompositionLocalProvider(LocalPlayerForeground provides foreground) {
                            Box(placement.then(captureMini(transitioning, artwork))
                                .then(artwork?.mini?.slotModifier() ?: Modifier)) { mini() }
                        }
                    }
                }
                if (portraitTransition) {
                    // Keep the Mini at its measured size outside the moving page clip.
                    miniContent(Modifier.inBounds { state.miniContent.translate(-host.topLeft) }.graphicsLayer {
                        translationY = state.portraitBarTranslationY
                        alpha = 1f - playerPortraitReveal(state.morphProgress)
                        compositingStrategy = CompositingStrategy.Offscreen
                    })
                }
                Box(Modifier.inBounds { state.shellLayoutBounds(host, fixedShell) }
                    .graphicsLayer {
                        this.shape = if (fixedShell && transitioning) {
                            PlayerShellOutline(state.shellDrawBounds(host), state.shellCornerRadiusPx())
                        } else shape()
                        clip = true
                    }
                    .drawBehind { light.draw(this, source, { state.morphProgress }, shellOffset) }
                    .then(if (collapsed) Modifier.clickable(
                        interactionSource = miniClickInteraction,
                        indication = null,
                        onClick = onExpandRequest,
                    ) else Modifier)) {
                    if (!portraitTransition && !expanded && (measuringArtwork || miniActive)) {
                        val placement = Modifier.inBounds { state.miniLayoutBounds(fixedShell) }.graphicsLayer {
                            alpha = playerMiniContentAlpha(state.morphProgress)
                            // Keep the recorded native commands rasterized at the Mini's fixed size during the fade.
                            if (measuringArtwork && chrome.miniRecording != null) compositingStrategy = CompositingStrategy.Offscreen
                            if (fixedShell) {
                                val target = state.miniDrawBounds().pixelBounds()
                                val origin = shellOffset() + target.topLeft
                                transformOrigin = TransformOrigin(0f, 0f)
                                translationX = origin.x
                                translationY = origin.y
                                scaleX = target.width / size.width
                                scaleY = target.height / size.height
                            }
                        }
                        miniContent(placement)
                    }
                    if (keepPrepared || measuringArtwork || backgroundActive || fullActive) {
                        val pageTransform = Modifier.graphicsLayer {
                            val scale = playerFullContentRect(state.pageBounds, host).width / host.width
                            val origin = shellOffset()
                            transformOrigin = TransformOrigin(0f, 0f)
                            translationX = origin.x
                            translationY = origin.y
                            scaleX = scale
                            scaleY = scale
                        }
                        // Measure the real page at rest. An unplaced subtree cannot draw or receive input.
                        Box(Modifier.inBounds(place = !collapsed) { Rect(Offset.Zero, host.size) }
                            .then(if (portraitBackground == null) pageTransform else Modifier)) {
                            val recordOverlayBackdrop = overlay != null && chrome.glassEnabled && Build.VERSION.SDK_INT >= 33
                            val overlayBackdrop = if (recordOverlayBackdrop) rememberLayerBackdrop() else null
                            Box(if (overlayBackdrop != null) Modifier.fillMaxSize().layerBackdrop(overlayBackdrop) else Modifier.fillMaxSize()) {
                                if (portraitBackground != null) {
                                    Box(Modifier.fillMaxSize().graphicsLayer {
                                        translationY = if (state.portraitTransition) state.motionOffset.y else 0f
                                    }.clearAndSetSemantics { }) {
                                        if (keepPrepared || backgroundActive) background(backgroundOpacity)
                                        portraitBackground()
                                    }
                                } else if (keepPrepared || backgroundActive) background(backgroundOpacity)
                                if (keepPrepared || measuringArtwork || fullActive) {
                                    Box(Modifier.fillMaxSize().then(if (portraitBackground != null) pageTransform else Modifier).graphicsLayer {
                                        alpha = playerContentAlpha(state.morphProgress)
                                        compositingStrategy = fullContentCompositing
                                    }.then(artwork?.full?.slotModifier() ?: Modifier)) {
                                        CompositionLocalProvider(LocalViewConfiguration provides config) { full() }
                                    }
                                }
                            }
                            if (overlay != null && fullActive) {
                                CompositionLocalProvider(LocalViewConfiguration provides config) {
                                    if (portraitBackground != null) Box(Modifier.fillMaxSize().then(pageTransform)) {
                                        overlay(overlayBackdrop)
                                    } else overlay(overlayBackdrop)
                                }
                            }
                        }
                    }
                }
            }
        }
        if (measuringArtwork) PlayerSheetArtworkOverlay(artwork)
    }
}

private fun Modifier.fallbackMaterial(
    state: PlayerSheetState, isDark: Boolean, miniBar: Boolean = false, bounds: (() -> Rect)? = null,
): Modifier = drawBehind {
    val rect = bounds?.invoke() ?: Rect(Offset.Zero, size)
    val radius = if (miniBar) rect.size.minDimension / 2f else minOf(state.shellCornerRadiusPx(), rect.size.minDimension / 2f)
    drawRoundRect(playerFallbackMaterialColor(isDark), rect.topLeft, rect.size, CornerRadius(radius))
}

internal fun PlayerSheetState.shellLayoutBounds(host: Rect, fixed: Boolean) =
    if (fixed) Rect(Offset.Zero, host.size) else frame.bounds.translate(-host.topLeft)

internal fun PlayerSheetState.shellDrawBounds(host: Rect) = pageBounds.translate(-host.topLeft).pixelBounds()

internal fun PlayerSheetState.miniLayoutBounds(fixed: Boolean) =
    if (fixed) Rect(Offset.Zero, geometry.miniContentBounds.size) else miniDrawBounds()

internal fun PlayerSheetState.miniDrawBounds(): Rect {
    val content = miniContent
    return Rect(content.topLeft - miniMaterial.topLeft, content.size)
}

private fun Rect.pixelBounds() = Rect(
    Offset(left.roundToInt().toFloat(), top.roundToInt().toFloat()),
    Size(width.roundToInt().toFloat(), height.roundToInt().toFloat()),
)

internal data class PlayerShellOutline(val bounds: Rect, val radius: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline =
        Outline.Rounded(RoundRect(bounds, CornerRadius(radius.coerceIn(0f, bounds.size.minDimension / 2f))))
}

/** Place in absolute pixels without converting back through dp or mirroring for RTL. */
private fun Modifier.inBounds(place: Boolean = true, rect: () -> Rect) = layout { measurable, constraints ->
    val bounds = rect()
    val child = measurable.measure(
        Constraints.fixed(bounds.width.roundToInt().coerceAtLeast(0), bounds.height.roundToInt().coerceAtLeast(0)),
    )
    layout(constraints.maxWidth, constraints.maxHeight) {
        if (place) child.place(bounds.left.roundToInt(), bounds.top.roundToInt())
    }
}

@Composable
private fun Modifier.playerInputFilter(state: PlayerSheetState, touchTopLeft: () -> Offset): Modifier {
    val currentTouchTopLeft by rememberUpdatedState(touchTopLeft)
    return pointerInput(state) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.type != PointerEventType.Press) continue
                val origin = currentTouchTopLeft()
                event.changes.forEach { change ->
                    if (!state.containsPoint(origin + change.position)) change.consume()
                }
            }
        }
    }
}

@Composable
private fun Modifier.sheetGestures(
    state: PlayerSheetState,
    light: PlayerPressLight,
    origin: () -> Offset,
    touchTopLeft: () -> Offset,
    verticalDragEnabled: () -> Boolean,
): Modifier {
    val canDrag by rememberUpdatedState(verticalDragEnabled)
    val localOrigin by rememberUpdatedState(origin)
    val currentTouchTopLeft by rememberUpdatedState(touchTopLeft)
    return pointerInput(state) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            if (!canDrag()) return@awaitEachGesture
            if (!state.containsPoint(currentTouchTopLeft() + down.position)) return@awaitEachGesture
            if (state.status == PlayerSheetStatus.COLLAPSED) light.capture(down.position + localOrigin())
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
                    light.move(change.position + localOrigin())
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
