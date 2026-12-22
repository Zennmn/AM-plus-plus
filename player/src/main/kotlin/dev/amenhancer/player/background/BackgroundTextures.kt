package dev.amenhancer.player.background

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.roundToInt

internal class BackgroundTextures(val regular: Bitmap, val lyrics: Bitmap) {
    fun blend(
        current: BackgroundTextures, currentWeight: Float, incoming: BackgroundTextures?, incomingWeight: Float,
    ): BackgroundTextures {
        val oldWeight = 1f - (currentWeight + incomingWeight)
        val side = AlbumTextureProcessor.Side
        fun Bitmap.readPixels() = IntArray(side * side).also {
            getPixels(it, 0, side, 0, 0, side, side)
        }

        fun mix(old: Bitmap, target: Bitmap, next: Bitmap?): Bitmap {
            val pixels = old.readPixels()
            val targetPixels = target.readPixels()
            val nextPixels = next?.readPixels()
            for (i in pixels.indices) {
                pixels[i] = mixPixel(pixels[i], targetPixels[i], nextPixels?.get(i) ?: Color.TRANSPARENT,
                    oldWeight, currentWeight, incomingWeight)
            }
            // HWUI may still hold a sampler from an earlier frame. Each snapshot has immutable storage.
            return Bitmap.createBitmap(pixels, side, side, Bitmap.Config.ARGB_8888)
        }

        return BackgroundTextures(mix(regular, current.regular, incoming?.regular),
            mix(lyrics, current.lyrics, incoming?.lyrics))
    }
}

private fun mixPixel(old: Int, current: Int, incoming: Int, oldWeight: Float, currentWeight: Float, incomingWeight: Float): Int {
    // getPixels returns straight ARGB. Blend coverage and premultiplied color like the mesh samplers.
    val base = Color.alpha(old) * oldWeight
    val target = Color.alpha(current) * currentWeight
    val next = Color.alpha(incoming) * incomingWeight
    val coverage = base + target + next
    val alpha = coverage.roundToInt()
    if (alpha == 0) return Color.TRANSPARENT
    return Color.argb(
        alpha,
        ((Color.red(old) * base + Color.red(current) * target + Color.red(incoming) * next) / coverage).roundToInt(),
        ((Color.green(old) * base + Color.green(current) * target + Color.green(incoming) * next) / coverage).roundToInt(),
        ((Color.blue(old) * base + Color.blue(current) * target + Color.blue(incoming) * next) / coverage).roundToInt(),
    )
}
