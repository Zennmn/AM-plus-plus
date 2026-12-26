package dev.amautomix.automix.dsp
import dev.amautomix.automix.bridge.*

import dev.amautomix.automix.catalog.StyleCatalog
import dev.amautomix.automix.render.Lane
import dev.amautomix.automix.render.LaneProgram
import dev.amautomix.automix.scheduler.AutomationPoint
import dev.amautomix.automix.scheduler.LaneTrack
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * task-40: the bridge samples the remix TapeDelay (remixfx_delay_*) and AUFilter peak EQ
 * (Fcf1/Fcg1/Fbw1) tracks. Neither is reachable in the unmodified 24-style 27.2.1 catalog, so the
 * streaming tests use synthetic lane tracks; the catalog check pins that reachability fact.
 */
class AutoMixEffectTrackSamplingTest {
    @Test
    fun tapeDelayAndPeakEqTracksComeFromTheLaneProgram() {
        val lane = LaneProgram(
            Lane.OUTGOING,
            listOf(
                LaneTrack("REMIX_FX", "remixfx_delay_on", listOf(AutomationPoint(0.0, 1.0))),
                LaneTrack("REMIX_FX", "remixfx_delay_rate", listOf(AutomationPoint(0.0, 9.0))),
                LaneTrack("REMIX_FX", "remixfx_delay_feedback", listOf(AutomationPoint(0.0, 0.7))),
                LaneTrack("REMIX_FX", "remixfx_delay_level", listOf(AutomationPoint(0.0, 0.5))),
                LaneTrack("FILTER", "Fcf1", listOf(AutomationPoint(0.0, 1_000.0))),
                LaneTrack("FILTER", "Fcg1", listOf(AutomationPoint(0.0, 6.0))),
                LaneTrack("FILTER", "Fbw1", listOf(AutomationPoint(0.0, 2.0))),
            ),
        )
        val effect = CupertinoAutoMixBridge.laneEffect(lane)
        assertNotNull(effect.tapeDelayOn)
        assertNotNull(effect.tapeDelayRate)
        assertNotNull(effect.tapeDelayFeedback)
        assertNotNull(effect.tapeDelayLevel)
        assertNotNull(effect.peakEqHz)
        assertNotNull(effect.peakEqGainDb)
        assertNotNull(effect.peakEqBandwidthOctaves)
        assertFalse(effect.isEmpty)
        // A lane with none of the sampled tracks still yields the empty effect (unchanged path).
        assertTrue(CupertinoAutoMixBridge.laneEffect(LaneProgram(Lane.OUTGOING, emptyList())).isEmpty)
    }

    @Test
    fun currentStyleCatalogDoesNotReachTapeDelayOrPeakEq() {
        val stream = javaClass.classLoader!!.getResourceAsStream("automix/TransitionStyles.json")
            ?: error("test resource automix/TransitionStyles.json is missing")
        val catalog = stream.bufferedReader(Charsets.UTF_8).use { StyleCatalog.parse(it.readText()) }
        assertEquals(24, catalog.size)
        val parameters = catalog.all().values.flatMap { style ->
            (style.outgoing + style.incoming).flatMap { instruction -> instruction.automations }
        }.map { it.parameterId }.toSet()
        assertTrue(parameters.isNotEmpty())
        for (parameter in listOf(
            "remixfx_delay_on",
            "remixfx_delay_rate",
            "remixfx_delay_feedback",
            "remixfx_delay_level",
            "Fcf1",
            "Fcg1",
            "Fbw1",
        )) {
            assertFalse(parameter in parameters, "27.2.1 catalog must not carry " + parameter)
        }
    }
}
