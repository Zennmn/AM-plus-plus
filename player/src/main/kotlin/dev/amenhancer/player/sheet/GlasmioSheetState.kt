// Adapted from Glasmio (7117f623), Apache-2.0. See THIRD_PARTY_NOTICES.md.
package dev.amenhancer.player.sheet

import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.animateTo
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.MotionDurationScale
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlin.math.abs

/** A modal presentation's semantic detents, independent of its window and content. */
internal enum class GlasmioSheetValue { Hidden, Medium, Large }

/** Window-relative top offsets in physical pixels, increasing towards the bottom edge. */
@Immutable
internal data class GlasmioSheetAnchors(
    val hidden: Float,
    val large: Float,
    val medium: Float? = null,
) {
    init {
        require(hidden.isFinite() && large.isFinite() && hidden > large) {
            "The hidden offset must be finite and below the large detent."
        }
        require(medium == null || medium.isFinite() && medium > large && medium < hidden) {
            "The medium detent must be strictly between large and hidden."
        }
    }

    internal fun offsetOf(value: GlasmioSheetValue): Float = when (value) {
        GlasmioSheetValue.Hidden -> hidden
        GlasmioSheetValue.Medium -> medium ?: large
        GlasmioSheetValue.Large -> large
    }

    internal fun values(includeHidden: Boolean): List<GlasmioSheetValue> = buildList {
        add(GlasmioSheetValue.Large)
        if (medium != null) add(GlasmioSheetValue.Medium)
        if (includeHidden) add(GlasmioSheetValue.Hidden)
    }
}

/**
 * State for an iOS modal sheet. The presenter resolves geometry; this state owns only detent
 * selection, interruption, drag resistance and the spring that follows a release.
 *
 * [currentValue] changes after settling. In particular, a closing sheet stays visible until its
 * spring reaches [GlasmioSheetValue.Hidden], allowing its host to retain the overlay and backdrop.
 */
@Stable
internal class GlasmioSheetState {
    private var settledDetent by mutableStateOf(GlasmioSheetValue.Hidden)
    private var requestedDetent by mutableStateOf(GlasmioSheetValue.Hidden)
    private var controllerDetent by mutableStateOf<GlasmioSheetValue?>(null)

    val currentValue: GlasmioSheetValue get() = availableDetent(settledDetent)
    val targetValue: GlasmioSheetValue get() = availableDetent(requestedDetent)
    var offset by mutableFloatStateOf(0f)
        private set
    var velocity by mutableFloatStateOf(0f)
        private set
    var isDragging by mutableStateOf(false)
        private set
    var isAnimationRunning by mutableStateOf(false)
        private set
    /**
     * A presentation controller translates the chosen platter without traversing other detents.
     * A finished dismissal retains this value until the presenter removes its overlay.
     */
    val presentationDetent: GlasmioSheetValue? get() = controllerDetent?.let(::availableDetent)

    private var anchors by mutableStateOf<GlasmioSheetAnchors?>(null)
    private var density = 1f
    private var safeAreaTop = 0f
    private var anchorsRevision = 0
    private var generation = 0
    private var animationJob: Job? = null
    private var rawOffset = 0f
    private var dragOrigin = GlasmioSheetValue.Large
    private var controllerDimmingActive by mutableStateOf(false)
    private var controllerDimming by mutableFloatStateOf(0f)
    private var controllerDimmingVelocity = 0f

    val hasAnchors: Boolean get() = anchors != null
    val hasMediumDetent: Boolean get() = anchors?.medium != null
    val isVisible: Boolean get() = anchors?.let {
        targetValue != GlasmioSheetValue.Hidden || currentValue != GlasmioSheetValue.Hidden ||
            offset < it.hidden
    } ?: false
    /** Controller dimming has its own spring; interactive dimming is full at the medium detent. */
    val presentationProgress: Float get() = if (controllerDimmingActive) {
        controllerDimming.coerceIn(0f, 1f)
    } else interactivePresentationProgress

    private val interactivePresentationProgress: Float get() = anchors?.let {
        ((it.hidden - offset) / (it.hidden - (it.medium ?: it.large))).coerceIn(0f, 1f)
    } ?: 0f

