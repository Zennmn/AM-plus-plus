package dev.amenhancer.module.hook

import android.os.Build
import android.view.Window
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
    private val freezeInsets: ((Boolean, () -> Unit) -> AutoCloseable?)? = null,
) : AutoCloseable {
    constructor(window: Window, freezeInsets: (Boolean, () -> Unit) -> AutoCloseable?) :
        this(window, WindowCompat.getInsetsController(window, window.decorView), freezeInsets)

    private constructor(
        window: Window,
        controller: WindowInsetsControllerCompat,
        freezeInsets: (Boolean, () -> Unit) -> AutoCloseable?,
    ) : this(
        { ViewCompat.getRootWindowInsets(window.decorView)?.isVisible(WindowInsetsCompat.Type.statusBars()) },
        { controller.systemBarsBehavior },
        { controller.systemBarsBehavior = it },
        { if (it) controller.show(WindowInsetsCompat.Type.statusBars()) else controller.hide(WindowInsetsCompat.Type.statusBars()) },
        freezeInsets.takeIf { Build.VERSION.SDK_INT >= 30 },
    )

    private var restore: AutoCloseable? = null

    fun update(
        enabled: Boolean, layout: PlayerLayout?, status: PlayerSheetStatus, shown: Boolean, fullScreen: Boolean,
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
        if (restore != null) return
        val wasVisible = visible() ?: return
        val previousBehavior = behavior()
        val frozen = freezeInsets?.invoke(wasVisible) { restoreWindow(true, previousBehavior) }
        if (wasVisible && freezeInsets != null && frozen == null) return
        restore = frozen ?: AutoCloseable { restoreWindow(wasVisible, previousBehavior) }
        setBehavior(WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE)
        setVisible(false)
    }

    private fun restoreWindow(wasVisible: Boolean, previousBehavior: Int) {
        try { setVisible(wasVisible) } finally { setBehavior(previousBehavior) }
    }

    override fun close() {
        val action = restore
        restore = null
        action?.close()
    }
}
