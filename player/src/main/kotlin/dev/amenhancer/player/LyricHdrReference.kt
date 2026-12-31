package dev.amenhancer.player

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RuntimeShader
import androidx.annotation.RequiresApi
import androidx.compose.runtime.FloatState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.nativeCanvas
import java.util.Locale

/** The two rows straddle the actual lyric additive layer. No extra surface or input target. */
@RequiresApi(33)
internal class LyricHdrReference(
    private val ratio: FloatState?,
    private val directLabel: String,
    private val lyricsLabel: String,
) {
    private val background = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xffd6d6d6.toInt()
        textSize = 11f
        textAlign = Paint.Align.CENTER
    }
    private val targets = floatArrayOf(1f, 1.5f, 2f, 3f)
    private val labels = arrayOf("1×", "1.5×", "2×", "3×")
    private val white = Paint().apply { color = Color.WHITE }
    private val light = RuntimeShader("""
        uniform float level;
        half4 main(float2 p) {
            return half4(fromLinearSrgb(half3(level)), 1.0);
        }
    """.trimIndent())
    private val swatch = Paint()
    private var lastRatio = 0f
    private var readout = ""

    val outside = Modifier.layer(direct = true)
    val inside = Modifier.layer(direct = false)

    private fun Modifier.layer(direct: Boolean) = drawWithContent {
        val canvas = drawContext.canvas.nativeCanvas
        val scale = minOf(density, size.width / 260f, size.height / 100f)
        if (!canvas.isHardwareAccelerated || scale <= 0f) {
            drawContent()
            return@drawWithContent
        }
        val left = (size.width - 244f * scale) * .5f
        val top = 8f * scale
        // Start with a black destination so that an animated album cannot brighten the samples.
        if (direct) canvas.drawRoundRect(left, top, left + 244f * scale, top + 80f * scale,
            12f * scale, 12f * scale, background)
        drawContent()
        val saved = canvas.save()
        canvas.translate(left, top)
        canvas.scale(scale, scale)
        if (!direct) canvas.drawRoundRect(0f, 0f, 244f, 80f, 12f, 12f, background)
        drawRow(canvas, direct, ratio?.floatValue ?: 1f)
        canvas.restoreToCount(saved)
    }

    internal fun drawRow(canvas: Canvas, direct: Boolean, available: Float) {
        val y = if (direct) 34f else 60f
        if (direct) {
            if (lastRatio != available) {
                readout = String.format(Locale.ROOT, "%.2f×", available)
                lastRatio = available
            }
            canvas.drawText(readout, 31f, 15f, text)
        }
        canvas.drawText(if (direct) directLabel else lyricsLabel, 31f, y + 4f, text)
        for (i in targets.indices) {
            val x = 79f + 44f * i
            if (direct) canvas.drawText(labels[i], x, 15f, text)
            // The first column is a genuine SDR white drawn without an HDR shader.
            val level = minOf(targets[i], available)
            val paint = if (level <= 1f) white else {
                light.setFloatUniform("level", level)
                swatch.shader = light
                swatch
            }
            canvas.drawRect(x - 15f, y - 9f, x + 15f, y + 9f, paint)
        }
    }
}
