package io.github.zennmn.lyrickt

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.os.SystemClock
import android.util.TypedValue
import android.view.View.MeasureSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import kotlin.math.abs
import kotlin.math.sqrt

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LyricInkViewTest {
    private val line = LyricLine(
        1000L, 3000L,
        LyricVoice(tokens = listOf(
            LyricToken(1000L, 2000L, "MMMM", spaceAfter = true),
            LyricToken(2200L, 3000L, "MMMM"),
        )),
    )

    @Test
    fun timedWordsRespectExplicitBreaksEvenWhenTheyFitSideBySide() {
        fun height(separator: String): Int {
            val tokens = listOf(LyricToken(1000, 2000, "A" + separator), LyricToken(2000, 3000, "B"))
            return row(line.copy(main = LyricVoice(tokens = tokens))).measuredHeight
        }
        val twoRows = height("\n")
        assertTrue(twoRows > height(" "))
        assertTrue(height("\n\n") > twoRows)
    }

    @Test
    fun canvasKeepsUnsweptInkAtRestingOpacityAndHoldsThroughTheWordGap() {
        val row = row().apply { reduceMotion = true }
        val now = SystemClock.uptimeMillis()
        row.setLinePresentation(emphasized = false, snap = true, now)
        assertEquals(51, row.frame(0L).peakOpacity())
        row.setLinePresentation(emphasized = true, snap = true, now)
        assertEquals(51, row.frame(0L).peakOpacity())

        val atHandoff = row.frame(2000L)
        assertEquals(255, atHandoff.peakOpacity())
        assertTrue(atHandoff.sameAs(row.frame(2199L)))

        val freshlyBound = row().apply { reduceMotion = true }
        freshlyBound.setLinePresentation(emphasized = true, snap = true, now)
        assertTrue(row.frame(2600L).sameAs(freshlyBound.frame(2600L)))
    }

    @Test
    fun lateTailDoesNotRelightARowAlreadyFadingOut() {
        val row = row()
        row.setLinePresentation(emphasized = true, snap = true, SystemClock.uptimeMillis())
        row.frame(2600L)
        row.setLinePresentation(emphasized = false, snap = false, SystemClock.uptimeMillis())
        ShadowSystemClock.advanceBy(Duration.ofMillis(350))
        val before = row.frame(2600L).peakOpacity()
        row.setLinePresentation(emphasized = false, snap = false, SystemClock.uptimeMillis(), mainTail = true)
        ShadowSystemClock.advanceBy(Duration.ofMillis(75))
        val after = row.frame(2600L).peakOpacity()
        assertTrue("retiring alpha rose from $before to $after", after <= before)
    }

    @Test
    fun emphasizedCanvasGlyphsKeepTheirFrameWhenTheMediaPositionPauses() {
        val sustained = LyricLine(1_000L, 5_000L, LyricVoice(tokens = listOf(LyricToken(1_000L, 5_000L, "MMMM"))))
        val row = row(sustained)
        row.setLinePresentation(emphasized = true, snap = true, SystemClock.uptimeMillis())
        val activeFrame = row.frame(3_400L)
        ShadowSystemClock.advanceBy(Duration.ofMillis(750))
        assertTrue(activeFrame.sameAs(row.frame(3_400L)))

        row.reduceMotion = true
        assertFalse(activeFrame.sameAs(row.frame(3_400L)))
    }

    @Test
    fun outgoingEmphasisDoesNotJumpToTheNewSeekPosition() {
        val note = LyricLine(1_000L, 5_000L, LyricVoice(tokens = listOf(LyricToken(1_000L, 5_000L, "MMMM"))))
        val row = row(note)
        row.setLinePresentation(emphasized = true, snap = true, SystemClock.uptimeMillis())
        row.frame(2_500L)
        row.setLinePresentation(emphasized = false, snap = false, SystemClock.uptimeMillis())
        ShadowSystemClock.advanceBy(Duration.ofMillis(70))

        val originalTimeline = row.frame(2_570L)
        assertTrue(originalTimeline.sameAs(row.frame(7_200L)))
        assertTrue(originalTimeline.sameAs(row.frame(650L)))
    }

    @Test
    fun sustainedWordGlowIsCompositedAboveTheMeasuredRow() {
        val voice = LyricVoice(translation = "闪耀吧", tokens = listOf(LyricToken(1_000L, 6_000L, "Shine")))
        val row = row(LyricLine(1_000L, 6_000L, voice))
        row.setAnnotations(translation = true, pronunciation = false)
        row.setLinePresentation(emphasized = true, snap = true, SystemClock.uptimeMillis())
        row.measure(MeasureSpec.makeMeasureSpec(400, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        row.layout(0, 0, row.measuredWidth, row.measuredHeight)

        val top = 30
        val height = row.height
        row.position = 3_500L
        fun render(canvas: Canvas) {
            canvas.translate(0f, top.toFloat())
            row.draw(canvas)
        }
        val full = Bitmap.createBitmap(row.width, top + height, Bitmap.Config.ARGB_8888)
        render(Canvas(full))
        row.wrapperOpacity = .85f
        val composited = Bitmap.createBitmap(row.width, top + height, Bitmap.Config.ARGB_8888)
        render(Canvas(composited))

        fun peakAt(bitmap: Bitmap, y: Int) =
            (0 until bitmap.width).maxOf { x -> Color.alpha(bitmap.getPixel(x, y)) }
        val originalGlow = peakAt(full, top - 1)
        assertTrue("fixture needs a glow that crosses the row top", originalGlow >= 12)
        assertEquals(originalGlow * .85f, peakAt(composited, top - 1).toFloat(), 1f)
        assertEquals(0, peakAt(composited, top - 15))
        assertEquals(height, row.height)

        val snapshot = Class.forName("android.graphics.HardwareRenderer")
            .getMethod("createHardwareBitmap", RenderNode::class.java, Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType)
        fun capture(draw: (Canvas) -> Unit): Bitmap {
            val node = RenderNode("lyricViewport")
            node.setPosition(0, 0, row.width, top + height)
            draw(node.beginRecording())
            node.endRecording()
            return (snapshot.invoke(null, node, node.width, node.height) as Bitmap)
                .copy(Bitmap.Config.ARGB_8888, false)
        }
        val sharp = capture(::render)
        assertEquals(peakAt(composited, top - 1).toFloat(), peakAt(sharp, top - 1).toFloat(), 2f)

        val blur = RenderEffect.createBlurEffect(5f, 5f, Shader.TileMode.DECAL)
        // Reproduce the previous Android effect node, whose input was only as tall as the row.
        row.wrapperOpacity = 1f
        val tight = RenderNode("measuredLyricRow")
        tight.setPosition(0, top, row.width, top + height)
        tight.setClipToBounds(false)
        tight.alpha = .85f
        tight.setRenderEffect(blur)
        row.draw(tight.beginRecording())
        tight.endRecording()
        val clipped = capture { it.drawRenderNode(tight) }

        row.wrapperOpacity = .85f
        row.setRowBlur(blur, 5f)
        val blurred = capture(::render)
        fun upperGlow(bitmap: Bitmap) = (top - 10 until top).sumOf { y -> peakAt(bitmap, y) }
        val clippedGlow = upperGlow(clipped)
        val extendedGlow = upperGlow(blurred)
        assertTrue("the measured-row effect loses part of the upper glow ($clippedGlow vs $extendedGlow)",
            extendedGlow > clippedGlow * 1.15f)
        assertTrue("row blur should soften the glyph", blurred.peakOpacity() < sharp.peakOpacity())
        assertEquals(height, row.height)
        assertFalse(row.isLayoutRequested)
    }

    @Test
    fun ordinaryLiftMovesInkAcrossSubpixelFrames() {
        val shortWord = LyricLine(1_000L, 1_250L,
            LyricVoice(tokens = listOf(LyricToken(1_000L, 1_250L, "HHHH"))))
        val row = row(shortWord)
        row.setLinePresentation(emphasized = true, snap = true, SystemClock.uptimeMillis())
        val samples = (0..20).map { row.frame(1_300L + it * 16L).verticalInkCenter() }
        val changes = samples.zipWithNext { from, to -> from - to }
        assertTrue("only integer steps in $changes", changes.count { it > .005 } >= 12)
        assertTrue("visible discontinuity in $changes", changes.all { abs(it) < .25 })

        // At a higher refresh rate the same motion still covers the same distance.
        val highRefresh = (0..40).map { row.frame(1_300L + it * 8L).verticalInkCenter() }
        val highRefreshChanges = highRefresh.zipWithNext { from, to -> from - to }
        assertEquals(samples.last(), highRefresh.last(), .001)
        assertTrue("high-refresh discontinuity in $highRefreshChanges", highRefreshChanges.all { abs(it) < .12 })
    }

    @Test
    fun emphasizedGlyphKeepsShrinkingBetweenFramesAfterTheSweepHasSettled() {
        val note = LyricLine(1_000L, 5_000L, LyricVoice(tokens = listOf(LyricToken(1_000L, 5_000L, "口"))))
        val row = row(note)
        row.setLinePresentation(emphasized = true, snap = true, SystemClock.uptimeMillis())
        val spread = (0..20).map { row.frame(5_000L + it * 16L).horizontalInkSpread() }
        val deltas = spread.zipWithNext { from, to -> from - to }
        assertTrue("emphasis barely contracted in $deltas", spread.first() - spread.last() > .025)
        assertTrue("emphasis contracted in jumps in $deltas", deltas.count { abs(it) > .001 } >= 12)
        assertTrue("visible discontinuity in $deltas", deltas.all { abs(it) < .15 })
    }

    @Test
    fun stationaryDimAndMovingBrightInkAddDuringTheLineCrossfade() {
        val row = row()
        val now = SystemClock.uptimeMillis()
        row.setLinePresentation(emphasized = false, snap = true, now)
        row.setLinePresentation(emphasized = true, snap = false, now)
        ShadowSystemClock.advanceBy(Duration.ofMillis(150))
        val expected = LyricSweepPalette(AmllWordMotion.lineEaseOut(.5f), backing = false).bright
        assertTrue(abs(expected - row.frame(3_600L).peakOpacity()) <= 2)
    }

    @Test
    fun unsweptInkKeepsItsRestingOpacityThroughoutEntryAndExit() {
        val row = row()
        row.setLinePresentation(emphasized = false, snap = true, now = SystemClock.uptimeMillis())
        val resting = row.frame(0L).peakOpacity()

        for (active in listOf(true, false)) {
            row.setLinePresentation(emphasized = active, snap = false, now = SystemClock.uptimeMillis())
            val duration = if (active) AmllWordMotion.LINE_ENTER_MS else AmllWordMotion.LINE_EXIT_MS
            assertEquals(resting, row.frame(0L).peakOpacity())
            repeat(5) {
                ShadowSystemClock.advanceBy(Duration.ofMillis(duration / 5))
                assertEquals(resting, row.frame(0L).peakOpacity())
            }
        }
    }

    @Test
    fun ordinarySweepAndItsPendingEntranceDrawWithoutPerWordLayers() {
        val words = List(12) { index ->
            val start = 1_000L + index * 200L
            LyricToken(start, start + 150L, "Hi", spaceAfter = true)
        }
        val view = row(LyricLine(1_000L, 3_400L, LyricVoice(tokens = words)))
        val now = SystemClock.uptimeMillis()
        view.setLinePresentation(emphasized = false, snap = true, now)
        view.setLinePresentation(emphasized = true, snap = false, now)
        ShadowSystemClock.advanceBy(Duration.ofMillis(60))
        view.position = 975L
        val pendingEntrance = view.countDrawLayers()
        assertEquals("offscreen layers before any glyph is moving", 0, pendingEntrance.layers)
        view.setLinePresentation(emphasized = true, snap = true, SystemClock.uptimeMillis())
        val sweepPeaks = (0..15).map { step ->
            view.position = 1_000L + step * 10L
            val activeSweep = view.countDrawLayers()
            assertEquals("offscreen layers for flowing ordinary ink", 0, activeSweep.layers)
            activeSweep.bitmap.peakOpacity()
        }
        assertTrue("the moving mask lost its intermediate brightness: $sweepPeaks",
            sweepPeaks.any { it in 110..254 })
    }

    @Test
    fun harmonySlideDrawsWithoutRequestingAnotherLayout() {
        val view = row(line.copy(background = LyricVoice("harmony")))
        val now = SystemClock.uptimeMillis()
        view.setLinePresentation(emphasized = true, snap = false, now)
        view.measure(MeasureSpec.makeMeasureSpec(400, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
        ShadowSystemClock.advanceBy(Duration.ofMillis(50))
        view.frame(1_100L)
        assertFalse(view.isLayoutRequested)
    }

    @Test
    fun rubyAndBaseHoldBetweenNotesWhileTheReadingKeepsSweeping() {
        val token = LyricToken(
            1_000L, 3_000L, "漢字", pronunciation = "kanji",
            ruby = listOf(LyricRuby("かん", 1_000L, 1_400L), LyricRuby("じ", 2_100L, 3_000L)),
        )
        val view = row(LyricLine(1_000L, 3_000L, LyricVoice(tokens = listOf(token)))).apply {
            reduceMotion = true
            setAnnotations(translation = false, pronunciation = true)
            setLinePresentation(emphasized = true, snap = true, SystemClock.uptimeMillis())
            measure(MeasureSpec.makeMeasureSpec(400, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            layout(0, 0, measuredWidth, measuredHeight)
        }
        val blocks = view.javaClass.getDeclaredField("blocks").apply { isAccessible = true }.get(view) as List<*>
        val baselines = blocks.filterNotNull().associate { block ->
            val label = block.javaClass.getDeclaredField("text").apply { isAccessible = true }.get(block) as String
            val top = block.javaClass.getDeclaredField("y").apply { isAccessible = true }.getFloat(block)
            label to top
        }
        assertTrue(baselines.getValue("かんじ") < baselines.getValue("漢字"))
        assertTrue(baselines.getValue("漢字") < baselines.getValue("kanji"))
        val readingTop = baselines.getValue("kanji").toInt()
        fun Bitmap.bodyAndRuby() = Bitmap.createBitmap(this, 0, 0, width, readingTop)
        val firstNoteEnd = view.frame(1_400L)
        val betweenNotes = view.frame(2_099L)
        assertTrue(firstNoteEnd.bodyAndRuby().sameAs(betweenNotes.bodyAndRuby()))
        assertFalse(firstNoteEnd.sameAs(betweenNotes))
        assertFalse(firstNoteEnd.bodyAndRuby().sameAs(view.frame(2_600L).bodyAndRuby()))
    }

    @Test
    fun adjacentWideReadingsDoNotRestartTheGradientAtTheirSeam() {
        val words = listOf(
            LyricToken(1_000L, 1_400L, "別", pronunciation = "betsu"),
            LyricToken(1_400L, 1_800L, "々", pronunciation = "betsu"),
            LyricToken(1_800L, 2_200L, "の", pronunciation = "no"),
        )
        val view = row(LyricLine(1_000L, 2_200L, LyricVoice(tokens = words)))
        view.setTypography(LyricTypography(mainTextSizeSp = 24f, pronunciationTextSizeSp = 26f))
        view.setAnnotations(translation = false, pronunciation = true)
        view.setLinePresentation(emphasized = true, snap = true, SystemClock.uptimeMillis(), playing = false)
        view.measure(MeasureSpec.makeMeasureSpec(400, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)

        val full = view.frame(2_200L)
        val palette = LyricSweepPalette(1f, backing = false)
        for (time in listOf(1_350L, 1_400L, 1_450L)) {
            val frame = view.frame(time)
            val peaks = (0 until full.width).mapNotNull { x ->
                val opaque = (full.height / 2 until full.height)
                    .filter { y -> Color.alpha(full.getPixel(x, y)) == 255 }
                opaque.maxOfOrNull { y -> Color.alpha(frame.getPixel(x, y)) }
            }
            assertTrue("expected bright and dim reading pixels at $time",
                peaks.any { it >= palette.bright - 10 } && peaks.any { abs(it - palette.dark) <= 10 })
            // At the exact handoff the middle of the feather can lie in the padding.
            if (time != 1_400L) {
                assertTrue("expected feathered reading pixels at $time",
                    peaks.any { it in (palette.dark + 25)..(palette.bright - 25) })
            }
            assertTrue("reading brightens again across a word seam at $time: $peaks",
                peaks.zipWithNext().all { (left, right) -> right <= left + 2 })
        }
    }

    @Test
    fun leadingHarmonyChangesRowHeightDuringItsSlide() {
        val view = row(line.copy(background = LyricVoice("harmony")), backgroundAbove = true)
        fun remeasure(): Int {
            view.measure(MeasureSpec.makeMeasureSpec(400, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            view.layout(0, 0, view.measuredWidth, view.measuredHeight)
            return view.measuredHeight
        }

        val collapsed = view.measuredHeight
        view.setLinePresentation(emphasized = true, snap = false, SystemClock.uptimeMillis())
        remeasure()
        ShadowSystemClock.advanceBy(Duration.ofMillis(100))
        view.frame(1_100L)
        assertTrue(view.isLayoutRequested)
        val opening = remeasure()

        view.setLinePresentation(emphasized = true, snap = true, SystemClock.uptimeMillis())
        val expanded = remeasure()
        assertTrue(opening > collapsed && opening < expanded)

        view.setLinePresentation(emphasized = false, snap = false, SystemClock.uptimeMillis())
        ShadowSystemClock.advanceBy(Duration.ofMillis(100))
        view.frame(1_200L)
        assertTrue(view.isLayoutRequested)
        val closing = remeasure()
        assertTrue(closing > collapsed && closing < expanded)
    }

    @Test
    fun harmonySlideFollowsItsExistingVelocityUntilTheQueuedStagger() {
        val row = row(line.copy(background = LyricVoice("harmony")))
        fun reveal(at: Long): Float = row.javaClass
            .getDeclaredMethod("currentBackingReveal", java.lang.Long.TYPE)
            .apply { isAccessible = true }
            .invoke(row, at) as Float

        row.setLinePresentation(emphasized = true, snap = false, now = 0L)
        val moving = reveal(100L)
        row.setLinePresentation(emphasized = false, snap = false, now = 100L, deferBackingSlide = true)
        row.setLinePresentation(emphasized = false, snap = false, now = 110L, animationDelayMs = 80L)
        assertTrue(reveal(150L) > moving)
        val atHandoff = reveal(190L)
        assertTrue(abs(reveal(191L) - atHandoff) < .02f)
        assertTrue(reveal(500L) < atHandoff)
    }

    @Test
    fun nonCjkSyllablesDoNotMergeIntoEmphasisAcrossSilentPause() {
        fun glyphEmphases(vararg tokens: LyricToken): List<List<Any?>> {
            val end = tokens.maxOf { it.end }.coerceAtLeast(1_000L)
            val view = row(LyricLine(1_000L, end, LyricVoice(tokens = tokens.toList())))
            val blocks = view.javaClass.getDeclaredField("blocks").apply { isAccessible = true }.get(view) as List<*>
            return blocks.filterNotNull().map { block ->
                val bands = block.javaClass.getDeclaredField("bands").apply { isAccessible = true }.get(block) as List<*>
                bands.filterNotNull().flatMap { band ->
                    val glyphs = band.javaClass.getDeclaredField("glyphs").apply { isAccessible = true }.get(band) as List<*>
                    glyphs.filterNotNull().map { glyph ->
                        glyph.javaClass.getDeclaredField("emphasis").apply { isAccessible = true }.get(glyph)
                    }
                }
            }
        }

        // Split English or Korean syllables separated by a real silence pause must not trigger emphasis.
        val pausedEnglishLine = LyricLine(1_000L, 3_300L, LyricVoice(tokens = listOf(
            LyricToken(1_000L, 1_300L, "Hel"),
            LyricToken(3_000L, 3_300L, "lo"),
        )))
        val pausedEnglishView = row(pausedEnglishLine).apply {
            setLinePresentation(emphasized = true, snap = true, SystemClock.uptimeMillis())
        }
        assertTrue(glyphEmphases(LyricToken(1_000L, 1_300L, "Hel"), LyricToken(3_000L, 3_300L, "lo")).flatten().all { it == null })
        assertTrue(pausedEnglishView.frame(2_100L).sameAs(pausedEnglishView.frame(2_900L)))
        assertFalse(pausedEnglishView.frame(2_900L).sameAs(pausedEnglishView.frame(3_300L)))

        val pausedKorean = glyphEmphases(LyricToken(1_000L, 1_400L, "사"), LyricToken(2_200L, 2_600L, "랑"))
        assertTrue(pausedKorean.flatten().all { it == null })

        // Untimed trailing punctuation must not merge and drag the emphasis start down to 0ms.
        val untimedPunct = glyphEmphases(LyricToken(1_000L, 1_400L, "you"), LyricToken(0L, 0L, "."))
        assertTrue(untimedPunct.flatten().all { it == null })

        // Continuous (0ms or brief consonant gap) non-CJK syllables still merge into one emphasis group.
        val contiguousEnglish = glyphEmphases(LyricToken(1_000L, 1_600L, "Hel"), LyricToken(1_600L, 2_200L, "lo"))
        assertEquals(2, contiguousEnglish.size)
        assertTrue(contiguousEnglish.all { list -> list.isNotEmpty() && list.all { it === contiguousEnglish[0][0] && it != null } })

        val briefGapEnglish = glyphEmphases(LyricToken(1_000L, 1_450L, "Hel"), LyricToken(1_500L, 2_200L, "lo"))
        assertEquals(2, briefGapEnglish.size)
        assertTrue(briefGapEnglish.all { list -> list.isNotEmpty() && list.all { it === briefGapEnglish[0][0] && it != null } })

        val contiguousKorean = glyphEmphases(LyricToken(1_000L, 1_500L, "사"), LyricToken(1_500L, 2_100L, "랑"))
        assertEquals(2, contiguousKorean.size)
        assertTrue(contiguousKorean.all { list -> list.isNotEmpty() && list.all { it === contiguousKorean[0][0] && it != null } })
    }

    private fun row(model: LyricLine = line, backgroundAbove: Boolean = false) =
        LyricInkView(RuntimeEnvironment.getApplication()).apply {
            bind(model, timing = "Word", credits = "", attribution = "", interlude = false,
                translation = false, pronunciation = false, fontWeight = 0, backgroundAbove = backgroundAbove)
            measure(MeasureSpec.makeMeasureSpec(400, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            layout(0, 0, measuredWidth, measuredHeight)
        }

    private fun LyricInkView.frame(time: Long): Bitmap {
        position = time
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { draw(Canvas(it)) }
    }

    private fun LyricInkView.countDrawLayers(): LayerCounter =
        LayerCounter(Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)).also(::draw)

    private class LayerCounter(val bitmap: Bitmap) : Canvas(bitmap) {
        var layers = 0
            private set

        override fun saveLayer(left: Float, top: Float, right: Float, bottom: Float, paint: Paint?): Int {
            layers++
            return super.saveLayer(left, top, right, bottom, paint)
        }

        override fun saveLayerAlpha(left: Float, top: Float, right: Float, bottom: Float, alpha: Int): Int {
            layers++
            return super.saveLayerAlpha(left, top, right, bottom, alpha)
        }
    }

    private fun Bitmap.peakOpacity(): Int {
        val pixels = IntArray(width * height)
        getPixels(pixels, 0, width, 0, 0, width, height)
        return pixels.maxOf(Color::alpha)
    }

    private fun Bitmap.verticalInkCenter(): Double {
        val pixels = IntArray(width * height)
        getPixels(pixels, 0, width, 0, 0, width, height)
        var totalAlpha = 0
        var weightedY = 0.0
        for (index in pixels.indices) {
            val alpha = Color.alpha(pixels[index])
            totalAlpha += alpha
            weightedY += (index / width) * alpha
        }
        check(totalAlpha > 0)
        return weightedY / totalAlpha
    }

    private fun Bitmap.horizontalInkSpread(): Double {
        val pixels = IntArray(width * height)
        getPixels(pixels, 0, width, 0, 0, width, height)
        var totalAlpha = 0
        var sum = 0.0
        var squares = 0.0
        for (index in pixels.indices) {
            val alpha = Color.alpha(pixels[index])
            val x = (index % width).toDouble()
            totalAlpha += alpha
            sum += x * alpha
            squares += x * x * alpha
        }
        check(totalAlpha > 0)
        val center = sum / totalAlpha
        return sqrt(squares / totalAlpha - center * center)
    }
}
