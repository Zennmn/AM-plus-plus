package dev.amenhancer.player

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toAndroidRectF
import kotlin.math.roundToInt

internal class TabletLight(val centered: ImageBitmap, val split: ImageBitmap, val live: Boolean)

// Downsample the same crop that ArtworkImage will show, including non-square fallback covers.
private fun TabletArtFrame.samples(image: Bitmap?, content: Rect, base: Int, grid: Int, rows: Int): IntArray {
    if (image == null) return IntArray(grid * rows) { base }
    val target = Bitmap.createBitmap(grid * 4, rows * 4, Bitmap.Config.ARGB_8888)
    val src = if (image.config == Bitmap.Config.HARDWARE) {
        Bitmap.createScaledBitmap(image, target.width, target.height, true).copy(Bitmap.Config.ARGB_8888, false)
    } else image
    val dst = artworkDestination(Size(image.width.toFloat(), image.height.toFloat()), content,
        Size(width.toFloat(), height.toFloat()))
    val canvas = Canvas(target)
    canvas.drawColor(base)
    canvas.scale(target.width.toFloat() / width, target.height.toFloat() / height)
    canvas.drawBitmap(src, null, dst.toAndroidRectF(), Paint(Paint.FILTER_BITMAP_FLAG))
    val half = Bitmap.createScaledBitmap(target, grid * 2, rows * 2, true)
    val pixels = IntArray(grid * rows)
    Bitmap.createScaledBitmap(half, grid, rows, true).getPixels(pixels, 0, grid, 0, 0, grid, rows)
    return pixels
}

