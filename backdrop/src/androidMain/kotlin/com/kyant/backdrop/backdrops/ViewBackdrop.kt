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
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.findRootCoordinates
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
            compositeCaptureStrip: Boolean = false,
            renderNodeProvider: () -> RenderNode?,
        ): ViewBackdrop = ViewBackdrop(source, onFailure).apply {
            this.renderNodeProvider = renderNodeProvider
            this.fallbackSource = fallbackSource
            this.compositeCaptureStrip = compositeCaptureStrip
        }
    }

    private var renderNodeProvider: (() -> RenderNode?)? = null
    private var fallbackSource: (() -> View)? = null
    private var compositeCaptureStrip = false
    private val node = RenderNode("AM++ content backdrop")
    private var sharedStrip: RenderNode? = null
    private val sharedStripBounds = Rect()
    private var samples: BackdropSamples? = null
    private val consumerBounds = Rect()
    private val bottomEdgePaint = Paint()
    private class TrackedConsumer(
        val view: View,
        var root: LayoutCoordinates,
        var alwaysLive: Boolean,
    ) {
        var useLiveMatrix = alwaysLive
        var positionRevision by mutableLongStateOf(0L)
        val previousToGlobal = Matrix()
        var hasPrevious = false
    }

    private val trackedConsumers = mutableListOf<TrackedConsumer>()
    private val consumerToGlobal = Matrix()
    private var globalToWindowOffset = Offset.Zero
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
    private var windowBackgroundRefreshPending = false
    /** Ignore dirt on the window from an independently moving consumer until it settles. */
    var deferWindowBackgroundInvalidation = false
        set(value) {
            if (field == value) return
            field = value
            if (!value && windowBackgroundRefreshPending && captureEnabled && !closed) source.postInvalidateOnAnimation()
        }
    var chromeMotion: (() -> Boolean)? = null
    var tabMotion: (() -> Boolean)? by mutableStateOf(null)
    // Host scrolling changes the material revision. Only capture and glass UI state gate sampling.
    val isSamplingPaused: Boolean
        get() = closed || !captureEnabled || !ready ||
            chromeMotion?.invoke() == true || tabMotion?.invoke() == true
    val isBorrowingHostRenderNode: Boolean get() = recordedHost != null
    var ready by mutableStateOf(false)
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
        if (!enabled) samples?.clear()
        if (enabled) {
            ready = false
            source.postInvalidateOnAnimation()
        }
        return enabled // The caller can defer this draw until the fresh capture.
    }

    /** Bind the Compose root of a surface whose Android ancestors can move independently. */
    fun trackMovingConsumer(view: View, coordinates: LayoutCoordinates, alwaysLive: Boolean = false) {
        val root = coordinates.findRootCoordinates()
        trackedConsumers.removeAll { it.view !== view && (!it.view.isAttachedToWindow || !it.root.isAttached) }
        val existing = trackedConsumers.firstOrNull { it.view === view }
        if (existing != null) {
            existing.root = root
            existing.alwaysLive = alwaysLive
            if (alwaysLive) existing.useLiveMatrix = true
        } else {
            trackedConsumers += TrackedConsumer(view, root, alwaysLive).apply {
                if (alwaysLive && view.isAttachedToWindow) {
                    view.transformMatrixToGlobal(previousToGlobal)
                    hasPrevious = true
                }
            }
        }
    }

    /** Publish placement before drawing the visible transition, including its landing frame. */
    fun updateMovingConsumerPosition(follow: Boolean) {
        for (consumer in trackedConsumers) {
            if (!consumer.alwaysLive) syncConsumer(consumer, follow)
        }
    }

    /** Publish live ancestor placement for always-tracked surfaces such as the Mini glass. */
    fun syncLiveConsumerPositions() {
        trackedConsumers.removeAll { !it.view.isAttachedToWindow || !it.root.isAttached }
        for (consumer in trackedConsumers) {
            if (consumer.alwaysLive) syncConsumer(consumer, follow = true)
        }
    }

    private fun syncConsumer(consumer: TrackedConsumer, follow: Boolean) {
        val wasFollowing = consumer.useLiveMatrix
        consumer.useLiveMatrix = consumer.alwaysLive || follow
        if (!consumer.useLiveMatrix || !consumer.view.isAttachedToWindow) return
        consumerToGlobal.reset()
        consumer.view.transformMatrixToGlobal(consumerToGlobal)
        if (wasFollowing && consumer.hasPrevious && consumer.previousToGlobal == consumerToGlobal) return
        consumer.previousToGlobal.set(consumerToGlobal)
        consumer.hasPrevious = true
        // Apply now so the capture observers invalidate their draw nodes in this traversal.
        Snapshot.withMutableSnapshot { consumer.positionRevision++ }
    }

    /** Source-local pixels. The strip must cover all consumers and their effect padding. */
    fun setCaptureStrip(strip: Rect?) {
        val cropped = strip?.takeUnless { it.contains(0, 0, source.width, source.height) }
        if (cropped == requestedStrip || (cropped == null && requestedStrip.isEmpty)) return
        if (cropped == null) {
            requestedStrip.setEmpty()
            if (clearSharedStrip()) generation++
        } else requestedStrip.set(cropped)
        if (recordedHost == null || compositeCaptureStrip) source.postInvalidateOnAnimation()
    }

    private fun captureStrip(): Rect? {
        clippedStrip.set(requestedStrip)
        return clippedStrip.takeIf {
            it.intersect(0, 0, source.width, source.height) &&
                !(it.left == 0 && it.top == 0 && it.right == source.width && it.bottom == source.height)
        }
    }

    private fun clearSharedStrip(): Boolean {
        if (sharedStripBounds.isEmpty) return false
        // Existing consumer display lists can finish the frame with this layer.
        // The compositor releases its texture once those lists stop referencing it.
        sharedStripBounds.setEmpty()
        return true
    }

    private fun updateSharedStrip(bounds: Rect?, sourceChanged: Boolean): Boolean {
        if (bounds == null) return clearSharedStrip()
        val layer = sharedStrip ?: RenderNode("AM++ bottom backdrop strip").apply {
            setClipToBounds(true)
            setUseCompositingLayer(true, null)
            sharedStrip = this
        }
        if (bounds == sharedStripBounds && !sourceChanged) return false
        layer.setPosition(bounds.left, bounds.top, bounds.right, bounds.bottom)
        // The layer queue coalesces raster updates to this node. HWUI still walks
        // its display-list children when different consumers reference it.
        traceBackdrop("AM++/source/recordStrip") {
            val canvas = layer.beginRecording()
            try {
                canvas.translate(-bounds.left.toFloat(), -bounds.top.toFloat())
                canvas.drawRenderNode(node)
            } finally { layer.endRecording() }
        }
        sharedStripBounds.set(bounds)
        return true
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
            val windowBackgroundDirty = background != null && root.isDirty &&
                (background !is ColorDrawable || background.isStateful ||
                    background.colorFilter != null || root.backgroundTintList != null)
            if (windowBackgroundDirty && deferWindowBackgroundInvalidation) windowBackgroundRefreshPending = true
            val refreshWindowBackground = !deferWindowBackgroundInvalidation &&
                (windowBackgroundDirty || windowBackgroundRefreshPending)
            val backgroundChanged = root !== recordedRoot || background !== recordedBackground ||
                baseColor != recordedBackgroundColor || solidColor != recordedSolidColor ||
                !backgroundValues.contentEquals(previousBackgroundMatrix) ||
                (background != null && background.bounds != recordedBackgroundBounds) || refreshWindowBackground

            val boundedStrip = if (captureSource === source && (host == null || compositeCaptureStrip)) captureStrip() else null
            val strip = boundedStrip.takeIf { host == null }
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
                bottomEdgePaint.color = baseColor
                recordedSolidColor = solidColor
                backgroundValues.copyInto(previousBackgroundMatrix)
                if (strip == null) recordedStrip.setEmpty() else recordedStrip.set(strip)
                ready = true
                windowBackgroundRefreshPending = false
                recordings++
            }
            val sourceChanged = rebuild || moved || contentDirty
            val sharedChanged = if (compositeCaptureStrip) {
                updateSharedStrip(boundedStrip.takeIf { host != null }, sourceChanged)
            } else false
            if (sourceChanged || sharedChanged) {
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
        globalToWindowOffset = Offset(location[0] - rootOrigin[0], location[1] - rootOrigin[1])
        sourceToWindow.postTranslate(globalToWindowOffset.x, globalToWindowOffset.y)
        rootToWindow.postTranslate(globalToWindowOffset.x, globalToWindowOffset.y)
    }

    private fun updateTargetMatrix(coordinates: LayoutCoordinates): Boolean {
        val consumer = trackedConsumers.firstOrNull {
            coordinates.findRootCoordinates() === it.root
        }
        if (consumer != null) {
            // Read under the capture observer so moving this root dirties only its recordings.
            @Suppress("UNUSED_VARIABLE") val position = consumer.positionRevision
        }
        val useLiveMatrix = consumer != null && consumer.useLiveMatrix
        // Compose's View-to-window matrix can still be cached from before pre-draw.
        fun map(point: Offset) = if (useLiveMatrix) coordinates.localToRoot(point) else coordinates.localToWindow(point)
        val origin = map(Offset.Zero)
        val x = map(Offset(1f, 0f)) - origin
        val y = map(Offset(0f, 1f)) - origin
        targetValues[Matrix.MSCALE_X] = x.x
        targetValues[Matrix.MSKEW_X] = y.x
        targetValues[Matrix.MTRANS_X] = origin.x
        targetValues[Matrix.MSKEW_Y] = x.y
        targetValues[Matrix.MSCALE_Y] = y.y
        targetValues[Matrix.MTRANS_Y] = origin.y
        targetToWindow.setValues(targetValues)
        if (useLiveMatrix) {
            // Read after any island layout in pre-draw. localToRoot includes the Compose layers.
            consumerToGlobal.reset()
            consumer.view.transformMatrixToGlobal(consumerToGlobal)
            targetToWindow.postConcat(consumerToGlobal)
            targetToWindow.postTranslate(globalToWindowOffset.x, globalToWindowOffset.y)
        }
        return consumer != null
    }

    internal fun sharedSamples() = samples ?: BackdropSamples(this).also { samples = it }

    internal fun mapSample(coordinates: LayoutCoordinates, bounds: RectF): Boolean {
        updateTargetMatrix(coordinates)
        if (!recordedSourceToWindow.invert(windowToSource)) return false
        windowToSource.preConcat(targetToWindow)
        windowToSource.mapRect(bounds)
        return bounds.intersect(0f, 0f, node.width.toFloat(), node.height.toFloat())
    }

    /** Both nodes draw in source coordinates, including the strip's RenderNode position. */
    internal fun sampleSource(area: RectF): RenderNode {
        val strip = sharedStrip
        if (strip != null && area.left >= sharedStripBounds.left && area.top >= sharedStripBounds.top &&
            area.right <= sharedStripBounds.right && area.bottom <= sharedStripBounds.bottom) {
            area.set(sharedStripBounds)
            return strip
        }
        return node
    }

    override fun DrawScope.drawBackdrop(
        density: Density,
        coordinates: LayoutCoordinates?,
        layerBlock: (GraphicsLayerScope.() -> Unit)?,
    ) {
        @Suppress("UNUSED_VARIABLE") val frame = generation
        if (!ready || closed || coordinates == null || !coordinates.isAttached) return
        val moving = updateTargetMatrix(coordinates)
        if (!targetToWindow.invert(windowToTarget)) return
        val canvas = drawContext.canvas.nativeCanvas
        check(canvas.isHardwareAccelerated) { "ViewBackdrop cannot render into a software canvas" }
        val save = canvas.save()
        try {
            canvas.concat(windowToTarget)
            canvas.concat(recordedSourceToWindow)
            val strip = sharedStrip?.takeUnless { sharedStripBounds.isEmpty }
            val hasBounds = (strip != null || moving) && canvas.getClipBounds(consumerBounds)
            if (moving && hasBounds && consumerBounds.bottom > node.height) {
                // The bottom surface crosses this edge. Keep its padded blur input opaque
                // outside the source with the same window base color used by the recording.
                canvas.drawRect(consumerBounds.left.toFloat(), node.height.toFloat(),
                    consumerBounds.right.toFloat(), consumerBounds.bottom.toFloat(), bottomEdgePaint)
            }
            // Test the intersected, padded clip in source pixels against the strip.
            if (strip != null && hasBounds && consumerBounds.intersect(0, 0, node.width, node.height) &&
                sharedStripBounds.contains(consumerBounds)) {
                canvas.drawRenderNode(strip)
            } else canvas.drawRenderNode(node)
        } finally { canvas.restoreToCount(save) }
    }

    override fun close() {
        if (closed) return
        closed = true
        samples?.clear()
        samples = null
        observer?.takeIf { it.isAlive }?.removeOnPreDrawListener(this)
        observer = null
        sharedStrip?.let {
            it.discardDisplayList()
            it.setUseCompositingLayer(false, null)
        }
        sharedStrip = null
        sharedStripBounds.setEmpty()
        node.discardDisplayList()
        recordedHost = null
        recordedSource = null
        recordedRoot = null
        recordedBackground = null
        trackedConsumers.clear()
        ready = false
        generation++
    }
}