    /**
     * Relocate settled detents and preserve the presentation position and velocity of active motion.
     * [safeAreaTop] and [density] convert UIKit's geometry-dependent rubber-band extents and speeds.
     */
    fun updateAnchors(anchors: GlasmioSheetAnchors, density: Float = 1f, safeAreaTop: Float = 0f) {
        require(density.isFinite() && density > 0f) { "Density must be finite and positive." }
        require(safeAreaTop.isFinite()) { "The top safe area must be finite." }
        val previous = this.anchors
        this.density = density
        this.safeAreaTop = safeAreaTop
        if (previous == anchors) return
        this.anchors = anchors
        anchorsRevision++
        // Preserve the current position during a drag or animation. Motion reads the new anchors.
        if (previous == null) offset = anchors.hidden
        else if (!isDragging && !isAnimationRunning) offset = anchors.offsetOf(settledDetent)
        rawOffset = if (isDragging) unconstrainedOffset(anchors) else offset
    }

    suspend fun show() {
        if (!hasAnchors) snapshotFlow { anchors }.filterNotNull().first()
        val resting = if (hasMediumDetent) GlasmioSheetValue.Medium else GlasmioSheetValue.Large
        animateConfirmed(resting, velocity, presentationMotion = true, restingDetent = resting)
    }

    suspend fun hide() {
        if (!hasAnchors) return
        animateConfirmed(GlasmioSheetValue.Hidden, velocity, presentationMotion = true,
            restingDetent = visibleRestingDetent())
    }

    suspend fun expand() = animateConfirmed(GlasmioSheetValue.Large, velocity)
    suspend fun partialExpand() = animateConfirmed(GlasmioSheetValue.Medium, velocity)

    fun beginDrag() {
        val geometry = anchors ?: return
        if (!isVisible || isDragging) return
        dragOrigin = controllerDetent ?: if (requestedDetent == GlasmioSheetValue.Hidden) {
            IosSheetMotion.closestValue(offset, 0f, geometry, false, density)
        } else requestedDetent
        generation++
        animationJob?.cancel()
        animationJob = null
        isAnimationRunning = false
        isDragging = true
        controllerDetent = null
        controllerDimmingActive = false
        controllerDimmingVelocity = 0f
        rawOffset = unconstrainedOffset(geometry)
        velocity = 0f
    }

    /**
     * Apply a downward-positive finger delta. Scroll arbitration can disable [allowOverdrag] so
     * remaining upward movement passes directly into the child when the large detent is reached.
     */
    fun dragBy(deltaPx: Float, allowOverdrag: Boolean = true): Float {
        if (!deltaPx.isFinite() || deltaPx == 0f) return 0f
        if (!isDragging) beginDrag()
        if (!isDragging) return 0f
        val geometry = anchors ?: return 0f
        val previousOffset = offset
        val lower = geometry.hidden
        rawOffset += deltaPx
        offset = if (!allowOverdrag) {
            rawOffset = rawOffset.coerceIn(geometry.large, lower)
            rawOffset
        } else when {
            rawOffset < geometry.large -> geometry.large + IosSheetMotion.rubberBand(
                rawOffset - geometry.large,
                IosSheetMotion.upperRubberBandExtent(geometry, safeAreaTop, density),
            )
            rawOffset > lower -> lower + IosSheetMotion.rubberBand(
                rawOffset - lower, IosSheetMotion.lowerRubberBandExtent(geometry, density),
            )
            else -> rawOffset
        }
        return offset - previousOffset
    }

    suspend fun endDrag(velocityPxPerSecond: Float) {
        if (!isDragging) return
        val geometry = anchors ?: return
        val releaseVelocity = velocityPxPerSecond.takeIf { it.isFinite() } ?: 0f
        val destination = IosSheetMotion.closestValue(rawOffset, releaseVelocity, geometry, true, density)
        val lower = geometry.hidden
        val constrainedVelocity = IosSheetMotion.constrainedReleaseVelocity(
            releaseVelocity, rawOffset, geometry.large, lower,
            IosSheetMotion.upperRubberBandExtent(geometry, safeAreaTop, density),
            IosSheetMotion.lowerRubberBandExtent(geometry, density), density,
        )
        animateConfirmed(
            destination, constrainedVelocity,
            highSpeed = abs(releaseVelocity) >= IosSheetMotion.HighSpeedThreshold * density,
            releaseNudge = true,
        )
    }

    suspend fun cancelDrag() {
        if (!isDragging) return
        animateConfirmed(dragOrigin, 0f)
    }

    private fun availableDetent(value: GlasmioSheetValue): GlasmioSheetValue =
        if (value == GlasmioSheetValue.Medium && anchors?.medium == null) GlasmioSheetValue.Large else value

    private fun visibleRestingDetent(): GlasmioSheetValue = controllerDetent
        ?: requestedDetent.takeIf { it != GlasmioSheetValue.Hidden }
        ?: settledDetent.takeIf { it != GlasmioSheetValue.Hidden }
        ?: if (hasMediumDetent) GlasmioSheetValue.Medium else GlasmioSheetValue.Large

