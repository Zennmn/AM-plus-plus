package dev.amenhancer.glass

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt

class LiquidMenuMorphMotionTest {
    private val source = Rect(934f, 97f, 970f, 133f)
    private val menu = Rect(732f, 97f, 970f, 249f)
    private fun motion() = LiquidMenuMorphMotion().apply { initialize(source, menu, 34f) }

    @Test fun ejectsFromTheFullButtonAndAbsorbsBackIntoIt() {
        val motion = motion()
        assertEquals(source, motion.frame.sourceLobe)
        assertEquals(0f, motion.frame.contentProgress, 0f)
        motion.retarget(true)
        motion.advanceBy(.08f)
        val during = motion.frame
        assertTrue(during.smoothing > 0f)
        assertTrue(during.sourceLobe.width < source.width)
        assertTrue(during.bounds.width > 18f)
        assertTrue(during.sourceBlur > 0f && during.contentBlur > 0f)
        assertTrue(during.sourceZoom > 1f && during.contentZoom > 1f)
        assertTrue(during.contentProgress < .95f)
        motion.advanceBy(.10f)
        val readable = motion.frame
        assertTrue(readable.contentProgress >= .95f && readable.contentProgress < 1f)
        assertTrue(readable.sourceOpacity * (1f - readable.contentProgress) < .01f)
        assertTrue(readable.contentBlur <= .2f)
        motion.advanceBy(.12f)
        assertTrue(motion.isRunning)
        assertTrue(motion.advanceBy(3f))
        assertEquals(menu, motion.frame.bounds)
        assertEquals(34f, motion.frame.radiusX, .01f)
        assertEquals(1f, motion.frame.contentProgress, 0f)
        assertFalse(motion.isRunning)
        motion.retarget(false)
        motion.advanceBy(.12f)
        assertTrue(motion.frame.contentProgress < 1f)
        assertTrue(motion.advanceBy(3f))
        assertEquals(source, motion.frame.sourceLobe)
        assertEquals(1f, motion.frame.sourceOpacity, 0f)
        assertEquals(0f, motion.frame.contentProgress, 0f)
    }

    @Test fun bothReversalsRetainThePhysicalPoseAndTheSpringsKeepTheirVelocity() {
        val spring = LiquidMenuSpring()
        spring.target(100f, LiquidMenuSpringSpec(.75f, .35f))
        spring.advance(.08f, false)
        val value = spring.value
        val velocity = spring.velocity
        spring.target(0f, LiquidMenuSpringSpec(.8f, .49f))
        assertEquals(value, spring.value, 0f)
        assertEquals(velocity, spring.velocity, 0f)
        spring.advance(.001f, false)
        assertTrue(spring.value > value)

        val motion = motion()
        motion.retarget(true)
        motion.advanceBy(.11f)
        val opening = motion.frame
        motion.retarget(false)
        assertEquals(opening.bounds, motion.frame.bounds)
        assertEquals(opening.sourceLobe, motion.frame.sourceLobe)
        assertEquals(opening.lensHeight, motion.frame.lensHeight, 0f)
        motion.advanceBy(.07f)
        val closing = motion.frame
        motion.retarget(true)
        assertEquals(closing.bounds, motion.frame.bounds)
        assertEquals(closing.sourceLobe, motion.frame.sourceLobe)
        assertTrue(motion.advanceBy(3f))
        assertEquals(menu, motion.frame.bounds)
    }

    @Test fun translationTouchFollowsTheSourceThroughBothReversals() {
        for (anchor in LiquidTranslationBounds.Anchor.entries) {
            val opensAbove = anchor == LiquidTranslationBounds.Anchor.BottomStart
            val touch = if (opensAbove) IntRect(38, 300, 86, 348) else IntRect(352, 50, 400, 98)
            val geometry = checkNotNull(LiquidTranslationBounds.place(touch, IntRect(0, 0, 420, 380), 1f,
                LiquidTranslationBounds.menuSize(1f, 3, anchor), anchor))
            fun IntRect.rect() = Rect(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat())
            val motion = LiquidMenuMorphMotion().apply {
                initialize(geometry.circle.rect(), geometry.menu.rect(), 28f, opensAbove = opensAbove)
            }
            fun movingTouch() = geometry.movingTouch(motion.frame.sourceLobe.center)
            assertEquals(touch, movingTouch())

            motion.retarget(true)
            motion.advanceBy(.18f)
            assertTrue(motion.isRunning)
            val openingTouch = movingTouch()
            val openingSource = motion.frame.sourceLobe
            val openingEdge = if (opensAbove) openingSource.right - 1f else openingSource.left + 1f
            val openPoint = IntOffset(openingEdge.roundToInt(), openingSource.center.y.roundToInt())
            assertFalse(touch.contains(openPoint))
            assertTrue(openingTouch.contains(openPoint))

            motion.retarget(false)
            assertEquals(openingTouch, movingTouch())
            motion.advanceBy(.06f)
            assertTrue(motion.isRunning)
            val closingTouch = movingTouch()
            val closingCenter = motion.frame.sourceLobe.center
            val closePoint = IntOffset(closingCenter.x.roundToInt(), closingCenter.y.roundToInt())
            assertTrue(closingTouch.contains(closePoint))
            assertTrue(geometry.envelope.contains(closePoint))

            motion.retarget(true)
            assertEquals(closingTouch, movingTouch())
            motion.retarget(false)
            assertTrue(motion.advanceBy(3f))
            assertEquals(touch, movingTouch())
        }
    }

