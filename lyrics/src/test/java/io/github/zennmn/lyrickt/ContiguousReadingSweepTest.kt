package io.github.zennmn.lyrickt

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RectF
import android.os.SystemClock
import android.text.StaticLayout
import android.util.TypedValue
import android.view.View.MeasureSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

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

    @Test
    fun overwideCjkSpanAndItsTrailingWordFlowTogetherAndBothSweep() {
        val row = flowRow(longCjkLine(duetRightAligned = false))
        val body = row.lyricRows(pronunciation = false)
        val reading = row.lyricRows(pronunciation = true)

        assertEquals(2, body.size)
        assertEquals(2, reading.size)
        assertEquals("上", body.last().last().text)
        assertEquals("shang", reading.last().last().text)
        assertEquals(LONG_CJK + "上", body.flatten().joinToString("") { it.text })
        assertEquals("$LONG_READING shang", reading.flatten().joinToString(" ") { it.text })
        assertTrue(row.contentDescription.contains("$LONG_READING shang"))
        assertAbove(body, reading)
        assertRowEdges(body + reading, row.contentInset, rightAligned = false)
        assertSweepProgress(row, body.first().first().bounds, body.last().last().bounds)
        assertSweepProgress(row, reading.first().first().bounds, reading.last().last().bounds)

        row.measureAndLayout(1000)
        assertNull(field(row, "mainReadingSweep"))
    }

    @Test
    fun rightDuetAlignsBothFlowsToTheRightInset() {
        val row = flowRow(longCjkLine(duetRightAligned = true))
        val body = row.lyricRows(pronunciation = false)
        val reading = row.lyricRows(pronunciation = true)

        assertEquals(2, body.size)
        assertEquals(2, reading.size)
        assertAbove(body, reading)
        assertRowEdges(body + reading, row.width - row.contentInset, rightAligned = true)
    }

    @Test
    fun rightDuetAlignsInternalSoftWrapsInBaseReadingAndRuby() {
        val longBase = "M".repeat(13)
        val longAnnotation = "M".repeat(26)
        val cases = listOf(
            LyricToken(1_000L, 2_000L, longBase) to longBase,
            LyricToken(1_000L, 2_000L, longBase, pronunciation = "word") to longBase,
            LyricToken(1_000L, 2_000L, "词", pronunciation = longAnnotation) to longAnnotation,
            LyricToken(1_000L, 2_000L, "词", pronunciation = "ci", ruby = listOf(LyricRuby(longAnnotation))) to longAnnotation,
        )
        for ((token, wrappedText) in cases) {
            val row = flowRow(LyricLine(1_000L, 2_000L, LyricVoice(tokens = listOf(token)),
                duetRightAligned = true, narrow = true))
            val block = row.blocks().single { field(it, "text") == wrappedText }
            val layout = field(block, "layout") as StaticLayout
            val lastLine = layout.lineCount - 1
            assertTrue("expected a soft wrap for $token", lastLine > 0)
            assertTrue("expected a visibly shorter final line for $token", layout.getLineWidth(lastLine) < layout.width - 5f)
            val edge = (field(block, "x") as Float) + layout.getLineRight(lastLine) * (field(block, "scaleX") as Float)
            assertEquals("final line edge for $token", row.width - row.contentInset, edge, 1f)
        }
    }

    @Test
    fun rtlVoiceAlsoAlignsItsLtrReadingToTheRight() {
        val tokens = listOf(
            LyricToken(1_000L, 4_000L, "مرحبا", pronunciation = LONG_READING),
            LyricToken(4_000L, 4_500L, "بكم", pronunciation = "bikum"),
        )
        val row = flowRow(LyricLine(1_000L, 4_500L, LyricVoice(text = "مرحبا بكم", tokens = tokens)))
        val body = row.lyricRows(pronunciation = false)
        val reading = row.lyricRows(pronunciation = true)

        assertAbove(body, reading)
        assertRowEdges(body + reading, row.width - row.contentInset, rightAligned = true)
    }

    @Test
    fun overwideBaseAloneSeparatesReadingsWhereverItAppears() {
        val shortWords = listOf("你" to "ni", "好" to "hao")
        for (longIndex in 0..shortWords.size) {
            val words = shortWords.toMutableList().apply { add(longIndex, LONG_CJK to "long") }
            val tokens = words.mapIndexed { index, (text, reading) ->
                LyricToken(1_000L + index * 1_000L, 2_000L + index * 1_000L, text, pronunciation = reading)
            }
            val row = flowRow(LyricLine(1_000L, 4_000L, LyricVoice(tokens = tokens)))
            val body = row.lyricRows(pronunciation = false)
            val reading = row.lyricRows(pronunciation = true)

            assertTrue(body.size > 1)
            assertAbove(body, reading)
            assertEquals(words.joinToString("") { it.first }, body.flatten().joinToString("") { it.text })
            assertEquals(words.map { it.second }, reading.single().map { it.text })
        }
    }

    @Test
    fun overwideReadingAloneKeepsSpacesBreaksAndProportionalWordTiming() {
        val longWord = "m".repeat(40)
        val tokens = listOf(
            LyricToken(1_000L, 2_000L, "前", pronunciation = "before"),
            LyricToken(2_000L, 6_100L, "中", pronunciation = "i $longWord\n\n"),
            LyricToken(6_100L, 7_000L, "后", pronunciation = "after"),
        )
        val row = flowRow(LyricLine(1_000L, 7_000L, LyricVoice(tokens = tokens)))
        val body = row.lyricRows(pronunciation = false)
        val reading = row.lyricRows(pronunciation = true)

        assertEquals(1, body.size)
        assertAbove(body, reading)
        val (before, i) = reading.first()
        assertEquals("before", before.text)
        assertEquals("i", i.text)
        assertTrue(i.bounds.left - before.bounds.right > 1f)
        val after = reading.last().single()
        assertEquals("after", after.text)
        val lastLongWordRow = reading[reading.lastIndex - 1].single()
        assertTrue(after.bounds.top - lastLongWordRow.bounds.bottom >= lastLongWordRow.bounds.height() - 1f)

        val block = row.blocks().single { field(it, "text") == longWord }
        val bands = field(block, "bands") as List<*>
        val firstBand = checkNotNull(bands.first())
        val sweep = field(firstBand, "sweep") as LyricSweepBand
        val inkBounds = checkNotNull(field(firstBand, "inkBounds"))
        val startEdge = field(inkBounds, "left") as Float
        val track = field(row, "mainReadingSweep") as LyricSweepTrack
        assertEquals(startEdge, sweep.center(track.sample(2_100L)), .01f)
        assertTrue(sweep.center(track.sample(2_050L)) < startEdge)
        assertTrue(sweep.center(track.sample(2_150L)) > startEdge)
    }

    @Test
    fun spacedMergedSpanKeepsItsFullInlineReadingWhenSegmentCountsDiffer() {
        val row = inlineRow(spacedMergedSpanLine(), readingSize = 16f)
        val body = row.lyricRows(pronunciation = false).single()
        val reading = row.lyricRows(pronunciation = true).single()

        assertEquals(listOf("想问你", "在", MERGED_TEXT, "奈", "吧"), body.map { it.text })
        assertEquals(listOf("xiang wen ni", "zai", MERGED_READING, "nai", "ba"), reading.map { it.text })
        assertAbove(listOf(body), listOf(reading))
        assertEquals(body[2].bounds.centerX(), reading[2].bounds.centerX(), 1f)
        assertNull(field(row, "mainReadingSweep"))

        val mergedBlock = row.blocks().single { field(it, "text") == MERGED_TEXT }
        val layout = field(mergedBlock, "layout") as StaticLayout
        val spaceWidth = layout.paint.measureText(" ")
        assertEquals(spaceWidth, body[2].bounds.left - body[1].bounds.right, 1f)
        assertEquals(2 * spaceWidth, body[3].bounds.left - body[2].bounds.right, 1f)
    }

    @Test
    fun overwideSpacedMergedSpanFlowsWithOtherWordsAndBothTracksSweep() {
        val row = inlineRow(spacedMergedSpanLine(), width = 244, readingSize = 16f)
        val body = row.lyricRows(pronunciation = false)
        val reading = row.lyricRows(pronunciation = true)

        assertNotNull(field(row, "mainReadingSweep"))
        assertAbove(body, reading)
        val originals = body.flatten()
        val readings = reading.flatten()
        assertEquals("想问你在哪如今只剩无奈吧", originals.joinToString("") { it.text })
        assertEquals("xiang wen ni zai $MERGED_READING nai ba", readings.joinToString(" ") { it.text })
        assertSweepProgress(row, originals.single { it.text == "哪" }.bounds, originals.single { it.text == "无" }.bounds)
        assertSweepProgress(row, readings.single { it.text == "na" }.bounds, readings.single { it.text == "wu" }.bounds)
    }

    @Test
    fun separatedKanaReadingsKeepUntimedTokensInTextOrder() {
        val longReading = "あいうえおかきくけこ".repeat(3)
        val rubyText = "まんなか"
        val tokens = listOf(
            LyricToken(1_000L, 4_000L, "始", pronunciation = longReading),
            LyricToken(0L, 0L, "間", pronunciation = "ま", ruby = listOf(LyricRuby(rubyText))),
            LyricToken(4_000L, 4_500L, "終", pronunciation = "お"),
        )
        val row = flowRow(LyricLine(1_000L, 4_500L, LyricVoice(tokens = tokens)))
        val body = row.lyricRows(pronunciation = false)
        val reading = row.lyricRows(pronunciation = true)

        assertEquals(longReading + "まお", reading.flatten().joinToString("") { it.text })
        assertEquals(2, reading.size)
        assertTrue(reading.last().size > 2)
        assertEquals(listOf("ま", "お"), reading.last().takeLast(2).map { it.text })
        assertAbove(body, reading)

        val ruby = body.flatten().single { it.text == rubyText }.bounds
        val base = body.flatten().single { it.text == "間" }.bounds
        assertTrue(ruby.width() > base.width())
        assertTrue(ruby.bottom <= base.top)
        assertEquals(base.centerX(), ruby.centerX(), 1f)
    }

    @Test
    fun shortInlineSpansStillInterleaveMainAndReadingRowsInBothLayouts() {
        val tokens = List(12) { index ->
            LyricToken(1_000L + index * 400L, 1_400L + index * 400L, "天", pronunciation = "tian")
        }
        val line = LyricLine(1_000L, 5_800L, LyricVoice(tokens = tokens))
        for (layout in InlinePronunciationLayout.entries) {
            val row = inlineRow(line, layout, width = 400)
            val body = row.lyricRows(pronunciation = false)
            val reading = row.lyricRows(pronunciation = true)
            assertEquals(2, body.size)
            assertEquals(2, reading.size)
            assertAbove(body.take(1), reading.take(1))
            assertAbove(reading.take(1), body.takeLast(1))
            assertAbove(body.takeLast(1), reading.takeLast(1))
            assertNull(field(row, "mainReadingSweep"))
        }
    }

    @Test
    fun overwideBackingReadingsSweepAndFitTheExpandedHeightOnEitherSide() {
        val line = longCjkLine(duetRightAligned = false).let { long ->
            long.copy(main = LyricVoice(tokens = listOf(LyricToken(1_000L, 4_500L, "主", pronunciation = "lead"))),
                background = long.main)
        }
        for (above in listOf(false, true)) {
            val row = flowRow(line, backgroundAbove = above)
            val expanded = row.measuredHeight
            val body = row.lyricRows(pronunciation = false, backing = true)
            val reading = row.lyricRows(pronunciation = true, backing = true)
            assertAbove(body, reading)
            assertNull(field(row, "mainReadingSweep"))
            assertNotNull(field(row, "backingReadingSweep"))
            assertEquals(expanded, field(row, "expandedContentHeight"))
            assertEquals(above, (field(row, "backgroundAboveHeightPx") as Float) > 0f)
            assertSweepProgress(row, reading.first().first().bounds, reading.last().last().bounds)

            row.setLinePresentation(emphasized = false, snap = true, now = SystemClock.uptimeMillis())
            row.measureAndLayout(400)
            assertTrue(row.measuredHeight < expanded)
            assertNull(field(row, "backingReadingSweep"))
        }
    }

    private data class TextPiece(val text: String, val bounds: RectF, val baseline: Float)

    private fun LyricInkView.lyricRows(pronunciation: Boolean, backing: Boolean = false): List<List<TextPiece>> =
        blocks().filter { field(it, "pronunciation") == pronunciation && field(it, "backing") == backing }
            .flatMap { block ->
                val layout = field(block, "layout") as StaticLayout
                val x = field(block, "x") as Float
                val y = field(block, "y") as Float
                val scale = field(block, "scaleX") as Float
                (0 until layout.lineCount).map { line ->
                    TextPiece(
                        layout.text.substring(layout.getLineStart(line), layout.getLineVisibleEnd(line)),
                        RectF(x + layout.getLineLeft(line) * scale, y + layout.getLineTop(line),
                            x + layout.getLineRight(line) * scale, y + layout.getLineBottom(line)),
                        y + layout.getLineBaseline(line),
                    )
                }
            }.groupBy { it.baseline }.toSortedMap().values.map { row -> row.sortedBy { it.bounds.left } }

    private fun assertAbove(upper: List<List<TextPiece>>, lower: List<List<TextPiece>>) {
        assertTrue(upper.flatten().maxOf { it.bounds.bottom } <= lower.flatten().minOf { it.bounds.top })
    }

    private fun assertRowEdges(rows: List<List<TextPiece>>, edge: Float, rightAligned: Boolean) {
        for (row in rows) {
            val actual = if (rightAligned) row.maxOf { it.bounds.right } else row.minOf { it.bounds.left }
            assertEquals(row.joinToString(" ") { it.text }, edge, actual, 1f)
        }
    }

    private fun assertSweepProgress(row: LyricInkView, first: RectF, last: RectF) {
        val before = row.frame(0L)
        val midway = row.frame(2_500L)
        val after = row.frame(4_500L)
        val restingAlpha = before.peakAlpha(last, 0f, 1f)
        val midwayAlpha = midway.peakAlpha(last, 0f, 1f)
        assertTrue(midway.peakAlpha(first, 0f, 1f) > before.peakAlpha(first, 0f, 1f) + 25)
        assertTrue(abs(restingAlpha - midwayAlpha) <= ALPHA_TOLERANCE)
        assertTrue(after.peakAlpha(last, 0f, 1f) > midwayAlpha + 25)
    }

    private val LyricInkView.contentInset: Float
        get() = resources.displayMetrics.density * LyricMotion.karaokeContentInsetDp

    private fun longCjkLine(duetRightAligned: Boolean): LyricLine = LyricLine(
        1_000L, 4_500L, LyricVoice(text = LONG_CJK + "上", tokens = listOf(
            LyricToken(1_000L, 4_000L, LONG_CJK, pronunciation = LONG_READING),
            LyricToken(4_000L, 4_500L, "上", pronunciation = "shang"),
        )), duetRightAligned = duetRightAligned, narrow = duetRightAligned,
    )

    private fun spacedMergedSpanLine(): LyricLine = LyricLine(
        1_000L, 4_500L, LyricVoice(tokens = listOf(
            LyricToken(1_000L, 1_650L, "想问你", pronunciation = "xiang wen ni"),
            LyricToken(1_650L, 2_000L, "在", pronunciation = "zai"),
            LyricToken(2_000L, 3_500L, " $MERGED_TEXT ", spaceAfter = true, pronunciation = MERGED_READING),
            LyricToken(3_500L, 4_000L, "奈", pronunciation = "nai"),
            LyricToken(4_000L, 4_500L, "吧", pronunciation = "ba"),
        )),
    )

    private fun flowRow(line: LyricLine, backgroundAbove: Boolean = false) =
        inlineRow(line, width = 400, readingSize = 18f, backgroundAbove = backgroundAbove)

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
        width: Int = 720,
        readingSize: Float = READING_SIZE_SP,
        backgroundAbove: Boolean = false,
    ) = LyricInkView(RuntimeEnvironment.getApplication()).apply {
        setTypography(LyricTypography(
            mainTextSizeSp = 34f,
            pronunciationTextSizeSp = readingSize,
            inlinePronunciationLayout = layout,
        ))
        bind(line, timing = "Word", credits = "", attribution = "", interlude = false,
            translation = false, pronunciation = true, fontWeight = 0, backgroundAbove = backgroundAbove)
        reduceMotion = true
        setLinePresentation(emphasized = true, snap = true, now = SystemClock.uptimeMillis())
        measureAndLayout(width)
    }

    private fun LyricInkView.measureAndLayout(width: Int) {
        measure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
        )
        layout(0, 0, measuredWidth, measuredHeight)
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
        const val LONG_CJK = "从小他就住在士林区外双溪的山腰"
        const val LONG_READING = "cong xiao ta jiu zhu zai shi lin qu wai shuang xi de shan yao"
        const val MERGED_TEXT = "哪 如今只剩无"
        const val MERGED_READING = "na ru jin zhi sheng wu"
        const val READING_SIZE_SP = 26f
        const val ALPHA_TOLERANCE = 10
    }
}
