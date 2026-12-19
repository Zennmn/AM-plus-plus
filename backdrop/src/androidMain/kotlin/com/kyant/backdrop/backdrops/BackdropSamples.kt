package com.kyant.backdrop.backdrops

import android.graphics.RectF
import android.os.Build
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.GraphicsContext
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.MaterialSampler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.ceil
import kotlin.math.roundToInt

private const val INTERVAL_MS = 160L
private const val QUIET_MS = 45L

fun Backdrop.luminanceSampler(
    sampleBounds: () -> Rect?,
    paused: () -> Boolean,
    onLuminance: (Float) -> Unit,
): MaterialSampler {
    val samples = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && this is ViewBackdrop) {
        sharedSamples()
    } else BackdropSamples(null)
    return samples.Consumer(sampleBounds, paused, onLuminance)
}

/** Main-thread registrations. Only the frozen regions and the shared pixels cross threads. */
internal class BackdropSamples(private val backdrop: ViewBackdrop?) {
    private val consumers = mutableListOf<Consumer>()
    private var layerContext: GraphicsContext? = null
    private var layer: GraphicsLayer? = null
    private var pixels = IntArray(0)
    private var worker: Job? = null
    private var reading = false
    private var changedAt = 0L
    private var nextSampleAt = 0L

    inner class Consumer(
        private val sampleBounds: () -> Rect?,
        private val paused: () -> Boolean,
        val onLuminance: (Float) -> Unit,
    ) : MaterialSampler {
        val region = RectF()
        private val mapped = RectF()
        private var generation = -1L
        private var revision = -1L
        private var bounds: Rect? = null
        private var retry by mutableIntStateOf(0)
        var registration = 0
        var dirty = false
        lateinit var context: GraphicsContext
        var panel = Size.Zero
        var density: Density = Density(1f)
        var direction = LayoutDirection.Ltr
        var replay: (DrawScope.() -> Unit)? = null

        fun isPaused() = backdrop?.isSamplingPaused == true || paused()

        override fun sample(
            scope: DrawScope,
            context: GraphicsContext,
            coordinates: LayoutCoordinates?,
            revision: Long,
            drawSource: DrawScope.() -> Unit,
        ) {
            retry // A pause detected between draws must also observe its end.
            if (isPaused()) return detach()
            val face = sampleBounds()
            val frame = backdrop?.generation ?: revision
            if (this.revision == revision && generation == frame && bounds == face && panel == scope.size) return
            val width = face?.width ?: scope.size.width
            val height = face?.height ?: scope.size.height
            if (width < 8f || height < 8f) return detach()
            val left = face?.left ?: 0f
            val top = face?.top ?: 0f
            mapped.set(left + width * .15f, top + height * .25f, left + width * .85f, top + height * .75f)
            if (backdrop != null) {
                if (coordinates == null || !coordinates.isAttached || !backdrop.mapSample(coordinates, mapped)) {
                    return detach()
                }
            } else {
                replay = drawSource
                density = Density(scope.density, scope.fontScale)
                direction = scope.layoutDirection
            }
            if (this.revision == -1L) consumers.add(this)
            this.context = context
            this.revision = revision
            bounds = face
            panel = scope.size
            if (generation == frame && region == mapped) return
            region.set(mapped)
            generation = frame
            dirty = true
            schedule()
        }

        override fun detach() {
            if (revision == -1L) return
            revision = -1L
            generation = -1L
            registration++
            replay = null
            consumers.remove(this)
            if (!reading) {
                if (consumers.none { it.dirty }) {
                    worker?.cancel()
                    worker = null
                }
                releaseUnusedLayer()
            }
        }

        fun pause() {
            detach()
            retry++
        }
    }

    fun clear() {
        while (consumers.isNotEmpty()) consumers.last().detach()
    }

    private fun releaseUnusedLayer() {
        val context = layerContext ?: return
        if (consumers.any { it.context === context }) return
        context.releaseGraphicsLayer(checkNotNull(layer))
        layer = null
        layerContext = null
    }

