package dev.amautomix.automix.render

import dev.amautomix.automix.catalog.Automation
import dev.amautomix.automix.catalog.Curve
import dev.amautomix.automix.catalog.Instruction
import dev.amautomix.automix.catalog.Placement
import dev.amautomix.automix.catalog.RelativeTime
import dev.amautomix.automix.catalog.ScalarSpec
import dev.amautomix.automix.catalog.StyleDef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PureDataRendererTest {
    private val tolerance = 1e-9

    private fun style(): StyleDef = StyleDef(
        id = 5,
        name = "BM - Short filter high to low",
        durationBars = 2,
        offset = null,
        outgoing = listOf(
            Instruction(
                name = "TIME_STRETCHING",
                placement = Placement(),
                automations = listOf(
                    Automation(
                        parameterId = "ts_rate",
                        startValue = ScalarSpec(1.0, null),
                        endValue = ScalarSpec(2.0, null),
                        curve = Curve.LINEAR
                    )
                )
            ),
            Instruction(
                name = "RECEIVE_MIXER",
                placement = Placement(),
                automations = listOf(
                    Automation(
                        parameterId = "out_gain",
                        startValue = ScalarSpec(1.0, null),
                        endValue = ScalarSpec(0.0, null),
                        curve = Curve.EASE_IN_05
                    )
                )
            )
        ),
        incoming = listOf(
            Instruction(
                name = "TIME_STRETCHING",
                placement = Placement(),
                automations = listOf(
                    Automation(
                        parameterId = "ts_rate",
                        startValue = ScalarSpec(2.0, null),
                        endValue = ScalarSpec(1.0, null),
                        curve = Curve.LINEAR
                    )
                )
            )
        )
    )

    private fun request(): RenderRequest = RenderRequest(
        style = style(),
        outgoingRegion = TimeRegion(0.0, 10.0),
        incomingRegion = TimeRegion(0.0, 10.0),
        outgoingBpm = 120.0,
        incomingBpm = 120.0,
        transitionSeconds = 10.0,
        samplePeriodSeconds = 0.05
    )

    @Test
    fun emitsBothLaneProgramsAndDualMix() {
        val program = PureDataRenderer().render(request())
        assertEquals(5, program.styleId)
        assertEquals(10.0, program.durationSeconds, tolerance)
        assertTrue(program.events().isNotEmpty())
        assertTrue(program.dualLaneMix.isNotEmpty())
        assertEquals(Lane.OUTGOING, program.outgoing.lane)
        assertEquals(Lane.INCOMING, program.incoming.lane)
    }

    @Test
    fun timeStretchRampsAreExposed() {
        val program = PureDataRenderer().render(request())
        val outgoingRate = program.outgoing.timeStretchTrack()
        val incomingRate = program.incoming.timeStretchTrack()
        assertNotNull(outgoingRate)
        assertNotNull(incomingRate)
        assertEquals(1.0, outgoingRate!!.points.first().value, tolerance)
        assertEquals(2.0, outgoingRate.points.last().value, tolerance)
        assertEquals(2.0, incomingRate!!.points.first().value, tolerance)
        assertEquals(1.0, incomingRate.points.last().value, tolerance)
    }

    @Test
    fun dualMixUsesOutGainEnvelope() {
        val program = PureDataRenderer().render(request())
        assertEquals(1.0, program.dualLaneMix.first().outgoingGain, tolerance)
        assertEquals(0.0, program.dualLaneMix.last().outgoingGain, tolerance)
        assertEquals(0.0, program.dualLaneMix.first().incomingGain, tolerance)
    }

    @Test
    fun songRegionOffsetsMapToTransitionSeconds() {
        val shifted = request().copy(
            outgoingRegion = TimeRegion(100.0, 110.0),
            incomingRegion = TimeRegion(200.0, 210.0)
        )
        val program = PureDataRenderer().render(shifted)
        val outgoingRate = program.outgoing.timeStretchTrack()!!
        assertEquals(0.0, outgoingRate.points.first().timeSec, tolerance)
        assertEquals(10.0, outgoingRate.points.last().timeSec, tolerance)
        val incomingRate = program.incoming.timeStretchTrack()!!
        assertEquals(0.0, incomingRate.points.first().timeSec, tolerance)
        assertEquals(10.0, incomingRate.points.last().timeSec, tolerance)
    }

    @Test
    fun exposesFilterDelayAndReverbCategories() {
        val style = style().copy(
            outgoing = style().outgoing + listOf(
                Instruction(
                    name = "LOW_PASS",
                    placement = Placement(),
                    automations = listOf(
                        Automation(
                            parameterId = "lp_cutoff_freq",
                            startValue = ScalarSpec(20000.0, null),
                            endValue = ScalarSpec(200.0, null),
                            curve = Curve.EASE_OUT_2
                        )
                    )
                ),
                Instruction(
                    name = "AUX_REVERB",
                    placement = Placement(RelativeTime(0.4, 0.0), RelativeTime(0.8, 0.0)),
                    automations = listOf(
                        Automation(
                            parameterId = "fx_reverb_dry_wet",
                            startValue = ScalarSpec(0.0, null),
                            endValue = ScalarSpec(100.0, null)
                        )
                    )
                )
            )
        )
        val program = PureDataRenderer().render(request().copy(style = style))
        assertEquals(1, program.outgoing.filterTracks().size)
        assertEquals(1, program.outgoing.reverbTracks().size)
    }
}
