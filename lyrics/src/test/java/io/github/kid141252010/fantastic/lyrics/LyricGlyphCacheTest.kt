package io.github.kid141252010.fantastic.lyrics

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.text.TextPaint
import android.util.DisplayMetrics
import android.util.TypedValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w393dp-h873dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LyricGlyphCacheTest {
    @Test
    fun aSeekWorkingSetNoLongerThrashesTheGlyphTextures() {
        val context = RuntimeEnvironment.getApplication()
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            textSize = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP,
                LyricMotion.karaokeMainSp,
                context.resources.displayMetrics,
            )
            typeface = Typeface.DEFAULT
            color = Color.WHITE
        }
        val canvas = Canvas(Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888))
        val outgoing = uniqueGlyphs(0x4E00, 72)
        val incoming = uniqueGlyphs(0x5200, 72)
        val emphasisHalo = uniqueGlyphs(0x6000, 8)
        val colorGlyph = listOf("😀", "😃")
        val oldViewportCache = LyricGlyphInk.Cache(4 * 1024 * 1024)
        val seekCache = LyricGlyphInk.Cache.forLyrics(context.resources.displayMetrics)

        fill(oldViewportCache, outgoing, paint, canvas)
        fill(oldViewportCache, incoming, paint, canvas)
        fill(oldViewportCache, emphasisHalo, paint, canvas, shadowRadius = paint.textSize * .2f)
        fill(oldViewportCache, colorGlyph, paint, canvas)
        fill(seekCache, outgoing, paint, canvas)
        fill(seekCache, incoming, paint, canvas)
        fill(seekCache, emphasisHalo, paint, canvas, shadowRadius = paint.textSize * .2f)
        fill(seekCache, colorGlyph, paint, canvas)

        val oldBaseline = oldViewportCache.statsForTest()
        val seekBaseline = seekCache.statsForTest()
        fill(oldViewportCache, outgoing, paint, canvas)
        fill(oldViewportCache, incoming, paint, canvas)
        fill(oldViewportCache, emphasisHalo, paint, canvas, shadowRadius = paint.textSize * .2f)
        fill(oldViewportCache, colorGlyph, paint, canvas)
        fill(seekCache, outgoing, paint, canvas)
        fill(seekCache, incoming, paint, canvas)
        fill(seekCache, emphasisHalo, paint, canvas, shadowRadius = paint.textSize * .2f)
        fill(seekCache, colorGlyph, paint, canvas)

        val old = oldViewportCache.statsForTest()
        val next = seekCache.statsForTest()
        val oldRasterizations = old.misses - oldBaseline.misses
        val seekHits = next.hits - seekBaseline.hits
        val seekRasterizations = next.misses - seekBaseline.misses
        println("4MiB repeated rasterizations=$oldRasterizations; " +
            "seek cache hits=$seekHits rasterizations=$seekRasterizations entries=${next.entries} " +
            "bytes=${next.bytes}")
        assertTrue("the 4 MiB cache must demonstrate repeated evictions", oldRasterizations >= 154L)
        assertTrue("the browsing cache should reuse its first pass", seekHits >= 154L)
        assertEquals("the two-viewport working set should stay resident",
            0L, seekRasterizations)
        assertTrue(next.maxBytes >= 16 * 1024 * 1024)
    }

    @Test
    fun cacheBudgetTracksTheMeasuredTextScaleWithinTheMemoryCeiling() {
        val normal = DisplayMetrics().apply {
            density = 3f
            scaledDensity = 3f
        }
        val largeText = DisplayMetrics().apply {
            density = 3f
            scaledDensity = 3.9f
        }
        val lowDensity = DisplayMetrics().apply {
            density = 2f
            scaledDensity = 2f
        }

        assertEquals(16 * 1024 * 1024, LyricGlyphInk.Cache.recommendedBytesFor(normal))
        assertEquals(24 * 1024 * 1024, LyricGlyphInk.Cache.recommendedBytesFor(largeText))
        assertEquals(16 * 1024 * 1024, LyricGlyphInk.Cache.recommendedBytesFor(lowDensity))
    }

    private fun fill(
        cache: LyricGlyphInk.Cache,
        glyphs: List<String>,
        paint: TextPaint,
        canvas: Canvas,
        shadowRadius: Float = 0f,
    ) {
        for (glyph in glyphs) {
            cache.get(
                text = glyph,
                start = 0,
                end = glyph.length,
                rtl = false,
                paint = paint,
                x = 20f,
                width = 84f,
                top = 0f,
                bottom = 120f,
                baseline = 96f,
                shadowRadius = shadowRadius,
            ).apply {
                if (shadowRadius > 0f) drawHalo(canvas, Paint(), 255, 1f, shadowRadius, 1f, 0f, 0f)
                drawBody(canvas, Paint(), 255, 1f, 0f, 0f)
            }
        }
    }

    private fun uniqueGlyphs(first: Int, count: Int): List<String> =
        List(count) { Character.toString(first + it) }
}
