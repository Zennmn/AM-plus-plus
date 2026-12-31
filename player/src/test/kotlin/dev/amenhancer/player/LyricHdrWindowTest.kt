package dev.amenhancer.player

import android.app.Activity
import android.content.pm.ActivityInfo.COLOR_MODE_DEFAULT
import android.content.pm.ActivityInfo.COLOR_MODE_HDR
import android.content.pm.ActivityInfo.COLOR_MODE_WIDE_COLOR_GAMUT
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.Paint
import android.graphics.RuntimeShader
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LyricHdrWindowTest {
    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun bothReferenceRowsTrackTheAvailableRange() {
        val chart = LyricHdrReference(null, "Direct", "Lyrics")
        val out = Bitmap.createBitmap(244, 80, Bitmap.Config.RGBA_F16, true,
            ColorSpace.get(ColorSpace.Named.LINEAR_EXTENDED_SRGB))
        val canvas = object : Canvas(out) { override fun isHardwareAccelerated() = true }
        for (headroom in listOf(3f, 1.7f, 1f, 2f)) {
            chart.drawRow(canvas, true, headroom)
            chart.drawRow(canvas, false, headroom)
            for (y in listOf(34, 60)) {
                for ((i, level) in listOf(1f, 1.5f, 2f, 3f).withIndex()) {
                    assertEquals(minOf(level, headroom), out.getColor(79 + 44 * i, y).red(), .004f)
                }
            }
        }
    }

    @Test fun restoresWindowAndRespectsHostLimitsAndChanges() {
        Robolectric.buildActivity(Activity::class.java).setup().use { activity ->
            val window = activity.get().window
            window.colorMode = COLOR_MODE_WIDE_COLOR_GAMUT
            window.desiredHdrHeadroom = 0f
            requestLyricHdr(window).use {
                assertEquals(COLOR_MODE_HDR, window.colorMode)
                assertEquals(3f, window.desiredHdrHeadroom, .001f)
            }
            assertEquals(COLOR_MODE_WIDE_COLOR_GAMUT, window.colorMode)
            assertEquals(0f, window.desiredHdrHeadroom, 0f)
            requestLyricHdr(window).use { window.colorMode = COLOR_MODE_DEFAULT }
            assertEquals(COLOR_MODE_DEFAULT, window.colorMode)
            assertEquals(0f, window.desiredHdrHeadroom, 0f)
            window.desiredHdrHeadroom = 1f
            requestLyricHdr(window).use { assertEquals(COLOR_MODE_DEFAULT, window.colorMode) }
            window.desiredHdrHeadroom = 1.1f
            requestLyricHdr(window).use {
                assertEquals(1.1f, window.desiredHdrHeadroom, 0f)
                window.desiredHdrHeadroom = 2f
            }
            assertEquals(2f, window.desiredHdrHeadroom, 0f)
            assertEquals(COLOR_MODE_HDR, window.colorMode)
            requestLyricHdr(window).use { assertEquals(2f, window.desiredHdrHeadroom, 0f) }
        }
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun brightArtworkCannotPushOrdinaryLyricsOverWhite() {
        // Run the same blend function as the API 36 xfermode through Skia on a linear F16 target.
        val program = RuntimeShader(LyricHdrBlend + """
            uniform float3 values;
            half4 main(float2 p) {
                return lyricBlend(half4(half3(values.x), values.y), half4(half3(values.z), 1.0));
            }
        """)
        val paint = Paint()
        val out = Bitmap.createBitmap(2, 2, Bitmap.Config.RGBA_F16, true,
            ColorSpace.get(ColorSpace.Named.LINEAR_EXTENDED_SRGB))
        val canvas = object : Canvas(out) { override fun isHardwareAccelerated() = true }
        fun blend(ink: Float, opacity: Float, background: Float): Float {
            program.setFloatUniform("values", ink, opacity, background)
            paint.shader = program
            canvas.drawRect(0f, 0f, 2f, 2f, paint)
            return out.getColor(0, 0).red()
        }
        assertEquals(1f, blend(1f, 1f, .8f), .002f)
        assertEquals(1f, blend(.2f, .2f, .91f), .002f)
        assertEquals(.4f, blend(.2f, .2f, .2f), .002f)
        assertEquals(1.15f, blend(1.15f, 1f, .9f), .006f)
        assertEquals(1.15f, blend(1.15f, 1f, 0f), .006f)
        assertEquals(3f, blend(3f, 1f, .4f), .006f)
        assertEquals(1.05f, blend(.25f, .2f, .9f), .006f)
        assertEquals(1.2f, blend(0f, 0f, 1.2f), .002f)
    }
}
