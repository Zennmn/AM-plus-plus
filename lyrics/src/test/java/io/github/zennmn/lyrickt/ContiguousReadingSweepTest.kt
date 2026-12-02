package io.github.zennmn.lyrickt

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RectF
import android.os.SystemClock
import android.util.TypedValue
import android.view.View.MeasureSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ContiguousReadingSweepTest {
    @Test
    fun adjacentInlineReadingsKeepOneMonotonicSweepAtTheHandoff() {
        val row = inlineRow(LyricLine(
            1_000L,
            2_000L,
            LyricVoice(
                text = "別々",
                tokens = listOf(
                    LyricToken(1_000L, 1_500L, "別", pronunciation = "betsu"),
                    LyricToken(1_500L, 2_000L, "々", pronunciation = "betsu"),
                ),
            ),
        ))

        val readings = row.inkBounds(pronunciation = true)
        assertEquals("the fixture must draw both readings as separate timed cells", 2, readings.size)
        val readingEm = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, READING_SIZE_SP, row.resources.displayMetrics)
        val gap = readings[1].left - readings[0].right
        assertTrue("adjacent wide readings ran together: advance gap was $gap px", gap >= readingEm * .25f)

        // Pause exactly at the first word's end and the second word's beginning. The first
        // reading must be at least as bright on its trailing edge as the next reading is on
        // its leading edge; resetting the mask at the next cell produced a visible relight.
        val bitmap = row.frame(1_500L)
        val firstTrailing = bitmap.peakAlpha(readings[0], from = .80f, to = 1f)
        val secondLeading = bitmap.peakAlpha(readings[1], from = 0f, to = .20f)
        assertTrue(
            "adjacent reading handoff relit from $firstTrailing to $secondLeading",
            secondLeading <= firstTrailing + ALPHA_TOLERANCE,
        )

        val beforeSweep = row.frame(0L).peakAlpha(readings[1], from = 0f, to = .20f)
        val afterHandoff = row.frame(1_525L).peakAlpha(readings[1], from = 0f, to = .20f)
        assertTrue("the shared feather must already reach the next word at the handoff", secondLeading > beforeSweep)
        assertTrue("the leading edge darkened when its word started singing", afterHandoff >= secondLeading)

        assertNonIncreasingAcross(bitmap, readings[0])
        assertNonIncreasingAcross(bitmap, readings[1])
    }

    @Test
    fun inlineReadingCentersOnLettersInsideAnOpeningOrClosingQuote() {
        val row = inlineRow(LyricLine(1_000L, 2_000L, LyricVoice(tokens = listOf(
            LyricToken(1_000L, 1_500L, "「天地", pronunciation = "ai"),
            LyricToken(1_500L, 2_000L, "天地」", pronunciation = "ai"),
        ))))
        val body = row.inkBounds(pronunciation = false)
        val readings = row.inkBounds(pronunciation = true)
        assertEquals(2, body.size)
        assertEquals(2, readings.size)
        assertTrue("the opening quote should shift the reading toward the letters",
            readings[0].centerX() > body[0].centerX() + body[0].width() * .06f)
        assertTrue("the closing quote should shift the reading toward the letters",
            readings[1].centerX() < body[1].centerX() - body[1].width() * .06f)
    }

    @Test
    fun amllInlineReadingsShareOneSweepAcrossAdjacentWords() {
        val row = inlineRow(LyricLine(1_000L, 2_000L, LyricVoice(tokens = listOf(
            LyricToken(1_000L, 1_500L, "別", pronunciation = " betsu "),
            LyricToken(1_500L, 2_000L, "々", pronunciation = " betsu "),
        ))), InlinePronunciationLayout.AMLL)
        val track = row.sweepTrack()
        val readings = row.inkBounds(pronunciation = true)
        val beforeHandoff = row.sweepCenters(track.sample(1_450L))
        val atHandoff = row.sweepCenters(track.sample(1_500L))
        val afterHandoff = row.sweepCenters(track.sample(1_550L))

        assertTrue(beforeHandoff.first() < atHandoff.first())
        assertEquals(readings[1].left, atHandoff.first(), .01f)
        assertTrue(atHandoff.first() < afterHandoff.first())
        for (centers in listOf(beforeHandoff, atHandoff, afterHandoff)) {
            assertEquals(4, centers.size)
            centers.forEach { assertEquals(centers.first(), it, .01f) }
        }

        val opening = row.frame(1_000L)
        val ending = row.frame(2_000L)
        for (reading in readings) {
            assertTrue(ending.peakAlpha(reading, 0f, 1f) > opening.peakAlpha(reading, 0f, 1f))
        }
    }

    @Test
    fun amllMultiCharacterWordAlignsItsSweepAndLiftWithItsReading() {
        val line = LyricLine(1_000L, 2_800L, LyricVoice(tokens = listOf(
            LyricToken(1_000L, 2_200L, "天地", pronunciation = " longromanization "),
            LyricToken(2_200L, 2_800L, "空", pronunciation = "sora"),
        )))
        val centered = inlineRow(line)
        val amll = inlineRow(line, InlinePronunciationLayout.AMLL)
        val centeredWord = centered.blocks().first()
        val amllWord = amll.blocks().first()
        val centeredBand = centeredWord.singleBand()
        val amllBand = amllWord.singleBand()
        val centeredSweeps = field(centeredBand, "sweep") as LyricSweepBand
        val amllSweeps = field(amllBand, "sweep") as LyricSweepBand

        assertTrue(amll.inkBounds(pronunciation = false).first().left <
            centered.inkBounds(pronunciation = false).first().left)
        assertEquals(centered.height, amll.height)
        assertEquals(centeredSweeps.halfFeather, amllSweeps.halfFeather, .01f)
        for (time in listOf(1_000L, 1_400L, 1_600L, 2_200L, 2_800L)) {
            val centers = amll.sweepCenters(amll.sweepTrack().sample(time))
            assertEquals(4, centers.size)
            centers.forEach { assertEquals(centers.first(), it, .01f) }
        }
        val centeredGlyphs = (field(centeredBand, "glyphs") as List<*>).filterNotNull()
        val amllGlyphs = (field(amllBand, "glyphs") as List<*>).filterNotNull()
        assertEquals(2, amllGlyphs.size)
        val centeredFirstLift = field(centeredGlyphs[0], "liftStart") as Double
        val amllFirstLift = field(amllGlyphs[0], "liftStart") as Double
        val amllSecondLift = field(amllGlyphs[1], "liftStart") as Double
        assertTrue(amllFirstLift < centeredFirstLift)
        assertTrue(amllFirstLift < amllSecondLift)
        assertEquals(centeredGlyphs.map { field(it, "liftDuration") }, amllGlyphs.map { field(it, "liftDuration") })
    }

    @Test
    fun rubyAndItsBaseStayTogetherWhenTheReadingMoves() {
        val line = LyricLine(1_000L, 2_200L, LyricVoice(tokens = listOf(
            LyricToken(1_000L, 2_200L, "漢", pronunciation = "longromanization", ruby = listOf(
                LyricRuby("よみ", 1_000L, 1_400L),
                LyricRuby("かな", 1_400L, 2_200L),
            )),
        )))
        val centered = inlineRow(line)
        val amll = inlineRow(line, InlinePronunciationLayout.AMLL)
        val (ruby, body) = amll.blocks()
        val (centeredRuby, centeredBody) = centered.blocks()
        val bodyShift = (field(body, "x") as Float) - (field(centeredBody, "x") as Float)
        val rubyShift = (field(ruby, "x") as Float) - (field(centeredRuby, "x") as Float)

        assertTrue(bodyShift < 0f)
        assertEquals(bodyShift, rubyShift, .01f)
        for (time in listOf(1_000L, 1_200L, 1_400L, 1_800L, 2_200L)) {
            val centers = amll.sweepCenters(amll.sweepTrack().sample(time))
            assertEquals(3, centers.size)
            centers.forEach { assertEquals(centers.first(), it, .01f) }
        }
    }

    private fun LyricInkView.sweepTrack(): LyricSweepTrack = field(this, "mainSweep") as LyricSweepTrack

    private fun LyricInkView.blocks(): List<Any> = (field(this, "blocks") as List<*>).filterNotNull()

    private fun Any.singleBand(): Any = checkNotNull((field(this, "bands") as List<*>).single())

    private fun LyricInkView.sweepCenters(sample: LyricSweepSample): List<Float> =
        blocks().map { block ->
            val band = block.singleBand()
            val sweep = field(band, "sweep") as LyricSweepBand
            (field(block, "x") as Float) + sweep.center(sample) * (field(block, "scaleX") as Float)
        }

    private fun inlineRow(
        line: LyricLine,
        layout: InlinePronunciationLayout = InlinePronunciationLayout.CENTERED,
    ) = LyricInkView(RuntimeEnvironment.getApplication()).apply {
        setTypography(LyricTypography(
            mainTextSizeSp = 34f,
            pronunciationTextSizeSp = READING_SIZE_SP,
            inlinePronunciationLayout = layout,
        ))
        bind(line, timing = "Word", credits = "", attribution = "", interlude = false,
            translation = false, pronunciation = true, fontWeight = 0)
        measure(
            MeasureSpec.makeMeasureSpec(720, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
        )
        layout(0, 0, measuredWidth, measuredHeight)
        reduceMotion = true
        setLinePresentation(emphasized = true, snap = true, now = SystemClock.uptimeMillis())
    }

    private fun assertNonIncreasingAcross(bitmap: Bitmap, bounds: RectF) {
        val peaks = (0 until 5).map { index ->
            bitmap.peakAlpha(bounds, index / 5f, (index + 1) / 5f)
        }
        assertTrue(
            "a reading's bright front moved backwards: $peaks",
            peaks.zipWithNext().all { (left, right) -> right <= left + ALPHA_TOLERANCE },
        )
    }

    private fun LyricInkView.frame(time: Long): Bitmap {
        position = time
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { draw(Canvas(it)) }
    }

    private fun LyricInkView.inkBounds(pronunciation: Boolean): List<RectF> {
        @Suppress("UNCHECKED_CAST")
        val blocks = field(this, "blocks") as List<Any>
        return blocks.filter { field(it, "pronunciation") == pronunciation }.map { block ->
            val blockX = field(block, "x") as Float
            val blockY = field(block, "y") as Float
            val scaleX = field(block, "scaleX") as Float
            @Suppress("UNCHECKED_CAST")
            val bands = field(block, "bands") as List<Any>
            val band = bands.single()
            @Suppress("UNCHECKED_CAST")
            val glyphs = field(band, "glyphs") as List<Any>
            val glyphLeft = glyphs.minOf { field(it, "x") as Float }
            val glyphRight = glyphs.maxOf { glyph ->
                (field(glyph, "x") as Float) + (field(glyph, "width") as Float)
            }
            RectF(
                blockX + glyphLeft * scaleX,
                blockY + (field(band, "top") as Float),
                blockX + glyphRight * scaleX,
                blockY + (field(band, "bottom") as Float),
            )
        }
    }

    private fun Bitmap.peakAlpha(bounds: RectF, from: Float, to: Float): Int {
        val left = (bounds.left + bounds.width() * from).toInt().coerceIn(0, width - 1)
        val right = (bounds.left + bounds.width() * to).toInt().coerceIn(left + 1, width)
        val top = bounds.top.toInt().coerceIn(0, height - 1)
        val bottom = bounds.bottom.toInt().coerceIn(top + 1, height)
        var peak = 0
        for (y in top until bottom) {
            for (x in left until right) {
                peak = maxOf(peak, Color.alpha(getPixel(x, y)))
            }
        }
        return peak
    }

    private fun field(owner: Any, name: String): Any? =
        owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner)

    private companion object {
        const val READING_SIZE_SP = 26f
        const val ALPHA_TOLERANCE = 10
    }
}
