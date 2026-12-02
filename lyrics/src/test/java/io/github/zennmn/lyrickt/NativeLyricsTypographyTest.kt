package io.github.zennmn.lyrickt

import android.app.Activity
import android.content.Context
import android.graphics.Typeface
import android.os.SystemClock
import android.text.StaticLayout
import android.text.TextPaint
import android.util.TypedValue
import android.view.View
import androidx.recyclerview.widget.LinearLayoutManager
import org.junit.Assert.assertEquals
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
class NativeLyricsTypographyTest {
    @Test
    fun hostSizesApplyToEveryVoiceBeforeBindingAndDefaultsRestore() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val row = LyricInkView(host.get())
            val custom = LyricTypography(
                mainTextSizeSp = 46f,
                backgroundTextSizeSp = 31f,
                translationTextSizeSp = 27f,
                pronunciationTextSizeSp = 24f,
                backgroundTranslationTextSizeSp = 19f,
                backgroundPronunciationTextSizeSp = 17f,
                lineSpacingDp = 33f,
                leftContentInsetDp = 48f,
                rightContentInsetDp = 23f,
            )
            row.setTypography(custom)
            row.bind(line(), timing = "Word", credits = "", attribution = "", interlude = false,
                translation = true, pronunciation = true, fontWeight = 0)
            row.setLinePresentation(emphasized = true, snap = true, SystemClock.uptimeMillis(),
                backgroundExpanded = true)
            row.layoutForTest()

            assertBlockSize(row, backing = false, sizeSp = 46f)
            assertBlockSize(row, backing = true, sizeSp = 31f)
            assertBlockSize(row, backing = false, translation = true, sizeSp = 27f)
            assertBlockSize(row, backing = true, translation = true, sizeSp = 19f)
            assertBlockSize(row, backing = false, pronunciation = true, sizeSp = 24f)
            assertBlockSize(row, backing = true, pronunciation = true, sizeSp = 17f)
            assertEquals(dp(row, 48f), row.block(backing = false).x, .01f)

