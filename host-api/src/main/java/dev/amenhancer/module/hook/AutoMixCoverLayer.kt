package dev.amenhancer.module.hook

import android.annotation.TargetApi
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import dev.amenhancer.module.automix.AutoMixCoverDissolve
import kotlin.math.abs
import kotlin.math.roundToInt

/** Outgoing pixels only. The native card and the shared Compose cover supply their own clip. */
class AutoMixCoverLayer {
    private val area = RectF()
    private val content = RectF(0f, 0f, 1f, 1f)
    private val matrix = Matrix()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val oldSamples = IntArray(16 * 16)
    private var source: Bitmap? = null
    private var generation = 0
    private var paintBitmap: Bitmap? = null
    private var oldLayer: BitmapShader? = null
    private var gpu: CoverShader? = null
    private var mayUseShader = Build.VERSION.SDK_INT >= 33
    private var incomingMs: Long? = null
    private var progress = 0f
    val ready get() = incomingMs != null
    var showing = false
        private set

    /** False retires this layer for the rest of the mix, including equal artwork and timeout. */
    fun update(current: Bitmap?, handoffMs: Long?, nowMs: Long, region: RectF? = null): Boolean {
        if (region != null && region != content) {
            content.set(region)
            area.setEmpty()
        }
        if (handoffMs == null) {
            if (current != null && !isSource(current)) capture(current)
            return true
        }
        if (oldLayer == null) return false
        progress = AutoMixCoverDissolve.progress(handoffMs, incomingMs, nowMs)
        if (progress >= 1f) return false
        if (current != null && !isSource(current) && incomingMs == null) {
            val pixels = readable(current) ?: return false
            if (sameImage(pixels)) return false
            incomingMs = nowMs
            source = null
        }
        if (incomingMs != null && current == null) return false
        showing = current == null || !isSource(current)
        return true
    }

    private fun capture(bitmap: Bitmap) {
        source = bitmap
        generation = bitmap.generationId
        val pixels = readable(bitmap)
        paintBitmap = pixels?.let {
            val scale = minOf(1f, 768f / maxOf(it.width, it.height))
            if (scale < 1f) Bitmap.createScaledBitmap(it,
                (it.width * scale).roundToInt().coerceAtLeast(1),
                (it.height * scale).roundToInt().coerceAtLeast(1), true)
            else if (it === bitmap) it.copy(Bitmap.Config.ARGB_8888, false) else it
        }?.let { scaled ->
            if (scaled.config == Bitmap.Config.ARGB_8888) scaled else scaled.copy(Bitmap.Config.ARGB_8888, false)
        }
        oldLayer = paintBitmap?.let { BitmapShader(it, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) }
        pixels?.let { for (index in oldSamples.indices) oldSamples[index] = sample(it, index) }
    }

    private fun isSource(bitmap: Bitmap) = source === bitmap && generation == bitmap.generationId

    private fun readable(bitmap: Bitmap): Bitmap? {
        if (bitmap.config != Bitmap.Config.HARDWARE) return bitmap
        val scale = minOf(1f, 768f / maxOf(bitmap.width, bitmap.height))
        val small = Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).roundToInt().coerceAtLeast(1),
            (bitmap.height * scale).roundToInt().coerceAtLeast(1), true)
        return if (small.config == Bitmap.Config.HARDWARE) small.copy(Bitmap.Config.ARGB_8888, false) else small
    }

    private fun sameImage(bitmap: Bitmap): Boolean {
        var difference = 0
        for (index in oldSamples.indices) {
            val a = oldSamples[index]
            val b = sample(bitmap, index)
            for (shift in 0..24 step 8) difference += abs((a ushr shift and 255) - (b ushr shift and 255))
        }
        return difference <= oldSamples.size * 4 * 3 // tolerate a different decode size of the same art
    }

    private fun sample(bitmap: Bitmap, index: Int): Int =
        bitmap.getPixel((index % 16 * 2 + 1) * bitmap.width / 32, (index / 16 * 2 + 1) * bitmap.height / 32)

    fun close() {
        // A hardware display list may still reference the private copy. Drop all owners together.
        showing = false
        incomingMs = null
        source = null
        paintBitmap = null
        oldLayer = null
        paint.shader = null
        gpu = null
    }

    fun draw(canvas: Canvas, left: Float, top: Float, right: Float, bottom: Float, radius: Float) {
        val old = oldLayer ?: return
        val resized = area.left != left || area.top != top || area.right != right || area.bottom != bottom
        if (resized) {
            area.set(left, top, right, bottom)
            val bitmap = checkNotNull(paintBitmap)
            val scale = maxOf(area.width() / (bitmap.width * content.width()),
                area.height() / (bitmap.height * content.height()))
            matrix.setScale(scale, scale)
            matrix.postTranslate(area.centerX() - bitmap.width * scale * content.centerX(),
                area.centerY() - bitmap.height * scale * content.centerY())
            old.setLocalMatrix(matrix)
        }
        if (Build.VERSION.SDK_INT >= 33 && mayUseShader && canvas.isHardwareAccelerated) {
            try {
                if (resized) gpu?.bind(old)
                val shader = gpu ?: CoverShader(old).also { gpu = it }
                shader.draw(canvas, area, radius, progress)
                return
            } catch (_: RuntimeException) {
                mayUseShader = false
                gpu = null
            }
        }
        paint.shader = old
        paint.alpha = (255 * AutoMixCoverDissolve.crossfadeOpacity(progress)).roundToInt()
        canvas.drawRoundRect(area, radius, radius, paint)
    }
}

@TargetApi(33)
private class CoverShader(old: BitmapShader) {
    private val shader = RuntimeShader("""
        uniform shader oldCover;
        $AUTO_MIX_COVER_CURVE
        half4 main(float2 xy) {
            return dissolve(oldCover.eval(xy));
        }
    """.trimIndent())
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = this@CoverShader.shader }

    init { bind(old) }

    fun bind(old: BitmapShader) { shader.setInputShader("oldCover", old) }

    fun draw(canvas: Canvas, area: RectF, radius: Float, progress: Float) {
        shader.setFloatUniform("curve", AutoMixCoverDissolve.threshold(progress), AutoMixCoverDissolve.feather / 2f,
            AutoMixCoverDissolve.fade(progress), AutoMixCoverDissolve.highlight(progress))
        canvas.drawRoundRect(area, radius, radius, paint)
    }
}

const val AUTO_MIX_COVER_CURVE = """
    uniform float4 curve;
    half4 dissolve(half4 old) {
        float3 color = float3(old.rgb) / max(float(old.a), 0.001);
        float luma = dot(color, float3(0.299, 0.587, 0.114));
        float keep = smoothstep(curve.x - curve.y, curve.x + curve.y, luma) * curve.z;
        half3 light = mix(old.rgb, half3(old.a), half(curve.w * luma));
        return half4(light, old.a) * half(keep);
    }
"""
