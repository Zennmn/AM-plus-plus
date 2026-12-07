package dev.amenhancer.glass

import android.os.Build
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlin.math.pow

@Composable
internal fun rememberGlassTextContrast(
    backdrop: Backdrop,
    enabled: Boolean = true,
    sampleBounds: (() -> Rect)? = null,
    paused: () -> Boolean = { false },
): GlassTextContrast? {
    if (!enabled) return null
    val layer = rememberGraphicsLayer()
    val scope = rememberCoroutineScope()
    val latestPause = rememberUpdatedState(paused)
    val latestBounds = rememberUpdatedState(sampleBounds)
    return remember(layer, scope, backdrop) {
        GlassTextContrast(layer, scope, backdrop as? ViewBackdrop, { latestBounds.value?.invoke() }) { latestPause.value() }
    }
}

/** Read back the first visible material, then wait for motion to settle. */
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
    private var latestRevision = -1L
    private var attemptedRevision = -1L
    private var pendingSince = 0L
    private var materialChangedAt = 0L
    private var wasPaused = false
    private var readback: Job? = null
    private var deferredDraw: Job? = null
    private var drawRequest by mutableIntStateOf(0)

    val sampleMaterial: DrawScope.(Long, DrawScope.() -> Unit) -> Unit = sample@{ revision, paint ->
        // The replay is stable for one draw node. Revisions can repeat across new nodes.
        if (materialReplay !== paint) {
            materialReplay = paint
            latestRevision = -1L
            attemptedRevision = -1L
        }
        if (revision == attemptedRevision) return@sample

        val panel = size
        val face = sampleBounds() ?: Rect(Offset.Zero, panel)
        if (face.width < SAMPLE_SIZE || face.height < SAMPLE_SIZE) return@sample
        val now = SystemClock.uptimeMillis()
        if (revision != latestRevision) {
            if (latestRevision == attemptedRevision) pendingSince = now
            latestRevision = revision
            materialChangedAt = now
        }
        if (isPaused()) {
            wasPaused = true
            deferredDraw?.cancel()
            return@sample
        }
        if (wasPaused) {
            wasPaused = false
            pendingSince = now
            materialChangedAt = now
        }
        val deadline = sampleDeadline()
        if (readback?.isActive == true || now < deadline) {
            drawRequest // The deferred draw samples whichever revision is visible then.
            requestDeferredDraw(deadline)
            return@sample
        }

        drawRequest // Also allow the dispatch-time gate to request a fresh draw.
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
        readback = scope.launch {
            if (materialReplay !== paint || latestRevision != revision) return@launch
            // Touch and scroll can start after the draw recorded the sample.
            if (isPaused() || SystemClock.uptimeMillis() < sampleDeadline()) {
                drawRequest++
                return@launch
            }
            // Invalid pixels can retry on a new revision, without waking a static transparent panel.
            attemptedRevision = revision
            val luminance = try {
                layer.toImageBitmap().readPixels(pixels)
                averageLuminance()
            } catch (_: IllegalStateException) {
                ensureActive()
                null
            }
            ensureActive()
            if (materialReplay !== paint) return@launch
            foreground = luminance?.let {
                // Split near equal black/white contrast, with a gap to prevent flicker.
                val boundary = when (foreground) {
                    Color.Black -> .16
                    Color.White -> .20
                    else -> .18
                }
                if (it >= boundary) Color.Black else Color.White
            }
        }
    }

    private fun isPaused(): Boolean =
        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && backdrop?.isSamplingPaused == true) || paused()

    private fun sampleDeadline(): Long {
        // Native scroll notifications extend the quiet period even past the live-artwork limit.
        val hostQuietAt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            (backdrop?.lastHostMotionAt ?: Long.MIN_VALUE) + QUIET_MS
        } else Long.MIN_VALUE
        val materialQuietAt = if (attemptedRevision == -1L) Long.MIN_VALUE
            else minOf(materialChangedAt + QUIET_MS, pendingSince + MAX_WAIT_MS)
        return maxOf(hostQuietAt, materialQuietAt)
    }

    private fun requestDeferredDraw(deadline: Long) {
        if (deferredDraw?.isActive == true) return
        deferredDraw = scope.launch {
            readback?.join()
            val now = SystemClock.uptimeMillis()
            if (deadline > now) delay(deadline - now)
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
        const val QUIET_MS = 170L
        const val MAX_WAIT_MS = 1000L
        val linear = DoubleArray(256) { channel ->
            val srgb = channel / 255.0
            if (srgb <= .04045) srgb / 12.92 else ((srgb + .055) / 1.055).pow(2.4)
        }
    }
}
