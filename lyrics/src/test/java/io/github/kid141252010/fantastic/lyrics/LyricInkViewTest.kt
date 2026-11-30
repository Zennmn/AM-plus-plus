package io.github.kid141252010.fantastic.lyrics

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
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
    fun canvasDrawsTheAmllRestingAndActiveLevelsAndHoldsThroughTheWordGap() {
        val row = row().apply { reduceMotion = true }
        val now = SystemClock.uptimeMillis()
        row.setLinePresentation(emphasized = false, snap = true, now)
        assertEquals(51, row.frame(0L).peakOpacity())
        row.setLinePresentation(emphasized = true, snap = true, now)
        assertEquals(102, row.frame(0L).peakOpacity())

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
    fun leadingHarmonyChangesRowHeightDuringItsSlide() {
        val view = row(line.copy(background = LyricVoice("harmony")), backgroundAbove = true)
        fun remeasure(): Int {
            view.measure(MeasureSpec.makeMeasureSpec(400, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            view.layout(0, 0, view.measuredWidth, view.measuredHeight)
            return view.measuredHeight
        }

        val collapsed = view.measuredHeight
        val fontPx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP, LyricMotion.karaokeMainSp, view.resources.displayMetrics)
        assertEquals(.3f * fontPx, (collapsed - row().measuredHeight).toFloat(), 1f)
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
