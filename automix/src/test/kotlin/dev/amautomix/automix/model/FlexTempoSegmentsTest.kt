package dev.amautomix.automix.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class FlexTempoSegmentsTest {
    private fun markers(times: List<Double>, stride: Int): List<FlexMarker> {
        val events = ArrayList<FlexMarker>()
        for (index in 0 until times.size - 1) {
            val start = times[index]
            val end = times[index + 1]
            for (offset in 0 until stride) {
                events.add(
                    FlexMarker(
                        time = start + (end - start) * offset / stride,
                        scale = if (offset == 0) 1 else 0,
                    )
                )
            }
        }
        events.add(FlexMarker(times.last(), 1))
        return events
    }

    @Test
    fun buildsTargetTempoSegmentsFromTempoSpans() {
        // Target smoke.c am_apple_build_tempo_segments fixture (10 spans, stride 4,
        // 5 spans at 2 s and 5 spans at 3 s): segments 0..20/120 and 20..40/80.
        val times = listOf(0.0, 2.0, 4.0, 6.0, 8.0, 10.0, 13.0, 16.0, 19.0, 22.0, 25.0)
        val segments = flexTempoSegments(markers(times, 4))!!
        assertEquals(2, segments.size)
        assertEquals(0.0, segments[0].startTime, 1e-9)
        assertEquals(10.0, segments[0].endTime, 1e-9)
        assertEquals(120.0, segments[0].bpm, 1e-9)
        assertEquals(10.0, segments[1].startTime, 1e-9)
        assertEquals(25.0, segments[1].endTime, 1e-9)
        assertEquals(80.0, segments[1].bpm, 1e-9)
    }

    @Test
    fun fewerThanFiveSpansYieldEmptySegments() {
        val times = listOf(0.0, 2.0, 4.0, 6.0, 8.0)
        assertTrue(flexTempoSegments(markers(times, 4)).orEmpty().isEmpty())
    }

    @Test
    fun halfBpmQuantizationUsesRoundHalfToEven() {
        // rint(120 * 16 / 7.97) * 0.5 = rint(240.9...) * 0.5 = 120.5
        // rint(120 * 481 / 240) * 0.5 = rint(240.5) * 0.5 = 120.0 (ties to even)
        // rint(120 * 483 / 240) * 0.5 = rint(241.5) * 0.5 = 121.0
        assertEquals(120.5, bpmFor(16, 7.97), 1e-9)
        assertEquals(120.0, bpmFor(481, 240.0), 1e-9)
        assertEquals(121.0, bpmFor(483, 240.0), 1e-9)
    }

    private fun bpmFor(intervals: Int, elapsedPerSpan: Double): Double {
        val times = (0..5).map { it * elapsedPerSpan }
        val segments = flexTempoSegments(markers(times, intervals))!!
        return segments.first().bpm
    }
}
