package dev.amenhancer.module.hook

import android.annotation.TargetApi
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import dev.amenhancer.module.automix.AutoMixCoverDissolve
import kotlin.math.abs
import kotlin.math.roundToInt

/** The live card continues rendering the incoming image underneath this outgoing-only layer. */
internal class AutoMixCoverOverlay(
    private val card: ViewGroup,
    private val image: ImageView,
    private val video: TextureView,
) : Drawable(), View.OnAttachStateChangeListener {
    private val outline = Outline()
    private val outlineRect = Rect()
    private val area = RectF()
    private val matrix = Matrix()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val oldSamples = IntArray(16 * 16)
    private var source: Bitmap? = null
    private var generation = 0
    private var paintBitmap: Bitmap? = null
    private var oldLayer: BitmapShader? = null
    private var gpu: CoverShader? = null
    private var mayUseShader = Build.VERSION.SDK_INT >= 33
    private var installed = false
    private var incomingMs: Long? = null
    private var radius = 0f
    private var progress = 0f

    init { card.addOnAttachStateChangeListener(this) }

    /** Called within the owning pane's pre-draw. Snapshot work happens only on image changes. */
    fun update(handoffMs: Long?, nowMs: Long): Boolean {
        if (!card.isAttachedToWindow || !card.isShown || card.alpha <= .05f ||
            (video.isShown && video.alpha > .01f)) return false
        val current = (image.drawable as? BitmapDrawable)?.bitmap?.takeIf {
            image.isShown && image.alpha >= .99f && !it.isRecycled && it.width >= 32 && it.height >= 32
        }
        if (handoffMs == null) {
            if (current != null && !isSource(current)) capture(current)
            return true
        }
        val old = oldLayer ?: return false
        progress = AutoMixCoverDissolve.progress(handoffMs, incomingMs, nowMs)
        if (progress >= 1f) return false
        if (current != null && !isSource(current) && incomingMs == null) {
            val pixels = readable(current) ?: return false
            if (sameImage(pixels)) return false
            incomingMs = nowMs
            source = null
        }
        if (incomingMs != null && current == null) return false
        // Until the native image starts changing, the unchanged card is already the hold frame.
        if (current != null && isSource(current)) return true

        val provider = card.outlineProvider ?: return false
        outline.setEmpty()
        provider.getOutline(card, outline)
        if (!outline.getRect(outlineRect) || outlineRect.isEmpty) return false
        radius = outline.radius
        if (!installed || bounds != outlineRect) {
            setBounds(outlineRect)
            area.set(outlineRect)
            val bitmap = checkNotNull(paintBitmap)
            val scale = maxOf(area.width() / bitmap.width, area.height() / bitmap.height)
            matrix.setScale(scale, scale)
            matrix.postTranslate(area.centerX() - bitmap.width * scale / 2f,
                area.centerY() - bitmap.height * scale / 2f)
            old.setLocalMatrix(matrix)
            gpu = null
        }
        if (!installed) {
            card.overlay.add(this)
            installed = true
        }
        invalidateSelf()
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
        }
        oldLayer = paintBitmap?.let { BitmapShader(it, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) }
        pixels?.let { for (index in oldSamples.indices) oldSamples[index] = sample(it, index) }
    }

    private fun isSource(bitmap: Bitmap) = source === bitmap && generation == bitmap.generationId

    private fun readable(bitmap: Bitmap) =
        if (bitmap.config == Bitmap.Config.HARDWARE) bitmap.copy(Bitmap.Config.ARGB_8888, false) else bitmap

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
        card.removeOnAttachStateChangeListener(this)
        releaseLayer()
    }

    private fun releaseLayer() {
        if (installed) card.overlay.remove(this)
        installed = false
        source = null
        paintBitmap = null
        oldLayer = null
        paint.shader = null
        gpu = null
    }

    override fun onViewAttachedToWindow(v: View) = Unit
    override fun onViewDetachedFromWindow(v: View) = releaseLayer()

    override fun draw(canvas: Canvas) {
        val old = oldLayer ?: return
        if (Build.VERSION.SDK_INT >= 33 && mayUseShader && canvas.isHardwareAccelerated) {
            try {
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

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit
    @Deprecated("Drawable opacity is advisory")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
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

    init { shader.setInputShader("oldCover", old) }

    fun draw(canvas: Canvas, area: RectF, radius: Float, progress: Float) {
        shader.setFloatUniform("curve", AutoMixCoverDissolve.threshold(progress), AutoMixCoverDissolve.feather / 2f,
            AutoMixCoverDissolve.fade(progress), AutoMixCoverDissolve.highlight(progress))
        canvas.drawRoundRect(area, radius, radius, paint)
    }
}

internal const val AUTO_MIX_COVER_CURVE = """
    uniform float4 curve;
    half4 dissolve(half4 old) {
        float3 color = float3(old.rgb) / max(float(old.a), 0.001);
        float luma = dot(color, float3(0.299, 0.587, 0.114));
        float keep = smoothstep(curve.x - curve.y, curve.x + curve.y, luma) * curve.z;
        half3 light = mix(old.rgb, half3(old.a), half(curve.w * luma));
        return half4(light, old.a) * half(keep);
    }
"""
