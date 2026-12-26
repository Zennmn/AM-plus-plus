package dev.amautomix.automix.bridge
import dev.amautomix.automix.dsp.*

import dev.amautomix.automix.render.DualLaneMixPoint
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** The style gain envelope sampling that drives the two decks' volumes during a transition. */
class AutoMixStyleGainsTest {
    private val gains = AutoMixStyleGains(
        points = listOf(
            DualLaneMixPoint(0.0, 1.0, 0.0),
            DualLaneMixPoint(10.0, 0.5, 0.5),
            DualLaneMixPoint(20.0, 0.0, 1.0),
        ),
        usesOutgoing = true,
        usesIncoming = true,
    )

    @Test
    fun samplesTheEnvelopeLinearly() {
        val quarter = autoMixStyleGainsAt(0.25f, 0.9f, 0.1f, gains)
        assertEquals(0.75f, quarter.first, 1e-4f)
        assertEquals(0.25f, quarter.second, 1e-4f)

        val end = autoMixStyleGainsAt(1f, 0.9f, 0.1f, gains)
        assertEquals(0f, end.first, 1e-4f)
        assertEquals(1f, end.second, 1e-4f)
    }

    @Test
    fun laneWithoutAStyleRampKeepsTheCrossfadeCurve() {
        val mixed = gains.copy(usesOutgoing = false)
        val (outgoing, incoming) = autoMixStyleGainsAt(0.25f, 0.9f, 0.1f, mixed)

        assertEquals(0.9f, outgoing, 1e-4f)
        assertEquals(0.25f, incoming, 1e-4f)
    }

    @Test
    fun noEnvelopeIsAPassThrough() {
        val (outgoing, incoming) = autoMixStyleGainsAt(0.5f, 0.7f, 0.3f, null)

        assertEquals(0.7f, outgoing, 1e-4f)
        assertEquals(0.3f, incoming, 1e-4f)
    }

    @Test
    fun perLaneProgressSamplesEachLaneAtItsOwnRegionTime() {
        // The outgoing lane at 25% of its own region (t=5 s -> 0.75) and the incoming lane at 75%
        // of its own region (t=15 s -> 0.75) are independent: a shorter incoming region is not
        // stretched onto the outgoing's transition duration.
        val (outgoing, incoming) = autoMixStyleGainsAt(0.25f, 0.75f, 0.9f, 0.1f, gains)

        assertEquals(0.75f, outgoing, 1e-4f)
        assertEquals(0.75f, incoming, 1e-4f)
    }

    @Test
    fun laneProgressFollowsTheLaneContentSpanAndFallsBackWhenSpanIsUnknown() {
        // Incoming region [1000, 11000] ms: 3000 ms is 20% of the region, not of the transition.
        assertEquals(0.2f, autoMixLaneProgress(3_000L, 1_000L, 10_000L, 0.9f), 1e-4f)
        // Before the region start and past its end the lane progress clamps.
        assertEquals(0f, autoMixLaneProgress(500L, 1_000L, 10_000L, 0.9f), 0f)
        assertEquals(1f, autoMixLaneProgress(12_000L, 1_000L, 10_000L, 0.9f), 0f)
        // No known incoming span (legacy planner / fallback): the transition progress rules.
        assertEquals(0.42f, autoMixLaneProgress(3_000L, 1_000L, 0L, 0.42f), 1e-6f)
    }
}