    @Test fun bottomStartEjectsUpAndRightAndReturnsToTheSameCircle() {
        val geometry = checkNotNull(LiquidTranslationBounds.place(IntRect(27, 300, 75, 348), IntRect(0, 249, 320, 350), 1f,
            LiquidTranslationBounds.menuSize(1f, 3, LiquidTranslationBounds.Anchor.BottomStart),
            LiquidTranslationBounds.Anchor.BottomStart, 37))
        fun IntRect.toRect() = Rect(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat())
        val source = geometry.circle.toRect()
        val panel = geometry.menu.toRect()
        val envelope = geometry.envelope.toRect()
        val motion = LiquidMenuMorphMotion().apply { initialize(source, panel, 28f, opensAbove = true) }
        motion.retarget(true)
        motion.advanceBy(.08f)
        assertTrue(motion.frame.bounds.center.x > source.center.x)
        assertTrue(motion.frame.bounds.center.y < source.center.y)
        assertTrue(motion.advanceBy(3f))
        assertEquals(panel, motion.frame.bounds)
        motion.retarget(false)
        repeat(180) {
            motion.advanceBy(1f / 120)
            val frame = motion.frame
            for (lobe in listOf(frame.bounds, frame.sourceLobe)) {
                assertTrue("$lobe outside $envelope", lobe.left >= envelope.left && lobe.right <= envelope.right &&
                    lobe.top >= envelope.top && lobe.bottom <= envelope.bottom)
            }
        }
        assertFalse(motion.isRunning)
        assertEquals(source, motion.frame.sourceLobe)
    }

    @Test fun reservedLayerContainsLobesAndNeckAcrossViewportsAndReversals() {
        for (density in listOf(1f, 2.625f, 4f)) {
            fun px(dp: Int) = (dp * density).roundToInt()
            for (viewport in listOf(IntRect(0, 0, px(1024), px(768)), IntRect(px(800), px(70), px(980), px(160)))) {
                for (rowCount in 1..4) {
                    val geometry = checkNotNull(LiquidTranslationBounds.place(
                        IntRect(px(930), px(93), px(978), px(141)), viewport, density,
                        LiquidTranslationBounds.menuSize(density, rowCount),
                    ))
                    fun IntRect.toRect() = Rect(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat())
                    val envelope = geometry.envelope.toRect()
                    val motion = LiquidMenuMorphMotion().apply {
                        initialize(geometry.circle.toRect(), geometry.menu.toRect(), px(34).toFloat(), density)
                    }
                    repeat(6) { pass ->
                        motion.retarget(pass % 2 == 0)
                        repeat(if (pass >= 4) 180 else 13 + pass * 7) {
                            motion.advanceBy(1f / 120)
                            val f = motion.frame
                            val shortRadius = minOf(f.radiusX, f.radiusY)
                            val aspect = if (shortRadius <= .001f) 1f else maxOf(f.radiusX, f.radiusY) / shortRadius
                            for (lobe in listOf(f.bounds, f.sourceLobe)) {
                                val margin = f.smoothing * .25f * aspect
                                assertTrue("$density/$viewport/$rowCount/$pass: $lobe +$margin exceeds $envelope",
                                    lobe.left - margin >= envelope.left && lobe.right + margin <= envelope.right &&
                                        lobe.top - margin >= envelope.top && lobe.bottom + margin <= envelope.bottom)
                            }
                        }
                    }
                }
            }
        }
    }
}
