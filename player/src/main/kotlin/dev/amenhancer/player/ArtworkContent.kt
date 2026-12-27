package dev.amenhancer.player

import android.graphics.Bitmap
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal val WholeArtwork = Rect(0f, 0f, 1f, 1f)

// The host owns these bitmaps and can replace their pixels in place.
private val regions = WeakHashMap<Bitmap, Pair<Int, Rect>>()

internal fun Bitmap.cachedArtworkContent(): Rect? {
    val entry = synchronized(regions) { regions[this] }
    return entry?.takeIf { it.first == generationId }?.second
}

internal fun Bitmap.needsArtworkAnalysis() =
    !isRecycled && width == height && width >= 64 && config != Bitmap.Config.HARDWARE

internal suspend fun artworkContent(bitmap: Bitmap?, trimBlackBars: Boolean): Rect {
    if (!trimBlackBars || bitmap == null || !bitmap.needsArtworkAnalysis()) return WholeArtwork
    bitmap.cachedArtworkContent()?.let { return it }
    return withContext(Dispatchers.Default) {
        if (bitmap.isRecycled) return@withContext WholeArtwork
        val generation = bitmap.generationId
        bitmap.cachedArtworkContent()?.let { return@withContext it }
        val content = try {
            detectBlackBars(bitmap)
        } catch (_: IllegalStateException) {
            // A borrowed bitmap can be retired before a background read.
            return@withContext WholeArtwork
        }
        if (!bitmap.isRecycled && generation == bitmap.generationId) {
            synchronized(regions) { regions[bitmap] = generation to content }
            content
        } else WholeArtwork
    }
}

private fun detectBlackBars(source: Bitmap): Rect {
    val width = source.width
    val n = minOf(width, 270)
    val sample = Bitmap.createScaledBitmap(source, n, n, false)
    val pixels = IntArray(n * n)
    sample.getPixels(pixels, 0, n, 0, 0, n, n)
    if (sample !== source) sample.recycle()

    // Check whole lines for uniform bars. Only the middle half can rule out a perpendicular
    // bar at depth zero, as the corners may belong to the other axis.
    fun band(horizontal: Boolean, reverse: Boolean): Int {
        var sum = 0L
        var squared = 0L
        for (depth in 0..n / 4 + 1) {
            val pos = if (reverse) n - 1 - depth else depth
            var dark = 0
            var middleContent = 0
            var lineSum = 0
            var lineSquared = 0
            for (i in 0 until n) {
                val pixel = pixels[if (horizontal) pos * n + i else i * n + pos]
                val r = pixel ushr 16 and 255
                val g = pixel ushr 8 and 255
                val b = pixel and 255
                val max = maxOf(r, g, b)
                if (pixel ushr 24 == 255 && max <= 10 && max - minOf(r, g, b) <= 6) dark++
                if (depth == 0 && i in n / 4 until n - n / 4 && pixel ushr 24 == 255 && max > 10) middleContent++
                lineSum += max
                lineSquared += max * max
            }
            if (dark < n * .99f) {
                if (depth == 0) return if (middleContent >= n / 4) 0 else -1
                // The first impure line can be a compression seam. Verify the step at source resolution.
                val count = (depth * n).toDouble()
                val mean = sum / count
                return if (mean <= 6 && squared / count - mean * mean <= 4) depth else -1
            }
            sum += lineSum
            squared += lineSquared
        }
        return -1
    }

    val left = band(false, false)
    val right = band(false, true)
    val top = band(true, false)
    val bottom = band(true, true)
    val horizontal = when {
        top == 0 && bottom == 0 && left > 0 && right > 0 -> false
        left == 0 && right == 0 && top > 0 && bottom > 0 -> true
        else -> return WholeArtwork
    }
    val first = if (horizontal) top else left
    val last = if (horizontal) bottom else right
    if (abs(first - last) > 1 || first < n * .025f - .5f) return WholeArtwork

    // Refine only the two boundaries. Allow two mixed pixels between the black band
    // and a mostly non-black line with a clear rise in mean level, even in shadow.
    fun boundary(depth: Int, reverse: Boolean): Int {
        val center = (depth * width.toFloat() / n).roundToInt()
        val delta = ceil(width.toDouble() / n).toInt().coerceAtMost(6)
        val probes = 48
        val seam = 2
        var edgeLimit = -1
        for (d in center - delta..center + delta + seam) {
            val pos = if (reverse) width - 1 - d else d
            var dark = 0
            var bright = 0
            var sum = 0
            for (i in 0 until probes) {
                val cross = (2 * i + 1) * width / (2 * probes)
                val pixel = if (horizontal) source.getPixel(cross, pos) else source.getPixel(pos, cross)
                if (pixel ushr 24 != 255) return -1
                val level = maxOf(pixel ushr 16 and 255, pixel ushr 8 and 255, pixel and 255)
                if (level <= 10) dark++
                if (level >= 24) bright++
                sum += level
            }
            if (dark >= probes * .90f && sum <= probes * 8) edgeLimit = d + seam + 1
            if (d <= edgeLimit && dark <= probes * .25f &&
                bright >= probes * .25f && sum >= probes * 26) return d
        }
        return -1
    }
    val a = boundary(first, false)
    val b = boundary(last, true)
    if (abs(a - b) > 1 || minOf(a, b) < width * .025f || maxOf(a, b) > width * .25f) return WholeArtwork
    val start = a.toFloat() / width
    val end = 1f - b.toFloat() / width
    return if (horizontal) Rect(0f, start, 1f, end) else Rect(start, 0f, end, 1f)
}

internal fun artworkAspect(width: Int, height: Int, content: Rect): Float {
    if (width <= 2 || height <= 2) return 1f
    val ratio = width * content.width / (height * content.height)
    return if (abs(ratio - 1f) < .02f) 1f else ratio.coerceIn(.5f, 2f)
}

internal fun artworkCardSize(side: Float, aspect: Float) =
    Size(side * minOf(aspect, 1f), side / maxOf(aspect, 1f))

internal fun Bitmap?.cardAspect(content: Rect): Float =
    if (this == null || isRecycled) 1f else artworkAspect(width, height, content)

// Map the effective source to the current clip with one uniform scale on both axes.
internal fun artworkDestination(source: Size, content: Rect, card: Size): Rect {
    val scale = maxOf(card.width / (source.width * content.width), card.height / (source.height * content.height))
    val size = source * scale
    val x = card.width * .5f - content.center.x * size.width
    val y = card.height * .5f - content.center.y * size.height
    return Rect(x, y, x + size.width, y + size.height)
}
