package dev.amenhancer.player

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.dp
import dev.amenhancer.module.hook.TabletArtworkLayoutPolicy
import org.junit.Assert.*
import org.junit.Test

class MusicVideoCardTest {
    @Test fun eachCoverRegionFitsWideAndVerticalVideoAtRest() {
        val portrait = PortraitGeometry(390.dp, 790.dp, 24.dp)
        val tablet = checkNotNull(TabletArtworkLayoutPolicy.songColumn(1280, 800, 24f))
        val tabletSide = minOf(tablet.contentWidth, tablet.metadataTop - tablet.coverTop).toFloat()
        val coverRegions = mapOf(
            PlayerLayout.Portrait to portrait.size.value,
            PlayerLayout.Tablet to tabletSide,
            PlayerLayout.Narrow to 250f,
        )
        for ((layout, side) in coverRegions) {
            val slot = Size(side, side)
            val wide = musicVideoCardSize(slot, 16f / 9f)
            assertEquals(layout.name, side, wide.width, .001f)
            assertEquals(layout.name, 16f / 9f, wide.width / wide.height, .001f)
            val tall = musicVideoCardSize(slot, 9f / 16f)
            assertEquals(layout.name, side, tall.height, .001f)
            assertEquals(layout.name, .75f, tall.width / tall.height, .001f)
        }
    }

    @Test fun textureMatrixFitsTheActualRatioInsideAClampedCard() {
        val wide = musicVideoCardSize(Size(300f, 300f), 3f)
        val scale = musicVideoTextureScale(wide, 3f)
        assertEquals(2.4f, wide.width / wide.height, .0001f)
        assertEquals(1f, scale.width, .0001f)
        assertEquals(.8f, scale.height, .0001f)
        assertEquals(3f, wide.width * scale.width / (wide.height * scale.height), .0001f)
        val portrait = musicVideoTextureScale(Size(225f, 300f), .5f)
        assertEquals(2f / 3f, portrait.width, .0001f)
        assertEquals(1f, portrait.height, .0001f)
        val fallback = musicVideoCardSize(Size(320f, 320f), Float.NaN)
        assertEquals(Size(320f, 180f), fallback)
        assertEquals(Size(1f, 1f), musicVideoTextureScale(fallback, null))
    }

    @Test fun portraitHeaderMovesTheSameCardWithoutStretchingItAndHidesTheButton() {
        val base = Rect(20f, 100f, 340f, 280f)
        val shift = Offset(-120f, -115f)
        assertEquals(base, musicVideoCardBounds(base, 68f, shift, 0f))
        val midway = musicVideoCardBounds(base, 68f, shift, .5f)
        val header = musicVideoCardBounds(base, 68f, shift, 1f)
        assertEquals(base.width / base.height, midway.width / midway.height, .0001f)
        assertEquals(base.width / base.height, header.width / header.height, .0001f)
        assertEquals(68f, header.width, .001f)
        assertEquals(base.center.x + shift.x, header.center.x, .001f)
        assertEquals(base.center.y + shift.y, header.center.y, .001f)
        assertEquals(1f, musicVideoFullScreenAlpha(0f), .0001f)
        assertEquals(.5f, musicVideoFullScreenAlpha(.25f), .0001f)
        assertEquals(0f, musicVideoFullScreenAlpha(1f), .0001f)
    }
}
