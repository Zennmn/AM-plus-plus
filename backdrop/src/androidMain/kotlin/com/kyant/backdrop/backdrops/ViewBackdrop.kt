/*
 * Derived from AndroidLiquidGlass / Backdrop 2.0.1
 * (https://github.com/Kyant0/AndroidLiquidGlass), commit
 * 65ab177e90e5c1d8c62e70cf7755841982da65f6, Apache License 2.0.
 * AM++ adds View capture, stable source strips and live host RenderNode reuse.
 * See backdrop/UPSTREAM.md and THIRD_PARTY_NOTICES.md.
 */

package com.kyant.backdrop.backdrops

import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.RenderNode
import android.os.Build
import android.util.TypedValue
import android.view.View
import android.view.ViewTreeObserver
import androidx.annotation.RequiresApi
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.unit.Density
import com.kyant.backdrop.Backdrop
import dev.amenhancer.backdrop.traceBackdrop
import kotlin.math.abs

/** AM++ Android View bridge. The source must NOT contain any consumer of this backdrop. */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
class ViewBackdrop(
    private val source: View,
    private val onFailure: (Throwable) -> Unit,
    /** Return false without drawing when a compatible host recording is unavailable. */
    private val sourceRenderer: ((Canvas) -> Boolean)? = null,
) : Backdrop, AutoCloseable, ViewTreeObserver.OnPreDrawListener {
    companion object {
        /** The provider returns an already validated, host-owned display list. */
        fun withHostRenderNode(
            source: View,
            onFailure: (Throwable) -> Unit,
            fallbackSource: (() -> View)? = null,
            renderNodeProvider: () -> RenderNode?,
        ): ViewBackdrop = ViewBackdrop(source, onFailure).apply {
            this.renderNodeProvider = renderNodeProvider
            this.fallbackSource = fallbackSource
        }
    }

    private var renderNodeProvider: (() -> RenderNode?)? = null
    private var fallbackSource: (() -> View)? = null
    private val node = RenderNode("AM++ content backdrop")
    private val sourceToWindow = Matrix()
    private val targetToWindow = Matrix()
    private val windowToTarget = Matrix()
    private val windowToSource = Matrix()
    private val rootToWindow = Matrix()
    private val rootToSource = Matrix()
    private val recordedSourceToWindow = Matrix()
    private val previousMatrix = FloatArray(9)
    private val matrixValues = FloatArray(9)
    private val location = IntArray(2)
    private val rootOrigin = FloatArray(2)
    private val targetValues = FloatArray(9).apply { this[Matrix.MPERSP_2] = 1f }
    private val backgroundValues = FloatArray(9)
    private val previousBackgroundMatrix = FloatArray(9)
    private val themeValue = TypedValue()
    private val requestedStrip = Rect()
    private val clippedStrip = Rect()
    private val recordedStrip = Rect()
    private val recordedBackgroundBounds = Rect()
    private var recordedHost: RenderNode? = null
    private var recordedSource: View? = null
    private var recordedRoot: View? = null
    private var recordedBackground: Drawable? = null
    private var recordedBackgroundColor = 0
    private var recordedSolidColor = 0
    internal var generation by mutableLongStateOf(0L)
        private set
    private var observer: ViewTreeObserver? = null
    private var recording = false
    private var closed = false
    private var captureEnabled = true
    var ready: Boolean = false
        private set
    var recordings: Long = 0
        private set

    override val isCoordinatesDependent = true

    fun start() {
        check(!closed)
        if (observer != null) return
        observer = source.viewTreeObserver.also { it.addOnPreDrawListener(this) }
    }

    /** Suspend source recording while no backdrop consumer is visible. */
    fun setCaptureEnabled(enabled: Boolean): Boolean {
        if (closed || captureEnabled == enabled) return false
        captureEnabled = enabled
        if (enabled) {
            ready = false
            source.postInvalidateOnAnimation()
        }
        return enabled // The caller can defer this draw until the fresh capture.
    }

    /** Source-local pixels. The strip must cover all consumers and their effect padding. */
    fun setCaptureStrip(strip: Rect?) {
        val cropped = strip?.takeUnless { it.contains(0, 0, source.width, source.height) }
        if (cropped == requestedStrip || (cropped == null && requestedStrip.isEmpty)) return
        if (cropped == null) requestedStrip.setEmpty() else requestedStrip.set(cropped)
        // Keep the request for a later View fallback. Live host playback ignores the strip.
        if (recordedHost == null) source.postInvalidateOnAnimation()
    }

    private fun captureStrip(): Rect? {
        clippedStrip.set(requestedStrip)
        return clippedStrip.takeIf {
            it.intersect(0, 0, source.width, source.height) &&
                !(it.left == 0 && it.top == 0 && it.right == source.width && it.bottom == source.height)
        }
    }

    override fun onPreDraw(): Boolean {
        if (closed || !captureEnabled || recording) return true
        try {
            val host = renderNodeProvider?.invoke()
            val captureSource = if (host == null) fallbackSource?.invoke() ?: source else source
            if (!captureSource.isAttachedToWindow || captureSource.width == 0 || captureSource.height == 0) return true
            check(captureSource.isHardwareAccelerated) { "Hardware accelerated window required" }
            val root = captureSource.rootView
            updateSourceMatrix(captureSource, root)
            sourceToWindow.getValues(matrixValues)
            val moved = hasSignificantMatrixChange()
            val sizeChanged = node.width != captureSource.width || node.height != captureSource.height
            val background = root.background
            val solidColor = (background as? ColorDrawable)?.color ?: 0
            val baseColor = windowBackgroundColor(captureSource)
            val hasBackgroundTransform = background != null && sourceToWindow.invert(windowToSource)
            if (hasBackgroundTransform) {
                rootToSource.setConcat(windowToSource, rootToWindow)
                rootToSource.getValues(backgroundValues)
            } else {
                backgroundValues.fill(0f)
            }
            val backgroundChanged = root !== recordedRoot || background !== recordedBackground ||
                baseColor != recordedBackgroundColor || solidColor != recordedSolidColor ||
                !backgroundValues.contentEquals(previousBackgroundMatrix) ||
                (background != null && (background.bounds != recordedBackgroundBounds ||
                    (root.isDirty && (background !is ColorDrawable || background.isStateful ||
                        background.colorFilter != null || root.backgroundTintList != null))))

            val strip = if (host == null && captureSource === source) captureStrip() else null
            val stripChanged = if (strip == null) !recordedStrip.isEmpty else strip != recordedStrip
            val contentDirty = captureSource.isDirty || (host != null && (source.parent as? View)?.isDirty == true)
            val rebuild = !ready || sizeChanged || host !== recordedHost || captureSource !== recordedSource ||
                backgroundChanged || stripChanged ||
                (host == null && (contentDirty || moved))
            if (rebuild) {
                recording = true
                if (sizeChanged) node.setPosition(0, 0, captureSource.width, captureSource.height)
                traceBackdrop("AM++/source/record") {
                    val canvas = node.beginRecording()
                    try {
                        canvas.drawColor(baseColor)
                        if (hasBackgroundTransform) {
                            val save = canvas.save()
                            try {
                                canvas.concat(rootToSource)
                                background.draw(canvas)
                            } finally { canvas.restoreToCount(save) }
                        }
                        if (host != null) canvas.drawRenderNode(host)
                        else if (sourceRenderer?.invoke(canvas) != true) drawSource(captureSource, canvas, strip)
                    } finally { node.endRecording(); recording = false }
                }
                recordedHost = host
                recordedSource = captureSource
                recordedRoot = root
                recordedBackground = background
                if (background != null) recordedBackgroundBounds.set(background.bounds)
                recordedBackgroundColor = baseColor
                recordedSolidColor = solidColor
                backgroundValues.copyInto(previousBackgroundMatrix)
                if (strip == null) recordedStrip.setEmpty() else recordedStrip.set(strip)
                ready = true
                recordings++
            }
            if (rebuild || moved || contentDirty) {
                matrixValues.copyInto(previousMatrix)
                recordedSourceToWindow.set(sourceToWindow)
                generation++
            }
        } catch (error: Throwable) {
            recording = false
            close()
            // Never mutate the hierarchy inside traversal.
            source.post { onFailure(error) }
            return false
        }
        return true
    }

    private fun drawSource(source: View, canvas: Canvas, strip: Rect?) {
        if (strip == null) {
            source.draw(canvas)
        } else {
            val save = canvas.save()
            try {
                canvas.clipRect(strip)
                source.draw(canvas)
            } finally { canvas.restoreToCount(save) }
        }
    }

    // Measure against the last published matrix so small translations accumulate.
    private fun hasSignificantMatrixChange(): Boolean {
        for (index in matrixValues.indices) {
            if (index == Matrix.MTRANS_X || index == Matrix.MTRANS_Y) {
                val delta = abs(matrixValues[index] - previousMatrix[index])
                if (!delta.isFinite() || delta >= 0.5f) return true
            } else if (matrixValues[index] != previousMatrix[index]) return true
        }
        return false
    }

    /** Include the window beneath transparent source content before recording the View. */
    private fun windowBackgroundColor(source: View): Int {
        val resolved = source.context.theme.resolveAttribute(android.R.attr.colorBackground, themeValue, true)
        val color = if (resolved && themeValue.type in TypedValue.TYPE_FIRST_COLOR_INT..TypedValue.TYPE_LAST_COLOR_INT) {
            themeValue.data
        } else if (source.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES
        ) android.graphics.Color.BLACK else android.graphics.Color.WHITE
        return color or 0xff000000.toInt()
    }

    private fun updateSourceMatrix(source: View, root: View) {
        sourceToWindow.reset()
        source.transformMatrixToGlobal(sourceToWindow)
        rootToWindow.reset()
        root.transformMatrixToGlobal(rootToWindow)
        rootOrigin.fill(0f)
        rootToWindow.mapPoints(rootOrigin)
        root.getLocationInWindow(location)
        val x = location[0] - rootOrigin[0]
        val y = location[1] - rootOrigin[1]
        sourceToWindow.postTranslate(x, y)
        rootToWindow.postTranslate(x, y)
    }

    override fun DrawScope.drawBackdrop(
        density: Density,
        coordinates: LayoutCoordinates?,
        layerBlock: (GraphicsLayerScope.() -> Unit)?,
    ) {
        @Suppress("UNUSED_VARIABLE") val frame = generation
        if (!ready || closed || coordinates == null || !coordinates.isAttached) return
        val origin = coordinates.localToWindow(Offset.Zero)
        val x = coordinates.localToWindow(Offset(1f, 0f)) - origin
        val y = coordinates.localToWindow(Offset(0f, 1f)) - origin
        targetValues[Matrix.MSCALE_X] = x.x
        targetValues[Matrix.MSKEW_X] = y.x
        targetValues[Matrix.MTRANS_X] = origin.x
        targetValues[Matrix.MSKEW_Y] = x.y
        targetValues[Matrix.MSCALE_Y] = y.y
        targetValues[Matrix.MTRANS_Y] = origin.y
        targetToWindow.setValues(targetValues)
        if (!targetToWindow.invert(windowToTarget)) return
        // localToWindow already includes the consumer's layer transform.
        val canvas = drawContext.canvas.nativeCanvas
        check(canvas.isHardwareAccelerated) { "ViewBackdrop cannot render into a software canvas" }
        val save = canvas.save()
        try {
            canvas.concat(windowToTarget)
            canvas.concat(recordedSourceToWindow)
            canvas.drawRenderNode(node)
        } finally { canvas.restoreToCount(save) }
    }

    override fun close() {
        if (closed) return
        closed = true
        observer?.takeIf { it.isAlive }?.removeOnPreDrawListener(this)
        observer = null
        node.discardDisplayList()
        recordedHost = null
        recordedSource = null
        recordedRoot = null
        recordedBackground = null
        ready = false
        generation++
    }
}
