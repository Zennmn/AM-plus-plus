package dev.amenhancer.module.hook

import android.app.Activity
import android.os.Trace
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewTreeObserver
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FloatSpringSpec
import androidx.compose.animation.core.spring
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.platform.AndroidUiDispatcher
import dev.amenhancer.glass.GlassBarCollapsePolicy
import dev.amenhancer.glass.GlassBarCollapseSpec
import dev.amenhancer.glass.GlassBarExpandSpec
import dev.amenhancer.glass.GlassPolicy
import dev.amenhancer.module.model.EnhancementDefaults
import dev.amenhancer.module.model.ModuleSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal data class GlassBarCollapseAppearance(
    val collapseReboundScale: Float = EnhancementDefaults.GLASS_COLLAPSE_REBOUND_PERCENT / 100f,
    val expandReboundScale: Float = EnhancementDefaults.GLASS_EXPAND_REBOUND_PERCENT / 100f,
    val miniReboundScale: Float = EnhancementDefaults.GLASS_MINI_REBOUND_PERCENT / 100f,
    val miniSinkBounceDp: Int = EnhancementDefaults.GLASS_MINI_SINK_BOUNCE_DP,
)

/** One animation owner for the navigation, native mini, content padding and sheet peek. */
@RequiresApi(33)
internal class GlassBarCollapseController(
    private val activity: Activity,
    private val host: ChromeHostBinding,
    private val inputActive: () -> Boolean,
    private val onSettled: () -> Unit,
    private val failure: (Throwable) -> Unit,
) : AutoCloseable {
    private val animation = Animatable(0f)
    private val miniHorizontal = Animatable(0f)
    private val miniVertical = Animatable(0f)
    private var collapseHintProgress by mutableFloatStateOf(0f)
    private var hintRequested by mutableStateOf(false)
    private val scope = CoroutineScope(AndroidUiDispatcher.Main + SupervisorJob())
    private var motionJob: Job? = null
    private var hintJob: Job? = null
    private var hintTarget = 0f
    private val density get() = activity.resources.displayMetrics.density
    private var inputDensity = density
    private val input = newInput()
    private var observer: ViewTreeObserver? = null
    private var closed = false
    private var targetCollapsed = false
    private var invalidatePending = false
    private val invalidateDecor = Runnable {
        invalidatePending = false
        if (Trace.isEnabled()) {
            Trace.setCounter("AM++/collapse/progress", (progress * 10000f).toLong())
            Trace.setCounter("AM++/collapse/running", if (isRunning) 1L else 0L)
        }
        activity.window.decorView.invalidate()
    }
    private val scrollListener = ViewTreeObserver.OnScrollChangedListener {
        runCatching { input.onScroll(enabled && inputActive()) }.onFailure(failure)
    }

    var enabled by mutableStateOf(false)
        private set
    var appearance by mutableStateOf(GlassBarCollapseAppearance())
        private set
    val progress: Float get() = animation.value
    val miniHorizontalProgress: Float get() = miniHorizontal.value
    val verticalProgress: Float get() = miniVertical.value
    val contentProgress: Float get() = GlassBarCollapsePolicy.progress(progress)
    val hintProgress: Float get() = if (enabled) collapseHintProgress.coerceIn(0f, 1f) else 0f
    val isHinting: Boolean get() = hintRequested || collapseHintProgress != 0f
    var isRunning by mutableStateOf(false)
        private set
    val hasPresentation: Boolean get() = enabled || isRunning || progress != 0f ||
        miniHorizontalProgress != 0f || verticalProgress != 0f

    private fun newInput(): GlassBarCollapseInput {
        val configuration = ViewConfiguration.get(activity)
        return GlassBarCollapseInput(host, configuration.scaledTouchSlop.toFloat(),
            configuration.scaledMinimumFlingVelocity.toFloat(), SCROLL_THRESHOLD_DP * density,
            isAnimating = { isRunning }, canHint = { !targetCollapsed && !isRunning },
            onHint = ::updateHint, onIntent = ::request)
    }

    fun configure(settings: ModuleSettings, supported: Boolean) {
        if (closed) return
        if (observer != null) attach(activity.window.decorView.viewTreeObserver)
        appearance = GlassBarCollapseAppearance(
            ModuleSettings.normalizePhoneLiquidGlassCollapseReboundPercent(settings.phoneLiquidGlassCollapseReboundPercent) / 100f,
            ModuleSettings.normalizePhoneLiquidGlassExpandReboundPercent(settings.phoneLiquidGlassExpandReboundPercent) / 100f,
            ModuleSettings.normalizePhoneLiquidGlassMiniReboundPercent(settings.phoneLiquidGlassMiniReboundPercent) / 100f,
            ModuleSettings.normalizePhoneLiquidGlassMiniSinkBounceDp(settings.phoneLiquidGlassMiniSinkBounceDp),
        )
        if (inputDensity != density) {
            val configuration = ViewConfiguration.get(activity)
            input.configureMetrics(configuration.scaledTouchSlop.toFloat(),
                configuration.scaledMinimumFlingVelocity.toFloat(), SCROLL_THRESHOLD_DP * density)
            inputDensity = density
        }
        val wanted = supported && settings.phoneLiquidGlassCollapseEnabled
        if (wanted == enabled) return
        enabled = wanted
        input.reset()
        updateScrollListener()
        if (!enabled) expand()
    }

    fun attach(tree: ViewTreeObserver) {
        if (closed || !tree.isAlive || observer === tree) return
        observer?.takeIf { it.isAlive }?.removeOnScrollChangedListener(scrollListener)
        observer = tree
        updateScrollListener()
    }

    private fun updateScrollListener() {
        val tree = observer?.takeIf { it.isAlive } ?: return
        tree.removeOnScrollChangedListener(scrollListener)
        if (enabled) tree.addOnScrollChangedListener(scrollListener)
    }

    fun updateTargets(native: List<View>, compose: List<View>) = input.updateTargets(native, compose)

    fun observeTouch(event: MotionEvent, chromeOrigin: () -> Boolean) {
        input.onTouch(event, enabled && !closed && inputActive(), chromeOrigin)
    }

    fun resetInput() = input.reset()

    fun expand() {
        input.reset()
        request(false)
    }

    fun snapToTarget() {
        if (closed) return
        val target = if (targetCollapsed) 1f else 0f
        if (!isRunning && animation.value == target && miniHorizontal.value == target &&
            miniVertical.value == target && collapseHintProgress == 0f && hintTarget == 0f) return
        motionJob?.cancel()
        hintJob?.cancel()
        hintTarget = 0f
        hintRequested = false
        collapseHintProgress = 0f
        motionJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            animation.snapTo(target)
            miniHorizontal.snapTo(target)
            miniVertical.snapTo(target)
            isRunning = false
            onSettled()
            invalidateFrame()
        }
    }

    private fun updateHint(target: Float) {
        if (closed || hintTarget == target) return
        hintTarget = target
        hintRequested = target > 0f
        if (hintJob?.isActive == true) return
        // Follow the most recent input once per frame, carrying velocity through retargets.
        hintJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val durationScale = coroutineContext[MotionDurationScale]
            var previousFrame = withFrameNanos { it }
            var velocity = 0f
            do {
                val settled = withFrameNanos { frame ->
                    val destination = hintTarget
                    val scale = durationScale?.scaleFactor ?: 1f
                    if (scale == 0f) {
                        collapseHintProgress = destination
                        invalidateFrame()
                        true
                    } else {
                        val elapsed = ((frame - previousFrame) / scale.toDouble()).toLong()
                        previousFrame = frame
                        val spec = if (destination == 0f) HintReleaseSpec else HintDragSpec
                        val previous = collapseHintProgress
                        val value = spec.getValueFromNanos(elapsed, previous, destination, velocity)
                        velocity = spec.getVelocityFromNanos(elapsed, previous, destination, velocity)
                        val done = abs(value - destination) < HintThreshold && abs(velocity) < HintThreshold * 62.5f
                        collapseHintProgress = if (done) destination else value
                        invalidateFrame()
                        done
                    }
                }
            } while (!settled)
        }
    }

    private fun request(collapsed: Boolean) {
        if (closed || (collapsed && !enabled) || targetCollapsed == collapsed) return
        val target = if (collapsed) 1f else 0f
        // Peek movement accounts for most of the Mini's vertical travel in window coordinates.
        val remainingDp = abs(target - GlassBarCollapsePolicy.progress(verticalProgress)) * MiniTravelDp
        val shortReversal = isRunning && remainingDp <= 15f
        val barVelocity = animation.velocity
        val horizontalVelocity = miniHorizontal.velocity
        val verticalVelocity = miniVertical.velocity
        motionJob?.cancel()
        targetCollapsed = collapsed
        updateHint(0f)
        isRunning = true
        val spec = if (collapsed) GlassBarCollapseSpec else GlassBarExpandSpec
        val horizontalSpec = if (shortReversal) MiniSettleSpec else MiniHorizontalSpec
        val verticalSpec = when {
            shortReversal -> MiniSettleSpec
            collapsed -> MiniSinkSpec
            else -> MiniLiftSpec
        }
        // Cancel pending stages along with running springs. Capture each velocity before cancellation.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                coroutineScope {
                    launch {
                        if (!collapsed && !shortReversal) delay(MiniStaggerMs)
                        miniHorizontal.animateTo(target, horizontalSpec, initialVelocity = horizontalVelocity) { invalidateFrame() }
                    }
                    launch {
                        if (collapsed && !shortReversal) delay(MiniStaggerMs)
                        miniVertical.animateTo(target, verticalSpec, initialVelocity = verticalVelocity) { invalidateFrame() }
                    }
                    animation.animateTo(target, spec, initialVelocity = barVelocity) { invalidateFrame() }
                }
            } finally {
                if (motionJob === coroutineContext[Job]) {
                    isRunning = false
                    onSettled()
                    invalidateFrame()
                }
            }
        }
        motionJob = job
        job.start()
    }

    private fun invalidateFrame() {
        if (closed || invalidatePending) return
        invalidatePending = true
        // All presentation channels share one draw request for the next VSYNC.
        activity.window.decorView.postOnAnimation(invalidateDecor)
    }

    fun miniDropPx(expandedMiniHeightPx: Float): Float {
        if (!hasPresentation) return 0f
        val rowHeightPx = (GlassBarCollapsePolicy.ROW_DP * density).roundToInt().toFloat()
        return GlassBarCollapsePolicy.miniDrop(expandedMiniHeightPx, rowHeightPx, verticalProgress) +
            GlassBarCollapsePolicy.miniSinkOvershoot(appearance.miniSinkBounceDp * density,
                MiniSinkOvershoot, verticalProgress)
    }

    fun miniMargins(expanded: IntArray, detachedSearch: Boolean, rtl: Boolean): IntArray {
        if (!hasPresentation) return expanded
        val policy = GlassBarCollapsePolicy
        val fraction = policy.sprungFraction(miniHorizontalProgress, appearance.miniReboundScale, appearance.miniReboundScale)
        val capsulePx = (policy.CAPSULE_DP * density).roundToInt().toFloat()
        val gapPx = (policy.GAP_DP * density).roundToInt().toFloat()
        val endReserve = if (detachedSearch) (policy.SEARCH_DP * density).roundToInt() + gapPx else 0f
        val start = policy.miniStartMargin(expanded[if (rtl) 1 else 0].toFloat(),
            capsulePx, gapPx, fraction).roundToInt().coerceAtLeast(0)
        val end = policy.miniEndMargin(expanded[if (rtl) 0 else 1].toFloat(), endReserve, fraction)
            .roundToInt().coerceAtLeast(0)
        return if (rtl) intArrayOf(end, start) else intArrayOf(start, end)
    }

    override fun close() {
        if (closed) return
        closed = true
        observer?.takeIf { it.isAlive }?.removeOnScrollChangedListener(scrollListener)
        observer = null
        activity.window.decorView.removeCallbacks(invalidateDecor)
        input.clear()
        scope.cancel()
    }

    private companion object {
        const val SCROLL_THRESHOLD_DP = 64f
        const val MiniStaggerMs = 50L
        private const val MiniSinkDamping = 0.76f
        private const val MiniTravelDp = GlassPolicy.NAV_HEIGHT_DP + GlassPolicy.MINI_HEIGHT_DP +
            GlassPolicy.GAP_DP - GlassBarCollapsePolicy.ROW_DP
        val MiniHorizontalSpec = spring(0.72f, 304.6f, 0.001f)
        val MiniSinkSpec = spring(MiniSinkDamping, 223.8f, 0.001f)
        val MiniLiftSpec = spring(0.72f, 438.6f, 0.001f)
        val MiniSettleSpec = spring(1f, 438.6f, 0.001f)
        const val HintThreshold = 0.0001f
        val HintDragSpec = FloatSpringSpec(0.8f, 3947.8f, HintThreshold)
        val HintReleaseSpec = FloatSpringSpec(0.8f, 438.6f, HintThreshold)
        val MiniSinkOvershoot = with(MiniSinkDamping.toDouble()) {
            exp(-PI * this / sqrt(1.0 - this * this)).toFloat()
        }
    }
}