            row.setTypography(LyricTypography())
            row.layoutForTest()
            assertBlockSize(row, backing = false, sizeSp = LyricMotion.karaokeMainSp)
            assertBlockSize(row, backing = true, sizeSp = LyricMotion.backgroundSp)
            assertBlockSize(row, backing = false, translation = true,
                sizeSp = LyricMotion.karaokeTranslationSp)
            assertBlockSize(row, backing = true, translation = true,
                sizeSp = LyricMotion.backgroundTranslationSp)
            assertBlockSize(row, backing = false, pronunciation = true,
                sizeSp = LyricMotion.karaokePronunciationSp)
            assertBlockSize(row, backing = true, pronunciation = true,
                sizeSp = LyricMotion.backgroundPronunciationSp)
            assertEquals(dp(row, LyricMotion.karaokeContentInsetDp), row.block(backing = false).x, .01f)
        }
    }

    @Test
    fun textOffsetScalesEveryVoiceAndChangingOnlyInheritanceReflowsTheBackingAnnotations() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val row = LyricInkView(host.get())
            val typography = LyricTypography(
                mainTextSizeSp = 40f,
                backgroundTextSizeSp = 24f,
                translationTextSizeSp = 24f,
                pronunciationTextSizeSp = 20f,
                textSizeOffsetSp = 10f,
            )
            row.setTypography(typography)
            row.bind(line(), timing = "Word", credits = "", attribution = "", interlude = false,
                translation = true, pronunciation = true, fontWeight = 0)
            row.setLinePresentation(emphasized = true, snap = true, SystemClock.uptimeMillis(),
                backgroundExpanded = true)
            row.layoutForTest()

            assertBlockSize(row, backing = false, sizeSp = 50f)
            assertBlockSize(row, backing = true, sizeSp = 30f)
            assertBlockSize(row, backing = false, translation = true, sizeSp = 30f)
            assertBlockSize(row, backing = true, translation = true, sizeSp = 30f)
            assertBlockSize(row, backing = false, pronunciation = true, sizeSp = 25f)
            assertBlockSize(row, backing = true, pronunciation = true, sizeSp = 25f)

            val independentBacking = typography.copy(inheritBackgroundAnnotationSizes = false)
            row.setTypography(independentBacking)
            row.layoutForTest()
            assertBlockSize(row, backing = true, translation = true, sizeSp = 17.5f)
            assertBlockSize(row, backing = true, pronunciation = true, sizeSp = 17.5f)

            row.setTypography(independentBacking.copy(
                backgroundTranslationTextSizeSp = 16f,
                backgroundPronunciationTextSizeSp = 12f,
                textSizeOffsetSp = -10f,
            ))
            row.layoutForTest()
            assertBlockSize(row, backing = false, sizeSp = 30f)
            assertBlockSize(row, backing = true, translation = true, sizeSp = 12f)
            assertBlockSize(row, backing = true, pronunciation = true, sizeSp = 9f)
        }
    }

    @Test
    fun refreshingTheThemeTypefaceRebuildsThePausedSweepWithoutMovingPlayback() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            var font = Typeface.SANS_SERIF
            val theme = object : LyricInkTheme by DefaultLyricInkTheme {
                override fun typeface(context: Context, sizeSp: Float, weight: Int, exactWeight: Boolean): Typeface =
                    font
            }
            val view = NativeLyricsView(host.get(), theme)
            host.get().setContentView(view)
            val paused = 2_600L
            view.setSong(LyricSong(timing = "Word", duration = 5_000L, lines = listOf(longLine())),
                positionMs = paused, playing = false)
            view.layoutForTest()

            val row = view.firstVisibleLyric() as LyricInkView
            val before = row.sweepDistance(paused)
            val focus = view.focusedAdapterPositionForTest()
            assertEquals(font, row.block(backing = false).typeface)

            font = Typeface.MONOSPACE
            view.refreshTypeface()
            view.layoutForTest()

            val refreshed = view.firstVisibleLyric() as LyricInkView
            assertEquals(font, refreshed.block(backing = false).typeface)
            assertTrue(before != refreshed.sweepDistance(paused))
            assertEquals(paused, refreshed.position)
            assertEquals(paused, view.mediaPositionForTest())
            assertEquals(focus, view.focusedAdapterPositionForTest())
        }
    }

    @Test
    fun pausedTypographyChangeRewrapsAndRebuildsTheSweepAtTheSameMediaTime() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val row = LyricInkView(host.get())
            row.bind(longLine(), timing = "Word", credits = "", attribution = "", interlude = false,
                translation = false, pronunciation = false, fontWeight = 0)
            row.position = 2_600L
            row.setLinePresentation(emphasized = true, snap = true, SystemClock.uptimeMillis())
            row.layoutForTest(width = 400)

            val beforeHeight = row.height
            val beforeDistance = row.sweepDistance(2_600L)
            row.setTypography(LyricTypography(
                mainTextSizeSp = 70f,
                leftContentInsetDp = 110f,
                rightContentInsetDp = 110f,
            ))
            row.layoutForTest(width = 400)

            assertTrue("typography did not add wrapped rows: $beforeHeight -> ${row.height}",
                row.height > beforeHeight)
            assertTrue("typography change lost the paused sweep cursor", beforeDistance != row.sweepDistance(2_600L))
            assertEquals(2_600L, row.position)
        }
    }

    @Test
    fun liveWindowTypographyKeepsBrowseAnchorFocusSpacingAndPlaybackTime() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val view = NativeLyricsView(host.get())
            host.get().setContentView(view)
            view.showAnnotations(translation = true, pronunciation = true)
            view.setSong(browseSong(), positionMs = 4_000L, playing = false)
            view.layoutForTest()

            (view.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(3, 72)
            view.layoutForTest()
            view.setManualBrowseForTest()
            val anchor = view.firstVisibleLyric()
            val anchorPosition = view.getChildAdapterPosition(anchor)
            val anchorTop = anchor.top + anchor.translationY
            val clock = view.mediaPositionForTest()
            val focus = view.focusedAdapterPositionForTest()

            val typography = LyricTypography(
                mainTextSizeSp = 41f,
                backgroundTextSizeSp = 28f,
                translationTextSizeSp = 25f,
                pronunciationTextSizeSp = 22f,
                lineSpacingDp = 35f,
                lineSpacingOffsetDp = 5f,
                leftContentInsetDp = 44f,
                rightContentInsetDp = 28f,
            )
            view.setTypography(typography)
            view.layoutForTest(width = 520)

            val reflowed = checkNotNull(view.findViewHolderForAdapterPosition(anchorPosition)).itemView
            assertEquals("manual browse row moved during typography reflow", anchorTop, reflowed.top + reflowed.translationY, 1f)
            assertEquals(clock, view.mediaPositionForTest())
            assertEquals(focus, view.focusedAdapterPositionForTest())
            val first = checkNotNull(view.findViewHolderForAdapterPosition(anchorPosition)).itemView
            val second = checkNotNull(view.findViewHolderForAdapterPosition(anchorPosition + 1)).itemView
            assertEquals(dp(view, 40f), (second.top - first.bottom).toFloat(), .01f)

            view.setTypography(typography.copy(lineSpacingOffsetDp = -45f))
            view.layoutForTest(width = 520)

            val firstWithNoGap = checkNotNull(view.findViewHolderForAdapterPosition(anchorPosition)).itemView
            val secondWithNoGap = checkNotNull(view.findViewHolderForAdapterPosition(anchorPosition + 1)).itemView
            assertEquals(firstWithNoGap.bottom, secondWithNoGap.top)
        }
    }

    @Test
    fun hostCanSwitchInlinePronunciationWhilePaused() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val view = NativeLyricsView(host.get())
            host.get().setContentView(view)
            val typography = LyricTypography(mainTextSizeSp = 34f, pronunciationTextSizeSp = 20f)
            val line = LyricLine(1_000L, 3_000L, LyricVoice(
                text = "別々",
                tokens = listOf(
                    LyricToken(1_000L, 2_000L, "別", pronunciation = "betsu"),
                    LyricToken(2_000L, 3_000L, "々", pronunciation = "betsu"),
                ),
            ), duetRightAligned = true)
            val paused = 1_800L
            view.showAnnotations(translation = false, pronunciation = true)
            view.setTypography(typography)
            view.setSong(LyricSong(timing = "Word", duration = 3_000L, lines = listOf(line)),
                positionMs = paused, playing = false)
            view.layoutForTest()

            fun row() = view.firstVisibleLyric() as LyricInkView
            val centeredBody = row().block(backing = false).x
            val centeredReading = row().block(backing = false, pronunciation = true).x
            assertTrue(centeredBody > centeredReading)
            val times = listOf(1_000L, paused, 2_000L, 2_100L, 3_000L)
            val centeredSweep = times.map { row().sweepDistance(it) }

            val amllTypography = typography.copy(inlinePronunciationLayout = InlinePronunciationLayout.AMLL)
            assertEquals(InlinePronunciationLayout.AMLL, amllTypography.copy(mainTextSizeSp = 36f).inlinePronunciationLayout)
            view.setTypography(amllTypography)
            view.layoutForTest()

            val start = row().block(backing = false).x
            assertEquals(start, row().block(backing = false, pronunciation = true).x, .01f)
            assertTrue(start < centeredReading)
            assertEquals(paused, row().position)
            assertEquals(paused, view.mediaPositionForTest())
            assertEquals(centeredSweep, times.map { row().sweepDistance(it) })

            view.setTypography(typography)
            view.layoutForTest()

            assertEquals(centeredBody, row().block(backing = false).x, .01f)
            assertEquals(centeredReading, row().block(backing = false, pronunciation = true).x, .01f)
        }
    }

    private fun line() = LyricLine(
        1_000L, 5_000L,
        LyricVoice(
            text = "MAIN",
            tokens = listOf(LyricToken(1_000L, 5_000L, "MAIN")),
            translation = "MAIN TRANSLATION",
            pronunciation = "MAIN READING",
        ),
        background = LyricVoice(
            text = "HARMONY",
            tokens = listOf(LyricToken(1_000L, 5_000L, "HARMONY")),
            translation = "HARMONY TRANSLATION",
            pronunciation = "HARMONY READING",
        ),
    )

    private fun longLine() = LyricLine(
        1_000L, 5_000L,
        LyricVoice(
            text = "RENDER THE MEASURED SWEEP ACROSS THIS WIDE LYRIC LINE",
            tokens = listOf(LyricToken(
                1_000L, 5_000L, "RENDER THE MEASURED SWEEP ACROSS THIS WIDE LYRIC LINE",
            )),
        ),
    )

    private fun browseSong() = LyricSong(
        timing = "Word",
        duration = 30_000L,
        lines = (0 until 10).map { index ->
            val begin = index * 2_500L
            val end = begin + 2_100L
            LyricLine(
                begin, end,
                LyricVoice(
                    text = "long lyric row $index keeps wrapping while the window changes",
                    tokens = listOf(LyricToken(
                        begin, end, "long lyric row $index keeps wrapping while the window changes",
                    )),
                    translation = "translation $index",
                    pronunciation = "reading $index",
                ),
            )
        },
    )

    private fun assertBlockSize(
        row: LyricInkView,
        backing: Boolean,
        translation: Boolean = false,
        pronunciation: Boolean = false,
        sizeSp: Float,
    ) {
        assertEquals(sp(row, sizeSp), row.block(backing, translation, pronunciation).textSize, .01f)
    }

    private fun LyricInkView.block(
        backing: Boolean,
        translation: Boolean = false,
        pronunciation: Boolean = false,
    ): BlockProbe = blocks().first { block ->
        block.backing == backing && block.translation == translation &&
            block.pronunciation == pronunciation && !block.writerCredit && !block.attribution
    }

    private fun LyricInkView.blocks(): List<BlockProbe> {
        val blocks = javaClass.getDeclaredField("blocks").apply { isAccessible = true }.get(this) as List<*>
        return blocks.map { value ->
            val block = checkNotNull(value)
            val paint = block.field("paint") as TextPaint
            BlockProbe(
                textSize = paint.textSize,
                typeface = paint.typeface,
                x = block.field("x") as Float,
                lineCount = (block.field("layout") as StaticLayout).lineCount,
                backing = block.field("backing") as Boolean,
                translation = block.field("translation") as Boolean,
                pronunciation = block.field("pronunciation") as Boolean,
                writerCredit = block.field("writerCredit") as Boolean,
                attribution = block.field("attribution") as Boolean,
            )
        }
    }

    private fun LyricInkView.sweepDistance(timeMs: Long): Float {
        val track = javaClass.getDeclaredField("mainSweep").apply { isAccessible = true }.get(this)
            ?: error("timed line has no sweep")
        val sample = track.javaClass.getMethod("sample", Long::class.javaPrimitiveType).invoke(track, timeMs)
        return sample.javaClass.getMethod("getDistance").invoke(sample) as Float
    }

    private fun NativeLyricsView.setManualBrowseForTest() {
        javaClass.getDeclaredField("browsing").apply { isAccessible = true }.setBoolean(this, true)
        javaClass.getDeclaredField("touched").apply { isAccessible = true }.setBoolean(this, true)
    }

    private fun NativeLyricsView.firstVisibleLyric(): View =
        (0 until childCount).map(::getChildAt).first { it.bottom + it.translationY > 0f }

    private fun NativeLyricsView.layoutForTest(width: Int = 680, height: Int = 1_000) {
        shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(32))
        measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        layout(0, 0, width, height)
        shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(32))
    }

    private fun LyricInkView.layoutForTest(width: Int = 400) {
        measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        layout(0, 0, measuredWidth, measuredHeight)
    }

    private fun NativeLyricsView.mediaPositionForTest(): Long = javaClass
        .getDeclaredField("position").apply { isAccessible = true }.getLong(this)

    private fun NativeLyricsView.focusedAdapterPositionForTest(): Int = javaClass
        .getDeclaredField("installedFocusPosition").apply { isAccessible = true }.getInt(this)

    private fun Any.field(name: String): Any? =
        javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)

    private fun sp(view: View, value: Float): Float = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_SP, value, view.resources.displayMetrics,
    )

    private fun dp(view: View, value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, view.resources.displayMetrics)

    private data class BlockProbe(
        val textSize: Float,
        val typeface: Typeface?,
        val x: Float,
        val lineCount: Int,
        val backing: Boolean,
        val translation: Boolean,
        val pronunciation: Boolean,
        val writerCredit: Boolean,
        val attribution: Boolean,
    )
}