private fun ramp(start: Float, end: Float, x: Float): Float {
    val t = ((x - start) / (end - start)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

private fun weight(x: Float): Float {
    val a = (1f - x * x).coerceAtLeast(0f)
    return a * a
}

// Source-over an opaque picture. Keep opacity and light contribution on the same
// curve, quantizing the premultiplied values to avoid bands on low-contrast skies.
private fun lightPixel(r: Float, g: Float, b: Float, mix: Float, gain: Float, lift: Float, bias: Float): Int {
    val transmission = gain * (1f - lift)
    val alpha = ((1f - transmission * (1f - mix)) * 255f + bias).toInt()
    if (alpha == 0) return 0
    val scale = mix * transmission
    val bounce = gain * lift * 255f + bias
    fun channel(c: Float) = (minOf(alpha, (c * scale + bounce).toInt()) * (255f / alpha)).roundToInt()
    return Color.argb(alpha, channel(r), channel(g), channel(b))
}

/** Both endpoints span the union of the two viewports in artwork coordinates. */
internal fun tabletLight(
    frame: TabletArtFrame, image: Bitmap?, content: Rect, base: Int, live: Boolean,
    preview: Boolean = false,
): TabletLight {
    val grid = if (preview) 16 else 48
    val resolution = if (preview) 20 else 112
    val width = frame.width.toFloat()
    val rows = (grid * frame.height / width).roundToInt()
    val samples = frame.samples(image, content, base, grid, rows)
    val luminance = samples.sumOf {
        .2126 * Color.red(it) + .7152 * Color.green(it) + .0722 * Color.blue(it)
    }.toFloat() / samples.size
    // Bright pastel covers still have colour in the reading area. Let their
    // ambient level rise with the artwork rather than clipping every row to grey.
    val gain = (89f / luminance.coerceAtLeast(1f)).coerceIn(.67f, .98f)
    val exposure = ramp(35f, 118f, luminance)
    val bright = ramp(132f, 192f, luminance)
    val white = ramp(217f, 251f, luminance)
    val ceiling = 95f + 62f * bright - 19f * white
    val w = (frame.extent.width * resolution / width).roundToInt().coerceAtMost(resolution * 6)
    val h = (frame.extent.height * resolution / width).roundToInt().coerceAtMost(resolution * 3)
    val centered = IntArray(w * h)
    val split = IntArray(w * h)
    val limit = frame.visibleHeight / width
    val colors = FloatArray(rows * 6)
    val rtl = frame.split > frame.centered
    val edge = if (rtl) frame.viewport.width - frame.split else frame.split + frame.width
    val gap = ((frame.viewport.width * .48f - edge) / width).coerceIn(.08f, .45f)
    // Finish the fade at least one texel before the live glow (or the raw image) ends.
    val guard = 1f / resolution
    fun feather(d: Float, inside: Float) = if (live) ramp(-.012f, .134f - guard, d)
        else ramp(-inside - guard, -guard, d)
    for (x in 0 until w) {
        val u = ((x + .5f) * frame.extent.width / w - frame.anchor) / width
        val side = maxOf(-u, u - 1f)
        val d = side.coerceAtLeast(0f)
        val spread = d * d / (d * d + .24f * .24f)
        val cx = u.coerceIn(.01f, .99f)
        val lateral = ramp(-.12f + .08f * bright, .62f, side)
        val reading = ramp(-.13f - .07f * bright - .1f * white, .34f + (gap - .1f) * .64f + .11f * bright - .27f * white,
            if (rtl) -u else u - 1f)
        val splitSide = lateral + (maxOf(reading, lateral) - lateral) * bright
        val through = 1f - feather(side, .073f)
        val skyGlow = .38f * bright * (1f - ramp(-.1f, .34f, side))
        // Each side samples its own edge. Broaden the horizontal kernel at the
        // top and bottom as well, so no vertical streaks survive below the title.
        colors.fill(0f)
        for (band in 0..1) {
            val radius = if (band == 0) .048f + .54f * spread else .42f + .36f * spread
            var total = 0f
            for (i in 0 until grid) {
                val k = weight(((i + .5f) / grid - cx) / radius)
                if (k == 0f) continue
                total += k
                for (j in 0 until rows) {
                    val pixel = samples[j * grid + i]
                    val p = 6 * j + band * 3
                    colors[p] += k * Color.red(pixel)
                    colors[p + 1] += k * Color.green(pixel)
                    colors[p + 2] += k * Color.blue(pixel)
                }
            }
            for (j in 0 until rows) {
                val p = 6 * j + band * 3
                for (i in p..p + 2) colors[i] /= total
            }
        }
        for (y in 0 until h) {
            val v = ((y + .5f) * frame.extent.height / h - frame.top) / width
            val low = v - limit
            val bottom = ramp(-.19f + .036f * bright - .113f * white, .168f + .026f * bright - .138f * white, low)
            val sky = ramp(-.03f, .12f, -v)
            val floor = ramp(-.09f, .13f, low)
            val wide = maxOf(sky, floor)
            val foot = if (live) ramp(-.023f, .087f, low) else feather(low, .168f)
            val mix = 1f - through * (1f - feather(-v, .063f)) * (1f - foot)
            // Use a shallow strip of sky so letters below it cannot bleed
            // upward. Down at the controls we want a much broader sample.
            val radius = .05f + .74f * spread * (1f - .53f * bottom) + .082f * sky + .295f * floor
            val cy = v.coerceIn(.012f, frame.height / width - .05f)
            var r = 0f
            var g = 0f
            var b = 0f
            var total = 0f
            val first = maxOf(0, ((cy - radius) * grid).toInt())
            val end = minOf(rows, ((cy + radius) * grid).toInt() + 1)
            for (j in first until end) {
                val k = weight(((j + .5f) / grid - cy) / radius)
                val p = 6 * j
                val diffuse = wide * k
                val near = k - diffuse
                r += near * colors[p] + diffuse * colors[p + 3]
                g += near * colors[p + 1] + diffuse * colors[p + 4]
                b += near * colors[p + 2] + diffuse * colors[p + 5]
                total += k
            }
            r /= total
            g /= total
            b /= total
            val intensity = .2126f * r + .7152f * g + .0722f * b
            val ambient = minOf(gain, ceiling / intensity.coerceAtLeast(1f))
            // Diffuse the sky into the top edge only where the neighbouring
            // artwork is luminous. Bake it into the same premultiplied mask.
            val lift = skyGlow * ramp(105f, 185f, intensity) * ramp(.29f, -.025f, v)
            val shade = 1f - (1f - lateral) * (1f - bottom)
            val gainAtPixel = 1f - (1f - ambient) * shade
            val panel = 1f - (1f - reading) * (1f - bottom)
            val splitShade = 1f - (1f - splitSide) * (1f - bottom)
            val dual = (1f - (1f - ambient) * splitShade) *
                (1f - .064f * exposure * (1f - bright) - (.23f + .15f * exposure - .04f * bright) * panel)
            // Preserve dark artwork, but temper bright details crossing the text baseline.
            val highlight = ramp(145f, 205f, intensity) * (1f - bright)
            val solo = gainAtPixel * (1f - bottom * (.066f * exposure + .13f * highlight + .09f * bright + .12f * white))
            val bias = ((x * 37 + y * 73) and 127) / 128f
            val index = y * w + x
            centered[index] = lightPixel(r, g, b, mix, solo, lift, bias)
            split[index] = lightPixel(r, g, b, mix, dual, lift, bias)
        }
    }
    fun texture(data: IntArray) = Bitmap.createBitmap(data, w, h, Bitmap.Config.ARGB_8888)
        .apply { prepareToDraw() }.asImageBitmap()
    return TabletLight(texture(centered), texture(split), live)
}
