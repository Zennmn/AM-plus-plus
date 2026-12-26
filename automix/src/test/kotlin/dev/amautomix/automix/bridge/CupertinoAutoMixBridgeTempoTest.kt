package dev.amautomix.automix.bridge
import dev.amautomix.automix.dsp.*

import dev.amautomix.automix.model.Beat
import dev.amautomix.automix.model.TransitionInfo
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * Style scalar resolution tempo. TahoePlanner27.resolveLane derives the lane tempo from the beat
 * grid inside the lane's own region and resolves dynamic_beat_length with the half-time rule for
 * tempos above 120 BPM (Hiphop Delay). The engine resolves the same scalars through
 * MappedAutomationValue at schedule time (DefaultSteppedTransitionScheduler).
 */
class CupertinoAutoMixBridgeTempoTest {
    @Test
    fun regionTempoIsDerivedFromTheBeatGridRoundedToHalfABpm() {
        // style 16 outgoing on 1468058171: 16 beats at 0.7068 s across 11.303 s -> 85 BPM
        // (the song average from Apple's analysis is 84/84.4; the engine's scalar uses the grid).
        val beats = (0 until 16).map { Beat(time = 161.177 + it * 0.7068, index = it) }
        val info = TransitionInfo(beats = beats, averageTempo = 84.4)
        assertEquals(85.0, CupertinoAutoMixBridge.nativeRegionBpm(info, 161.177, 172.480, 84.4), 1e-6)

        // style 16 incoming on 1193701392: 32 beats at 0.3125 s over 9.987 s -> 192 BPM.
        val incoming = (0 until 32).map { Beat(time = 1.263 + it * 0.3125, index = it) }
        val incomingInfo = TransitionInfo(beats = incoming, averageTempo = 192.0)
        assertEquals(192.0, CupertinoAutoMixBridge.nativeRegionBpm(incomingInfo, 1.263, 11.250, 192.0), 1e-6)

        // No beat grid: beatIntervals falls back to the average tempo, which the rule then rounds
        // to half a BPM (10 s at 84.4 BPM -> 14.07 intervals -> 168.8 -> 84.5); a degenerate
        // region keeps the caller's tempo fallback.
        assertEquals(
            84.5,
            CupertinoAutoMixBridge.nativeRegionBpm(TransitionInfo(averageTempo = 84.4), 0.0, 10.0, 84.4),
            1e-6,
        )
        assertEquals(84.4, CupertinoAutoMixBridge.nativeRegionBpm(TransitionInfo(), 5.0, 5.0, 84.4), 1e-6)
    }

    @Test
    fun dynamicBeatLengthUsesHalfTempoAbove120() {
        assertEquals(60.0 / 85.0, CupertinoAutoMixBridge.dynamicBeatLengthSec(85.0), 1e-9)
        assertEquals(60.0 / 120.0, CupertinoAutoMixBridge.dynamicBeatLengthSec(120.0), 1e-9)
        // Above 120 BPM the dynamic beat is the half-time beat: 60 / (bpm * 0.5).
        assertEquals(60.0 / 64.0, CupertinoAutoMixBridge.dynamicBeatLengthSec(128.0), 1e-9)
    }
}
