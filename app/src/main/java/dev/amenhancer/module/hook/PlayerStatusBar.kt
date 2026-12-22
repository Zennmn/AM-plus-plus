package dev.amenhancer.module.hook

import android.view.Window
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import dev.amenhancer.player.PlayerLayout
import dev.amenhancer.player.contract.PlayerSheetStatus

/** Owns the status bar while the tablet sheet is expanded or in motion. */
internal class PlayerStatusBar(
    private val visible: () -> Boolean?,
    private val behavior: () -> Int,
    private val setBehavior: (Int) -> Unit,
    private val setVisible: (Boolean) -> Unit,
) : AutoCloseable {
    constructor(window: Window) : this(window, WindowCompat.getInsetsController(window, window.decorView))

    private constructor(window: Window, controller: WindowInsetsControllerCompat) : this(
        { ViewCompat.getRootWindowInsets(window.decorView)?.isVisible(WindowInsetsCompat.Type.statusBars()) },
        { controller.systemBarsBehavior },
        { controller.systemBarsBehavior = it },
        { if (it) controller.show(WindowInsetsCompat.Type.statusBars()) else controller.hide(WindowInsetsCompat.Type.statusBars()) },
    )

    private var restore: (() -> Unit)? = null
    private var restoringVisibility: Boolean? = null

    fun update(
        enabled: Boolean, layout: PlayerLayout?, status: PlayerSheetStatus, shown: Boolean, fullScreen: Boolean,
        beforeHide: () -> Unit = {},
    ) {
        val contentVisible = when (status) {
            PlayerSheetStatus.DRAGGING, PlayerSheetStatus.SETTLING, PlayerSheetStatus.EXPANDED -> true
            PlayerSheetStatus.HIDDEN, PlayerSheetStatus.COLLAPSED -> false
        }
        val hide = enabled && layout == PlayerLayout.Tablet && contentVisible && shown && !fullScreen
        if (!hide) {
            close()
            return
        }
        if (restore != null || !layoutRestored()) return
        val wasVisible = visible() ?: return
        val previousBehavior = behavior()
        if (wasVisible) beforeHide()
        restore = {
            restoringVisibility = wasVisible
            try { setVisible(wasVisible) } finally { setBehavior(previousBehavior) }
        }
        setBehavior(WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE)
        setVisible(false)
    }

    /** Read in pre-draw, after the host has laid out with its restored insets. */
    fun layoutRestored(): Boolean {
        val expected = restoringVisibility ?: return true
        if (visible() != expected) return false
        restoringVisibility = null
        return true
    }

    override fun close() {
        val action = restore
        restore = null
        action?.invoke()
    }
}

/** Retain the pre-hide player and Mini positions in window pixels during an inset-only layout. */
internal data class PlayerStatusBarViewport(val window: IntRect, val layerOrigin: IntOffset) {
    fun layerOffset(origin: IntOffset): IntOffset = layerOrigin - origin
}
