package dev.amenhancer.module.hook

import kotlin.math.roundToInt

/** Converts the independent sheet progress into verified host coordinates and deduplicates callbacks. */
internal class PlayerMotionSync(
    private val readTop: (Int) -> Int,
    private val readSheetTop: () -> Int,
    private val offsetSheet: (Int) -> Unit,
    private val notifyProgress: (Int) -> Unit,
    private val notifyState: (Int) -> Unit,
    private val moveWhileTransitioning: Boolean = true,
) {
    var writeback = false
        private set
    private var notifiedTop: Int? = null
    private var notifiedState: Int? = null
    private var lastCollapsed = 0
    private var lastExpanded = 0
    private var lastProgress: Float? = null

    val collapsedTop: Int get() = readTop(4)
    val expandedTop: Int get() = readTop(3)

    fun reset() {
        notifiedTop = null
        notifiedState = null
        lastProgress = null
        writeback = false
    }

    fun request(state: Int, onTarget: (Boolean) -> Unit) {
        if (!writeback && (state == 3 || state == 4)) onTarget(state == 3)
    }

    fun sync(progress: Float, state: Int): Boolean {
        if (writeback || !progress.isFinite() || state !in 1..4) return false
        val stateChanged = notifiedState != state
        val move = moveWhileTransitioning || state >= 3
        if (!move && !stateChanged) {
            lastProgress = progress
            return true
        }
        writeback = true
        try {
            val position = if (moveWhileTransitioning) progress else if (state == 3) 1f else 0f
            if (move && !syncPosition(position, forceProgress = !moveWhileTransitioning && stateChanged)) return false
            lastProgress = if (move) position else progress
            if (stateChanged) {
                notifiedState = state
                notifyState(state)
            }
        } finally {
            writeback = false
        }
        return true
    }

    private fun syncPosition(progress: Float, forceProgress: Boolean): Boolean {
        val collapsed = collapsedTop
        val expanded = expandedTop
        if (collapsed <= expanded) return false
        val target = topAt(progress, collapsed, expanded)
        val current = readSheetTop()
        val moved = current != target
        if (moved) offsetSheet(target - current)
        val actual = readSheetTop()
        if (forceProgress || moved || notifiedTop != actual || lastCollapsed != collapsed || lastExpanded != expanded) {
            lastCollapsed = collapsed
            lastExpanded = expanded
            notifiedTop = actual
            notifyProgress(actual)
        }
        return true
    }

    /** The hidden tablet sheet stays at its last anchor. Use independent progress on an interrupted handoff. */
    fun restoreExpanded(): Boolean {
        val collapsed = collapsedTop
        val expanded = expandedTop
        val progress = lastProgress
        val top = if (!moveWhileTransitioning && progress != null) topAt(progress, collapsed, expanded) else readSheetTop()
        return top - expanded < collapsed - top
    }

    private fun topAt(progress: Float, collapsed: Int, expanded: Int) =
        collapsed - ((collapsed - expanded) * progress.coerceIn(0f, 1f)).roundToInt()
}

/** Routes host predictive-back events to the player callback and guarantees one commit. */
internal class PlayerPredictiveBackControl(
    private val callbacks: () -> FragmentPlayerPredictiveBack?,
    private val onFailure: (Throwable) -> Unit,
) {
    var active = false
        private set

    fun start(): Boolean {
        if (active) return true
        val current = callbacks() ?: return false
        val accepted = runCatching { current.start() }.onFailure(onFailure).getOrDefault(false)
        active = accepted
        return accepted
    }

    fun update(progress: Float) {
        if (!active || !progress.isFinite()) return
        runCatching { callbacks()?.update(progress.coerceIn(0f, 1f)) }.onFailure(onFailure)
    }

    fun cancel() {
        if (!active) return
        active = false
        runCatching { callbacks()?.cancel() }.onFailure(onFailure)
    }

    fun commit(): Boolean {
        if (!active) return false
        active = false
        val current = callbacks() ?: return false
        runCatching { current.commit() }.onFailure(onFailure)
        return true
    }

    fun reset() { active = false }
}
