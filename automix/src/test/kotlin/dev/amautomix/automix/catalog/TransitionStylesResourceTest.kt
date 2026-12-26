package dev.amautomix.automix.catalog

import dev.amautomix.automix.bridge.AppleAudioAnalysis
import dev.amautomix.automix.bridge.CupertinoAutoMixBridge
import dev.amautomix.automix.bridge.CupertinoTrack
import dev.amautomix.automix.planner.PlannerCore
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TransitionStylesResourceTest {
    @Test
    fun loadFromClasspathMatchesInputStreamAndContainsCatalogStyles() {
        val fromClasspath = StyleCatalog.loadFromClasspath()
        val stream = StyleCatalog::class.java.classLoader
            .getResourceAsStream(StyleCatalog.DEFAULT_RESOURCE_PATH)
        assertNotNull(stream)
        val fromStream = StyleCatalog.load(stream!!)

        assertTrue(fromClasspath.size >= 24)
        assertEquals(fromStream.styleIds(), fromClasspath.styleIds())
        for (requiredId in listOf(0, 1, 3, 4, 8, 9, 12, 33, 44)) {
            assertNotNull(fromClasspath.byId(requiredId), "Missing style id $requiredId")
        }
    }

    @Test
    fun bridgeDefaultsToCore27AndSupportsOptionalLogger() {
        val catalog = StyleCatalog.loadFromClasspath()
        fun beatTrack(durationMs: Long): CupertinoTrack {
            val beatStep = 500L // 120 BPM
            val barStep = beatStep * 4
            val beats = (0 until (durationMs / beatStep).toInt()).map { it * beatStep }.toLongArray()
            val bars = (0 until (durationMs / barStep).toInt()).map { it * barStep }.toLongArray()
            return CupertinoTrack(
                apple = AppleAudioAnalysis(
                    bpm = 120.0,
                    bpmBeginning = 120.0,
                    bpmEnding = 120.0,
                    beatsMs = beats,
                    barsMs = bars,
                    key = "C major",
                ),
                // Empty genres: CORE27 rejects empty genres, while CORE26 plans without a genre gate.
                genreIds = emptySet(),
                durationMs = durationMs,
            )
        }

        val outgoing = beatTrack(120_000L)
        val incoming = beatTrack(120_000L)

        // CORE27 explicitly declines empty genres and invokes the logger callback.
        val logs = ArrayList<String>()
        val core27 = CupertinoAutoMixBridge.plan(
            outgoing = outgoing,
            incoming = incoming,
            catalog = catalog,
            core = PlannerCore.CORE27,
            logger = { logs.add(it) },
        )
        assertNull(core27)
        assertTrue(logs.any { it.contains("genres") })

        // Only an explicit Core 26 selection permits BeatMatched without catalog trees.
        val defaultDecision = CupertinoAutoMixBridge.plan(
            outgoing = outgoing,
            incoming = incoming,
            catalog = catalog,
        )
        val explicitCore26 = CupertinoAutoMixBridge.plan(
            outgoing = outgoing,
            incoming = incoming,
            catalog = catalog,
            core = PlannerCore.CORE26,
        )
        assertNull(defaultDecision)
        assertNotNull(explicitCore26)
        assertEquals(PlannerCore.CORE26, explicitCore26!!.core)
        assertTrue(explicitCore26.plan.gainRampPerFrame)
        val fallback = CupertinoAutoMixBridge.planWithFallback(outgoing, incoming, catalog)!!
        assertEquals(PlannerCore.CORE27, fallback.core)
        assertTrue(fallback.fallback)
    }
}
