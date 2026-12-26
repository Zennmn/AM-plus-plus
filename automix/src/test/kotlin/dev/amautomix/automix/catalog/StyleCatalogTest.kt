package dev.amautomix.automix.catalog

import java.io.ByteArrayInputStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class StyleCatalogTest {
    private val fixture = """
[
  {
    "id": 5,
    "name": "BM - Short filter high to low",
    "offset": {"relative": 0, "offsetInSeconds": 0},
    "duration": 2,
    "instructions": {
      "outgoing": [
        {
          "name": "AUX_DELAY",
          "placement": {
            "start": {"relative": 1, "offsetInSeconds": -0.3},
            "end": {"relative": 1},
            "incoming": [{"name": "ignored-extra-key"}]
          },
          "automations": [
            {
              "parameterId": "fx_delay_delay_time",
              "startTime": {"default": {"relative": 0}},
              "endTime": {"default": {"relative": 1}},
              "startValue": {"parameterName": "beat_length"},
              "endValue": {"parameterName": "dynamic_beat_length"},
              "interpolation": "ease-out-2"
            },
            {
              "parameterId": "out_gain",
              "startTime": {"default": {"relative": 0}},
              "endTime": {"default": {"relative": 1}},
              "startValue": {"default": 1},
              "endValue": {"default": 0},
              "interpolation": "ease-in-0.5"
            }
          ]
        }
      ],
      "incoming": []
    }
  },
  {
    "id": 22,
    "name": "splice",
    "offset": null,
    "duration": null,
    "instructions": {"outgoing": [], "incoming": []}
  }
]
"""

    @Test
    fun parsesTopLevelArrayAndDuration() {
        val catalog = StyleCatalog.parse(fixture)
        assertEquals(2, catalog.size)
        val style = catalog.byId(5)
        assertNotNull(style)
        val loaded = style!!
        assertEquals("BM - Short filter high to low", loaded.name)
        assertEquals(2, loaded.durationBars)
        assertEquals(0.0, loaded.offset!!.relative, 1e-12)
        assertEquals(1, loaded.outgoing.size)
        assertTrue(loaded.incoming.isEmpty())
    }

    @Test
    fun parsesPlacementAndAutomationBoxes() {
        val style = StyleCatalog.parse(fixture).byId(5)!!
        val instruction = style.outgoing[0]
        assertEquals("AUX_DELAY", instruction.name)
        assertEquals(2, instruction.automations.size)

        val placementStart = instruction.placement.resolveStart(0.0, 10.0)
        val placementEnd = instruction.placement.resolveEnd(0.0, 10.0)
        assertEquals(9.7, placementStart, 1e-12)
        assertEquals(10.0, placementEnd, 1e-12)

        val delay = instruction.automations[0]
        assertEquals("fx_delay_delay_time", delay.parameterId)
        assertEquals(Curve.EASE_OUT_2, delay.curve)
        assertEquals("beat_length", delay.startValue.parameterName)
        assertEquals("dynamic_beat_length", delay.endValue.parameterName)

        val gain = instruction.automations[1]
        assertEquals("out_gain", gain.parameterId)
        assertEquals(Curve.EASE_IN_05, gain.curve)
        assertEquals(1.0, gain.startValue.resolve(120.0, 0.5), 1e-12)
        assertEquals(0.0, gain.endValue.resolve(120.0, 0.5), 1e-12)
    }

    @Test
    fun handlesNullOffsetAndNullDuration() {
        val style = StyleCatalog.parse(fixture).byId(22)!!
        assertNull(style.offset)
        assertNull(style.durationBars)
        assertTrue(style.outgoing.isEmpty())
    }

    @Test
    fun loadStreamsFromInputStream() {
        val input = ByteArrayInputStream(fixture.toByteArray(Charsets.UTF_8))
        val catalog = StyleCatalog.load(input)
        assertEquals(2, catalog.size)
        assertNotNull(catalog.byId(22))
    }

    @Test
    fun missingIdsReturnNull() {
        assertNull(StyleCatalog.parse(fixture).byId(999))
        assertNull(StyleCatalog.EMPTY.byId(1))
    }
}
