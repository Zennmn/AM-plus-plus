package dev.amautomix.automix.catalog

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class CurveTest {
    private val tolerance = 1e-12

    @Test
    fun linearIsIdentity() {
        assertEquals(0.0, Curve.LINEAR.apply(0.0), tolerance)
        assertEquals(0.5, Curve.LINEAR.apply(0.5), tolerance)
        assertEquals(1.0, Curve.LINEAR.apply(1.0), tolerance)
    }

    @Test
    fun easeInHalf() {
        assertEquals(0.0, Curve.EASE_IN_05.apply(0.0), tolerance)
        assertEquals(1.0 - Math.sqrt(0.5), Curve.EASE_IN_05.apply(0.5), tolerance)
        assertEquals(1.0, Curve.EASE_IN_05.apply(1.0), tolerance)
    }

    @Test
    fun easeInPowerCurves() {
        assertEquals(0.25, Curve.EASE_IN_2.apply(0.5), tolerance)
        assertEquals(0.0625, Curve.EASE_IN_4.apply(0.5), tolerance)
        assertEquals(0.0, Curve.EASE_IN_4.apply(0.0), tolerance)
        assertEquals(1.0, Curve.EASE_IN_4.apply(1.0), tolerance)
    }

    @Test
    fun easeOutCurves() {
        assertEquals(Math.sqrt(0.5), Curve.EASE_OUT_05.apply(0.5), tolerance)
        assertEquals(0.75, Curve.EASE_OUT_2.apply(0.5), tolerance)
        assertEquals(0.9375, Curve.EASE_OUT_4.apply(0.5), tolerance)
        assertEquals(0.0, Curve.EASE_OUT_4.apply(0.0), tolerance)
        assertEquals(1.0, Curve.EASE_OUT_4.apply(1.0), tolerance)
    }

    @Test
    fun valuesAreClamped() {
        assertEquals(0.0, Curve.LINEAR.apply(-3.0), tolerance)
        assertEquals(1.0, Curve.LINEAR.apply(3.0), tolerance)
        assertEquals(1.0 - Math.sqrt(0.5), Curve.EASE_IN_05.apply(0.5), tolerance)
    }

    @Test
    fun parsesAllSevenNames() {
        assertEquals(Curve.LINEAR, Curve.parse("linear"))
        assertEquals(Curve.LINEAR, Curve.parse("unknown"))
        assertEquals(Curve.LINEAR, Curve.parse(null))
        assertEquals(Curve.EASE_IN_05, Curve.parse("ease-in-0.5"))
        assertEquals(Curve.EASE_IN_2, Curve.parse("ease-in-2"))
        assertEquals(Curve.EASE_IN_4, Curve.parse("ease-in-4"))
        assertEquals(Curve.EASE_OUT_05, Curve.parse("ease-out-0.5"))
        assertEquals(Curve.EASE_OUT_2, Curve.parse("ease-out-2"))
        assertEquals(Curve.EASE_OUT_4, Curve.parse("ease-out-4"))
    }
}
