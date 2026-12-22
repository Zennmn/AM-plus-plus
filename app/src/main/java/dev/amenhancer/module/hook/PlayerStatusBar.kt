package dev.amenhancer.module.hook

import android.view.Window
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import dev.amenhancer.player.PlayerLayout
import dev.amenhancer.player.contract.PlayerSheetStatus

/** Owns only the host window's status bar for one expanded tablet session. */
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

    fun update(enabled: Boolean, layout: PlayerLayout?, status: PlayerSheetStatus, shown: Boolean, fullScreen: Boolean) {
        val hide = enabled && layout == PlayerLayout.Tablet && status == PlayerSheetStatus.EXPANDED && shown && !fullScreen
        if (!hide) {
            close()
            return
        }
        if (restore != null) return
        val wasVisible = visible() ?: return
        val previousBehavior = behavior()
        restore = {
            try { setVisible(wasVisible) } finally { setBehavior(previousBehavior) }
        }
        setBehavior(WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE)
        setVisible(false)
    }

    override fun close() {
        val action = restore
        restore = null
        action?.invoke()
    }
}
