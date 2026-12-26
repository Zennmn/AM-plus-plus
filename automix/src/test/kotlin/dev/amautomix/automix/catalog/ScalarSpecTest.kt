package dev.amautomix.automix.catalog

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ScalarSpecTest {
    private val tolerance = 1e-12

    @Test
    fun literalDefaultWins() {
        val spec = ScalarSpec(defaultValue = 0.75, parameterName = null)
        assertEquals(0.75, spec.resolve(128.0, 0.4), tolerance)
    }

    @Test
    fun bpmUsesValidWindow() {
        val spec = ScalarSpec(parameterName = "bpm")
        assertEquals(128.0, spec.resolve(128.0, 0.4), tolerance)
        assertEquals(120.0, spec.resolve(10.0, 0.4), tolerance)
        assertEquals(120.0, spec.resolve(400.0, 0.4), tolerance)
        assertEquals(120.0, spec.resolve(Double.NaN, 0.4), tolerance)
    }

    @Test
    fun beatLengthIsSixtyOverBpm() {
        val spec = ScalarSpec(parameterName = "beat_length")
        assertEquals(0.5, spec.resolve(120.0, 0.4), tolerance)
        assertEquals(60.0 / 128.0, spec.resolve(128.0, 0.4), tolerance)
    }

    @Test
    fun dynamicBeatLengthUsesProvidedValueWhenValid() {
        val spec = ScalarSpec(parameterName = "dynamic_beat_length")
        assertEquals(0.4, spec.resolve(120.0, 0.4), tolerance)
        assertEquals(0.5, spec.resolve(120.0, 0.0), tolerance)
        assertEquals(0.5, spec.resolve(120.0, Double.NaN), tolerance)
    }

    @Test
    fun unknownParameterFallsBackToDefault() {
        val spec = ScalarSpec(defaultValue = 0.3, parameterName = "unknown_parameter")
        assertEquals(0.3, spec.resolve(120.0, 0.5), tolerance)
    }
}