    private fun presentationVelocity(): Float {
        if (controllerDimmingActive) return controllerDimmingVelocity
        val geometry = anchors ?: return 0f
        val firstDetent = geometry.medium ?: geometry.large
        return if (offset > firstDetent && offset < geometry.hidden) {
            -velocity / (geometry.hidden - firstDetent)
        } else 0f
    }

    private fun unconstrainedOffset(geometry: GlasmioSheetAnchors): Float {
        val lower = geometry.hidden
        return when {
            offset < geometry.large -> geometry.large + IosSheetMotion.unconstrainedExcess(
                offset - geometry.large,
                IosSheetMotion.upperRubberBandExtent(geometry, safeAreaTop, density),
            )
            offset > lower -> lower + IosSheetMotion.unconstrainedExcess(
                offset - lower, IosSheetMotion.lowerRubberBandExtent(geometry, density),
            )
            else -> offset
        }
    }

    private suspend fun animateConfirmed(
        value: GlasmioSheetValue,
        initialVelocity: Float,
        highSpeed: Boolean = abs(initialVelocity) >= IosSheetMotion.HighSpeedThreshold * density,
        presentationMotion: Boolean = false,
        restingDetent: GlasmioSheetValue? = null,
        releaseNudge: Boolean = false,
    ) = coroutineScope {
        val initialDimming = presentationProgress
        val initialDimmingVelocity = presentationVelocity()
        val token = ++generation
        animationJob?.cancel()
        animationJob = coroutineContext.job
        isDragging = false
        isAnimationRunning = true
        requestedDetent = value
        velocity = initialVelocity
        if (releaseNudge && velocity != 0f && offset == requireNotNull(anchors).offsetOf(value)) {
            // HyperAnimator disambiguates a zero-distance release by one millisecond of motion.
            offset += velocity * 0.001f
        }
        if (presentationMotion) {
            controllerDetent = restingDetent ?: visibleRestingDetent()
            controllerDimming = initialDimming
            controllerDimmingVelocity = initialDimmingVelocity
            controllerDimmingActive = true
        } else {
            controllerDetent = null
            controllerDimmingActive = false
            controllerDimmingVelocity = 0f
        }
        val dimmingTarget = if (value == GlasmioSheetValue.Hidden) 0f else 1f
        val motionDurationScale = coroutineContext[MotionDurationScale]
        try {
            do {
                val revision = anchorsRevision
                val target = requireNotNull(anchors).offsetOf(targetValue)
                val dimmingStart = controllerDimming
                val dimmingStartVelocity = controllerDimmingVelocity
                if (offset == target && velocity == 0f && (!presentationMotion ||
                        dimmingStart == dimmingTarget && dimmingStartVelocity == 0f)) break
                val spec = if (presentationMotion) IosSheetPresentationMotion else IosSheetMotion.springSpec(highSpeed)
                AnimationState(offset, velocity).animateTo(target, spec) {
                    if (revision != anchorsRevision) {
                        cancelAnimation()
                    } else {
                        this@GlasmioSheetState.offset = this.value
                        this@GlasmioSheetState.velocity = this.velocity
                        if (presentationMotion) {
                            val durationScale = motionDurationScale?.scaleFactor ?: 1f
                            val playTime = if (durationScale == 0f) {
                                IosSheetPresentationMotion.DurationMillis * 1_000_000L
                            } else ((lastFrameTimeNanos - startTimeNanos) / durationScale).toLong()
                            controllerDimming = IosSheetPresentationMotion.getValueFromNanos(
                                playTime, dimmingStart, dimmingTarget, dimmingStartVelocity,
                            )
                            controllerDimmingVelocity = IosSheetPresentationMotion.getVelocityFromNanos(
                                playTime, dimmingStart, dimmingTarget, dimmingStartVelocity,
                            )
                        }
                    }
                }
            } while (token == generation && revision != anchorsRevision)
            if (token == generation) {
                offset = requireNotNull(anchors).offsetOf(targetValue)
                rawOffset = offset
                settledDetent = requestedDetent
                velocity = 0f
                if (presentationMotion) {
                    controllerDimming = dimmingTarget
                    controllerDimmingVelocity = 0f
                    if (targetValue != GlasmioSheetValue.Hidden) {
                        controllerDetent = null
                        controllerDimmingActive = false
                    }
                }
            }
        } finally {
            if (token == generation) {
                isAnimationRunning = false
                animationJob = null
            }
        }
    }
}
