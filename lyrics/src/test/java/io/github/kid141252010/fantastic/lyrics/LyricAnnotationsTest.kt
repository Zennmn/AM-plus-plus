package io.github.kid141252010.fantastic.lyrics

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Looper
import android.os.SystemClock
import android.view.View
import androidx.recyclerview.widget.RecyclerView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LyricAnnotationsTest {
    @Test
    fun bothAnnotationTogglesReenterFromBelowWithoutRebindingTheList() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val view = NativeLyricsView(host.get())
            host.get().setContentView(view)
            view.showAnnotations(translation = false, pronunciation = false)
            view.setFocusCenter(320f)
            view.setSong(annotationSong(), positionMs = 1_500L, playing = false)
            view.layoutForTest()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_200))

            val initialRow = view.firstRow()
            val collapsedHeight = initialRow.height
            assertEquals(1_500L, initialRow.position)
            assertFalse(initialRow.contentDescription.contains("TRANSLATION"))
            assertFalse(initialRow.contentDescription.contains("READING"))
            var rebinds = 0
            view.adapter!!.registerAdapterDataObserver(object : RecyclerView.AdapterDataObserver() {
                override fun onChanged() { rebinds++ }
                override fun onItemRangeChanged(positionStart: Int, itemCount: Int, payload: Any?) { rebinds++ }
            })

            view.showAnnotations(translation = true, pronunciation = true)
            view.layoutImmediately()
            val expandedRow = view.firstRow()
            val expandedHeight = expandedRow.height
            assertTrue("annotation sublines did not affect measured height", expandedHeight > collapsedHeight)
            assertTrue(expandedRow.contentDescription.contains("TRANSLATION"))
            assertTrue(expandedRow.contentDescription.contains("READING"))
            assertEquals(1_500L, expandedRow.position)
            val startY = maxOf(view.height, view.rootView.height) * 2f
            assertEquals(startY, expandedRow.top + expandedRow.translationY, 1f)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(128))
            val movingRow = view.firstRow()
            assertTrue(movingRow.top + movingRow.translationY < startY)

            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_200))
            val settledRow = view.firstRow()
            assertEquals(1_500L, settledRow.position)
            assertEquals(0f, settledRow.translationY, .01f)

            view.showAnnotations(translation = false, pronunciation = false)
            view.layoutImmediately()
            val collapsedRow = view.firstRow()
            assertEquals(collapsedHeight, view.firstRow().height)
            assertEquals(maxOf(view.height, view.rootView.height) * 2f,
                collapsedRow.top + collapsedRow.translationY, 1f)
            assertFalse(collapsedRow.contentDescription.contains("TRANSLATION"))
            assertEquals(1_500L, collapsedRow.position)
            assertEquals(0, rebinds)
        }
    }

    @Test
    fun unchangedAnnotationAvailabilityDoesNotRequestNewInkLayout() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val row = LyricInkView(host.get()).apply {
                bind(LyricLine(1_000L, 2_000L, LyricVoice(text = "MAIN")), timing = "Line",
                    credits = "", attribution = "", interlude = false, translation = false,
                    pronunciation = false, fontWeight = 0)
                layoutForTest()
            }
            assertFalse(row.setAnnotations(translation = true, pronunciation = true))
            assertFalse(row.isLayoutRequested)
        }
    }

    @Test
    fun switchingToInlineReadingCommitsTheNewLayoutInTheRebuildFrame() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val line = LyricLine(1_000L, 2_000L, LyricVoice(
                text = "MAIN",
                translation = "TRANSLATION",
                tokens = listOf(LyricToken(1_000L, 2_000L, "MAIN", pronunciation = "reading")),
            ))
            val row = LyricInkView(host.get())
            row.bind(line, timing = "Word", credits = "", attribution = "", interlude = false,
                translation = true, pronunciation = false, fontWeight = 0)
            row.layoutForTest()
            val translatedHeight = row.height
            assertTrue(row.contentDescription.contains("TRANSLATION"))
            assertTrue(row.setAnnotations(translation = false, pronunciation = true))
            row.layoutForTest()
            val readingHeight = row.height
            assertTrue(row.contentDescription.contains("reading"))
            assertFalse(row.contentDescription.contains("TRANSLATION"))
            assertTrue(row.setAnnotations(translation = true, pronunciation = true))
            row.layoutForTest()
            assertTrue(row.height > maxOf(translatedHeight, readingHeight))
        }
    }

    @Test
    fun annotationInkStaysAtAmllThirtyPercentWhileTheMainTextIsSwept() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val line = LyricLine(
                1_000L,
                2_000L,
                LyricVoice(
                    text = "MAIN",
                    tokens = listOf(LyricToken(1_000L, 2_000L, "MAIN")),
                    translation = "TRANSLATION ".repeat(12),
                    pronunciation = "READING ".repeat(12),
                ),
            )
            val row = LyricInkView(host.get()).apply {
                bind(line, timing = "Word", credits = "", attribution = "", interlude = false,
                    translation = true, pronunciation = true, fontWeight = 0)
                measure(
                    View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                )
                layout(0, 0, measuredWidth, measuredHeight)
                reduceMotion = true
                setLinePresentation(emphasized = true, snap = true, now = SystemClock.uptimeMillis())
            }

            val pixels = row.frame(2_000L).pixels()
            val alphas = IntArray(256)
            for (color in pixels) alphas[Color.alpha(color)]++

            // The completed main word reaches full coverage. Translation and romanization are
            // separate, unswept sublines and keep the CSS opacity of 0.3.
            assertTrue("main lyric pixel was not fully bright", alphas[255] > 0)
            val annotationPixels = (74..79).sumOf { alphas[it] }
            assertTrue("translation/romanization was not painted near 30% opacity", annotationPixels > 0)
        }
    }

    private fun annotationSong() = LyricSong(
        timing = "Word",
        duration = 3_000L,
        lines = listOf(
            LyricLine(
                1_000L,
                2_000L,
                LyricVoice(
                    text = "MAIN",
                    tokens = listOf(LyricToken(1_000L, 2_000L, "MAIN")),
                    translation = "TRANSLATION",
                    pronunciation = "READING",
                ),
            ),
        ),
    )

    private fun NativeLyricsView.layoutForTest() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32))
        layoutImmediately()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32))
    }

    private fun NativeLyricsView.layoutImmediately() {
        measure(
            View.MeasureSpec.makeMeasureSpec(680, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1_000, View.MeasureSpec.EXACTLY),
        )
        layout(0, 0, 680, 1_000)
    }

    private fun LyricInkView.layoutForTest() {
        measure(
            View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        layout(0, 0, measuredWidth, measuredHeight)
    }

    private fun NativeLyricsView.firstRow() =
        checkNotNull(findViewHolderForAdapterPosition(0)).itemView as LyricInkView

    private fun LyricInkView.frame(time: Long): Bitmap {
        position = time
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            .also { draw(Canvas(it)) }
    }

    private fun Bitmap.pixels(): IntArray =
        IntArray(width * height).also { getPixels(it, 0, width, 0, 0, width, height) }
}
