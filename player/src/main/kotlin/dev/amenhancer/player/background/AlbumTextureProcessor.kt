package dev.amenhancer.player.background

import android.graphics.Bitmap
import android.graphics.Color
import androidx.core.graphics.ColorUtils
import androidx.compose.ui.geometry.Rect
import dev.amenhancer.player.WholeArtwork
import kotlin.math.roundToInt

internal object AlbumTextureProcessor {
    const val Side = 32
    private const val MAX_RED_SATURATION = 0.6f
    private const val MAX_RED_LUMINANCE = 0.16

    fun processVariants(bitmap: Bitmap, content: Rect = WholeArtwork): Pair<Bitmap, Bitmap>? {
        // Keep a little more spatial detail behind lyrics. Both endpoints come from
        // the same color treatment and can be interpolated in the source texture.
        val lyricsTexture = soften(prepareTexture(bitmap, content) ?: return null, passes = 2)
        val artworkTexture = soften(
            checkNotNull(lyricsTexture.copy(Bitmap.Config.ARGB_8888, false)),
            passes = 2,
        )
        return artworkTexture to lyricsTexture
    }

    private fun soften(bitmap: Bitmap, passes: Int): Bitmap {
        var texture = bitmap
        repeat(passes) { texture = stackBlur(texture, 2) }
        return texture
    }

