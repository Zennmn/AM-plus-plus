package dev.amenhancer.player

import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import dev.amenhancer.glass.LiquidMenuMorphMotion
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class PlayerTitleNavigationMenuTest {
    @Test fun portraitMenuCentersBelowTheTitleAndOpensFromTheAnchorSide() {
        val placement = checkNotNull(playerTitleMenuPlacement(
            IntRect(28, 500, 302, 546), IntRect(0, 36, 360, 800), IntSize(238, 188), density = 1f,
        ))
        assertEquals(IntRect(61, 546, 299, 734), placement.bounds)
        assertEquals(IntRect(166, 518, 194, 546), placement.source)
        assertFalse(placement.opensAbove)
    }

    @Test fun landscapeMenuFlipsAboveInsideTheControlPane() {
        val placement = checkNotNull(playerTitleMenuPlacement(
            IntRect(371, 242, 558, 280), IntRect(360, 40, 760, 320), IntSize(238, 188), density = 1f,
        ))
        assertEquals(IntRect(441, 54, 679, 242), placement.bounds)
        assertEquals(IntRect(546, 242, 574, 270), placement.source)
        assertTrue(placement.opensAbove)
    }

    @Test fun constrainedMenuShrinksForScrollingAndCentersItsSourceOnTheMenu() {
        val placement = checkNotNull(playerTitleMenuPlacement(
            IntRect(505, 160, 525, 210), IntRect(320, 50, 520, 300), IntSize(238, 188), density = 1f,
        ))
        assertEquals(IntRect(332, 50, 508, 160), placement.bounds)
        assertEquals(IntRect(406, 160, 434, 188), placement.source)
    }

    @Test fun anchorMustBeVisibleAndLeaveSpaceOnOneSide() {
        val pane = IntRect(100, 50, 340, 150)
        val preferred = IntSize(238, 132)
        assertNull(playerTitleMenuPlacement(IntRect(30, 70, 90, 110), pane, preferred, density = 1f))
        assertNull(playerTitleMenuPlacement(IntRect(110, 50, 230, 150), pane, preferred, density = 1f))
    }

    @Test fun materialEnvelopeContainsBothTripsAndReservesTheLiveLensDisplacement() = runBlocking {
        val cases = listOf(
            checkNotNull(playerTitleMenuPlacement(
                IntRect(28, 500, 302, 546), IntRect(0, 36, 360, 800), IntSize(238, 188), density = 1f,
            )) to 1f,
            checkNotNull(playerTitleMenuPlacement(
                IntRect(520, 110, 1450, 320), IntRect(500, 40, 1480, 340), IntSize(850, 330), density = 2.5f,
            )) to 2.5f,
        )
        for ((placement, density) in cases) {
            val source = placement.source.rect()
            val shell = placement.bounds.rect()
            val envelope = placement.envelope.rect()
            val motion = LiquidMenuMorphMotion().apply {
                initialize(source, shell, 34f * density, density, opensAbove = placement.opensAbove)
            }
            val clock = BroadcastFrameClock()
            var now = 0L
            for (expanded in listOf(true, false)) {
                val animation = launch(clock, start = CoroutineStart.UNDISPATCHED) { motion.animateTo(expanded) }
                repeat(360) {
                    if (!animation.isCompleted) {
                        now += 8_333_333L
                        clock.sendFrame(now)
                        yield()
                        val frame = motion.frame
                        val lobe = frame.bounds
                        assertTrue("$lobe escaped $envelope", lobe.left >= envelope.left && lobe.top >= envelope.top &&
                            lobe.right <= envelope.right && lobe.bottom <= envelope.bottom)
                        assertTrue(-frame.lensAmount <= placement.maxLensDisplacementPx + .01f)
                    }
                }
                assertTrue("The morph did not settle", animation.isCompleted)
                assertEquals(if (expanded) shell.center else source.center, motion.frame.bounds.center)
                assertEquals(if (expanded) 1f else 0f, motion.frame.contentProgress, 0f)
            }
        }
    }

    private fun IntRect.rect() = Rect(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat())
}
