package io.github.zennmn.lyrickt

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import androidx.recyclerview.widget.LinearLayoutManager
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
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sqrt

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NativeLyricsViewTest {
    @Test
    fun seekPreviewIgnoresStaleSamplesAndSurvivesSameSongReplacement() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val view = NativeLyricsView(host.get())
            host.get().setContentView(view)
            view.setSong(song("first"), 1_100L)
            view.layoutForTest()
            assertEquals(1_100L, view.row().position)

            view.previewSeek(1_500L)
            view.syncPlayback(1_230L, false, discontinuity = true)
            view.layoutForTest()
            assertEquals(1_500L, view.row().position)

            view.previewSeek(1_700L)
            view.replaceSong(song("refreshed"))
            view.syncPlayback(1_500L, false, discontinuity = true)
            view.confirmSeek(1_510L, false, requestedPositionMs = 1_500L)
            view.layoutForTest()
            assertEquals(1_700L, view.row().position)

            view.confirmSeek(1_730L, false, requestedPositionMs = 1_700L)
            view.layoutForTest()
            assertEquals(1_730L, view.row().position)
        }
    }

    @Test
    fun aHostWithoutSeekConfirmationResumesItsLatestClockSample() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val view = NativeLyricsView(host.get())
            host.get().setContentView(view)
            val requested = ArrayList<Long>()
            view.onSeek = { requested.add(it) }
            view.setSong(song("first"), 1_520L)
            view.layoutForTest()

            view.row().performClick()
            view.syncPlayback(1_610L, false)
            view.layoutForTest()
            assertEquals(listOf(1_000L), requested)
            assertEquals(1_000L, view.row().position)

            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(8))
            view.layoutForTest()
            assertEquals(1_610L, view.row().position)
        }
    }

    @Test
    fun anAuthoritativePositionReaderHoldsDuringAStallAndUsesTheNextReading() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val view = NativeLyricsView(host.get())
            host.get().setContentView(view)
            var sourcePosition: Long? = 1_520L
            view.playbackPositionReader = { sourcePosition }
            view.setSong(song("first"), 1_520L)
            view.layoutForTest()
            view.syncPlayback(1_520L, playing = true)
            org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofMillis(200))
            view.runSingleFrameForTest()
            assertEquals(1_520L, view.row().position)

            sourcePosition = 1_610L
            org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofMillis(100))
            view.runSingleFrameForTest()
            assertEquals(1_610L, view.row().position)

            sourcePosition = null
            view.syncPlayback(1_800L, playing = true)
            org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofMillis(100))
            view.runSingleFrameForTest()
            assertEquals(1_610L, view.row().position)
        }
    }

    @Test
    fun centersTheMeasuredGroupAgainWhenAnnotationsChangeItsHeight() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val view = NativeLyricsView(host.get())
            host.get().setContentView(view)
            view.showAnnotations(translation = false, pronunciation = false)
            view.setFocusCenter(320f)
            view.setSong(song("translation adds another row"), 1_500L)
            view.layoutForTest()
            val initialHeight = view.row().height
            assertEquals(320f, view.row().top + initialHeight * .5f, 1f)

            view.showAnnotations(translation = true, pronunciation = false)
            view.layoutForTest()
            val expandedHeight = view.row().height
            assertTrue(expandedHeight > initialHeight)
            assertEquals(320f, view.row().top + expandedHeight * .5f, 1f)
        }
    }

    @Test
    fun creditsBlurDuringLyricsAndClearAtTheEnd() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val view = NativeLyricsView(host.get())
            host.get().setContentView(view)
            view.setSong(song("").copy(credits = listOf("Writer")), 1_500L)
            view.layoutForTest()
            fun creditsRenderEffect(): Any? {
                val credits = checkNotNull(view.findViewHolderForAdapterPosition(1)).itemView
                return credits.javaClass.getDeclaredField("rowRenderEffect")
                    .apply { isAccessible = true }.get(credits)
            }

            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
            assertTrue(creditsRenderEffect() != null)

            view.syncPlayback(2_200L, playing = false)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
            assertEquals(null, creditsRenderEffect())
        }
    }

    @Test
    fun portraitAnchorsInterludeDotsRatherThanTheNextLyric() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val view = NativeLyricsView(host.get())
            host.get().setContentView(view)
            val future = LyricLine(9_000L, 10_000L, LyricVoice("future"))
            view.setSong(LyricSong(timing = "Line", duration = 10_000L, lines = listOf(future)), 4_000L)
            view.layoutForTest()
            val dots = checkNotNull(view.findViewHolderForAdapterPosition(0)).itemView
            assertTrue(dots is LyricInterludeView)
            assertEquals(view.height * .1f, dots.top.toFloat(), 1f)
            assertEquals(view.interludeMargin(LyricMotion.karaokeRowTopPaddingDp),
                checkNotNull(view.findViewHolderForAdapterPosition(1)).itemView.top - dots.bottom)
        }
    }

    @Test
    fun interludeBalancesAdjacentSpacingAndKeepsFocusUntilTheAuthoredBoundary() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val view = NativeLyricsView(host.get())
            host.get().setContentView(view)
            val lines = listOf(
                LyricLine(0L, 2_000L, LyricVoice("previous")),
                LyricLine(12_000L, 14_000L, LyricVoice("next")),
            )
            view.setSong(LyricSong(timing = "Line", duration = 14_000L, lines = lines), 1_000L)
            view.layoutForTest()
            fun item(position: Int) = checkNotNull(view.findViewHolderForAdapterPosition(position)).itemView
            val lineSpacing = item(1).top - item(0).bottom
            assertTrue(lineSpacing > 0)

            view.syncPlayback(4_000L, playing = false, discontinuity = true)
            view.layoutForTest()
            val dots = item(1)
            assertTrue(dots is LyricInterludeView)
            assertEquals(view.interludeMargin(LyricMotion.karaokeRowBottomPaddingDp), dots.top - item(0).bottom)
            assertEquals(view.interludeMargin(LyricMotion.karaokeRowTopPaddingDp), item(2).top - dots.bottom)

            view.syncPlayback(11_800L, playing = false)
            view.layoutForTest()
            assertEquals(1, view.focusedAdapterPositionForTest())
            assertTrue(item(1) is LyricInterludeView)

            view.syncPlayback(12_000L, playing = false)
            view.layoutForTest()
            assertTrue(item(1) is LyricInkView)
            assertEquals(lineSpacing, item(1).top - item(0).bottom)
        }
    }

    private fun NativeLyricsView.interludeMargin(bodyPaddingDp: Float): Int {
        val metrics = resources.displayMetrics
        val padding = (LyricTypography().timedMainTextPx(metrics) * .4f).roundToInt()
        return padding - (bodyPaddingDp * metrics.density).roundToInt()
    }

    @Test
    fun annotationRebuildAnchorsTheInterludeWhileTheLyricGroupsEnter() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val view = NativeLyricsView(host.get())
            host.get().setContentView(view)
            view.showAnnotations(translation = false, pronunciation = false)
            val future = LyricLine(12_000L, 14_000L, LyricVoice("future", translation = "translation"))
            view.setSong(LyricSong(timing = "Line", duration = 14_000L, lines = listOf(future)), 4_000L)
            view.layoutForTest()

            view.showAnnotations(translation = true, pronunciation = false)
            view.measure(
                View.MeasureSpec.makeMeasureSpec(680, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY),
            )
            view.layout(0, 0, 680, 1_000)

            val dots = checkNotNull(view.findViewHolderForAdapterPosition(0)).itemView
            val next = checkNotNull(view.findViewHolderForAdapterPosition(1)).itemView
            assertTrue(dots is LyricInterludeView)
            assertEquals(0f, dots.translationY, 0.001f)
            assertEquals(2f * maxOf(view.height, view.rootView.height), next.top + next.translationY, 0.5f)
            assertEquals(view.interludeMargin(LyricMotion.karaokeRowTopPaddingDp), next.top - dots.bottom)

            view.syncPlayback(10_000L, playing = false)
            view.layoutForTest()
            assertTrue(view.findViewHolderForAdapterPosition(0)?.itemView is LyricInterludeView)
            view.showAnnotations(translation = false, pronunciation = false)
            view.layoutForTest()
            assertTrue(view.findViewHolderForAdapterPosition(0)?.itemView is LyricInkView)
        }
    }

    @Test
    fun clickingPastAnInterludeDoesNotReopenItAtAnEarlyDecoderReceipt() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val view = NativeLyricsView(host.get())
            host.get().setContentView(view)
            view.onSeek = {}
            val nextStart = 81_380L
            val lines = listOf(
                LyricLine(63_389L, 64_516L, LyricVoice("previous")),
                LyricLine(nextStart, 83_215L, LyricVoice("next")),
            )
            view.setSong(LyricSong(timing = "Line", duration = 85_000L, lines = lines), 67_000L)
            view.layoutForTest()
            assertTrue(view.findViewHolderForAdapterPosition(1)?.itemView is LyricInterludeView)
            checkNotNull(view.findViewHolderForAdapterPosition(2)).itemView.performClick()
            view.layoutForTest()
            view.resetFrameWorkCountersForTest()

            view.confirmSeek(nextStart - 22L, playing = false, requestedPositionMs = nextStart)
            view.layoutForTest()
            val target = checkNotNull(view.findViewHolderForAdapterPosition(1)).itemView as LyricInkView
            assertEquals(nextStart, target.position)
            assertEquals(0L, view.frameWorkCountersForTest().focusUpdates)

            view.syncPlayback(nextStart - 3_000L, playing = false, discontinuity = true)
            view.layoutForTest()
            assertTrue(view.findViewHolderForAdapterPosition(1)?.itemView is LyricInterludeView)

            view.syncPlayback(nextStart - 800L, playing = false, discontinuity = true)
            view.layoutForTest()
            assertTrue(view.findViewHolderForAdapterPosition(1)?.itemView is LyricInkView)
            assertEquals(1, view.focusedAdapterPositionForTest())
        }
    }

    @Test
    fun timedDuetsUseChronologicalRowsForFocusAndClicks() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val view = NativeLyricsView(host.get())
            host.get().setContentView(view)
            val requested = ArrayList<Long>()
            view.onSeek = { requested += it }

            view.setSong(duetSong(), 100L)
            view.layoutForTest()
            val right = checkNotNull(view.findViewHolderForAdapterPosition(0)).itemView
            val left = checkNotNull(view.findViewHolderForAdapterPosition(1)).itemView
            assertEquals("right", right.contentDescription)
            assertEquals("left", left.contentDescription)
            assertEquals(view.height * .1f, right.top.toFloat(), 1f)
            assertEquals(1f, (right as LyricInkView).alphaAt(SystemClock.uptimeMillis()), .001f)
            assertEquals(0f, (left as LyricInkView).alphaAt(SystemClock.uptimeMillis()), .001f)

            view.syncPlayback(700L, playing = false)
            view.layoutForTest()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(800))
            assertEquals(view.height * .1f, right.top.toFloat(), 1f)
            assertEquals(1f, right.alphaAt(SystemClock.uptimeMillis()), .001f)
            assertEquals(1f, left.alphaAt(SystemClock.uptimeMillis()), .001f)

            view.confirmSeek(700L, playing = false)
            view.layoutForTest()
            assertEquals(view.height * .1f, right.top.toFloat(), 1f)
            assertEquals(1f, left.alphaAt(SystemClock.uptimeMillis()), .001f)

            right.performClick()
            left.performClick()
            assertEquals(listOf(619L, 646L), requested)
        }
    }

    @Test
    fun installingPlainTextWithAPlayingClockStartsAtTheTopAndKeepsTheClockForReplacement() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val view = NativeLyricsView(host.get())
            // Drive layout and the clock explicitly so scheduled frames cannot run to the end of the song.
            view.setLightweightMode(true)
            val timed = longSong()
            val plain = timed.copy(timing = "None", lines = List(80) { LyricLine(0, 0, LyricVoice("plain $it")) })
            view.onSeek = { error("plain text dispatched a seek") }
            view.onLyricLongPress = { error("plain text dispatched a long press") }

            for (prepared in listOf(false, true)) {
                view.setSong(timed, 16_500L)
                view.layoutForTest()
                val layout = view.layoutManager as LinearLayoutManager
                assertTrue(layout.findFirstVisibleItemPosition() > 0)
                val anchorTime = SystemClock.uptimeMillis()
                if (prepared) view.setPreparedSong(NativeLyricsView.prepareSong(plain), 8_500L, playing = true)
                else view.setSong(plain, 8_500L, playing = true)
                view.layoutForTest()
                assertEquals(0, layout.findFirstVisibleItemPosition())
                assertEquals(view.paddingTop, view.row().top)
                assertTrue(!view.row().performClick())
                assertTrue(!view.row().performLongClick())

                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
                view.replaceSong(timed)
                view.layoutForTest()
                view.runSingleFrameForTest()
                assertEquals(4, view.focusedAdapterPositionForTest())
                val focused = checkNotNull(layout.findViewByPosition(4)) as LyricInkView
                assertEquals(8_500L + SystemClock.uptimeMillis() - anchorTime, focused.position)
            }
        }
    }

    @Test
    fun staticLyricsKeepTheirInputOrder() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val view = NativeLyricsView(host.get())
            host.get().setContentView(view)
            view.setSong(LyricSong(
                timing = "None",
                duration = 3_000L,
                lines = listOf(
                    LyricLine(2_000L, 3_000L, LyricVoice("first")),
                    LyricLine(1_000L, 2_000L, LyricVoice("second")),
                ),
            ))
            view.layoutForTest()

            assertEquals("first", checkNotNull(view.findViewHolderForAdapterPosition(0)).itemView.contentDescription)
            assertEquals("second", checkNotNull(view.findViewHolderForAdapterPosition(1)).itemView.contentDescription)
        }
    }

    @Test
    fun scrollStaggerDoesNotDelayMainScale() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val view = LyricInkView(host.get())
            view.bind(
                LyricLine(0L, 1_000L, LyricVoice("line",
                    tokens = listOf(LyricToken(0L, 1_000L, "line")))),
                "Word", "", "", false, false, false, 0,
            )
            view.setLinePresentation(emphasized = false, snap = true, now = 0L)
            val restingScale = view.scaleAt(1_000L)

            view.setLinePresentation(
                emphasized = true, snap = false, now = 1_000L, animationDelayMs = 200L,
            )

            assertEquals(restingScale, view.scaleAt(1_000L), .001f)
            assertTrue(view.scaleAt(1_016L) > restingScale)
            assertTrue(view.alphaAt(1_016L) > 0f)
        }
    }

    @Test
    fun scrollSpringsUseAmllCriticalBranchWhenDampingCrossesCritical() {
        fun assertCritical(parameters: LyricSpring.Parameters) {
            val origin = 120f
            val time = .12
            val frequency = sqrt(parameters.stiffness / parameters.mass)
            val expected = origin * (1 + frequency * time) * exp(-frequency * time)
            val actual = LyricSpring(origin, 0f, 0L, parameters).sample(120L).offset

            assertEquals(expected, actual.toDouble(), .001)
        }

        assertCritical(LyricSpring.scroll(false, 300L))
        assertCritical(LyricSpring.background)
    }

    @Test
    fun requeuedStaggerDropsAnObsoleteFutureTarget() {
        val running = LyricSpring(100f, 0f, 0L, LyricSpring.scroll(false, 100L))
        val first = DeferredLyricSpring(
            running, baseShift = 40f, switchAtMs = 100L,
            parameters = LyricSpring.scroll(false, 500L),
        )
        val next = DeferredLyricSpring(
            first.runningAt(50L), baseShift = 25f, switchAtMs = 150L,
            parameters = LyricSpring.scroll(false, 700L),
        )

        val expected = running.sample(120L).offset + 65f
        assertEquals(expected, next.sample(120L).offset, .001f)
        assertTrue(next.sample(120L).pending)
    }

    @Test
    fun unchangedRowsSkipPresentationWithoutStoppingTheActiveMediaClock() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val view = NativeLyricsView(host.get())
            host.get().setContentView(view)
            view.setSong(longSong(), 100L, playing = false)
            view.layoutForTest()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(700))
            assertTrue(view.childCount > 1)
            val active = checkNotNull(view.findViewHolderForAdapterPosition(0)).itemView as LyricInkView

            view.resetFrameWorkCountersForTest()
            repeat(24) { index ->
                view.syncPlayback(200L + index * 16L, playing = false)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
            }
            val counters = view.frameWorkCountersForTest()

            assertEquals(200L + 23 * 16L, active.position)
            assertTrue(counters.frames > 0L)
            assertEquals(0L, counters.presentationCommits)
            assertTrue(counters.presentationSkips > 0L)
            assertTrue(counters.activeMediaInvalidations > 0L)
            assertTrue(counters.activeMediaInvalidations < counters.rows)
            assertEquals(0L, counters.focusUpdates)
            assertEquals(0L, counters.focusLinearScans)
        }
    }

    @Test
    fun settledRowsDoNotReeaseBlurOrRebuildViewportShaders() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val view = NativeLyricsView(host.get())
            host.get().setContentView(view)
            view.setFocusCenter(500f)
            view.setSong(longSong(), 100L, playing = false)
            view.layoutForTest()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(900))

            view.resetFrameWorkCountersForTest()
            repeat(20) { index ->
                view.syncPlayback(300L + index * 10L, playing = false)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
            }
            val counters = view.frameWorkCountersForTest()

            assertEquals(0L, counters.blurEases)
            assertEquals(0L, counters.blurRadiusChanges)
            assertEquals(0L, counters.viewportShaderBuilds)
            assertEquals(0L, counters.focusUpdates)
        }
    }

    @Test
    fun distanceBlurOffsetCanExceedTheBaseCapAndClampsToZero() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val view = NativeLyricsView(host.get())
            host.get().setContentView(view)
            view.setSong(longSong(), 100L, playing = false)
            view.layoutForTest()
            val looper = shadowOf(Looper.getMainLooper())
            looper.idleFor(Duration.ofMillis(700))

            val baseline = view.blurRadiusTenthsAt(1)
            assertTrue("expected an inactive row with distance blur", baseline > 0)

            view.setDistanceBlur(enabled = true, offsetPx = 20)
            looper.idleFor(Duration.ofMillis(700))
            assertEquals(baseline + 200, view.blurRadiusTenthsAt(1))
            assertEquals(0, view.blurRadiusTenthsAt(0))

            view.setDistanceBlur(enabled = true, offsetPx = -20)
            looper.idleFor(Duration.ofMillis(700))
            assertEquals(0, view.blurRadiusTenthsAt(1))

            view.setDistanceBlur(enabled = false, offsetPx = 20)
            looper.idleFor(Duration.ofMillis(700))
            assertEquals(0, view.blurRadiusTenthsAt(1))
        }
    }

    @Test
    fun fadeMaskLayerIsNeededOnlyWhenAContentBoundsIntersectsTheStrip() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val view = NativeLyricsView(host.get())
            host.get().setContentView(view)
            view.setSong(longSong(), 100L, playing = false)
            view.layoutForTest()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(700))
            val edge = view.topFadeEndForTest()
            for (index in 0 until view.childCount) {
                view.getChildAt(index).apply {
                    val outset = (this as? LyricInkView)?.drawingOutsetPx ?: 0
                    val outside = ceil(edge).toInt() + outset + 1
                    translationY = 0f
                    layout(0, outside + index * 100, 680, outside + index * 100 + 100)
                }
            }

            assertTrue(!view.fadeOverlapsVisibleContent())

            val overlap = ceil(edge).toInt() + 1
            view.getChildAt(0).layout(0, overlap, 680, overlap + 100)
            assertTrue("topFadeEnd=${view.topFadeEndForTest()} top=${view.getChildAt(0).top}",
                view.fadeOverlapsVisibleContent())
        }
    }

    @Test
    fun interleavedDuetVoicesShareOneScrollTargetPerGroup() {
        val timeline = LyricTimeline(denseDuetSong())

        assertEquals(setOf(0, 1), timeline.sync(619L).highlightedLineIndices)
        val secondVoice = timeline.sync(646L)
        assertEquals(setOf(0, 1), secondVoice.highlightedLineIndices)
        assertEquals(0, secondVoice.scrollToIndex)

        val nextGroup = timeline.sync(2_225L)
        assertEquals(setOf(2, 3), nextGroup.highlightedLineIndices)
        assertEquals(2, nextGroup.scrollToIndex)
        assertEquals(2, timeline.sync(2_266L).scrollToIndex)
    }

    @Test
    fun seekLetsTheNewLineScaleAndBrightenInsteadOfSnappingIt() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val view = NativeLyricsView(host.get())
            host.get().setContentView(view)
            view.setSong(longSong(), 100L, playing = true)
            view.layoutForTest()

            val start = SystemClock.uptimeMillis()
            view.previewSeek(12_000L)
            view.layoutForTest()
            val target = checkNotNull(view.findViewHolderForAdapterPosition(6)).itemView as LyricInkView

            assertEquals(12_000L, target.position)
            assertTrue("seek snapped target scale", target.scaleAt(start) < .999f)
            assertTrue("seek snapped target brightness", target.alphaAt(start) < .5f)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun wordSweepSeparatesSungInkFromRestingInkOnALightBackground() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val view = NativeLyricsView(host.get())
            host.get().setContentView(view)
            view.setDistanceBlur(enabled = false, offsetPx = 0)
            view.setLightweightMode(true)
            val words = listOf(LyricToken(1_000L, 1_500L, "MMMM\n"), LyricToken(2_000L, 2_500L, "MMMM"))
            val line = LyricLine(1_000L, 2_500L, LyricVoice(tokens = words))
            view.setSong(LyricSong(timing = "Word", duration = 3_000L, lines = listOf(line)), 100L)
            view.layoutForTest()

            fun inkPeaks(): Pair<Int, Int> {
                val row = view.row()
                val bitmap = Bitmap.createBitmap(row.width, row.height, Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(Color.rgb(200, 200, 200))
                val canvas = Canvas(bitmap)
                canvas.translate(-row.left.toFloat(), -row.top.toFloat())
                view.draw(canvas)
                fun peak(rows: IntRange) = rows.maxOf { y ->
                    (0 until bitmap.width).maxOf { x -> Color.red(bitmap.getPixel(x, y)) }
                }
                val split = bitmap.height / 2
                return peak(0 until split) to peak(split until bitmap.height)
            }

            assertEquals(211 to 211, inkPeaks())
            view.syncPlayback(1_400L, playing = false)
            view.layoutForTest()
            val (sung, unsung) = inkPeaks()
            assertTrue("swept and unswept pixels were $sung and $unsung", sung - unsung >= 40)
            assertEquals(255, sung)
            assertEquals(211, unsung)
        }
    }

    @Test
    fun lineModeKeepsItsWrapperFadeOnEntryAndExit() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val view = NativeLyricsView(host.get())
            host.get().setContentView(view)
            val line = LyricLine(1_000L, 3_000L, LyricVoice("line"))
            view.setSong(LyricSong(timing = "Line", duration = 5_000L, lines = listOf(line)), 100L)
            view.layoutForTest()
            val row = view.row()
            assertEquals(.2f, row.wrapperOpacity, 0f)

            fun moveTo(time: Long, from: Float, to: Float) {
                view.syncPlayback(time, playing = false)
                view.runSingleFrameForTest()
                assertEquals(from, row.wrapperOpacity, 0f)
                ShadowSystemClock.advanceBy(Duration.ofMillis(200))
                view.runSingleFrameForTest()
                assertTrue(row.wrapperOpacity > .2f && row.wrapperOpacity < .85f)
                ShadowSystemClock.advanceBy(Duration.ofMillis(200))
                view.runSingleFrameForTest()
                assertEquals(to, row.wrapperOpacity, 0f)
            }

            moveTo(1_500L, from = .2f, to = .85f)
            moveTo(3_500L, from = .85f, to = .2f)
        }
    }

    @Test
    fun clickMeasuresOnlyTheRowsTravelingThroughTheViewport() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val view = NativeLyricsView(host.get())
            // Keep RecyclerView's dimensions fixed across Activity and test traversals.
            host.get().setContentView(FrameLayout(host.get()).apply {
                addView(view, FrameLayout.LayoutParams(680, 1000))
            })
            val lines = List(80) { index ->
                val begin = index * 2_000L
                val token = LyricToken(begin, begin + 1_800L, "line $index")
                LyricLine(begin, token.end, LyricVoice(token.text, tokens = listOf(token)))
            }
            view.setSong(LyricSong(timing = "Word", duration = 160_000L, lines = lines), 60_100L)
            view.layoutForTest()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
            val targetIndex = 33
            val target = checkNotNull(view.findViewHolderForAdapterPosition(targetIndex)).itemView
            var request = -1L
            view.onSeek = { request = it }
            val initialTop = target.top
            val attachedBefore = (0 until view.childCount)
                .map { view.getChildAdapterPosition(view.getChildAt(it)) }.toSet()

            view.resetFrameWorkCountersForTest()
            target.performClick()
            view.runSingleFrameForTest()

            val work = view.frameWorkCountersForTest()
            assertEquals(lines[targetIndex].begin, request)
            assertEquals(targetIndex, view.focusedAdapterPositionForTest())
            assertEquals(100, target.top)
            assertEquals(initialTop.toFloat(), target.top + target.translationY, 1f)
            assertEquals(0L, work.layoutPasses)
            val arrivingRows = (0 until view.childCount)
                .count { view.getChildAdapterPosition(view.getChildAt(it)) !in attachedBefore }
            assertTrue("bound ${work.rowBinds} rows while only $arrivingRows entered layout",
                work.rowBinds <= arrivingRows.toLong())
            assertTrue("extra layout=${work.maxExtraLayoutPixels}", work.maxExtraLayoutPixels in 1..500)
        }
    }

    @Test
    fun clickIntoAnXbgGroupKeepsLaterFramesIncremental() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val view = NativeLyricsView(host.get())
            host.get().setContentView(FrameLayout(host.get()).apply {
                addView(view, FrameLayout.LayoutParams(680, 1000))
            })
            val lines = List(80) { index ->
                val begin = index * 2_000L
                val main = LyricToken(begin, begin + 1_800L, "line $index")
                val backing = LyricToken(begin - 300L, begin + 1_600L, "backing")
                LyricLine(
                    begin,
                    main.end,
                    LyricVoice(main.text, tokens = listOf(main), translation = "translation"),
                    LyricVoice("backing", tokens = listOf(backing)),
                )
            }
            view.setSong(LyricSong(timing = "Word", duration = 160_000L, lines = lines), 60_100L)
            view.layoutForTest()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
            val target = checkNotNull(view.findViewHolderForAdapterPosition(33)).itemView
            var requested = -1L
            view.onSeek = { requested = it }
            view.resetFrameWorkCountersForTest()
            target.performClick()
            var initialRowBinds = 0L
            repeat(24) { frame ->
                view.runSingleFrameForTest()
                if (view.isLayoutRequested) {
                    view.measure(
                        View.MeasureSpec.makeMeasureSpec(680, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY),
                    )
                    view.layout(0, 0, 680, 1000)
                }
                if (frame == 0) initialRowBinds = view.frameWorkCountersForTest().rowBinds
                org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofMillis(16))
            }
            val work = view.frameWorkCountersForTest()
            assertEquals(lines[33].begin, requested)
            assertTrue(work.layoutPasses <= 1L)
            assertEquals("binding should end after the initial viewport layout", initialRowBinds, work.rowBinds)
        }
    }

    @Test
    fun bufferingDuringSeekPreviewDoesNotRetargetEveryVisibleRow() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val view = NativeLyricsView(host.get())
            host.get().setContentView(FrameLayout(host.get()).apply {
                addView(view, FrameLayout.LayoutParams(680, 1000))
            })
            view.setSong(longSong(), 4_100L, playing = true)
            view.layoutForTest()
            view.previewSeek(8_000L)
            view.runSingleFrameForTest()
            val inactive = firstInactiveRow(view)
            val before = inactive.scaleAt(SystemClock.uptimeMillis())

            // The player reports buffering while the requested media time is held by the preview.
            view.syncPlayback(8_000L, playing = false, discontinuity = true)
            view.resetFrameWorkCountersForTest()
            org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofMillis(80))
            view.runSingleFrameForTest()

            val work = view.frameWorkCountersForTest()
            assertEquals(before, inactive.scaleAt(SystemClock.uptimeMillis()), .001f)
            assertEquals(0L, work.presentationCommits)
        }
    }

    @Test
    fun rapidSeekPreviewsKeepThePlayIntentCapturedByTheFirstClick() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val view = NativeLyricsView(host.get())
            host.get().setContentView(FrameLayout(host.get()).apply {
                addView(view, FrameLayout.LayoutParams(680, 1000))
            })
            view.setSong(longSong(), 4_100L, playing = true)
            view.layoutForTest()
            view.previewSeek(8_000L)
            view.runSingleFrameForTest()
            view.syncPlayback(8_000L, playing = false, discontinuity = true)
            view.previewSeek(10_000L)
            view.runSingleFrameForTest()
            val inactive = firstInactiveRow(view)
            val before = inactive.scaleAt(SystemClock.uptimeMillis())

            view.confirmSeek(8_000L, playing = false, requestedPositionMs = 8_000L)
            view.syncPlayback(10_000L, playing = false, discontinuity = true)
            view.resetFrameWorkCountersForTest()
            org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofMillis(80))
            view.runSingleFrameForTest()

            assertEquals(before, inactive.scaleAt(SystemClock.uptimeMillis()), .001f)
            assertEquals(10_000L, inactive.position)
            assertEquals(0L, view.frameWorkCountersForTest().presentationCommits)
        }
    }

    @Test
    fun confirmationOnThePreviewedLineOnlySyncsTheClock() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val view = NativeLyricsView(host.get())
            host.get().setContentView(view)
            view.setSong(longSong(), 100L, playing = false)
            view.layoutForTest()
            view.previewSeek(4_000L)
            view.layoutForTest()

            view.resetFrameWorkCountersForTest()
            view.confirmSeek(4_020L, playing = false, requestedPositionMs = 4_000L)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))

            assertEquals(0L, view.frameWorkCountersForTest().focusUpdates)
            val target = checkNotNull(view.findViewHolderForAdapterPosition(2)).itemView as LyricInkView
            assertEquals(4_020L, target.position)
        }
    }

    @Test
    fun aPausedAppleConfirmationBehindThePreviewStillRebasesTheClock() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val view = NativeLyricsView(host.get())
            host.get().setContentView(view)
            view.setSong(longSong(), 5_000L, playing = false, allowBackwardCorrection = true)
            view.layoutForTest()

            view.previewSeek(7_000L)
            view.layoutForTest()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2_000))
            val target = checkNotNull(view.findViewHolderForAdapterPosition(3)).itemView as LyricInkView
            val focusBefore = view.focusedAdapterPositionForTest()
            val translationBefore = target.translationY
            // A normal sample may arrive while the host seek remains pending. It must not
            // make the authoritative paused confirmation look like clock jitter.
            view.syncPlayback(7_000L, playing = false)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))

            view.confirmSeek(6_980L, playing = false, requestedPositionMs = 7_000L)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))

            assertEquals(6_980L, target.position)
            assertEquals(focusBefore, view.focusedAdapterPositionForTest())
            assertEquals(translationBefore, target.translationY, .001f)
        }
    }

    @Test
    fun aRetiringRowKeepsTheCursorItDisplayedBeforeASeek() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val view = NativeLyricsView(host.get())
            host.get().setContentView(view)
            view.setSong(longSong(), 100L, playing = false)
            view.layoutForTest()
            view.syncPlayback(1_500L, playing = false)
            view.layoutForTest()
            val leaving = view.row()
            assertEquals(1_500L, leaving.position)

            view.previewSeek(2_000L)
            view.layoutForTest()

            assertEquals(2_000L, leaving.position)
            assertEquals(1_500L, leaving.retiredCursor())
        }
    }

    @Test
    fun annotationRestartSeedsEveryBoundRowAtTwiceTheViewport() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val view = NativeLyricsView(host.get())
            host.get().setContentView(view)
            view.showAnnotations(translation = false, pronunciation = false)
            view.setSong(song("expanded translation"), 1_100L, playing = false)
            view.layoutForTest()

            view.showAnnotations(translation = true, pronunciation = false)
            view.measure(
                View.MeasureSpec.makeMeasureSpec(680, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY),
            )
            view.layout(0, 0, 680, 1000)

            val absoluteStart = 2f * maxOf(view.height, view.rootView.height)
            assertTrue(view.childCount > 0)
            for (index in 0 until view.childCount) {
                val child = view.getChildAt(index)
                assertEquals(absoluteStart, child.top + child.translationY, .5f)
            }
        }
    }

    @Test
    fun naturalLineChangeRecoversOffscreenFocusAfterBrowsing() {
        assertOffscreenFocusRecovers(longSong(), expectedFocus = 1)
    }

    @Test
    fun overlappingLineEntryRealignsUnchangedOffscreenFocusAfterBrowsing() {
        assertOffscreenFocusRecovers(longSong(firstLineEnd = 2_600L), expectedFocus = 0)
    }

    @Test
    fun distantBrowseReturnAnimatesFromAboveWhenScrolledPastFocus() {
        assertDistantBrowseReturnAnimates(
            lineCount = 40,
            initialPositionMs = 1_000L,
            scrollToPosition = 35,
            expectedFocus = 1,
            nextLineTimeMs = 2_100L,
            expectPositiveTranslation = false,
        )
    }

    @Test
    fun distantBrowseReturnAnimatesFromBelowWhenScrolledBeforeFocus() {
        assertDistantBrowseReturnAnimates(
            lineCount = 40,
            initialPositionMs = 61_000L,
            scrollToPosition = 0,
            expectedFocus = 31,
            nextLineTimeMs = 62_100L,
            expectPositiveTranslation = true,
        )
    }

    private fun assertDistantBrowseReturnAnimates(
        lineCount: Int,
        initialPositionMs: Long,
        scrollToPosition: Int,
        expectedFocus: Int,
        nextLineTimeMs: Long,
        expectPositiveTranslation: Boolean,
    ) {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val view = NativeLyricsView(host.get())
            host.get().setContentView(FrameLayout(host.get()).apply {
                addView(view, FrameLayout.LayoutParams(680, 1000))
            })
            view.setSong(longSong(lineCount = lineCount), positionMs = initialPositionMs)
            view.layoutForTest()

            val downTime = SystemClock.uptimeMillis()
            fun touch(action: Int, y: Float, elapsed: Long) {
                val event = MotionEvent.obtain(downTime, downTime + elapsed, action, 340f, y, 0)
                view.dispatchTouchEvent(event)
                event.recycle()
            }
            // Enter browsing via a real drag, then jump far away so the old and new windows do not overlap.
            val dragEndY = if (scrollToPosition > expectedFocus) 150f else 900f
            val dragStartY = if (scrollToPosition > expectedFocus) 900f else 150f
            touch(MotionEvent.ACTION_DOWN, dragStartY, 0)
            touch(MotionEvent.ACTION_MOVE, (dragStartY + dragEndY) / 2f, 16)
            touch(MotionEvent.ACTION_MOVE, dragEndY, 32)
            touch(MotionEvent.ACTION_UP, dragEndY, 48)
            view.stopScroll()
            (view.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(scrollToPosition, 0)
            view.layoutForTest()
            assertTrue(view.isBrowsingForTest())
            assertEquals(null, view.findViewHolderForAdapterPosition(expectedFocus))

            view.syncPlayback(initialPositionMs, playing = true)
            ShadowSystemClock.advanceBy(Duration.ofMillis(550))
            view.runSingleFrameForTest()
            assertTrue(view.isBrowsingForTest())
            ShadowSystemClock.advanceBy(Duration.ofMillis(550))
            view.runSingleFrameForTest()
            assertFalse(view.isBrowsingForTest())
            assertEquals(expectedFocus, view.focusedAdapterPositionForTest())
            view.measure(
                View.MeasureSpec.makeMeasureSpec(680, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY),
            )
            view.layout(0, 0, 680, 1000)

            val focusedBeforeSettle = checkNotNull(view.findViewHolderForAdapterPosition(expectedFocus)).itemView
            val initialTranslation = focusedBeforeSettle.translationY
            if (expectPositiveTranslation) {
                assertTrue("expected entry from below (+translationY), got $initialTranslation", initialTranslation > 100f)
            } else {
                assertTrue("expected entry from above (-translationY), got $initialTranslation", initialTranslation < -100f)
            }

            view.syncPlayback(nextLineTimeMs, playing = false)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
            val focusedAfterSettle = checkNotNull(view.findViewHolderForAdapterPosition(expectedFocus)).itemView
            assertEquals(view.paddingTop.toFloat(), focusedAfterSettle.top + focusedAfterSettle.translationY, 1f)
        }
    }

    private fun assertOffscreenFocusRecovers(song: LyricSong, expectedFocus: Int) {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val view = NativeLyricsView(host.get())
            host.get().setContentView(FrameLayout(host.get()).apply {
                addView(view, FrameLayout.LayoutParams(680, 1000))
            })
            view.setSong(song, positionMs = 1_000L)
            view.layoutForTest()
            assertEquals(0, view.focusedAdapterPositionForTest())

            val downTime = SystemClock.uptimeMillis()
            fun touch(action: Int, y: Float, elapsed: Long) {
                val event = MotionEvent.obtain(downTime, downTime + elapsed, action, 340f, y, 0)
                view.dispatchTouchEvent(event)
                event.recycle()
            }
            touch(MotionEvent.ACTION_DOWN, 900f, 0)
            touch(MotionEvent.ACTION_MOVE, 600f, 16)
            touch(MotionEvent.ACTION_MOVE, 150f, 32)
            touch(MotionEvent.ACTION_UP, 150f, 48)
            view.stopScroll()
            assertEquals(RecyclerView.SCROLL_STATE_IDLE, view.scrollState)
            assertTrue(view.isBrowsingForTest())
            for (index in 0..1) {
                val row = view.findViewHolderForAdapterPosition(index)?.itemView
                assertTrue("row $index should be offscreen", row == null || row.bottom + row.translationY <= 0f)
            }

            view.syncPlayback(1_000L, playing = true)
            // Step the playing clock without draining its continuously queued animation frames.
            ShadowSystemClock.advanceBy(Duration.ofMillis(550))
            view.runSingleFrameForTest()
            assertTrue("idle alone should not end browsing", view.isBrowsingForTest())
            ShadowSystemClock.advanceBy(Duration.ofMillis(550))
            view.runSingleFrameForTest()
            view.syncPlayback(2_100L, playing = false)
            view.layoutForTest()
            assertFalse(view.isBrowsingForTest())
            assertEquals(expectedFocus, view.focusedAdapterPositionForTest())
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            val focused = checkNotNull(view.findViewHolderForAdapterPosition(expectedFocus)).itemView
            assertEquals(view.paddingTop.toFloat(), focused.top + focused.translationY, 1f)
        }
    }

    private fun song(translation: String) = LyricSong(
        timing = "Word",
        duration = 3000L,
        lines = listOf(LyricLine(1000L, 2200L, LyricVoice("welcome",
            tokens = listOf(LyricToken(1000L, 2200L, "welcome")), translation = translation))),
    )

    private fun longSong(firstLineEnd: Long = 1_800L, lineCount: Int = 10) = LyricSong(
        timing = "Word",
        duration = lineCount * 2_000L,
        lines = (0 until lineCount).map { index ->
            val begin = index * 2_000L
            val end = if (index == 0) firstLineEnd else begin + 1_800L
            LyricLine(begin, end, LyricVoice("line $index",
                tokens = listOf(LyricToken(begin, end, "line $index"))))
        },
    )

    private fun duetSong() = LyricSong(
        timing = "Word",
        duration = 3_000L,
        agents = mapOf("v1" to LyricAgent("person"), "v2" to LyricAgent("other")),
        lines = listOf(
            LyricLine(646L, 2_169L, LyricVoice("left",
                tokens = listOf(LyricToken(646L, 2_169L, "left"))), agent = "v1"),
            LyricLine(619L, 2_225L, LyricVoice("right",
                tokens = listOf(LyricToken(619L, 2_225L, "right"))), agent = "v2"),
        ),
    )

    private fun denseDuetSong() = LyricSong(
        timing = "Word",
        duration = 5_000L,
        agents = mapOf("v1" to LyricAgent("person"), "v2" to LyricAgent("other")),
        lines = listOf(
            LyricLine(619L, 2_225L, LyricVoice("first right",
                tokens = listOf(LyricToken(619L, 2_225L, "first right"))), agent = "v2"),
            LyricLine(646L, 2_169L, LyricVoice("first left",
                tokens = listOf(LyricToken(646L, 2_169L, "first left"))), agent = "v1"),
            LyricLine(2_251L, 4_527L, LyricVoice("next right",
                tokens = listOf(LyricToken(2_251L, 4_527L, "next right"))), agent = "v2"),
            LyricLine(2_266L, 4_518L, LyricVoice("next left",
                tokens = listOf(LyricToken(2_266L, 4_518L, "next left"))), agent = "v1"),
        ),
    )

    private fun NativeLyricsView.layoutForTest() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32))
        measure(View.MeasureSpec.makeMeasureSpec(680, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY))
        layout(0, 0, 680, 1000)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32))
    }

    private fun NativeLyricsView.row() = checkNotNull(findViewHolderForAdapterPosition(0)).itemView as LyricInkView

    private fun firstInactiveRow(view: NativeLyricsView): LyricInkView =
        (0 until view.childCount)
            .map { view.getChildAt(it) }
            .filterIsInstance<LyricInkView>()
            .first { view.getChildAdapterPosition(it) != view.focusedAdapterPositionForTest() }

    private fun LyricInkView.alphaAt(time: Long): Float = javaClass
        .getDeclaredMethod("currentAlpha", java.lang.Long.TYPE)
        .apply { isAccessible = true }
        .invoke(this, time) as Float

    private fun LyricInkView.scaleAt(time: Long): Float = javaClass
        .getDeclaredMethod("currentScale", java.lang.Long.TYPE)
        .apply { isAccessible = true }
        .invoke(this, time) as Float

    private fun LyricInkView.retiredCursor(): Long {
        val retirement = javaClass.getDeclaredField("mainRetirement").apply {
            isAccessible = true
        }.get(this) ?: error("row has no main retirement")
        return retirement.javaClass.getDeclaredField("mediaTime").apply {
            isAccessible = true
        }.getLong(retirement)
    }

    private fun NativeLyricsView.fadeOverlapsVisibleContent(): Boolean = javaClass
        .getDeclaredMethod("fadeOverlapsVisibleContent")
        .apply { isAccessible = true }
        .invoke(this) as Boolean

    private fun NativeLyricsView.blurRadiusTenthsAt(position: Int): Int {
        val holder = checkNotNull(findViewHolderForAdapterPosition(position))
        return holder.javaClass.getDeclaredField("blurRadius").apply { isAccessible = true }.getInt(holder)
    }

    private fun NativeLyricsView.topFadeEndForTest(): Float = javaClass
        .getDeclaredField("topFadeEnd")
        .apply { isAccessible = true }
        .get(this) as Float

    private fun NativeLyricsView.focusedAdapterPositionForTest(): Int = javaClass
        .getDeclaredField("installedFocusPosition")
        .apply { isAccessible = true }
        .getInt(this)

    private fun NativeLyricsView.isBrowsingForTest(): Boolean = javaClass
        .getDeclaredField("browsing")
        .apply { isAccessible = true }
        .getBoolean(this)

    private fun NativeLyricsView.runSingleFrameForTest() {
        javaClass.getDeclaredMethod("updateFrame", Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }
            .invoke(this, false)
    }
}
