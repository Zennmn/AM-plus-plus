package dev.amenhancer.player

import android.app.Activity
import android.content.pm.ActivityInfo.COLOR_MODE_DEFAULT
import android.content.pm.ActivityInfo.COLOR_MODE_HDR
import android.content.pm.ActivityInfo.COLOR_MODE_WIDE_COLOR_GAMUT
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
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
    fun hdrArtworkMatchesSrgbAcrossBlurAndShade() {
        // Simulate two blur samples, the feather over the sharp pixel, and the panel's darkening.
        val program = RuntimeShader(LandscapeEdgeBlend + """
            half4 main(float2 p) {
                half t = half(p.x / 256.0);
                half4 sky = half4(fromLinearSrgb(half3(0.603827)), 1.0);
                half4 shadow = half4(fromLinearSrgb(half3(0.010023)), 1.0);
                half4 blur = mix(artwork(shadow), artwork(sky), t);
                if (p.y < 1.0) return blendEdge(blur, shadow);
                if (p.y < 2.0) return blendEdge(blur * 0.5, sky);
                return blendEdge(half4(0.0, 0.0, 0.0, t), sky);
            }
        """)
        val out = Bitmap.createBitmap(256, 3, Bitmap.Config.RGBA_F16, true,
            ColorSpace.get(ColorSpace.Named.LINEAR_EXTENDED_SRGB))
        val canvas = object : Canvas(out) { override fun isHardwareAccelerated() = true }
        canvas.drawPaint(Paint().apply { shader = program })
        for (x in 0 until out.width) {
            val t = (x + .5f) / out.width
            // The input linear levels correspond to 80% and 10% sRGB.
            val blur = .1f + .7f * t
            fun check(row: Int, expected: Float) = assertEquals("pixel $x, $row",
                expected * 255f, Color.red(out.getPixel(x, row)).toFloat(), 1.1f)
            check(0, blur)
            check(1, .4f + .5f * blur)
            check(2, .8f * (1f - t))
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
