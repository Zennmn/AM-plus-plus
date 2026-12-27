package dev.amenhancer.module.hook

import android.os.Build
import android.view.Window
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import dev.amenhancer.player.PlayerLayout
import dev.amenhancer.player.contract.PlayerSheetStatus

/** Owns the requested system bars only between the expanded and collapsed endpoints. */
internal class PlayerStatusBar(
    private val visible: (Int) -> Boolean?,
    private val behavior: () -> Int,
    private val setBehavior: (Int) -> Unit,
    private val setVisible: (Int, Boolean) -> Unit,
    private val freezeInsets: ((Int, (Int) -> Unit) -> AutoCloseable?)? = null,
) : AutoCloseable {
    constructor(window: Window, freezeInsets: (Int, (Int) -> Unit) -> AutoCloseable?) :
        this(window, WindowCompat.getInsetsController(window, window.decorView), freezeInsets)

    private constructor(
        window: Window,
        controller: WindowInsetsControllerCompat,
        freezeInsets: (Int, (Int) -> Unit) -> AutoCloseable?,
    ) : this(
        { type -> ViewCompat.getRootWindowInsets(window.decorView)?.isVisible(type) },
        { controller.systemBarsBehavior },
        { controller.systemBarsBehavior = it },
        { types, show -> if (show) controller.show(types) else controller.hide(types) },
        freezeInsets.takeIf { Build.VERSION.SDK_INT >= 30 },
    )

    private val statusBars = WindowInsetsCompat.Type.statusBars()
    private val navigationBars = WindowInsetsCompat.Type.navigationBars()
    private var hiddenTypes = 0
    private var restore: AutoCloseable? = null

    fun update(
        enabled: Boolean, layout: PlayerLayout?, status: PlayerSheetStatus, shown: Boolean, fullScreen: Boolean,
    ) {
        val requested = when {
            layout == PlayerLayout.Narrow -> statusBars or navigationBars
            layout == PlayerLayout.Tablet && enabled -> statusBars
            else -> 0
        }
        if (requested == 0 || !shown || fullScreen || status == PlayerSheetStatus.HIDDEN ||
            status == PlayerSheetStatus.COLLAPSED) {
            close()
            return
        }
        if (hiddenTypes != 0 && hiddenTypes != requested) close()
        if (restore != null || status != PlayerSheetStatus.EXPANDED) return
        var visibleTypes = if (visible(statusBars) ?: return) statusBars else 0
        if (layout == PlayerLayout.Narrow && (visible(navigationBars) ?: return)) {
            visibleTypes = visibleTypes or navigationBars
        }
        val previousBehavior = behavior()
        fun restoreWindow(types: Int) {
            try { if (types != 0) setVisible(types, true) } finally { setBehavior(previousBehavior) }
        }
        val frozen = freezeInsets?.invoke(visibleTypes, ::restoreWindow)
        if (layout == PlayerLayout.Tablet && visibleTypes != 0 && freezeInsets != null && frozen == null) return
        restore = frozen ?: AutoCloseable { restoreWindow(visibleTypes) }
        hiddenTypes = requested
        setBehavior(WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE)
        setVisible(requested, false)
    }

    override fun close() {
        val action = restore
        restore = null
        hiddenTypes = 0
        action?.close()
    }
}
