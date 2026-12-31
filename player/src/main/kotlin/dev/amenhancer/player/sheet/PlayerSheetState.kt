package dev.amenhancer.player.sheet

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import dev.amenhancer.player.contract.PlayerMotionBridge
import dev.amenhancer.player.contract.PlayerSheetStatus
import dev.amenhancer.player.contract.StandalonePlayerChromeGeometry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private val StandalonePlayerChromeGeometry.travel get() = collapsedSheetTop - expandedSheetTop

internal fun StandalonePlayerChromeGeometry.isUsable() =
    travel.isFinite() && travel > 0f && hostBounds.isUsable() && collapsedMiniBounds.isUsable() &&
        miniMaterialBounds.isUsable() && miniContentBounds.isUsable() && miniTouchBounds.isUsable() &&
        hostBounds.intersect(collapsedMiniBounds) == collapsedMiniBounds &&
        hostBounds.intersect(miniContentBounds) == miniContentBounds &&
        hostBounds.intersect(miniMaterialBounds) == miniMaterialBounds &&
        hostBounds.intersect(miniTouchBounds) == miniTouchBounds

/** Supply a UI scope with a frame clock whose lifetime matches the fixed player layer. */
class PlayerSheetState(
    private val scope: CoroutineScope,
    initialGeometry: StandalonePlayerChromeGeometry,
    initiallyExpanded: Boolean = false,
    private val onFrame: (Float, PlayerSheetStatus) -> Unit = { _, _ -> },
    private val onTargetChanged: (Boolean) -> Unit = {},
) : PlayerMotionBridge {
    var geometry by mutableStateOf(initialGeometry)
        private set
    private val geometryUsable by derivedStateOf { geometry.isUsable() }
    override var p by mutableFloatStateOf(if (initiallyExpanded) 1f else 0f)
        private set
    override val sheetTopPx get() = geometry.collapsedSheetTop - p * geometry.travel

    private var motion: Job? = null
    private var pressMotion: Job? = null
    private var pressedMini by mutableStateOf<StandalonePlayerChromeGeometry?>(null)
    private var press by mutableFloatStateOf(0f)
    private var release by mutableStateOf<PlayerSheetRelease?>(null)
    private var settling by mutableStateOf(false)
    private var dragging by mutableStateOf(false)
    private var targetOpen = initiallyExpanded
    internal var closing by mutableStateOf(false)
        private set
    private var lastDeltaY = 0f
    private var predictiveStart: Float? = null
    private var rigidStart by mutableStateOf<PlayerSheetMotionFrame?>(null)
    private var startP = p

    private val isTransitioning get() = dragging || settling
    internal val transitioning get() = isTransitioning || release?.isRunning == true
    override val status: PlayerSheetStatus
        get() = when {
            !geometryUsable -> PlayerSheetStatus.HIDDEN
            dragging -> PlayerSheetStatus.DRAGGING
            transitioning -> PlayerSheetStatus.SETTLING
            p == 1f -> PlayerSheetStatus.EXPANDED
            geometry.miniVisible -> PlayerSheetStatus.COLLAPSED
            else -> PlayerSheetStatus.HIDDEN
        }

    // Only the visual origin relaxes. The optical reference and return target stay fixed.
    internal val miniMaterial get() = pressedMini?.let {
        playerContainerRect(geometry.miniMaterialBounds, it.miniMaterialBounds, press)
    } ?: geometry.miniMaterialBounds
    internal val miniContent get() = pressedMini?.let {
        playerContainerRect(geometry.miniContentBounds, it.miniContentBounds, press)
    } ?: geometry.miniContentBounds
    internal val miniArtwork get() = geometry.nativeArtwork?.let { rest ->
        pressedMini?.nativeArtwork?.let {
            rest.copy(bounds = playerContainerRect(rest.bounds, it.bounds, press), radius = mix(rest.radius, it.radius, press))
        } ?: rest
    }

    fun releaseMiniPress(start: StandalonePlayerChromeGeometry) {
        if (start.miniMaterialBounds == geometry.miniMaterialBounds && start.miniContentBounds == geometry.miniContentBounds) return
        pressMotion?.cancel()
        pressedMini = start
        press = 1f
        pressMotion = scope.launch {
            animate(1f, 0f, animationSpec = tween(180)) { value, _ -> press = value }
            pressedMini = null
        }
    }

    internal val frame by derivedStateOf(structuralEqualityPolicy()) { motionFrame() }

    // The native lens samples before the press transform. A moving navigation slot is real motion.
    internal val unpressedGlassBounds: Rect?
        get() {
            val start = pressedMini ?: return null
            if (rigidStart != null || release != null || start.collapseHorizontal != geometry.collapseHorizontal ||
                start.collapseVertical != geometry.collapseVertical) return null
            return playerContainerRect(geometry.miniMaterialBounds, geometry.hostBounds, p)
        }

    private fun motionFrame(): PlayerSheetMotionFrame {
        release?.frame?.let { return it }
        val start = rigidStart
        if (start != null) {
            if (startP == 1f && start.bounds == geometry.hostBounds) {
                return playerClosingDragFrame(geometry.hostBounds, p, geometry.travel)
            }
            return start.copy(bounds = start.bounds.translate(Offset(0f, (startP - p) * geometry.travel)))
        }
        return PlayerSheetMotionFrame(playerContainerRect(miniMaterial, geometry.hostBounds, p), p)
    }

    val morphProgress get() = frame.morphProgress
    val needsGlass get() = playerBackgroundAlpha(morphProgress) < 1f
    // A closing spring can start with an opaque shell and the position already at zero.
    val needsGlassCapture get() = (settling && !targetOpen) || needsGlass

    override fun updateGeometry(geometry: StandalonePlayerChromeGeometry) {
        val previous = this.geometry
        // A phone bar can finish its own collapse spring after the Mini has taken off.
        val movingMini = if (isTransitioning && previous.hostBounds == geometry.hostBounds &&
            (previous.collapseHorizontal != geometry.collapseHorizontal || previous.collapseVertical != geometry.collapseVertical)) {
            previous.copy(miniMaterialBounds = miniMaterial, miniContentBounds = miniContent, nativeArtwork = miniArtwork)
        } else null
        this.geometry = geometry
        if (!geometry.isUsable() || !geometry.miniVisible) {
            reset(targetOpen && geometry.miniVisible)
            return
        }
        if (movingMini != null) releaseMiniPress(movingMini)
        if (release != null && (previous.hostBounds != geometry.hostBounds ||
                previous.miniMaterialBounds != geometry.miniMaterialBounds)) {
            settle(targetOpen, retarget = true)
        } else if (previous.hostBounds != geometry.hostBounds && startP == 1f) {
            // A rigid drag from the expanded page follows its new viewport after rotation.
            val start = rigidStart
            if (start?.bounds == previous.hostBounds) rigidStart = start.copy(bounds = geometry.hostBounds)
        }
    }

    /** Adopt an endpoint without starting a spring. */
    fun reset(expanded: Boolean) {
        pressMotion?.cancel()
        pressedMini = null
        motion?.cancel()
        motion = null
        dragging = false
        settling = false
        release = null
        rigidStart = null
        predictiveStart = null
        closing = false
        targetOpen = expanded
        p = if (expanded) 1f else 0f
    }

    override fun expand() = settle(true)
    override fun collapse() = settle(false)
    override fun interruptForBack() = collapse()

    fun beginDrag() {
        if (status == PlayerSheetStatus.HIDDEN || dragging) return
        if (!transitioning) closing = p == 1f
        startP = p
        rigidStart = if (release != null || status == PlayerSheetStatus.EXPANDED) frame else null
        motion?.cancel()
        release = null
        settling = false
        dragging = true
        lastDeltaY = 0f
        onFrame(p, status)
    }

    fun dragBy(deltaY: Float) {
        if (!dragging || predictiveStart != null) return
        if (deltaY != 0f) lastDeltaY = deltaY
        p = (p - deltaY / geometry.travel).coerceIn(0f, 1f)
        onFrame(p, status)
    }

    fun endDrag(velocityY: Float, cancelled: Boolean = false) {
        if (!dragging || predictiveStart != null) return
        val opens = if (cancelled) targetOpen else playerDragOpens(velocityY, lastDeltaY, targetOpen)
        if (opens && targetOpen && p == 1f && frame.bounds == geometry.hostBounds) {
            reset(expanded = true)
            onFrame(p, status)
            return
        }
        settle(opens, if (cancelled) 0f else velocityY)
    }

    override fun startPredictiveBack() {
        if (status != PlayerSheetStatus.EXPANDED && status != PlayerSheetStatus.SETTLING) return
        beginDrag()
        predictiveStart = p
    }

    override fun updatePredictiveBack(progress: Float) {
        val start = predictiveStart ?: return
        if (!progress.isFinite()) return
        p = start * (1f - progress.coerceIn(0f, 1f))
        onFrame(p, status)
    }

    override fun cancelPredictiveBack() {
        if (predictiveStart != null) settle(targetOpen)
    }

    override fun commitPredictiveBack() {
        if (predictiveStart != null) collapse()
    }

    private fun settle(open: Boolean, velocityY: Float = 0f, retarget: Boolean = false) {
        if (!geometry.isUsable() || (!dragging && targetOpen == open && !retarget)) return
        if (!transitioning) closing = p == 1f
        val start = if (rigidStart != null || release != null) frame else null
        val target = if (open) geometry.hostBounds else geometry.miniMaterialBounds
        val end = if (open) 1f else 0f
        val travel = geometry.travel
        motion?.cancel()
        val changed = targetOpen != open
        targetOpen = open
        if (changed) onTargetChanged(open)
        predictiveStart = null
        rigidStart = null
        dragging = false
        settling = true
        val visual = start?.let { PlayerSheetRelease(it, target, returning = open) }
        release = visual
        onFrame(p, status)
        motion = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            // The visual top follows screen Y. The host's expansion axis points up.
            val shell = if (visual != null) launch(start = CoroutineStart.UNDISPATCHED) {
                var needsMaterial = needsGlass
                visual.settle(velocityY) {
                    val next = needsGlass
                    if (next != needsMaterial) {
                        needsMaterial = next
                        onFrame(p, status)
                    }
                }
            } else null
            animate(
                initialValue = p, targetValue = end,
                initialVelocity = playerFlingVelocity(velocityY, travel),
                animationSpec = spring(
                    stiffness = PlayerSheetStiffness,
                    visibilityThreshold = PlayerSheetPositionVisibilityThresholdPx / travel,
                ),
            ) { value, _ ->
                p = value.coerceIn(0f, 1f)
                onFrame(p, status)
            }
            p = end
            shell?.join()
            if (!open) pressMotion?.join()
            release = null
            settling = false
            onFrame(p, status)
        }
    }
}

internal fun playerFlingVelocity(velocityY: Float, travel: Float) = -velocityY / travel
