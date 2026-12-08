package dev.amenhancer.module.hook

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import dev.amenhancer.module.i18n.ModuleText
import kotlin.math.roundToInt

private const val BREATH_CYCLE_MS = 2_200L
private const val SWEEP_DUTY = 0.78f

/** The native binding keeps the real text, measurement and click target while this label is drawn. */
internal class AutoMixQualityOverlay(
    private val row: ViewGroup,
    private val pill: View,
    private val text: TextView,
    private val iconOnly: View,
) : Drawable() {
    private val pillAlpha = FragmentNativeAlphaLease({ pill.alpha }, { pill.alpha = it })
    private val iconAlpha = FragmentNativeAlphaLease({ iconOnly.alpha }, { iconOnly.alpha = it })
    private val label = ModuleText.AUTO_MIX_MIXING.text(locale = text.resources.configuration.locales[0])
    private val paint = Paint(text.paint).apply { textAlign = Paint.Align.CENTER }
    private val metrics = Paint.FontMetrics()
    private val shaderMatrix = Matrix()
    private var sweepShader: LinearGradient? = null
    private var cachedNative = 0
    private var cachedBandWidth = 0f
    private var sweepFraction = 0f

    init { row.overlay.add(this) }

    fun update(elapsedMs: Long) {
        if (pillAlpha.factor == 1f || pill.alpha != 0f) pillAlpha.hide(true)
        if (iconAlpha.factor == 1f || iconOnly.alpha != 0f) iconAlpha.hide(true)
        val cyclePhase = (elapsedMs.coerceAtLeast(0L) % BREATH_CYCLE_MS).toFloat() / BREATH_CYCLE_MS
        sweepFraction = (cyclePhase / SWEEP_DUTY).coerceIn(0f, 1f)
        setBounds(0, 0, row.width, row.height)
        invalidateSelf()
    }

    fun close() {
        row.overlay.remove(this)
        pillAlpha.scale(1f)
        iconAlpha.scale(1f)
    }

    override fun draw(canvas: Canvas) {
        paint.set(text.paint)
        paint.textAlign = Paint.Align.CENTER
        paint.style = Paint.Style.FILL
        val native = text.currentTextColor
        val rgb = native and 0x00ffffff
        val dimAlpha = (native ushr 24).coerceIn(130, 165)
        val dimColor = (dimAlpha shl 24) or rgb
        val textWidth = paint.measureText(label)
        val centerX = row.width / 2f
        if (textWidth > 0f) {
            val bandWidth = textWidth * 1.15f
            val shader = sweepShader?.takeIf { cachedNative == native && cachedBandWidth == bandWidth } ?: run {
                val midAlpha = ((dimAlpha + 255) / 2f).roundToInt()
                val midColor = (midAlpha shl 24) or rgb
                val peakColor = (0xff shl 24) or rgb
                LinearGradient(
                    0f, 0f, bandWidth, 0f,
                    intArrayOf(dimColor, midColor, peakColor, midColor, dimColor),
                    floatArrayOf(0f, 0.28f, 0.50f, 0.72f, 1f),
                    Shader.TileMode.CLAMP,
                ).also {
                    sweepShader = it
                    cachedNative = native
                    cachedBandWidth = bandWidth
                }
            }
            val left = centerX - textWidth / 2f
            val sweepCenter = left - bandWidth * 0.55f + (textWidth + bandWidth * 1.10f) * sweepFraction
            shaderMatrix.setTranslate(sweepCenter - bandWidth * 0.5f, 0f)
            shader.setLocalMatrix(shaderMatrix)
            paint.color = Color.WHITE
            paint.shader = shader
        } else {
            paint.shader = null
            paint.color = dimColor
        }
        val baseline = if (pill.visibility == View.VISIBLE && text.isLaidOut && text.baseline >= 0) {
            (pill.top + text.top + text.baseline).toFloat()
        } else {
            paint.getFontMetrics(metrics)
            val line = if (text.includeFontPadding) metrics.top + metrics.bottom else metrics.ascent + metrics.descent
            (row.height - line) / 2f
        }
        canvas.drawText(label, centerX, baseline, paint)
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit
    @Deprecated("Drawable opacity is advisory")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
