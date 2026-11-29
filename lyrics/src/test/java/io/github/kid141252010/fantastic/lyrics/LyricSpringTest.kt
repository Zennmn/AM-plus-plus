package io.github.kid141252010.fantastic.lyrics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricSpringTest {
    @Test
    fun rebuildVerticalPositionsMatchMusicPlusSpringSamples() {
        // MusicPlus constructs each new group at two window heights. These samples
        // come from the vendored Spring with Seek parameters and target y = 100.
        val spring = LyricSpring(1_900f, 0f, 0L, LyricSpring.scroll(true, null))
        val expected = mapOf(0L to 2_000f, 32L to 1918.6062f, 128L to 1237.6595f,
            240L to 538.3098f, 480L to 93.8783f, 720L to 91.5715f)
        for ((time, y) in expected) assertEquals(y, 100f + spring.sample(time).offset, .001f)
    }

    @Test
    fun retargetingPreservesMeasuredScreenPositionAndVelocity() {
        val firstTarget = 150f
        val moving = LyricSpring(300f, 0f, 0L, LyricSpring.scroll(false, 350L))
        val before = moving.sample(100L)
        val nextTarget = 80f
        val retargeted = LyricSpring(firstTarget + before.offset - nextTarget, before.velocity,
            100L, LyricSpring.scroll(false, 150L))
        val after = retargeted.sample(100L)

        assertEquals(firstTarget + before.offset, nextTarget + after.offset, .001f)
        assertEquals(before.velocity, after.velocity, .001f)
        assertTrue(retargeted.sample(2_000L).settled)
    }

    @Test
    fun aStationaryLineWaitsForItsStagger() {
        val delayed = LyricSpring(80f, 0f, 50L, LyricSpring.scroll(false, 300L))
        assertEquals(80f, delayed.sample(49L).offset, .001f)
        assertEquals(0f, delayed.sample(50L).velocity, .001f)
        assertTrue(delayed.sample(100L).offset < 80f)
    }

    @Test
    fun relayoutUsesTheSampledPoseNotTheSpringStart() {
        val spring = LyricSpring(80f, 0f, 0L, LyricSpring.scroll(false, 100L))
        val oldBase = 240f
        val newBase = 175f
        val before = spring.sample(133L)
        val after = spring.rebase(oldBase - newBase, 133L).sample(133L)
        assertEquals(oldBase + before.offset, newBase + after.offset, .001f)
        assertEquals(before.velocity, after.velocity, .001f)
    }

    @Test
    fun aQueuedStaggerContinuesTheOldMotionAndRetargetsAtTheActualSwitch() {
        val normal = LyricSpring.scroll(false, 100L)
        val spring = LyricSpring(70f, 0f, 0L, normal)
        val shift = 80f
        val queued = DeferredLyricSpring(spring, shift, 200L, normal)
        for (frame in listOf(150L, 183L, 199L, 200L)) {
            assertEquals(spring.sample(frame).offset + shift, queued.sample(frame).offset, .001f)
            assertEquals(spring.sample(frame).velocity, queued.sample(frame).velocity, .001f)
        }
        assertTrue(queued.sample(2_000L).settled)
        val waitsWhileAtZero = DeferredLyricSpring(LyricSpring(0f, 0f, 0L, normal), 0f, 230L, normal)
        assertFalse(waitsWhileAtZero.sample(229L).settled)
        assertTrue(waitsWhileAtZero.sample(230L).settled)
    }

    @Test
    fun seekSpringIsSlowerThanNormalLineChanges() {
        val regular = LyricSpring(100f, 0f, 0L, LyricSpring.scroll(false, 300L))
        val seeking = LyricSpring(100f, 0f, 0L, LyricSpring.scroll(true, 300L))
        assertTrue(seeking.sample(150L).offset > regular.sample(150L).offset)
        assertTrue(seeking.sample(3_000L).settled)
    }
}
