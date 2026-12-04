package dev.amenhancer.module.hook

import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.view.View
import androidx.annotation.RequiresApi
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.backdrops.ViewBackdrop
import com.kyant.backdrop.regular.regularGlassCaptureOutsetPx
import com.kyant.backdrop.regular.tabBarIndicatorCaptureOutsetPx
import dev.amenhancer.glass.GlassPolicy
import kotlin.math.ceil
import kotlin.math.floor

/** Projects the resting glass islands into the shared source using their largest sampling outset. */
@RequiresApi(33)
internal class GlassBackdropStrip {
    private val sourceToGlobal = Matrix()
    private val globalToSource = Matrix()
    private val surfaceToGlobal = Matrix()
    private val union = RectF()
    private val surface = RectF()
    private val strip = Rect()
    private var navEdge = 0
    private var miniEdge = 0
    private var density = 0f
    private var frostDp = 0
    private var outset = 0f

    fun update(backdrop: ViewBackdrop, source: View, nav: View?, mini: View?, scrim: View?, blurDp: Int) {
        if (source.isLayoutRequested || nav?.isLayoutRequested == true ||
            mini?.isLayoutRequested == true || scrim?.isLayoutRequested == true
        ) {
            backdrop.setCaptureStrip(null)
            return
        }
        val density = source.resources.displayMetrics.density
        val navEdge = nav?.let { minOf(it.width, it.height) } ?: 0
        val miniEdge = mini?.let { minOf(it.width, it.height) } ?: 0
        if (this.navEdge != navEdge || this.miniEdge != miniEdge || this.density != density || frostDp != blurDp) {
            this.navEdge = navEdge
            this.miniEdge = miniEdge
            this.density = density
            frostDp = blurDp
            val indicator = if (navEdge > 0) tabBarIndicatorCaptureOutsetPx(navEdge.toFloat(), density) else 0f
            outset = maxOf(regularOutset(navEdge), regularOutset(miniEdge), indicator)
        }

        union.setEmpty()
        // Include the navigation lift, bounded flex drift and panel nudge.
        add(nav, 24f * density)
        add(mini, miniEdge + 8f * density)
        add(scrim, GlassPolicy.BOTTOM_SCRIM_BLUR_DP * density)
        sourceToGlobal.reset()
        source.transformMatrixToGlobal(sourceToGlobal)
        if (union.isEmpty || !sourceToGlobal.invert(globalToSource)) {
            backdrop.setCaptureStrip(null)
            return
        }
        union.inset(-outset, -outset)
        globalToSource.mapRect(union)
        strip.set(floor(union.left).toInt(), floor(union.top).toInt(),
            ceil(union.right).toInt(), ceil(union.bottom).toInt())
        backdrop.setCaptureStrip(strip)
    }

    private fun regularOutset(edge: Int): Float =
        if (edge > 0) regularGlassCaptureOutsetPx(edge.toFloat(), density, frostDp.dp) *
            (1f + 8f * density / edge) else 0f

    private fun add(view: View?, motion: Float) {
        if (view == null || view.width <= 0 || view.height <= 0) return
        surfaceToGlobal.reset()
        view.transformMatrixToGlobal(surfaceToGlobal)
        surface.set(-motion, -motion, view.width + motion, view.height + motion)
        surfaceToGlobal.mapRect(surface)
        union.union(surface)
    }
}