    private fun schedule() {
        changedAt = SystemClock.uptimeMillis()
        if (worker?.isCompleted == false) return
        // Dispatch after traversal so separate Compose roots contribute to the same batch.
        worker = CoroutineScope(Dispatchers.Main).launch {
            while (consumers.any { it.dirty }) {
                val wait = minOf(nextSampleAt, changedAt + QUIET_MS) - SystemClock.uptimeMillis()
                if (wait > 0) {
                    delay(wait)
                    continue // Changes during the delay move only the quiet deadline.
                }
                for (i in consumers.indices.reversed()) {
                    if (consumers[i].isPaused()) consumers[i].pause()
                }
                if (consumers.none { it.dirty }) break
                nextSampleAt = SystemClock.uptimeMillis() + INTERVAL_MS
                // Never cancel a running read. Re-registration must wait for its pixels.
                reading = true
                try {
                    readBatch()
                } finally {
                    reading = false
                    releaseUnusedLayer()
                }
            }
        }
    }

    private class Region(val consumer: Consumer, area: RectF, size: IntSize) {
        val registration = consumer.registration
        // Round both edges on the same grid so adjacent regions never share a pixel.
        private val left = ((consumer.region.left - area.left) * size.width / area.width()).roundToInt()
        private val right = ((consumer.region.right - area.left) * size.width / area.width()).roundToInt()
        private val top = ((consumer.region.top - area.top) * size.height / area.height()).roundToInt()
        private val bottom = ((consumer.region.bottom - area.top) * size.height / area.height()).roundToInt()
        var luminance: Float? = null

        fun measure(pixels: IntArray, stride: Int) {
            var weighted = 0.0
            var totalAlpha = 0.0
            for (y in top until bottom) for (x in left until right) {
                val pixel = pixels[y * stride + x]
                val alpha = (pixel ushr 24) / 255.0
                val red = (pixel ushr 16 and 255) / 255.0
                val green = (pixel ushr 8 and 255) / 255.0
                val blue = (pixel and 255) / 255.0
                weighted += alpha * (.2126 * red + .7152 * green + .0722 * blue)
                totalAlpha += alpha
            }
            // Round only the final mean so uniform grey at a threshold stays inside the band.
            if (totalAlpha > 0.0) luminance = (weighted / totalAlpha).toFloat()
        }
    }

    private suspend fun readBatch() {
        val first = consumers.first()
        val area = RectF()
        for (consumer in consumers) {
            area.union(consumer.region)
            consumer.dirty = false
        }
        val source = backdrop?.sampleSource(area)
        // Aim for two pixel centres per axis, bounding the cost of partially clipped controls.
        val size = if (source == null) IntSize(8, 8) else IntSize(
            ceil(2f * area.width() / consumers.minOf { it.region.width() }).toInt().coerceIn(24, 128),
            ceil(2f * area.height() / consumers.minOf { it.region.height() }).toInt().coerceIn(16, 128),
        )
        val batch = consumers.map { Region(it, area, size) }
        try {
            val target = layer ?: first.context.createGraphicsLayer().also {
                layerContext = first.context
                layer = it
            }
            val panel = first.panel
            val replay = first.replay
            target.record(first.density, first.direction, size) {
                withTransform({
                    scale(size.width / area.width(), size.height / area.height(), Offset.Zero)
                    translate(-area.left, -area.top)
                }) {
                    if (source != null) drawContext.canvas.nativeCanvas.drawRenderNode(source)
                    else {
                        val original = drawContext.size
                        drawContext.size = panel
                        try { replay?.invoke(this) } finally { drawContext.size = original }
                    }
                }
            }
            val image = target.toImageBitmap()
            withContext(Dispatchers.Default) {
                val count = size.width * size.height
                if (pixels.size < count) pixels = IntArray(count)
                image.readPixels(pixels)
                for (region in batch) region.measure(pixels, size.width)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IllegalStateException) {
            // Keep the last colour until the next source or region change.
            return
        }
        for (region in batch) {
            val consumer = region.consumer
            if (consumer.registration != region.registration) continue
            if (consumer.isPaused()) consumer.pause()
            else region.luminance?.let(consumer.onLuminance)
        }
    }
}
