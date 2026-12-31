package dev.amenhancer.module.ui

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LyricsSongMatchTest {
    @Test fun comparesEachRecordingToThePlayingSong() {
        val zh = Locale.SIMPLIFIED_CHINESE
        assertEquals("短 4.6 秒", matchDurationDifference(252_000, 256_583, zh))
        assertEquals("短 0.1 秒", matchDurationDifference(256_530, 256_583, zh))
        assertEquals("时长相同", matchDurationDifference(255_951, 256_000, zh))
        assertEquals("长 0.1 秒", matchDurationDifference(256_050, 256_000, zh))
        assertEquals("短 1 秒", matchDurationDifference(255_050, 256_000, zh))
        assertEquals("长 3 秒", matchDurationDifference(259_000, 256_000, zh))
        assertEquals("时长相同", matchDurationDifference(256_000, 256_000, zh))
        assertEquals("0.5 s longer", matchDurationDifference(256_500, 256_000, Locale.US))
    }

    @Test fun unknownDurationsDoNotShowADifference() {
        assertNull(matchDurationDifference(252_000, null, Locale.US))
        assertNull(matchDurationDifference(252_000, 0, Locale.US))
        assertNull(matchDurationDifference(0, 256_000, Locale.US))
    }
}