    private fun prepareTexture(bitmap: Bitmap, content: Rect): Bitmap? {
        val w = Side
        val h = Side
        val scaled = if (content == WholeArtwork) Bitmap.createScaledBitmap(bitmap, w, h, true) else {
            val crop = android.graphics.Rect(
                (content.left * bitmap.width).roundToInt(), (content.top * bitmap.height).roundToInt(),
                (content.right * bitmap.width).roundToInt(), (content.bottom * bitmap.height).roundToInt(),
            )
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
                android.graphics.Canvas(it).drawBitmap(bitmap, crop, android.graphics.Rect(0, 0, w, h),
                    android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
            }
        }
        // Scaling a hardware bitmap can still return hardware storage (or the input itself).
        val readable = if (scaled.config == Bitmap.Config.HARDWARE) {
            checkNotNull(scaled.copy(Bitmap.Config.ARGB_8888, false))
        } else scaled
        val pixels = IntArray(w * h)
        readable.getPixels(pixels, 0, w, 0, 0, w, h)
        // Empty media metadata can contain a transparent placeholder.
        if (pixels.none { Color.alpha(it) != 0 }) return null

        val hsl = FloatArray(3)
        // Only vivid reds and rose hues need correction. All other colors retain
        // the original AMLL pipeline, including its final integer truncation.
        for (i in pixels.indices) {
            val source = pixels[i]
            val original = processColor(source, saturation = 3f)
            ColorUtils.colorToHSL(source, hsl)
            val strength = redCorrectionStrength(hsl[0], hsl[1])
            if (strength == 0f) {
                pixels[i] = original
                continue
            }

            ColorUtils.colorToHSL(processColor(source, saturation = 1.25f), hsl)
            hsl[1] = hsl[1].coerceAtMost(MAX_RED_SATURATION)
            val softened = ColorUtils.HSLToColor(hsl)
            var lowerScale = 0f
            var upperScale = 1f
            var scale = 1f
            if (ColorUtils.calculateLuminance(softened) > MAX_RED_LUMINANCE) {
                repeat(10) {
                    val candidateScale = (lowerScale + upperScale) * 0.5f
                    val candidate = Color.rgb(
                        (Color.red(softened) * candidateScale).toInt(),
                        (Color.green(softened) * candidateScale).toInt(),
                        (Color.blue(softened) * candidateScale).toInt(),
                    )
                    if (ColorUtils.calculateLuminance(candidate) <= MAX_RED_LUMINANCE) {
                        lowerScale = candidateScale
                    } else {
                        upperScale = candidateScale
                    }
                }
                scale = lowerScale
            }
            pixels[i] = Color.argb(
                Color.alpha(source),
                (Color.red(original) + (Color.red(softened) * scale - Color.red(original)) * strength).toInt(),
                (Color.green(original) + (Color.green(softened) * scale - Color.green(original)) * strength).toInt(),
                (Color.blue(original) + (Color.blue(softened) * scale - Color.blue(original)) * strength).toInt(),
            )
        }

        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, w, 0, 0, w, h)
        }
    }

    private fun redCorrectionStrength(hue: Float, saturation: Float): Float {
        val hueWeight = when {
            hue <= 10f || hue >= 320f -> 1f
            hue < 25f -> smoothStep((25f - hue) / 15f)
            hue > 300f -> smoothStep((hue - 300f) / 20f)
            else -> 0f
        }
        return hueWeight * smoothStep((saturation - 0.35f) / 0.3f)
    }

    private fun smoothStep(value: Float): Float {
        val t = value.coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun processColor(color: Int, saturation: Float): Int {
        var r = (Color.red(color) - 128f) * 0.4f + 128f
        var g = (Color.green(color) - 128f) * 0.4f + 128f
        var b = (Color.blue(color) - 128f) * 0.4f + 128f
        val gray = r * 0.3f + g * 0.59f + b * 0.11f
        r = gray * (1f - saturation) + r * saturation
        g = gray * (1f - saturation) + g * saturation
        b = gray * (1f - saturation) + b * saturation
        r = ((r - 128f) * 1.7f + 128f) * 0.75f
        g = ((g - 128f) * 1.7f + 128f) * 0.75f
        b = ((b - 128f) * 1.7f + 128f) * 0.75f
        return Color.argb(
            Color.alpha(color),
            r.toInt().coerceIn(0, 255),
            g.toInt().coerceIn(0, 255),
            b.toInt().coerceIn(0, 255),
        )
    }

    private fun stackBlur(bitmap: Bitmap, radius: Int): Bitmap {
        val w = bitmap.width
        val h = bitmap.height
        val src = IntArray(w * h)
        bitmap.getPixels(src, 0, w, 0, 0, w, h)

        val r = radius.coerceAtLeast(1)
        val window = r * 2 + 1
        val invSize = 1f / window

        // Horizontal pass — float accumulation, no integer truncation
        val hR = FloatArray(w * h)
        val hG = FloatArray(w * h)
        val hB = FloatArray(w * h)
        val hA = FloatArray(w * h)

        for (y in 0 until h) {
            for (x in 0 until w) {
                var rr = 0f; var gg = 0f; var bb = 0f; var aa = 0f
                for (kx in -r..r) {
                    val sx = (x + kx).coerceIn(0, w - 1)
                    val pixel = src[y * w + sx]
                    rr += Color.red(pixel).toFloat()
                    gg += Color.green(pixel).toFloat()
                    bb += Color.blue(pixel).toFloat()
                    aa += Color.alpha(pixel).toFloat()
                }
                val idx = y * w + x
                hR[idx] = rr * invSize
                hG[idx] = gg * invSize
                hB[idx] = bb * invSize
                hA[idx] = aa * invSize
            }
        }

        // Vertical pass — float accumulation, round-to-nearest
        val dst = IntArray(w * h)
        for (x in 0 until w) {
            for (y in 0 until h) {
                var rr = 0f; var gg = 0f; var bb = 0f; var aa = 0f
                for (ky in -r..r) {
                    val sy = (y + ky).coerceIn(0, h - 1)
                    val idx = sy * w + x
                    rr += hR[idx]; gg += hG[idx]
                    bb += hB[idx]; aa += hA[idx]
                }
                dst[y * w + x] = Color.argb(
                    (aa * invSize + 0.5f).toInt().coerceIn(0, 255),
                    (rr * invSize + 0.5f).toInt().coerceIn(0, 255),
                    (gg * invSize + 0.5f).toInt().coerceIn(0, 255),
                    (bb * invSize + 0.5f).toInt().coerceIn(0, 255)
                )
            }
        }

        val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        result.setPixels(dst, 0, w, 0, 0, w, h)
        return result
    }
}
