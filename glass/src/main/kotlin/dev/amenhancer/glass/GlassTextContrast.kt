package dev.amenhancer.glass

import android.os.Build
import android.os.SystemClock
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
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
import androidx.compose.ui.graphics.lerp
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

@Composable
internal fun rememberGlassTextContrast(
    backdrop: Backdrop,
    isDark: Boolean,
    enabled: Boolean = true,
    sampleBounds: (() -> Rect)? = null,
    paused: () -> Boolean = { false },
): GlassTextContrast? {
    if (!enabled) return null
    return key(backdrop, isDark) {
        val layer = rememberGraphicsLayer()
        val scope = rememberCoroutineScope()
        val latestPause = rememberUpdatedState(paused)
        val latestBounds = rememberUpdatedState(sampleBounds)
        remember(layer, scope) {
            GlassTextContrast(layer, scope, backdrop as? ViewBackdrop, isDark,
                { latestBounds.value?.invoke() }, { latestPause.value() })
        }
    }
}

/** Sample the raw background at most once per interval, including during host scrolling. */
internal class GlassTextContrast(
    private val layer: GraphicsLayer,
    private val scope: CoroutineScope,
    private val backdrop: ViewBackdrop?,
    private val isDark: Boolean,
    private val sampleBounds: () -> Rect?,
    private val paused: () -> Boolean,
) {
    private var targetDark by mutableStateOf<Boolean?>(null)
    private val appearance = Animatable(if (isDark) 1f else 0f)
    val darkFraction: () -> Float = { appearance.value.coerceIn(0f, 1f) }
    val foreground: Color? get() = targetDark?.let { lerp(Color.Black, Color.White, darkFraction()) }
    val nativeForeground: Color? get() = targetDark?.let { if (it) Color.White else Color.Black }

    private val pixels = IntArray(SAMPLE_SIZE * SAMPLE_SIZE)
    private var sourceReplay: (DrawScope.() -> Unit)? = null
    private var attemptedBounds: Rect? = null
    private var attemptedRevision = -1L
    private var nextSampleAt = 0L
    private var readback: Job? = null
    private var deferredDraw: Job? = null
    private var drawRequest by mutableIntStateOf(0)

    val sampleMaterial: DrawScope.(Long, DrawScope.() -> Unit) -> Unit = sample@{ revision, paint ->
        // The replay is stable for one draw node. Revisions can repeat across new nodes.
        if (sourceReplay !== paint) {
            readback?.cancel()
            sourceReplay = paint
            attemptedRevision = -1L
        }
        // A cancelled readPixels can still own the array until its worker returns.
        val reading = readback?.isCompleted == false
        // A menu can switch sampling regions without changing its reserved capture.
        val bounds = sampleBounds()
        val unchanged = revision == attemptedRevision && bounds == attemptedBounds
        if (!reading && unchanged) return@sample
        if (isPaused()) {
            if (reading) {
                readback?.cancel()
                attemptedRevision = -1L
            }
            deferredDraw?.cancel()
            return@sample
        }
        drawRequest // Observe both deferred draws and pauses detected outside the draw pass.
        if (unchanged) return@sample
        val panel = size
        val face = bounds ?: Rect(Offset.Zero, panel)
        if (face.width < SAMPLE_SIZE || face.height < SAMPLE_SIZE) return@sample
        if (reading || SystemClock.uptimeMillis() < nextSampleAt) {
            requestDeferredDraw()
            return@sample
        }

        deferredDraw?.cancel()
        layer.record(this, layoutDirection, IntSize(SAMPLE_SIZE, SAMPLE_SIZE)) {
            val sampleSize = size
            // Draw the raw panel centre directly into the tiny target.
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
        attemptedBounds = bounds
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
                // A failed snapshot waits for a changed background just like a transparent sample.
                null
            }
            ensureActive()
            if (pausedDuringReadback() || luminance == null) return@launch
            val previous = targetDark ?: isDark
            val dark = when {
                luminance < (if (isDark) .6f else .2f) -> true
                luminance > (if (isDark) .9f else .5f) -> false
                else -> previous
            }
            targetDark = dark
            // Keep the spring independent of the readback job and its throttle.
            if (dark != previous) scope.launch {
                appearance.animateTo(if (dark) 1f else 0f,
                    spring(dampingRatio = 1f, stiffness = 157.91367f, visibilityThreshold = .001f))
            }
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

    private fun averageLuminance(): Float? {
        // Round only the final mean so uniform grey at a threshold stays inside the band.
        var weighted = 0.0
        var totalAlpha = 0.0
        for (pixel in pixels) {
            val alpha = (pixel ushr 24) / 255.0
            val red = (pixel ushr 16 and 255) / 255.0
            val green = (pixel ushr 8 and 255) / 255.0
            val blue = (pixel and 255) / 255.0
            weighted += alpha * (.2126 * red + .7152 * green + .0722 * blue)
            totalAlpha += alpha
        }
        return if (totalAlpha > 0.0) (weighted / totalAlpha).toFloat() else null
    }

    private companion object {
        const val SAMPLE_SIZE = 8
        const val SAMPLE_INTERVAL_MS = 50L
    }
}
