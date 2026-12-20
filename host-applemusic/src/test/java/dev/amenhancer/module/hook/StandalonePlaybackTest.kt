package dev.amenhancer.module.hook

import dev.amenhancer.host.applemusic.AppleMusicHostProfiles
import org.junit.Assert.*
import org.junit.Test

class StandalonePlaybackTest {
    @Test fun onlyExactReleaseEndpointsHaveTheCompletePlayerContract() {
        val expected = mapOf(1614L to "7.0.0", 1635L to "7.1.0")
        for (profile in AppleMusicHostProfiles.all) {
            val build = TargetBuild(profile.packageName, profile.versionName, profile.versionCode)
            val enabled = expected[build.versionCode] == build.versionName
            assertEquals(build.displayName, enabled, FragmentChromeFactory.supportsPlayer(build))
            assertEquals(enabled, profile.capability("standalonePlayer"))
            if (!enabled) continue
            assertFalse(FragmentChromeFactory.supportsPlayer(build.copy(versionName = "7.0.0-beta")))
            val player = profile.document.getJSONObject("standalonePlayer")
            val methods = player.getJSONObject("methods")
            val fields = player.getJSONObject("fields")
            assertEquals(StandalonePlayback.inventory.methods, methods.keys().asSequence().toSet())
            assertEquals(StandalonePlayback.inventory.fields, fields.keys().asSequence().toSet())
            val newer = build.versionCode == 1635L
            assertEquals(newer, player.getBoolean("dolbyAudio"))
            assertEquals(if (newer) "z0" else "A0", methods.getJSONObject("favorite").getString("name"))
            assertEquals(if (newer) "A0" else "B0", methods.getJSONObject("more").getString("name"))
            assertEquals(fields.getJSONObject("actions").getString("type"), methods.getJSONObject("more").getString("owner"))
            assertEquals(fields.getJSONObject("backOwner").getString("owner"), methods.getJSONObject("back").getString("owner"))
            assertEquals("long", methods.getJSONObject("skipToQueueItemWithId").getJSONArray("parameters").getString(0))
        }
    }

    @Test fun variantsAndUpcomingWindowUseTheirOwnNumbering() {
        assertEquals(PlaybackVariant.LOSSLESS, playbackVariant(2, false))
        assertEquals(PlaybackVariant.HI_RES, playbackVariant(3, false))
        assertEquals(PlaybackVariant.ATMOS, playbackVariant(4, true))
        assertNull(playbackVariant(5, false))
        assertEquals(PlaybackVariant.DOLBY_AUDIO, playbackVariant(5, true))
        assertNull(playbackVariant(1, true))
        assertFalse(truncatedQueue(42, 143, 100))
        assertTrue(truncatedQueue(42, 144, 100))
        assertTrue(truncatedQueue(-1, -1, 100))
    }
}
