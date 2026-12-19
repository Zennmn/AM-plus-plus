package dev.amenhancer.glass

import android.os.Build
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.unit.IntSize
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.ViewBackdrop
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.pow

@Composable
internal fun rememberGlassTextContrast(
    backdrop: Backdrop,
    enabled: Boolean = true,
    sampleBounds: (() -> Rect)? = null,
    paused: () -> Boolean = { false },
): GlassTextContrast? {
    if (!enabled) return null
    return key(backdrop) {
        val layer = rememberGraphicsLayer()
        val scope = rememberCoroutineScope()
        val latestPause = rememberUpdatedState(paused)
        val latestBounds = rememberUpdatedState(sampleBounds)
        remember(layer, scope) {
            GlassTextContrast(layer, scope, backdrop as? ViewBackdrop, { latestBounds.value?.invoke() }) { latestPause.value() }
        }
    }
}

/** Sample changed material at most once per interval, including during host scrolling. */
internal class GlassTextContrast(
    private val layer: GraphicsLayer,
    private val scope: CoroutineScope,
    private val backdrop: ViewBackdrop?,
    private val sampleBounds: () -> Rect?,
    private val paused: () -> Boolean,
) {
    var foreground by mutableStateOf<Color?>(null)
        private set
    private val pixels = IntArray(SAMPLE_SIZE * SAMPLE_SIZE)
    private var materialReplay: (DrawScope.() -> Unit)? = null
    private var attemptedRevision = -1L
    private var nextSampleAt = 0L
    private var readback: Job? = null
    private var deferredDraw: Job? = null
    private var drawRequest by mutableIntStateOf(0)

    val sampleMaterial: DrawScope.(Long, DrawScope.() -> Unit) -> Unit = sample@{ revision, paint ->
        // The replay is stable for one draw node. Revisions can repeat across new nodes.
        if (materialReplay !== paint) {
            readback?.cancel()
            materialReplay = paint
            attemptedRevision = -1L
        }
        // A cancelled readPixels can still own the array until its worker returns.
        val reading = readback?.isCompleted == false
        if (!reading && revision == attemptedRevision) return@sample
        if (isPaused()) {
            if (reading) {
                readback?.cancel()
                attemptedRevision = -1L
            }
            deferredDraw?.cancel()
            return@sample
        }
        drawRequest // Observe both deferred draws and pauses detected outside the draw pass.
        if (revision == attemptedRevision) return@sample
        val panel = size
        val face = sampleBounds() ?: Rect(Offset.Zero, panel)
        if (face.width < SAMPLE_SIZE || face.height < SAMPLE_SIZE) return@sample
        if (reading || SystemClock.uptimeMillis() < nextSampleAt) {
            requestDeferredDraw()
            return@sample
        }

        deferredDraw?.cancel()
        layer.record(this, layoutDirection, IntSize(SAMPLE_SIZE, SAMPLE_SIZE)) {
            val sampleSize = size
            // Replay the middle of the panel into the tiny target, clear of rounded edges.
            withTransform({
                scale(sampleSize.width / (face.width * .7f), sampleSize.height / (face.height * .5f), Offset.Zero)
                translate(-face.left - face.width * .15f, -face.top - face.height * .25f)
            }) {
                drawContext.size = panel
                try {
                    paint()
                } finally {
                    drawContext.size = sampleSize
                }
            }
        }
        attemptedRevision = revision
        readback = scope.launch {
            if (pausedDuringReadback()) return@launch
            nextSampleAt = SystemClock.uptimeMillis() + SAMPLE_INTERVAL_MS
            val luminance = try {
                val image = layer.toImageBitmap()
                withContext(Dispatchers.Default) {
                    image.readPixels(pixels)
                    averageLuminance()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: IllegalStateException) {
                // A failed snapshot waits for new material just like a transparent sample.
                null
            }
            ensureActive()
            if (pausedDuringReadback() || luminance == null) return@launch
            // Split near equal black/white contrast, with a gap to prevent flicker.
            val boundary = when (foreground) {
                Color.Black -> .16
                Color.White -> .20
                else -> .18
            }
            foreground = if (luminance >= boundary) Color.Black else Color.White
        }
    }

    private fun isPaused(): Boolean =
        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && backdrop?.isSamplingPaused == true) || paused()

    private fun pausedDuringReadback(): Boolean {
        if (!isPaused()) return false
        attemptedRevision = -1L
        drawRequest++ // Observe the pause in draw so its end wakes even an unchanged revision.
        return true
    }

    private fun requestDeferredDraw() {
        if (deferredDraw?.isActive == true) return
        deferredDraw = scope.launch {
            // One draw will see the latest revision, however many arrived during readback.
            readback?.join()
            delay(nextSampleAt - SystemClock.uptimeMillis())
            drawRequest++
        }
    }

    private fun averageLuminance(): Double? {
        var total = 0.0
        var opaque = 0
        for (pixel in pixels) {
            if (pixel ushr 24 < 250) continue
            total += .2126 * linear[pixel ushr 16 and 255] +
                .7152 * linear[pixel ushr 8 and 255] + .0722 * linear[pixel and 255]
            opaque++
        }
        return if (opaque >= pixels.size * 3 / 4) total / opaque else null
    }

    private companion object {
        const val SAMPLE_SIZE = 8
        const val SAMPLE_INTERVAL_MS = 150L
        val linear = DoubleArray(256) { channel ->
            val srgb = channel / 255.0
            if (srgb <= .04045) srgb / 12.92 else ((srgb + .055) / 1.055).pow(2.4)
        }
    }
}
