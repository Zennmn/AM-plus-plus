package dev.amenhancer.player.contract

import android.graphics.Picture
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.LayoutDirection
import com.kyant.backdrop.Backdrop
import dev.amenhancer.player.sheet.ArtworkFrame

data class PlayerInsets(val left: Int = 0, val top: Int = 0, val right: Int = 0, val bottom: Int = 0)

/** All rectangles and sheet tops are pixels local to the fixed host layer, including in RTL. */
data class StandalonePlayerChromeGeometry(
    val hostBounds: Rect,
    val collapsedMiniBounds: Rect,
    val collapsedSheetTop: Float,
    val expandedSheetTop: Float,
    val miniContentBounds: Rect = collapsedMiniBounds,
    val miniMaterialBounds: Rect = collapsedMiniBounds,
    val miniTouchBounds: Rect = collapsedMiniBounds,
    val topBarBounds: Rect? = null,
    val bottomBarBounds: Rect? = null,
    val drawerOpen: Boolean = false,
    val systemBars: PlayerInsets = PlayerInsets(),
    val cutout: PlayerInsets = PlayerInsets(),
    val layoutDirection: LayoutDirection = LayoutDirection.Ltr,
    val density: Float = 1f,
    val fontScale: Float = 1f,
    val miniVisible: Boolean = true,
    val backdrop: Backdrop? = null,
    val glassEnabled: Boolean = false,
    val screenCornerRadiusPx: Float = 0f,
    val collapseHorizontal: Float = 0f,
    val collapseVertical: Float = 0f,
    val collapseContent: Float = 0f,
    val isDark: Boolean = false,
    val diffusion: Float = dev.amenhancer.glass.GlassPolicy.DIFFUSION,
    val regular: Boolean = true,
    val adaptiveForeground: Boolean = true,
    val nativeArtwork: ArtworkFrame? = null,
    val miniDarkFraction: Float? = null,
    /** Artwork-free native drawing commands for the Mini handoff. */
    val miniRecording: Picture? = null,
)

enum class PlayerSheetStatus { DRAGGING, SETTLING, EXPANDED, COLLAPSED, HIDDEN }

/** Main thread. Read the three observable properties together, e.g. in snapshotFlow. */
interface PlayerMotionBridge {
    val sheetTopPx: Float
    val p: Float
    val status: PlayerSheetStatus

    fun expand()
    fun collapse()
    fun updateGeometry(geometry: StandalonePlayerChromeGeometry)
    fun interruptForBack()
    fun startPredictiveBack()
    fun updatePredictiveBack(progress: Float)
    fun cancelPredictiveBack()
    fun commitPredictiveBack()
}

class PlayerBackHandler(
    private val page: () -> PlayerPageState,
    private val motion: PlayerMotionBridge,
    private val lyricsMenuOpen: () -> Boolean = { false },
    private val closeLyricsMenu: () -> Unit = {},
    private val closeOverlay: () -> Unit,
) {
    private var predicting = false

    fun startPredictiveBack(): Boolean {
        if (lyricsMenuOpen() || page().overlay != null ||
            (motion.status != PlayerSheetStatus.EXPANDED && motion.status != PlayerSheetStatus.SETTLING)) return false
        predicting = true
        motion.startPredictiveBack()
        return true
    }

    fun updatePredictiveBack(progress: Float) {
        if (predicting) motion.updatePredictiveBack(progress)
    }

    fun cancelPredictiveBack() {
        if (predicting) {
            predicting = false
            motion.cancelPredictiveBack()
        }
    }

    fun commitPredictiveBack(): Boolean {
        if (!predicting) return false
        if (lyricsMenuOpen()) {
            cancelPredictiveBack()
            closeLyricsMenu()
        } else if (page().overlay != null) {
            cancelPredictiveBack()
            closeOverlay()
        } else {
            predicting = false
            motion.commitPredictiveBack()
        }
        return true
    }

    fun handleBack(): Boolean {
        if (commitPredictiveBack()) return true
        if (lyricsMenuOpen()) {
            closeLyricsMenu()
            return true
        }
        if (motion.status == PlayerSheetStatus.COLLAPSED || motion.status == PlayerSheetStatus.HIDDEN) return false
        if (page().overlay != null) closeOverlay() else motion.interruptForBack()
        return true
    }
}
