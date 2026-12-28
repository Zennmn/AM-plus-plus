package dev.amautomix.automix.bridge
import dev.amautomix.automix.dsp.*

import dev.amautomix.automix.catalog.StyleCatalog
import dev.amautomix.automix.model.LoudnessSample
import dev.amautomix.automix.render.PureDataRenderer
import dev.amautomix.automix.render.RenderRequest
import dev.amautomix.automix.render.TimeRegion
import dev.amautomix.automix.model.Tonality
import dev.amautomix.automix.model.TonalityMode
import dev.amautomix.automix.model.TonalityTonic
import dev.amautomix.automix.planner.GenreTree
import dev.amautomix.automix.planner.PlannerCore
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * The bridge turns Apple's server audio-analysis into the structure the cupertino-mix planner
 * consumes, then converts its decision into the SmartAutoMixPlan the controller already plays.
 * These tests pin the mapping and the end-to-end planning path. There is no on-device beat or
 * structure model: a track with apple = null has no beat grid or structure and reaches the A1
 * fallback; its on-device loudness curve (localLoudness) can still select DeadAir/Gapless.
 */
class CupertinoAutoMixBridgeTest {

    private val catalog: StyleCatalog by lazy {
        val stream = javaClass.classLoader!!.getResourceAsStream("automix/TransitionStyles.json")
            ?: error("test resource automix/TransitionStyles.json is missing")
        stream.bufferedReader(Charsets.UTF_8).use { StyleCatalog.parse(it.readText()) }
    }

    /** Raw Apple beats/bars grid without flexml: the bridge synthesizes the bar-domain events. */
    private fun appleGrid(durationMs: Long, bpm: Double = 120.0, key: String? = "D minor"): AppleAudioAnalysis {
        val beatStep = (60_000.0 / bpm).toLong()
        val barStep = beatStep * 4
        val beats = (0 until (durationMs / beatStep).toInt()).map { it * beatStep }
        val bars = (0 until (durationMs / barStep).toInt()).map { it * barStep }
        return AppleAudioAnalysis(
            bpm = bpm,
            bpmBeginning = bpm,
            bpmEnding = bpm,
            beatsMs = beats.toLongArray(),
            barsMs = bars.toLongArray(),
            key = key,
        )
    }

    /** Section markers every 8 bars, matching the target's regular 8-bar phrase grid. */
    private val flexSectionBars = listOf(0, 8, 16, 24, 32, 40, 48, 56)

    /**
     * Apple analysis with real flexml events: scale-0 beats, scale-1 bars and raw scale-3 section
     * markers at [sectionBars] (a section marker replaces the bar marker at the same time, so the
     * event stream has one marker per time like the decoded videoEvents).
     */
    private fun appleFlexGrid(
        durationMs: Long,
        bpm: Double = 120.0,
        key: String? = "D minor",
        sectionBars: List<Int> = flexSectionBars,
        loudnessCurve: List<Double> = emptyList(),
    ): AppleAudioAnalysis {
        val grid = appleGrid(durationMs, bpm, key)
        val barIndexByMs = grid.barsMs.withIndex().associate { (index, ms) -> ms to index }
        val sections = sectionBars.toSet()
        val events = ArrayList<AppleFlexEvent>(grid.beatsMs.size + sections.size)
        val coveredBars = HashSet<Int>()
        for (beat in grid.beatsMs) {
            val barIndex = barIndexByMs[beat]
            if (barIndex != null) {
                coveredBars.add(barIndex)
                events.add(AppleFlexEvent(beat / 1000.0, if (barIndex in sections) 3 else 1))
            } else {
                events.add(AppleFlexEvent(beat / 1000.0, 0))
            }
        }
        for (barIndex in sectionBars) {
            if (barIndex in grid.barsMs.indices && barIndex !in coveredBars) {
                events.add(AppleFlexEvent(grid.barsMs[barIndex] / 1000.0, 3))
            }
        }
        events.sortBy { it.time }
        return grid.copy(flexEvents = events, loudnessCurve = loudnessCurve)
    }

    /**
     * Default Apple-only track: catalog analysis with real flexml sections every 8 bars. Tests that
     * target the bar-domain fallback pass a plain [appleGrid] or apple = null explicitly.
     */
    private fun track(
        durationMs: Long,
        genres: Set<Int> = setOf(17),
        apple: AppleAudioAnalysis? = appleFlexGrid(durationMs),
    ) = CupertinoTrack(
        apple = apple,
        genreIds = genres,
        genreTree = if (genres.isEmpty()) null else GenreTree.build(listOf(34) + genres, genres.associateWith { 34 }),
        durationMs = durationMs,
    )

    @Test
    fun vocalRegionsComeOnlyFromAppleVocalActivity() {
        // Apple vocalActivity is the only vocal source; strengthRank maps to the 0..4 strength
        // buckets and an unknown bucket is dropped (no model fallback exists any more).
        val apple = appleFlexGrid(120_000L).copy(
            vocalActivity = listOf(
                AppleVocalRegion(startMs = 0L, endMs = 4_000L, strength = "high"),
                AppleVocalRegion(startMs = 10_000L, endMs = 12_000L, strength = "very-high"),
                AppleVocalRegion(startMs = 20_000L, endMs = 22_000L, strength = "unknown-bucket"),
            ),
        )
        val regions = CupertinoAutoMixBridge.vocalRegions(track(120_000L, apple = apple))

        assertEquals(2, regions.size)
        assertEquals(0.0, regions[0].start, 1e-12)
        assertEquals(4.0, regions[0].end, 1e-12)
        assertEquals(3, regions[0].strength)
        assertTrue(regions[0].isSignificant)
        assertEquals(10.0, regions[1].start, 1e-12)
        assertEquals(12.0, regions[1].end, 1e-12)
        assertEquals(4, regions[1].strength)
        assertTrue(regions[1].isSignificant)
        // Every strength bucket maps through AppleVocalRegion.strengthRank.
        assertEquals(0, AppleVocalRegion(0L, 1_000L, "very-low").strengthRank)
        assertEquals(1, AppleVocalRegion(0L, 1_000L, "low").strengthRank)
        assertEquals(2, AppleVocalRegion(0L, 1_000L, "medium").strengthRank)
        assertNull(AppleVocalRegion(0L, 1_000L, "loud").strengthRank)
    }

    @Test
    fun vocalRegionsAreEmptyWithoutAppleVocalActivityOrAnalysis() {
        // Apple analysis without vocalActivity: no vocal map, no model fallback.
        assertTrue(CupertinoAutoMixBridge.vocalRegions(track(120_000L)).isEmpty())
        // No Apple analysis at all: empty vocal map too.
        val local = CupertinoTrack(apple = null, genreIds = setOf(17), durationMs = 120_000L)
        assertTrue(CupertinoAutoMixBridge.vocalRegions(local).isEmpty())
        assertTrue(CupertinoAutoMixBridge.vocalRegions(null as AppleAudioAnalysis?).isEmpty())
    }

    @Test
    fun appleGridWithoutFlexmlFallsBackToBarDomainEvents() {
        // No real flexml: target fallbackTempo builds the event table from Apple's beats/bars
        // (scale 0 beats, scale 1 bars, every 16th bar a raw scale-3 section marker) plus one
        // tempo segment and one stable range.
        val info = CupertinoAutoMixBridge.transitionInfo(track(120_000L, apple = appleGrid(120_000L)))

        assertEquals(240, info.beats.size)
        assertEquals(240, info.flexEvents.size)
        assertEquals(180, info.flexEvents.count { it.scale == 0 })
        assertEquals(57, info.flexEvents.count { it.scale == 1 })
        assertEquals(3, info.flexEvents.count { it.scale == 3 })
        assertEquals(listOf(32.0, 64.0, 96.0), info.flexEvents.filter { it.scale == 3 }.map { it.time })
        // Downbeats are the 60 bars; raw section markers at bars 16/32/48 already sit on the
        // 4-bar phrase grid anchored at bar 0, so the snapped boundaries stay there.
        assertEquals(60, info.downbeats.size)
        assertFalse(info.downbeats[0].sectionBoundary)
        assertFalse(info.downbeats[8].sectionBoundary)
        assertTrue(info.downbeats[16].sectionBoundary)
        assertTrue(info.downbeats[32].sectionBoundary)
        assertTrue(info.downbeats[48].sectionBoundary)
        assertEquals(3, info.downbeats.count { it.sectionBoundary })
        // songStructure sections are intervals between consecutive scale-3 markers: 16-bar
        // sections [32,64] and [64,96]; there is no final tail after the last marker.
        assertEquals(2, info.sections.size)
        assertEquals(32.0, info.sections[0].startTime, 1e-9)
        assertEquals(64.0, info.sections[0].endTime, 1e-9)
        assertEquals(64.0, info.sections[1].startTime, 1e-9)
        assertEquals(96.0, info.sections[1].endTime, 1e-9)
        // fallbackTempo: one tempo segment and one stable range over the first..last bar. The BPM
        // is computed from the scale-0 beat events (bars override the downbeat beats): 180 beat
        // events from 0.5 s to 119.5 s give 60 * 179 / 119 = 90.2521 bpm, exactly like the target.
        assertEquals(1, info.tempoSegments.size)
        assertEquals(0.0, info.tempoSegments[0].startTime, 1e-9)
        assertEquals(118.0, info.tempoSegments[0].endTime, 1e-9)
        assertEquals(60.0 * 179.0 / 119.0, info.tempoSegments[0].bpm, 1e-9)
        assertEquals(1, info.beatStabilityMap.size)
        assertEquals(0.0, info.beatStabilityMap[0].startTime, 1e-9)
        assertEquals(118.0, info.beatStabilityMap[0].endTime, 1e-9)
        assertEquals(4, info.beatsPerBar)
        assertEquals(60.0 * 179.0 / 119.0, info.averageTempo, 1e-9)
        assertEquals(120.0, info.planningDurationSeconds, 1e-9)
        // 60 bars -> 8-bar phrases starting at 0, 16, ..., 112.
        assertEquals(8, info.phrases.size)
        assertEquals(112.0, info.phrases.last().startTime, 1e-9)
    }

    @Test
    fun barFallbackNeedsAtLeastFiveBars() {
        // Four bars are below the target's fallbackTempo minimum: no bar-domain events are
        // synthesized and the beats alone do not make a structure.
        val fourBars = appleGrid(10_000L).copy(
            barsMs = longArrayOf(0L, 2_000L, 4_000L, 6_000L),
        )
        val fourInfo = CupertinoAutoMixBridge.transitionInfo(track(10_000L, apple = fourBars))
        assertTrue(fourInfo.flexEvents.isEmpty())
        assertTrue(fourInfo.downbeats.isEmpty())
        assertTrue(fourInfo.sections.isEmpty())
        assertTrue(fourInfo.tempoSegments.isEmpty())

        // Five bars qualify: bars become events, one tempo segment and one stable range; no
        // section marker exists before bar 16, so the section list stays empty.
        val fiveBars = appleGrid(10_000L).copy(
            barsMs = longArrayOf(0L, 2_000L, 4_000L, 6_000L, 8_000L),
        )
        val fiveInfo = CupertinoAutoMixBridge.transitionInfo(track(10_000L, apple = fiveBars))
        assertEquals(5, fiveInfo.downbeats.size)
        assertTrue(fiveInfo.sections.isEmpty())
        assertEquals(1, fiveInfo.tempoSegments.size)
        assertEquals(0.0, fiveInfo.tempoSegments[0].startTime, 1e-9)
        assertEquals(8.0, fiveInfo.tempoSegments[0].endTime, 1e-9)
        // 15 scale-0 beat events from 0.5 s to 9.5 s: 60 * 14 / 9 = 93.3333 bpm.
        assertEquals(60.0 * 14.0 / 9.0, fiveInfo.tempoSegments[0].bpm, 1e-9)
        assertEquals(1, fiveInfo.beatStabilityMap.size)
        assertEquals(0.0, fiveInfo.beatStabilityMap[0].startTime, 1e-9)
        assertEquals(8.0, fiveInfo.beatStabilityMap[0].endTime, 1e-9)
        assertTrue(fiveInfo.flexEvents.any { it.scale == 1 })
    }

    @Test
    fun realFlexEventsDriveDownbeatsSectionsAndTempoSegments() {
        // Real flexml events: bars every 2 s and raw scale-3 section markers at 16 s (bar 8),
        // 40 s (bar 20) and 70 s (bar 35). The raw markers stay untouched; the downbeat view snaps
        // them onto the 4-bar phrase grid anchored at bar 0: 16 -> 16, 40 -> 40, 70 -> 72.
        val flex = appleFlexGrid(120_000L, sectionBars = listOf(8, 20, 35))
        val info = CupertinoAutoMixBridge.transitionInfo(track(120_000L, apple = flex))

        assertEquals(240, info.beats.size)
        assertEquals(240, info.flexEvents.size)
        assertEquals(3, info.flexEvents.count { it.scale == 3 })
        assertEquals(listOf(16.0, 40.0, 70.0), info.flexEvents.filter { it.scale == 3 }.map { it.time })
        assertEquals(60, info.downbeats.size)
        assertEquals(3, info.downbeats.count { it.sectionBoundary })
        assertTrue(info.downbeats[8].sectionBoundary)
        assertTrue(info.downbeats[20].sectionBoundary)
        // bar 35 (70 s) snaps to the phrase-grid bar 36 (72 s)
        assertFalse(info.downbeats[35].sectionBoundary)
        assertTrue(info.downbeats[36].sectionBoundary)
        // Raw songStructure sections: intervals between raw markers [16,40] and [40,70].
        assertEquals(2, info.sections.size)
        assertEquals(16.0, info.sections[0].startTime, 1e-9)
        assertEquals(40.0, info.sections[0].endTime, 1e-9)
        assertEquals(40.0, info.sections[1].startTime, 1e-9)
        assertEquals(70.0, info.sections[1].endTime, 1e-9)
        // Regular 2 s bar spans with 4 beat intervals: one tempo segment 0..118 s at 120 bpm.
        assertEquals(1, info.tempoSegments.size)
        assertEquals(0.0, info.tempoSegments[0].startTime, 1e-9)
        assertEquals(118.0, info.tempoSegments[0].endTime, 1e-9)
        assertEquals(120.0, info.tempoSegments[0].bpm, 1e-9)
        assertEquals(1, info.beatStabilityMap.size)
        assertEquals(0.0, info.beatStabilityMap[0].startTime, 1e-9)
        assertEquals(118.0, info.beatStabilityMap[0].endTime, 1e-9)
        assertEquals(120.0, info.averageTempo, 1e-9)
    }

    @Test
    fun missingAppleAnalysisReturnsAnEmptyTransitionInfo() {
        // No Apple analysis: no grid, flex, sections or loudness. The old local BeatNet window no
        // longer exists, so the bridge has nothing to build.
        val local = CupertinoTrack(apple = null, genreIds = setOf(17), durationMs = 120_000L)
        val info = CupertinoAutoMixBridge.transitionInfo(local)
        assertTrue(info.beats.isEmpty())
        assertTrue(info.downbeats.isEmpty())
        assertTrue(info.sections.isEmpty())
        assertTrue(info.flexEvents.isEmpty())
        assertTrue(info.tempoSegments.isEmpty())
        assertTrue(info.beatStabilityMap.isEmpty())
        assertEquals(0.0, info.averageTempo, 1e-9)
    }

    @Test
    fun tonalityTagFollowsTheCircleOfFifthsRules() {
        val dMinor = AppleAudioAnalysis(bpm = 120.0, key = "D minor")
        val aMinor = AppleAudioAnalysis(bpm = 120.0, key = "A minor")
        val eMinor = AppleAudioAnalysis(bpm = 120.0, key = "E minor")
        val dMajor = AppleAudioAnalysis(bpm = 120.0, key = "D major")
        val absent = AppleAudioAnalysis(bpm = 120.0)

        assertEquals(1, CupertinoAutoMixBridge.tonalityTag(dMinor, dMinor))
        assertEquals(1, CupertinoAutoMixBridge.tonalityTag(dMinor, aMinor))
        assertEquals(-1, CupertinoAutoMixBridge.tonalityTag(dMinor, eMinor))
        // parallel major/minor is incompatible in this model
        assertEquals(-1, CupertinoAutoMixBridge.tonalityTag(dMinor, dMajor))
        // Target 26B131 computes tonalityTag from TahoeMusicalInput.eligibleWith
        // (TransitionDiagnostics 4907-4910): a missing key is ABSENT tonality (incompatible
        // relationship), so without an out-of-band melodicness the tag is -1, not "missing".
        assertEquals(-1, CupertinoAutoMixBridge.tonalityTag(dMinor, absent))
        assertEquals(-1, CupertinoAutoMixBridge.tonalityTag(absent, dMinor))
        // With the analysis object absent the music input is unresolved -> tag 0.
        assertEquals(0, CupertinoAutoMixBridge.tonalityTag(null, dMajor))
        assertEquals(0, CupertinoAutoMixBridge.tonalityTag(dMinor, null))
        // An unreadable key string makes TahoeMusicalInput.read return null -> unresolved (0).
        assertEquals(
            0,
            CupertinoAutoMixBridge.tonalityTag(dMinor, AppleAudioAnalysis(bpm = 120.0, key = "No Key")),
        )
        // eligibleWith = compatible key OR melodicness outside the inclusive [0.25, 1.0] band.
        assertEquals(
            1,
            CupertinoAutoMixBridge.tonalityTag(dMinor, eMinor.copy(melodicness = 1.5)),
        )
        assertEquals(
            1,
            CupertinoAutoMixBridge.tonalityTag(dMinor.copy(melodicness = 0.2), absent),
        )
        // inside the band does not rescue an incompatible/absent key
        assertEquals(
            -1,
            CupertinoAutoMixBridge.tonalityTag(dMinor.copy(melodicness = 0.5), absent.copy(melodicness = 0.8)),
        )
    }

    @Test
    fun tonalityParsesEnharmonicKeyNames() {
        assertEquals(
            Tonality(TonalityTonic.D_FLAT, TonalityMode.MAJOR),
            CupertinoAutoMixBridge.tonalityOf("C# major"),
        )
        assertEquals(
            Tonality(TonalityTonic.E_FLAT, TonalityMode.MINOR),
            CupertinoAutoMixBridge.tonalityOf("D# minor"),
        )
        assertNull(CupertinoAutoMixBridge.tonalityOf("No Key"))
        assertNull(CupertinoAutoMixBridge.tonalityOf(null))
    }

    @Test
    fun plannerPicksTheBeatMatchedDanceStyleForMatchingTempos() {
        // Target weighted selection (DJB2 seed over 120/118 s) draws style 17 out of the
        // {17,19,8,9} winners; a 90 s incoming cannot host the 16-bar style 17 recipe and selects 9.
        val decision = CupertinoAutoMixBridge.plan(
            outgoing = track(120_000L),
            incoming = track(118_000L),
            catalog = catalog, core = PlannerCore.CORE27
        )

        assertNotNull(decision)
        decision!!
        assertEquals(17, decision.styleId)
        assertEquals("Dance - Repeater", decision.styleName)
        assertEquals(32_000L, decision.plan.durationMs)
        assertTrue(decision.plan.outgoingStartMs >= 75_000L)
        assertTrue(decision.plan.outgoingStartMs < 120_000L)
        assertEquals(0L, decision.plan.incomingStartMs)
        assertTrue(decision.plan.incomingStartMs + decision.plan.durationMs <= 60_000L)
        assertEquals(1.0f, decision.plan.outgoingEndRate, 1e-6f)
        assertEquals(1.0f, decision.plan.incomingStartRate, 1e-6f)
        assertTrue(decision.score > 70.0)
    }

    @Test
    fun plannerIsDeterministicForTheSamePair() {
        val first = CupertinoAutoMixBridge.plan(track(120_000L), track(90_000L), catalog, core = PlannerCore.CORE27)
        val second = CupertinoAutoMixBridge.plan(track(120_000L), track(90_000L), catalog, core = PlannerCore.CORE27)

        assertEquals(first?.plan, second?.plan)
        assertEquals(first?.styleId, second?.styleId)
    }

    @Test
    fun noGenresMeansNoBeatMatchedFamilyAndTheBridgeDeclines() {
        assertNull(
            CupertinoAutoMixBridge.plan(
                track(120_000L, genres = emptySet()),
                track(90_000L),
                catalog, core = PlannerCore.CORE27
            )
        )
    }

    @Test
    fun unknownGenrePairFallsBackInsteadOfInventingAFamily() {
        // A genre outside every 26B131 family (Soundtrack 16) must not enter a beat-matched
        // family. Target And-Mix declines Beat and lets the next tier win; with no loudness/Smart
        // evidence that is the A1 constant-power crossfade, not an invented filtered family.
        val outgoing = track(120_000L, genres = setOf(16))
        val incoming = track(90_000L, genres = setOf(16))

        val decision = CupertinoAutoMixBridge.planWithFallback(outgoing, incoming, catalog, core = PlannerCore.CORE27)!!

        assertTrue(decision.fallback)
        assertEquals(CupertinoAutoMixSource.FallbackCrossfade, decision.source)
    }

    @Test
    fun repeatOneLoopPairPlansTheSongIntoItsOwnHead() {
        // Repeat-one hands the controller the current item as the next one. The bridge must plan
        // that (song, song) pair like any other: target selection draws style 8 over the tail
        // 96..112 s and the head 0..16 s. The A1 fallback covers the same pair when no genre family
        // matches.
        val outgoing = track(120_000L)
        val incoming = track(120_000L)

        val decision = CupertinoAutoMixBridge.plan(outgoing, incoming, catalog, core = PlannerCore.CORE27)!!
        // Target weighted selection over the {17,19,8,9} winners of the 120/120 s pair draws
        // style 8 (score 20.096); its 8-bar recipe covers outgoing 96..112 s and incoming 0..16 s.
        assertEquals(17, decision.styleId)
        assertEquals("Dance - Repeater", decision.styleName)
        assertEquals(32_000L, decision.plan.durationMs)
        assertEquals(88_000L, decision.plan.outgoingStartMs)
        assertEquals(0L, decision.plan.incomingStartMs)

        val noGenres = track(120_000L, genres = emptySet())
        val fallback = CupertinoAutoMixBridge.planWithFallback(
            noGenres,
            noGenres,
            catalog, core = PlannerCore.CORE27
        )!!
        assertEquals(CupertinoAutoMixSource.FallbackCrossfade, fallback.source)
        assertEquals(118_000L, fallback.plan.outgoingStartMs)
        assertEquals(0L, fallback.plan.incomingStartMs)
        assertEquals(2_000L, fallback.plan.durationMs)
    }

    @Test
    fun excessiveTempoStretchDeclinesBeatMatchedAndFallsBackAtUnityRate() {
        val outgoing = CupertinoTrack(apple = appleFlexGrid(120_000L, bpm = 100.0), genreIds = emptySet(), durationMs = 120_000L)
        val incoming = CupertinoTrack(apple = appleFlexGrid(120_000L, bpm = 128.0), genreIds = emptySet(), durationMs = 120_000L)

        val uncapped = CupertinoAutoMixBridge.planWithFallback(
            outgoing, incoming, catalog, core = PlannerCore.CORE26,
        )!!
        assertEquals(CupertinoAutoMixSource.BeatMatched, uncapped.source)
        assertTrue(CupertinoAutoMixBridge.exceedsTempoStretchLimit(uncapped.plan, 1.18))

        val capped = CupertinoAutoMixBridge.planWithFallback(
            outgoing, incoming, catalog, core = PlannerCore.CORE26, maxTempoStretchRatio = 1.18,
        )!!
        assertFalse(capped.source == CupertinoAutoMixSource.BeatMatched)
        assertEquals(1.0f, capped.plan.outgoingEndRate, 1e-6f)
        assertEquals(1.0f, capped.plan.incomingStartRate, 1e-6f)
    }

    @Test
    fun noAppleAnalysisMeansNoPlan() {
        val local = CupertinoTrack(apple = null, genreIds = setOf(17), durationMs = 120_000L)
        assertNull(CupertinoAutoMixBridge.plan(local, track(90_000L), catalog, core = PlannerCore.CORE27))
        assertNull(CupertinoAutoMixBridge.plan(track(120_000L), local, catalog, core = PlannerCore.CORE27))
        assertNull(CupertinoAutoMixBridge.plan(local, local, catalog, core = PlannerCore.CORE27))
    }

    @Test
    fun tempoRideRatesFollowTheRegionSpans() {
        // am_apple_beat_matched_rates (tempo_relationship.c):
        //   ratio = multiplier * inIntervals / outIntervals; adjustedSpan = inSpan / ratio;
        //   outgoingEnd = outSpan / adjustedSpan;
        //   incomingStart = ramp(adjustedSpan/outSpan -> 1) at the incoming region start.
        // Equal spans and equal beat densities -> no ride at all.
        val (sameOut, sameIn) = CupertinoAutoMixBridge.tempoRideRates(
            outgoingIntervals = 64.0, incomingIntervals = 64.0,
            outgoingSpan = 32.0, incomingSpan = 32.0,
            incomingStartSec = 10.0, incomingEndSec = 42.0, multiplier = 1.0,
        )
        assertEquals(1.0, sameOut, 1e-9)
        assertEquals(1.0, sameIn, 1e-9)

        // Incoming region: 28 s holding 48 beats against an outgoing region of 32 s / 64 beats.
        val (out, inc) = CupertinoAutoMixBridge.tempoRideRates(
            outgoingIntervals = 64.0, incomingIntervals = 48.0,
            outgoingSpan = 32.0, incomingSpan = 28.0,
            incomingStartSec = 10.0, incomingEndSec = 38.0, multiplier = 1.0,
        )
        val ratio = 48.0 / 64.0
        val adjustedSpan = 28.0 / ratio
        assertEquals(32.0 / adjustedSpan, out, 1e-9)
        val initial = adjustedSpan / 32.0
        val progress = adjustedSpan / (adjustedSpan + 28.0)
        assertEquals(initial + (1.0 - initial) * progress, inc, 1e-9)
    }

    @Test
    fun tempoRideLeavesEqualisedRegionsAtOne() {
        // 90 bpm outgoing against 180 bpm incoming: the candidates are trimmed so their spans and
        // beat spans match (multiplier 0.5 * 2x beats), so am_apple_beat_matched_rates gives 1x on
        // both lanes. (The old 1/m, m mapping was wrong.)
        val decision = CupertinoAutoMixBridge.plan(
            outgoing = track(120_000L, apple = appleFlexGrid(120_000L, bpm = 90.0)),
            incoming = track(90_000L, apple = appleFlexGrid(90_000L, bpm = 180.0)),
            catalog = catalog, core = PlannerCore.CORE27
        )

        assertNotNull(decision)
        decision!!
        assertEquals(1.0f, decision.plan.outgoingEndRate, 1e-3f)
        assertEquals(1.0f, decision.plan.incomingStartRate, 1e-3f)
    }

    @Test
    fun styleGainEnvelopeComesFromTheChosenStyle() {
        // Both pop styles (16, 20) carry out_gain ramps on both lanes.
        val decision = CupertinoAutoMixBridge.plan(
            outgoing = track(120_000L, genres = setOf(14)),
            incoming = track(95_000L, genres = setOf(14)),
            catalog = catalog, core = PlannerCore.CORE27
        )

        assertNotNull(decision)
        val gains = decision!!.plan.styleGains
        assertNotNull(gains)
        assertTrue(gains!!.usesOutgoing)
        assertTrue(gains.usesIncoming)
        val last = gains.points.last()
        assertEquals(1.0, last.incomingGain, 0.05)
        assertEquals(0.0, last.outgoingGain, 0.05)
    }

    @Test
    fun danceStyleLeavesTheOutgoingTurnToTheCrossfadeCurve() {
        // Style 17 has no outgoing out_gain ramp: only the incoming envelope is taken from the style.
        val decision = CupertinoAutoMixBridge.plan(track(120_000L), track(118_000L), catalog, core = PlannerCore.CORE27)!!

        val gains = decision.plan.styleGains
        assertNotNull(gains)
        assertFalse(gains!!.usesOutgoing)
        assertTrue(gains.usesIncoming)
        assertEquals(1.0, gains.points.last().incomingGain, 0.05)
        // the transition plan also carries the style identity for the UI/log
        assertEquals(17, decision.plan.styleId)
        assertEquals("Dance - Repeater", decision.plan.styleName)
    }

    @Test
    fun filteredStyleCarriesLowPassAndHighPassFilters() {
        // Genre 8 only matches the filtered-crossfade family; its styles filter at least one lane.
        val decision = CupertinoAutoMixBridge.plan(
            outgoing = track(120_000L, genres = setOf(8)),
            incoming = track(90_000L, genres = setOf(8)),
            catalog = catalog, core = PlannerCore.CORE27
        )

        assertNotNull(decision)
        val filters = decision!!.plan.styleFilters
        assertNotNull(filters)
        filters!!
        val outgoingLowPass = filters.outgoing.lowPassHz
        assertNotNull(outgoingLowPass)
        assertTrue(outgoingLowPass!!.valueAt(0.0) > 10_000.0)
        assertTrue(outgoingLowPass.valueAt(filters.durationSeconds) < 3_000.0)
        val incomingLowPass = filters.incoming.lowPassHz
        assertNotNull(incomingLowPass)
        assertTrue(incomingLowPass!!.valueAt(filters.durationSeconds) > 10_000.0)
    }

    @Test
    fun popReverbStyleCarriesTheRemixReverb() {
        // The pop family's winner here is style 20 (reverb): its REMIX_FX opens a reverb on the
        // outgoing lane from 0.3125 on, but it has no AUX_DELAY.
        val decision = CupertinoAutoMixBridge.plan(
            outgoing = track(120_000L, genres = setOf(14)),
            incoming = track(95_000L, genres = setOf(14)),
            catalog = catalog, core = PlannerCore.CORE27
        )

        assertNotNull(decision)
        assertEquals(20, decision!!.styleId)
        val effects = decision.plan.styleEffects
        assertNotNull(effects)
        assertTrue(effects!!.outgoing.hasReverb)
        assertFalse(effects.outgoing.hasDelay)

        val start = autoMixEffectAt(0f, effects, effects.outgoing)!!
        assertFalse(start.reverbOn)
        assertEquals(0f, start.reverbSend, 1e-4f)
        val end = autoMixEffectAt(1f, effects, effects.outgoing)!!
        assertTrue(end.reverbOn)
        assertTrue(end.reverbSend > 0.5f)
        assertTrue(end.reverbWet > 0.5f)
    }

    @Test
    fun hipHopFamilyCarriesItsRemixChain() {
        // 120 vs 142 bpm sits outside the tight (0.16) gate but inside the expanded (0.287) one, so
        // the filtered family (tight gate) cannot take the pair and a Hiphop style wins:
        // 15 (delay out) or 18 (looping).
        val decision = CupertinoAutoMixBridge.plan(
            outgoing = track(120_000L, genres = setOf(15)),
            incoming = track(90_000L, genres = setOf(15), apple = appleFlexGrid(90_000L, bpm = 142.0)),
            catalog = catalog, core = PlannerCore.CORE27
        )

        assertNotNull(decision)
        decision!!
        assertTrue(decision.styleId == 15 || decision.styleId == 18, "winner style " + decision.styleId)
        val effects = decision.plan.styleEffects
        if (decision.styleId == 15) {
            assertNotNull(effects)
            assertTrue(effects!!.outgoing.hasDelay)
            assertNotNull(effects.outgoing.delayDryWet)
            assertTrue(effects.incoming.isEmpty)
        } else {
            assertNotNull(effects, "looping style should carry the repeater chain")
            assertNotNull(effects!!.outgoing.repeaterOn)
        }
    }

    @Test
    fun danceStyleCarriesRemixFilters() {
        // Style 17's REMIX_FX sweeps filter A (high-pass 20 -> 1000 Hz) and filter B (low-pass
        // 20000 -> 20 Hz) on the outgoing lane. 120/118 s is a target pair that selects style 17.
        val decision = CupertinoAutoMixBridge.plan(track(120_000L), track(118_000L), catalog, core = PlannerCore.CORE27)!!
        assertEquals(17, decision.styleId)
        val filters = decision.plan.styleFilters!!
        assertNotNull(filters.outgoing.remixFilterACutoff)
        assertNotNull(filters.outgoing.remixFilterBCutoff)

        val end = autoMixFilterAt(1f, filters, filters.outgoing)!!
        assertEquals(1_000f, end.remixFilterAHz, 5f)
        assertTrue(end.remixFilterAHighPass)
        assertEquals(20f, end.remixFilterBHz, 5f)
        assertFalse(end.remixFilterBHighPass)
        // the lane's plain LP/HP stay untouched by style 17; the remix sweep does the filtering
        assertEquals(AutoMixFilterState.DEFAULT_LOW_PASS_HZ, end.lowPassHz, 1f)
    }

    @Test
    fun danceStyleCarriesReverbAndFlanger() {
        // Style 17's REMIX_FX also opens a reverb (from 0.72) and a flanger (mix 0 -> 0.45).
        val decision = CupertinoAutoMixBridge.plan(track(120_000L), track(118_000L), catalog, core = PlannerCore.CORE27)!!
        assertEquals(17, decision.styleId)
        val effects = decision.plan.styleEffects
        assertNotNull(effects)
        assertTrue(effects!!.outgoing.hasReverb)
        assertNotNull(effects.outgoing.flangerOn)
        assertNotNull(effects.outgoing.flangerMix)

        assertNotNull(effects.outgoing.repeaterOn)
        // repeater opens at the halfway point (0.5), rate steps 1..5 near the end, mix stays 1
        val beforeRepeater = autoMixEffectAt(0.25f, effects, effects.outgoing)!!
        assertFalse(beforeRepeater.repeaterOn)
        val late = autoMixEffectAt(0.9f, effects, effects.outgoing)!!
        assertTrue(late.repeaterOn)
        assertEquals(1f, late.repeaterMix, 1e-3f)
        assertTrue(late.repeaterRate >= 3f)
        assertTrue(late.beatsPerMinute > 60f)

        val end = autoMixEffectAt(1f, effects, effects.outgoing)!!
        assertTrue(end.reverbOn)
        assertTrue(end.flangerOn)
        assertTrue(end.flangerMix > 0.1f)
        // The incoming lane of style 17 has REMIX_FX with remixfx_beats_per_minute (the filters live
        // in styleFilters), so the effect lane is non-empty but inert: bpm only, no switches/wet.
        val incomingSettings = autoMixEffectAt(1f, effects, effects.incoming)
        assertNotNull(incomingSettings)
        assertFalse(incomingSettings!!.repeaterOn)
        assertFalse(incomingSettings.flangerOn)
        assertFalse(incomingSettings.gaterOn)
        assertFalse(incomingSettings.reverbOn)
        assertFalse(incomingSettings.wetBranchEnabled)
        assertTrue(incomingSettings.remixFxEnabled == true)
    }

    @Test
    fun smartBarFallbackUsesAppleLoudnessAndTheSyntheticSections() {
        // No flexml: sections are the 16-bar intervals [32,64] and [64,96]. The outgoing is loud
        // until 112 s and fades to -60 dB; the incoming is loud throughout. Smart's last outgoing
        // section is [64,96]; the fade at 112 s yields a 15 s stable tail -> region [111,120].
        // The first incoming section [32,64] starts loud (non-silent start 0 s); the outgoing span
        // is 9 s, so the rhythmic start returns the earlier of the last two preceding bars (28 s,
        // 32-28 <= 9) -> region [28,37], incoming tag neutral, 15.98 s non-silent tail -> style 4.
        val outgoing = track(
            120_000L,
            genres = emptySet(),
            apple = appleGrid(120_000L).copy(
                loudnessCurve = loudnessCurve(120_000L) { seconds -> if (seconds < 112.0) -20f else -60f },
            ),
        )
        val incoming = track(
            90_000L,
            genres = emptySet(),
            apple = appleGrid(90_000L).copy(loudnessCurve = loudnessCurve(90_000L) { -20f }),
        )
        val decision = CupertinoAutoMixBridge.planWithFallback(
            outgoing, incoming, catalog, core = PlannerCore.CORE26, currentOutgoingPositionMs = 0L
        )!!

        assertEquals(PlannerCore.CORE26, decision.core)
        assertEquals(CupertinoAutoMixSource.Smart, decision.source)
        assertEquals(4, decision.styleId)
        assertEquals(111_000L, decision.plan.outgoingStartMs)
        assertEquals(28_000L, decision.plan.incomingStartMs)
        assertEquals(9_000L, decision.plan.durationMs)
        assertEquals(9_000L, decision.plan.incomingSpanMs)
        assertEquals(3.083, decision.score, 1e-9)
    }

    @Test
    fun outgoingLoudnessGateUsesTheAppleLoudnessCurve() {
        // -20 dB across the whole song: the gate passes and the pair still plans.
        assertNotNull(
            CupertinoAutoMixBridge.plan(
                trackWithLoudness(120_000L) { -20f },
                trackWithLoudness(90_000L) { -20f },
                catalog, core = PlannerCore.CORE27
            )
        )
        // -50 dB: below the -30 dB average floor, every outgoing candidate is rejected.
        assertNull(
            CupertinoAutoMixBridge.plan(
                trackWithLoudness(120_000L) { -50f },
                trackWithLoudness(90_000L) { -20f },
                catalog, core = PlannerCore.CORE27
            )
        )
        // No loudnessCurve at all: the outgoing gate is skipped (missing map), so the pair plans.
        assertNotNull(CupertinoAutoMixBridge.plan(track(120_000L), track(90_000L), catalog, core = PlannerCore.CORE27))
    }

    @Test
    fun rateRampWindowFollowsTheStyleTsRateAnchors() {
        // am_apple_resolve_style_rate_ramp: TIME_STRETCHING placement first, then ts_rate anchors.
        // The 27.2.1 reachable styles place TIME_STRETCHING over the whole region.
        val style8 = CupertinoAutoMixBridge.tsRampWindow(catalog.byId(8)!!, 10.0, 30.0, 2.0)
        assertEquals(0f, style8.first, 1e-6f)
        assertEquals(1f, style8.second, 1e-6f)
        // styles 15 / 16 finish the tempo ride early (ts_rate end 0.75 / 0.5)
        assertEquals(0.75f, CupertinoAutoMixBridge.tsRampWindow(catalog.byId(15)!!, 10.0, 30.0, 2.0).second, 1e-6f)
        assertEquals(0.5f, CupertinoAutoMixBridge.tsRampWindow(catalog.byId(16)!!, 10.0, 30.0, 2.0).second, 1e-6f)
        // style 10 places TIME_STRETCHING at 0.75..1: the window starts there, not at 0
        val style10 = CupertinoAutoMixBridge.tsRampWindow(catalog.byId(10)!!, 4.0, 12.0, 2.0)
        assertEquals(0.75f, style10.first, 1e-6f)
        assertEquals(1f, style10.second, 1e-6f)
    }

    @Test
    fun planCarriesTheNativeRateSchedulePerLane() {
        val decision = CupertinoAutoMixBridge.plan(track(120_000L), track(90_000L), catalog, core = PlannerCore.CORE27)!!
        val outgoing = decision.plan.outgoingRateLane
        val incoming = decision.plan.incomingRateLane
        assertNotNull(outgoing)
        assertNotNull(incoming)
        outgoing!!
        incoming!!
        // outgoing ramps 1x -> outgoingEndRate over the outgoing candidate region (song time)
        assertEquals(1.0, outgoing.startRate, 1e-6)
        assertEquals(decision.plan.outgoingEndRate.toDouble(), outgoing.endRate, 1e-6)
        val regionStart = decision.plan.outgoingStartMs / 1000.0
        val regionEnd = regionStart + decision.plan.durationMs / 1000.0
        assertEquals(regionStart, outgoing.steps.first().songStartSec, 1e-6)
        assertEquals(regionEnd, outgoing.steps.last().songEndSec, 1e-6)
        assertTrue(outgoing.steps.all { it.rate > 0f && it.songEndSec > it.songStartSec })
        // incoming starts at incomingStartRate and settles at 1x
        assertEquals(decision.plan.incomingStartRate.toDouble(), incoming.startRate, 1e-6)
        assertEquals(1.0, incoming.endRate, 1e-6)
        assertTrue(incoming.steps.isNotEmpty())
        // the controller sampler resolves a rate for a content position inside the table
        val sampled = autoMixTempoRate(outgoing, regionStart + 1.0, -1f)
        assertTrue(sampled > 0f)
    }

    @Test
    fun inputGainAndLfoPhaseSyncTracksComeFromTheStyleProgram() {
        fun program(styleId: Int) = PureDataRenderer().render(
            RenderRequest(
                style = catalog.byId(styleId)!!,
                outgoingRegion = TimeRegion(40.0, 60.0),
                incomingRegion = TimeRegion(0.0, 20.0),
                outgoingBpm = 120.0,
                incomingBpm = 120.0,
                transitionSeconds = 20.0,
            ),
        )
        // Style 16 (Pop - Delay out) carries INPUT_GAIN player_gain 1 -> 0: collected as the lane
        // input gain (Gain1, before AURemixFX).
        val pop = program(16)
        val popEffect = CupertinoAutoMixBridge.laneEffect(pop.outgoing)
        assertNotNull(popEffect.playerGain)
        // Style 17 (Dance - Repeater) has remixfx_lfo_phase_sync 1 -> 1: collected for the LFO reset.
        val dance = program(17)
        assertNotNull(CupertinoAutoMixBridge.laneEffect(dance.outgoing).lfoPhaseSync)
        // Style 19 has the gater noise pair (both 0 there): collected for the noise layer.
        val anyKey = program(19)
        val noiseEffect = CupertinoAutoMixBridge.laneEffect(anyKey.outgoing)
        assertNotNull(noiseEffect.gaterNoiseLevel)
        assertNotNull(noiseEffect.gaterNoiseCutoff)
        // No current style carries hp_reso (HIGH_PASS only has hp_cutoff_freq), so the lane filter
        // track stays null and the high-pass keeps Q = 1.
        assertNull(CupertinoAutoMixBridge.laneFilter(dance.outgoing).highPassResonance)
    }

    /** A whole-song 50 fps Apple loudnessCurve; [loudnessDb] receives song seconds and returns dB. */
    private fun trackWithLoudness(
        durationMs: Long,
        genres: Set<Int> = setOf(17),
        loudnessDb: (Double) -> Float,
    ): CupertinoTrack {
        val base = track(durationMs, genres)
        return base.copy(
            apple = base.apple!!.copy(loudnessCurve = loudnessCurve(durationMs, loudnessDb)),
        )
    }

    /** The sampled fallback gain pair at [seconds] (the native 0.02 s render grid). */
    private fun gainAt(gains: AutoMixStyleGains, seconds: Double): Pair<Double, Double> {
        val point = gains.points.minByOrNull { abs(it.timeSec - seconds) } ?: error("no gain points")
        assertTrue(abs(point.timeSec - seconds) < 0.011, "no gain point on the 0.02 s grid near " + seconds)
        return point.outgoingGain to point.incomingGain
    }

    /** A whole-song 50 fps loudness curve: sample i is at i * 0.02 s. */
    private fun loudnessCurve(durationMs: Long, level: (Double) -> Float): List<Double> {
        val frames = (durationMs / 1000.0 / 0.02).toInt()
        return List(frames) { index -> level(index * 0.02).toDouble() }
    }

    /** The on-device (decoded) 50 fps curve with the same sample times as [loudnessCurve]. */
    private fun localLoudness(durationMs: Long, level: (Double) -> Float): List<LoudnessSample> {
        val frames = (durationMs / 1000.0 / 0.02).toInt()
        return List(frames) { index ->
            val seconds = index * 0.02
            LoudnessSample(level(seconds).toDouble(), seconds)
        }
    }

    @Test
    fun noBeatMatchedWinnerFallsBackToTheConstantPowerCrossfade() {
        val outgoing = track(120_000L, genres = emptySet())
        val incoming = track(90_000L)
        // without genres the beat-matched families cannot match ...
        assertNull(CupertinoAutoMixBridge.plan(outgoing, incoming, catalog, core = PlannerCore.CORE27))
        // ... and the A1 fallback candidate stands in
        val decision = CupertinoAutoMixBridge.planWithFallback(outgoing, incoming, catalog, core = PlannerCore.CORE27)!!

        assertTrue(decision.fallback)
        assertEquals(CupertinoAutoMixSource.FallbackCrossfade, decision.source)
        assertEquals(1, decision.styleId)
        assertEquals("constant-power cross-fade", decision.styleName)
        assertNull(decision.family)
        assertEquals(0, decision.matchedBars)
        assertEquals(1.0, decision.relationship, 1e-12)
        // TahoeLowerPolicyScore: base 1.0 + 0.001 * (leadEnd - followEnd) = 1 + 0.001 * (120 - 2)
        assertEquals(1.118, decision.score, 1e-12)

        val plan = decision.plan
        // FallbackStyle.fallbackRegions: outgoing [D - 2, D], incoming [0, 2], 2 s transition
        assertEquals(118_000L, plan.outgoingStartMs)
        assertEquals(0L, plan.incomingStartMs)
        assertEquals(2_000L, plan.durationMs)
        assertEquals(1, plan.styleId)
        assertEquals("constant-power cross-fade", plan.styleName)
        // no tempo ride, filters or effects: the fallback is pure cross-fade gain ramps
        assertEquals(1.0f, plan.outgoingEndRate, 1e-6f)
        assertEquals(1.0f, plan.incomingStartRate, 1e-6f)
        assertNull(plan.outgoingRateLane)
        assertNull(plan.incomingRateLane)
        assertNull(plan.styleFilters)
        assertNull(plan.styleEffects)

        val gains = plan.styleGains!!
        assertTrue(gains.usesOutgoing)
        assertTrue(gains.usesIncoming)
        assertEquals(0.0, gains.points.first().timeSec, 1e-12)
        assertEquals(2.0, gains.points.last().timeSec, 1e-12)
        // TahoeNativeWindowBridge.gain uses complementary square roots over the outgoing window.
        assertEquals(1.0, gainAt(gains, 0.0).first, 1e-12)
        assertEquals(0.0, gainAt(gains, 0.0).second, 1e-12)
        assertEquals(0.0, gainAt(gains, 2.0).first, 1e-9)
        assertEquals(1.0, gainAt(gains, 2.0).second, 1e-12)
        assertEquals(sqrt(0.5), gainAt(gains, 1.0).first, 1e-9)
        assertEquals(sqrt(0.5), gainAt(gains, 1.0).second, 1e-9)
        assertEquals(sqrt(0.75), gainAt(gains, 0.5).first, 1e-9)
        assertEquals(0.5, gainAt(gains, 0.5).second, 1e-9)
        // the controller samples the envelope by transition progress
        val (outgoingMid, incomingMid) = autoMixStyleGainsAt(0.5f, 1f, 0f, gains)
        assertEquals(sqrt(0.5).toFloat(), outgoingMid, 1e-5f)
        assertEquals(sqrt(0.5).toFloat(), incomingMid, 1e-5f)
    }

    @Test
    fun beatMatchedWinnerStillWinsOverTheFallback() {
        val beatMatched = CupertinoAutoMixBridge.planWithFallback(track(120_000L), track(118_000L), catalog, core = PlannerCore.CORE27)!!

        assertFalse(beatMatched.fallback)
        assertEquals(CupertinoAutoMixSource.BeatMatched, beatMatched.source)
        assertEquals(17, beatMatched.styleId)
        assertEquals(32_000L, beatMatched.plan.durationMs)
        // the fallback-aware entry is exactly the beat-matched plan when there is a winner
        assertEquals(beatMatched, CupertinoAutoMixBridge.plan(track(120_000L), track(118_000L), catalog, core = PlannerCore.CORE27))
    }

    @Test
    fun noAppleAnalysisStillGetsTheFallbackCandidate() {
        // No Apple analysis on the outgoing side: no beat grid or sections, so the beat-matched
        // chain and Smart decline and only the duration-based style 1 fallback remains.
        val local = CupertinoTrack(apple = null, genreIds = setOf(17), durationMs = 120_000L)
        val incoming = track(90_000L)
        assertNull(CupertinoAutoMixBridge.plan(local, incoming, catalog, core = PlannerCore.CORE27))

        val decision = CupertinoAutoMixBridge.planWithFallback(local, incoming, catalog, core = PlannerCore.CORE27)!!

        assertEquals(CupertinoAutoMixSource.FallbackCrossfade, decision.source)
        assertEquals(118_000L, decision.plan.outgoingStartMs)
        assertEquals(0L, decision.plan.incomingStartMs)
        assertEquals(2_000L, decision.plan.durationMs)
    }

    @Test
    fun fallbackNeedsTwoSecondsOnBothTracks() {
        // FallbackStyle.fallbackRegions rejects either track below 2 s
        assertNull(
            CupertinoAutoMixBridge.planWithFallback(track(1_500L, genres = emptySet()), track(90_000L), catalog, core = PlannerCore.CORE27)
        )
        assertNull(
            CupertinoAutoMixBridge.planWithFallback(track(120_000L, genres = emptySet()), track(1_900L), catalog, core = PlannerCore.CORE27)
        )
        // exactly 2 s still qualifies, with the outgoing region starting at 0
        val edge = CupertinoAutoMixBridge.planWithFallback(
            track(2_000L, genres = emptySet()), track(90_000L), catalog, core = PlannerCore.CORE27
        )!!
        assertEquals(CupertinoAutoMixSource.FallbackCrossfade, edge.source)
        assertEquals(0L, edge.plan.outgoingStartMs)
        assertEquals(0L, edge.plan.incomingStartMs)
        assertEquals(2_000L, edge.plan.durationMs)
    }

    @Test
    fun deadAirFallbackBecomesTheGaplessPlan() {
        // outgoing: loud until 117 s, then a 3 s quiet tail (whole-song 50 fps loudnessCurve)
        val outgoing = trackWithLoudness(120_000L, genres = emptySet()) { seconds ->
            if (seconds < 117.0) -20f else -60f
        }
        // incoming: 1.5 s of quiet head, then loud (whole-song 50 fps loudnessCurve)
        val incoming = trackWithLoudness(90_000L) { seconds ->
            if (seconds < 1.5) -60f else -20f
        }

        val decision = CupertinoAutoMixBridge.planWithFallback(outgoing, incoming, catalog, core = PlannerCore.CORE27)!!

        assertTrue(decision.fallback)
        assertEquals(CupertinoAutoMixSource.FallbackDeadAir, decision.source)
        assertEquals(0, decision.styleId)
        assertEquals("Gapless", decision.styleName)
        // TahoeLowerPolicyScore: base 1.0 + 0.001 * (leadEnd - followEnd) = 1 + 0.001 * (120 - 4.52)
        assertEquals(1.11548, decision.score, 1e-12)
        assertNull(decision.family)
        assertEquals(1.0, decision.relationship, 1e-12)
        val plan = decision.plan
        // FallbackStyle.deadAirRegions: last sample > -30 dB at 116.98 s and first sample >= -50 dB
        // at 1.5 s; both remaining spans allow 3.02 s -> outgoing [116.98, 120], incoming [1.5, 4.52]
        assertEquals(116_980L, plan.outgoingStartMs)
        assertEquals(1_500L, plan.incomingStartMs)
        assertEquals(3_020L, plan.durationMs)
        assertEquals(0, plan.styleId)
        assertEquals("Gapless", plan.styleName)
        assertNull(plan.outgoingRateLane)
        assertNull(plan.incomingRateLane)
        assertNull(plan.styleFilters)
        assertNull(plan.styleEffects)

        val gains = plan.styleGains!!
        assertTrue(gains.usesOutgoing)
        assertTrue(gains.usesIncoming)
        assertEquals(3.02, gains.points.last().timeSec, 1e-12)
        // TahoeTransitionPlans.deadAir retains tag 0 over the outgoing fade at 2.72..3.02 s.
        assertEquals(1.0, gainAt(gains, 0.0).first, 1e-12)
        assertEquals(1.0, gainAt(gains, 0.0).second, 1e-12)
        assertEquals(1.0, gainAt(gains, 2.72).first, 1e-12)
        assertEquals(sqrt(0.6), gainAt(gains, 2.84).first, 1e-12)
        assertEquals(0.0, gainAt(gains, 3.02).first, 1e-12)
        assertTrue(gains.points.all { it.incomingGain == 1.0 })
        // controller sampling: the incoming stays at unity over the whole dead-air window while
        // the outgoing is still at 1 until the 0.3 s fade-out
        val (outgoingMid, incomingMid) = autoMixStyleGainsAt(0.5f, 0f, 0f, gains)
        assertEquals(1f, outgoingMid, 1e-5f)
        assertEquals(1f, incomingMid, 1e-5f)
        val (outgoingEnd, incomingEnd) = autoMixStyleGainsAt(1f, 0f, 0f, gains)
        assertEquals(0f, outgoingEnd, 1e-5f)
        assertEquals(1f, incomingEnd, 1e-5f)
    }

    @Test
    fun shortDeadAirStillSelectsGaplessLikeTheTarget() {
        // Both tracks are loud to the end / from the start: deadAirRegions finds the 20 ms sample
        // gap at the outgoing tail. Target DeadAir has no minimum region length and precedes
        // Fallback in OUTER_ORDER, so the gapless candidate is selected over the 2 s cross-fade.
        val outgoing = trackWithLoudness(120_000L, genres = emptySet()) { -20f }
        val incoming = trackWithLoudness(90_000L) { -20f }

        val decision = CupertinoAutoMixBridge.planWithFallback(outgoing, incoming, catalog, core = PlannerCore.CORE27)!!

        assertEquals(CupertinoAutoMixSource.FallbackDeadAir, decision.source)
        assertEquals(0, decision.styleId)
        assertEquals(119_980L, decision.plan.outgoingStartMs)
        assertEquals(0L, decision.plan.incomingStartMs)
        assertEquals(20L, decision.plan.durationMs)
        assertEquals(1.0f, decision.plan.outgoingEndRate, 1e-6f)
        // gapless fade-out clamped to the 20 ms region, incoming unity
        val gains = decision.plan.styleGains!!
        assertEquals(0.02, gains.points.last().timeSec, 1e-12)
        assertTrue(gains.points.all { it.incomingGain == 1.0 })
        assertEquals(1.0, gainAt(gains, 0.0).first, 1e-12)
        assertEquals(0.0, gainAt(gains, 0.02).first, 1e-12)
    }

    @Test
    fun deadAirNeedsBothLoudnessCurves() {
        // outgoing has a quiet tail, but the incoming analysis carries no loudness curve: dead air
        // is a pair property (native prerequisite leadLoudness && followLoudness), so the pair
        // keeps the 2 s cross-fade.
        val outgoing = trackWithLoudness(120_000L, genres = emptySet()) { seconds ->
            if (seconds < 117.0) -20f else -60f
        }
        val incoming = track(90_000L)

        val decision = CupertinoAutoMixBridge.planWithFallback(outgoing, incoming, catalog, core = PlannerCore.CORE27)!!

        assertEquals(CupertinoAutoMixSource.FallbackCrossfade, decision.source)
        assertEquals(118_000L, decision.plan.outgoingStartMs)
        assertEquals(0L, decision.plan.incomingStartMs)
        assertEquals(2_000L, decision.plan.durationMs)
    }

    @Test
    fun deadAirAtOrAboveTheFadeWindowRunsAtItsRealLength() {
        // outgoing quiet tail from 119.5 s -> last audible sample at 119.48 s: 0.52 s dead air.
        // That is above the 0.3 s gapless fade-out window, so the gapless plan keeps its real
        // 0.52 s duration (the controller's plan floor is 0.3 s; no 2 s stretch).
        val outgoing = trackWithLoudness(120_000L, genres = emptySet()) { seconds ->
            if (seconds < 119.5) -20f else -60f
        }
        val incoming = trackWithLoudness(90_000L) { -20f }

        val decision = CupertinoAutoMixBridge.planWithFallback(outgoing, incoming, catalog, core = PlannerCore.CORE27)!!

        assertEquals(CupertinoAutoMixSource.FallbackDeadAir, decision.source)
        assertEquals(0, decision.styleId)
        val plan = decision.plan
        assertEquals(119_480L, plan.outgoingStartMs)
        assertEquals(0L, plan.incomingStartMs)
        assertEquals(520L, plan.durationMs)

        val gains = plan.styleGains!!
        assertEquals(0.52, gains.points.last().timeSec, 1e-12)
        // Outgoing holds unity until 0.22 s, then uses tag 0. Incoming holds unity throughout.
        assertEquals(1.0, gainAt(gains, 0.0).first, 1e-12)
        assertEquals(1.0, gainAt(gains, 0.2).first, 1e-12)
        assertEquals(sqrt(0.14 / 0.30), gainAt(gains, 0.38).first, 1e-9)
        assertEquals(0.0, gainAt(gains, 0.52).first, 1e-12)
        assertTrue(gains.points.all { it.incomingGain == 1.0 })
        val (outgoingMid, incomingMid) = autoMixStyleGainsAt(0.5f, 1f, 0f, gains)
        assertEquals(sqrt(0.26 / 0.30).toFloat(), outgoingMid, 1e-3f)
        assertEquals(1f, incomingMid, 1e-5f)
    }

    @Test
    fun deadAirBelowTheFadeWindowIsStillDeadAir() {
        // Outgoing quiet tail from 119.86 s gives 0.16 s of dead air, with quarter points on the sample grid.
        // Target DeadAir has no 0.3 s threshold; the gapless fade window clamps to the region
        // (am_apple_resolve_rate_ramp clamps each relative point into the region).
        val outgoing = trackWithLoudness(120_000L, genres = emptySet()) { seconds ->
            if (seconds < 119.86) -20f else -60f
        }
        val incoming = trackWithLoudness(90_000L) { -20f }

        val decision = CupertinoAutoMixBridge.planWithFallback(outgoing, incoming, catalog, core = PlannerCore.CORE27)!!

        assertEquals(CupertinoAutoMixSource.FallbackDeadAir, decision.source)
        assertEquals(0, decision.styleId)
        assertEquals(119_840L, decision.plan.outgoingStartMs)
        assertEquals(0L, decision.plan.incomingStartMs)
        assertEquals(160L, decision.plan.durationMs)
        val gains = decision.plan.styleGains!!
        for (progress in listOf(0.0, 0.25, 0.5, 0.75, 1.0)) {
            val (outgoingGain, incomingGain) = gainAt(gains, 0.16 * progress)
            assertEquals(sqrt(1.0 - progress), outgoingGain, 1e-9)
            assertEquals(1.0, incomingGain, 1e-12)
        }
    }

    @Test
    fun fallbackRegionsUseTheObservedAssetDurationWhenKnown() {
        // Target fallbackCandidateDurations -> am_apple_fallback_duration: observed asset when
        // known, else catalog. Catalog 200 s / observed 180 s -> fallback outgoing [178,180].
        val outgoing = track(200_000L, genres = emptySet()).copy(observedAssetDurationMs = 180_000L)
        val incoming = track(90_000L).copy(observedAssetDurationMs = 90_000L)

        val decision = CupertinoAutoMixBridge.planWithFallback(
            outgoing, incoming, catalog, currentOutgoingPositionMs = 0L, core = PlannerCore.CORE27
        )!!

        assertEquals(CupertinoAutoMixSource.FallbackCrossfade, decision.source)
        assertEquals(178_000L, decision.plan.outgoingStartMs)
        assertEquals(180_000L, decision.outgoingEndMs)
        assertEquals(0L, decision.plan.incomingStartMs)
        assertEquals(2_000L, decision.plan.durationMs)
        // 1.0 + 0.001 * (leadEnd - followEnd) on the actual fallback regions.
        assertEquals(1.178, decision.score, 1e-12)
    }

    @Test
    fun fallbackPlacementCanRejectALatePlan() {
        // The 10.5 s safety margin places the actual cutoff at 107.5 s for a 118 s start.
        val outgoing = track(120_000L, genres = emptySet())
        val incoming = track(90_000L)

        assertNull(
            CupertinoAutoMixBridge.planWithFallback(
                outgoing, incoming, catalog, currentOutgoingPositionMs = 108_500L, core = PlannerCore.CORE27
            )
        )
        val edge = CupertinoAutoMixBridge.planWithFallback(
            outgoing, incoming, catalog, currentOutgoingPositionMs = 107_500L, core = PlannerCore.CORE27
        )!!
        assertEquals(CupertinoAutoMixSource.FallbackCrossfade, edge.source)
        // Smart declines (no loudness/sections); only the fallback tier is involved.
        val early = CupertinoAutoMixBridge.planWithFallback(
            outgoing, incoming, catalog, currentOutgoingPositionMs = 0L, core = PlannerCore.CORE27
        )!!
        assertEquals(CupertinoAutoMixSource.FallbackCrossfade, early.source)
    }

    @Test
    fun deadAirFallsBackToCrossfadeWhenTheDeadAirRegionIsBehindThePlayhead() {
        // Outgoing quiet tail from 117 s -> dead-air region [116.98,120]; fallback [118,120].
        // At 107 s the dead-air candidate is too early (116.98 < 107 + 10.5) but the
        // fallback candidate [118,120] is still eligible, so target policy selects Fallback.
        val outgoing = trackWithLoudness(120_000L, genres = emptySet()) { seconds ->
            if (seconds < 117.0) -20f else -60f
        }
        val incoming = trackWithLoudness(90_000L) { seconds ->
            if (seconds < 1.5) -60f else -20f
        }

        val fallback = CupertinoAutoMixBridge.planWithFallback(
            outgoing, incoming, catalog, currentOutgoingPositionMs = 107_000L, core = PlannerCore.CORE27
        )!!
        assertEquals(CupertinoAutoMixSource.FallbackCrossfade, fallback.source)
        assertEquals(1, fallback.styleId)
        assertEquals(118_000L, fallback.plan.outgoingStartMs)
        assertEquals(2_000L, fallback.plan.durationMs)

        // Before the dead-air start both candidates are eligible and DeadAir wins outer order.
        val deadAir = CupertinoAutoMixBridge.planWithFallback(
            outgoing, incoming, catalog, currentOutgoingPositionMs = 105_500L, core = PlannerCore.CORE27
        )!!
        assertEquals(CupertinoAutoMixSource.FallbackDeadAir, deadAir.source)
        assertEquals(0, deadAir.styleId)
        assertEquals(116_980L, deadAir.plan.outgoingStartMs)
    }

    @Test
    fun deadAirFallsBackToCrossfadeWhenIncomingEndExceedsObservedIncomingAsset() {
        // Dead-air incoming end is 4.52 s; the observed incoming asset is 4.0 s -> the DeadAir
        // candidate is INELIGIBLE, while Fallback incoming end 2.0 s fits -> Fallback is selected.
        val outgoing = trackWithLoudness(120_000L, genres = emptySet()) { seconds ->
            if (seconds < 117.0) -20f else -60f
        }.copy(observedAssetDurationMs = 120_000L)
        val incoming = trackWithLoudness(90_000L) { seconds ->
            if (seconds < 1.5) -60f else -20f
        }.copy(observedAssetDurationMs = 4_000L)

        val decision = CupertinoAutoMixBridge.planWithFallback(
            outgoing, incoming, catalog, currentOutgoingPositionMs = 0L, core = PlannerCore.CORE27
        )!!
        assertEquals(CupertinoAutoMixSource.FallbackCrossfade, decision.source)
        assertEquals(1, decision.styleId)
        assertEquals(2_000L, decision.plan.durationMs)
    }

    @Test
    fun deadAirSurvivesWhenTheObservedFallbackDurationIsBelowTwoSeconds() {
        // Target publishes DeadAir and Fallback as separate providers. An observed outgoing asset
        // below the 2 s fallback minimum rejects the Fallback candidate (fallbackSeconds -> observed),
        // but DeadAir uses the catalog millis for deadAirRegions and stays selectable.
        val outgoing = trackWithLoudness(120_000L, genres = emptySet()) { seconds ->
            if (seconds < 117.0) -20f else -60f
        }.copy(observedAssetDurationMs = 1_500L)
        val incoming = trackWithLoudness(90_000L) { seconds ->
            if (seconds < 1.5) -60f else -20f
        }.copy(observedAssetDurationMs = 90_000L)

        // Core 27 cannot clear its safety margin. The legacy emergency path still has DeadAir.
        assertNull(CupertinoAutoMixBridge.planWithFallback(
            outgoing, incoming, catalog, currentOutgoingPositionMs = 0L, core = PlannerCore.CORE27
        ))
        val decision = CupertinoAutoMixBridge.fallbackPlan(
            outgoing, incoming, catalog, core = PlannerCore.CORE26, currentOutgoingPositionMs = 0L,
        )!!
        assertEquals(CupertinoAutoMixSource.FallbackDeadAir, decision.source)
        assertEquals(0, decision.styleId)
        assertEquals(116_980L, decision.plan.outgoingStartMs)
        assertEquals(1_500L, decision.plan.incomingStartMs)
        assertEquals(3_020L, decision.plan.durationMs)
    }

    @Test
    fun hipHopScheduleDrivesWallClockAndRateLanes() {
        // 120/120 bpm on the HipHop last-section grid: the winning 4-bar style yields two equal
        // 8 s lane spans. alignedBeatSchedule27's outExitRate is 1, so the wall-clock transition
        // duration is the 8 s outgoing span and both rate lanes run at 1x.
        val decision = CupertinoAutoMixBridge.plan(
            outgoing = track(120_000L, genres = setOf(15)),
            incoming = track(120_000L, genres = setOf(15)),
            catalog = catalog,
            core = PlannerCore.CORE27,
        )!!
        assertTrue(decision.styleId == 15 || decision.styleId == 18, "winner style " + decision.styleId)
        assertEquals(8_000L, decision.plan.outgoingSpanMs)
        assertEquals(8_000L, decision.plan.durationMs)
        assertEquals(1.0f, decision.plan.outgoingEndRate, 1e-6f)
        assertEquals(1.0f, decision.plan.incomingStartRate, 1e-6f)
        val outgoingLane = decision.plan.outgoingRateLane!!
        val incomingLane = decision.plan.incomingRateLane!!
        val start = decision.plan.outgoingStartMs / 1000.0
        assertEquals(start, outgoingLane.steps.first().songStartSec, 1e-6)
        assertEquals(start + 8.0, outgoingLane.steps.last().songEndSec, 1e-6)
        assertTrue(outgoingLane.steps.all { kotlin.math.abs(it.rate - 1f) < 1e-6f })
        assertTrue(incomingLane.steps.all { kotlin.math.abs(it.rate - 1f) < 1e-6f })
    }

    @Test
    fun appleLoudnessCurveFeedsTheOutgoingGate() {
        // -50 dB across the outgoing song: below the -30 dB average floor, every candidate is
        // rejected and plan() declines. Without a curve the gate is skipped and the pair plans.
        val quiet = trackWithLoudness(120_000L) { -50f }
        val incoming = track(90_000L)
        assertNotNull(CupertinoAutoMixBridge.plan(track(120_000L), incoming, catalog, core = PlannerCore.CORE27))
        assertNull(CupertinoAutoMixBridge.plan(quiet, incoming, catalog, core = PlannerCore.CORE27))

        // The incoming side has no loudnessCurve, so Smart declines; the A1 fallback stands in.
        val decision = CupertinoAutoMixBridge.planWithFallback(quiet, incoming, catalog, core = PlannerCore.CORE27)!!
        assertTrue(decision.fallback)
        assertEquals(CupertinoAutoMixSource.FallbackCrossfade, decision.source)
    }

    @Test
    fun withoutAppleLoudnessSmartAndDeadAirDoNotRun() {
        // Apple grid, flexml sections and vocalActivity, but no loudnessCurve on either side:
        // Smart needs both loudness maps and DeadAir needs both as well, so the pair falls
        // through to the duration-based style 1 fallback.
        val outgoing = track(
            120_000L,
            genres = emptySet(),
            apple = appleFlexGrid(120_000L).copy(
                vocalActivity = listOf(AppleVocalRegion(0L, 5_000L, "high")),
            ),
        )
        val incoming = track(90_000L, genres = emptySet())
        val decision = CupertinoAutoMixBridge.planWithFallback(outgoing, incoming, catalog, core = PlannerCore.CORE27)!!

        assertEquals(CupertinoAutoMixSource.FallbackCrossfade, decision.source)
        assertEquals(1, decision.styleId)
        assertEquals(118_000L, decision.plan.outgoingStartMs)
        assertEquals(0L, decision.plan.incomingStartMs)
        assertEquals(2_000L, decision.plan.durationMs)
    }

    @Test
    fun appleLoudnessCurveDrivesDeadAir() {
        // Both sides carry only the Apple 50 fps loudnessCurve: it alone drives the dead-air
        // regions, with the same result as the window fixtures in deadAirFallbackBecomesTheGaplessPlan.
        val outgoing = track(120_000L, genres = emptySet()).let { base ->
            base.copy(
                apple = base.apple!!.copy(
                    loudnessCurve = loudnessCurve(120_000L) { seconds -> if (seconds < 117.0) -20f else -60f },
                ),
            )
        }
        val incoming = track(90_000L, genres = emptySet()).let { base ->
            base.copy(
                apple = base.apple!!.copy(
                    loudnessCurve = loudnessCurve(90_000L) { seconds -> if (seconds < 1.5) -60f else -20f },
                ),
            )
        }

        val decision = CupertinoAutoMixBridge.planWithFallback(outgoing, incoming, catalog, core = PlannerCore.CORE27)!!

        assertEquals(CupertinoAutoMixSource.FallbackDeadAir, decision.source)
        assertEquals(116_980L, decision.plan.outgoingStartMs)
        assertEquals(1_500L, decision.plan.incomingStartMs)
        assertEquals(3_020L, decision.plan.durationMs)
    }

    @Test
    fun noAppleAnalysisPairIsFallbackOnly() {
        // Neither side carries Apple analysis or genres: the beat-matched families cannot match,
        // Smart has no sections or loudness, and only the duration-based style 1 fallback remains.
        val outgoing = CupertinoTrack(apple = null, genreIds = emptySet(), durationMs = 120_000L)
        val incoming = CupertinoTrack(apple = null, genreIds = emptySet(), durationMs = 90_000L)

        assertNull(CupertinoAutoMixBridge.plan(outgoing, incoming, catalog, core = PlannerCore.CORE27))
        val decision = CupertinoAutoMixBridge.planWithFallback(outgoing, incoming, catalog, core = PlannerCore.CORE27)!!
        assertTrue(decision.fallback)
        assertEquals(CupertinoAutoMixSource.FallbackCrossfade, decision.source)
        assertEquals(118_000L, decision.plan.outgoingStartMs)
        assertEquals(0L, decision.plan.incomingStartMs)
        assertEquals(2_000L, decision.plan.durationMs)
    }

    @Test
    fun beatMatchedPlansMoveOutGainIntoTheDspSchedule() {
        // Target TahoeDsp27 applies RECEIVE_MIXER out_gain inside the audio-thread recipe (64-frame
        // sub-blocks); Smart/fallback plans keep their gain envelope on the controller volume.
        val beat = CupertinoAutoMixBridge.plan(
            track(120_000L, genres = setOf(17)),
            track(120_000L, genres = setOf(17)),
            catalog,
            PlannerCore.CORE27,
        )!!
        assertTrue(beat.plan.filtersInDsp)
        assertTrue(beat.plan.outGainInDsp)
        assertTrue(beat.plan.styleFilters?.outgoingRamps?.isNotEmpty() == true)
        assertTrue(beat.plan.styleFilters?.incomingRamps?.isNotEmpty() == true)

        // CORE26 BeatMatched uses the frozen 25G83 TahoeLaneDsp timeline: filters and out_gain
        // both run in the audio thread, with per-frame gain ramping (filters at sub-block start,
        // out_gain at the end key). CORE27 holds midpoint out_gain per 64-frame block.
        val core26 = CupertinoAutoMixBridge.plan(
            track(120_000L, genres = setOf(17)),
            track(120_000L, genres = setOf(17)),
            catalog,
            PlannerCore.CORE26,
        )!!
        assertTrue(core26.plan.filtersInDsp)
        assertTrue(core26.plan.outGainInDsp)
        assertTrue(core26.plan.gainRampPerFrame)
        assertFalse(beat.plan.gainRampPerFrame)
        assertTrue(core26.plan.styleFilters?.outgoingRamps?.isNotEmpty() == true)

        val fallback = CupertinoAutoMixBridge.planWithFallback(
            track(120_000L, genres = emptySet()),
            track(90_000L, genres = emptySet()),
            catalog, core = PlannerCore.CORE27
        )!!
        assertFalse(fallback.plan.filtersInDsp)
        assertFalse(fallback.plan.outGainInDsp)
        assertFalse(fallback.plan.gainRampPerFrame)
    }

    @Test
    fun localLoudnessSelectsDeadAirForALocalTrackWithoutAppleAnalysis() {
        // Local/downloaded tracks have no Apple grid or curve; the decoded whole-song curve is
        // the loudness map, so a quiet tail + quiet head still select DeadAir/Gapless.
        val outgoing = CupertinoTrack(
            apple = null,
            genreIds = emptySet(),
            durationMs = 120_000L,
            localLoudness = localLoudness(120_000L) { seconds -> if (seconds < 117.0) -20f else -60f },
        )
        val incoming = CupertinoTrack(
            apple = null,
            genreIds = emptySet(),
            durationMs = 90_000L,
            localLoudness = localLoudness(90_000L) { seconds -> if (seconds < 1.5) -60f else -20f },
        )

        val decision = CupertinoAutoMixBridge.planWithFallback(
            outgoing, incoming, catalog, currentOutgoingPositionMs = 0L, core = PlannerCore.CORE27
        )!!

        assertTrue(decision.fallback)
        assertEquals(CupertinoAutoMixSource.FallbackDeadAir, decision.source)
        assertEquals(0, decision.styleId)
        assertEquals("Gapless", decision.styleName)
        assertEquals(116_980L, decision.plan.outgoingStartMs)
        assertEquals(1_500L, decision.plan.incomingStartMs)
        assertEquals(3_020L, decision.plan.durationMs)
        assertEquals(
            "struct=none/none vocals=none/none grid=none/none genres=0/0 beats=0/0 bars=0/0 " +
                "loud=local:6000/local:4500",
            decision.inputSummary,
        )
    }

    @Test
    fun localLoudnessFeedsSmartWhenAppleHasAGridButNoCurve() {
        // The target's host loudness map is the same shape whichever side supplies it: when Apple
        // publishes beats/sections but no curve, the local curve still feeds Smart (44 here). The
        // 1 s slope window sees the fade at 115 s, so the region is [115, 120] (5 s) as in the
        // Apple-curve Smart test.
        val outgoing = track(120_000L, genres = emptySet()).copy(
            apple = appleFlexGrid(120_000L),
            localLoudness = localLoudness(120_000L) { seconds -> if (seconds < 116.0) -20f else -60f },
        )
        val incoming = track(90_000L, genres = emptySet()).copy(
            apple = appleFlexGrid(90_000L),
            localLoudness = localLoudness(90_000L) { if (it == 0.0) -28f else -10f },
        )

        val decision = CupertinoAutoMixBridge.planWithFallback(
            outgoing, incoming, catalog, currentOutgoingPositionMs = 0L, core = PlannerCore.CORE27
        )!!

        assertEquals(PlannerCore.CORE27, decision.core)
        assertEquals(CupertinoAutoMixSource.Smart, decision.source)
        assertEquals(44, decision.styleId)
        assertEquals(115_000L, decision.plan.outgoingStartMs)
        assertEquals(5_000L, decision.plan.durationMs)
    }

    @Test
    fun appleLoudnessCurveTakesPrecedenceOverTheLocalCurve() {
        // Apple says both sides are loud; the local curves have a 3 s quiet tail and 1.5 s quiet
        // head. The Apple curve wins: dead air is only the 20 ms tail sample gap, not the local
        // 3.02 s region.
        val outgoing = trackWithLoudness(120_000L, genres = emptySet()) { -20f }.copy(
            localLoudness = localLoudness(120_000L) { seconds -> if (seconds < 117.0) -20f else -60f },
        )
        val incoming = trackWithLoudness(90_000L, genres = emptySet()) { -20f }.copy(
            localLoudness = localLoudness(90_000L) { seconds -> if (seconds < 1.5) -60f else -20f },
        )

        val decision = CupertinoAutoMixBridge.planWithFallback(
            outgoing, incoming, catalog, currentOutgoingPositionMs = 0L, core = PlannerCore.CORE27
        )!!

        assertEquals(CupertinoAutoMixSource.FallbackDeadAir, decision.source)
        assertEquals(119_980L, decision.plan.outgoingStartMs)
        assertEquals(20L, decision.plan.durationMs)
        assertTrue(decision.inputSummary.contains("loud=apple:6000/apple:4500"))
    }

    @Test
    fun invalidAppleLoudnessCurveFallsBackToTheLocalCurve() {
        // A non-finite Apple curve is not a loudness map; the on-device curve then supplies DeadAir.
        val noGrid = AppleAudioAnalysis(bpm = 120.0, loudnessCurve = listOf(Double.NaN))
        val outgoing = CupertinoTrack(
            apple = noGrid,
            genreIds = emptySet(),
            durationMs = 120_000L,
            localLoudness = localLoudness(120_000L) { seconds -> if (seconds < 117.0) -20f else -60f },
        )
        val incoming = CupertinoTrack(
            apple = noGrid,
            genreIds = emptySet(),
            durationMs = 90_000L,
            localLoudness = localLoudness(90_000L) { seconds -> if (seconds < 1.5) -60f else -20f },
        )

        val decision = CupertinoAutoMixBridge.planWithFallback(
            outgoing, incoming, catalog, currentOutgoingPositionMs = 0L, core = PlannerCore.CORE27
        )!!

        assertEquals(CupertinoAutoMixSource.FallbackDeadAir, decision.source)
        assertEquals("Gapless", decision.styleName)
        assertTrue(decision.inputSummary.contains("loud=local:6000/local:4500"))
    }

    @Test
    fun fallbackPlanAllowsUnknownIncomingDurationOnlyWhenAsked() {
        val outgoing = track(120_000L, genres = emptySet())
        val incoming = CupertinoTrack(apple = null, genreIds = emptySet(), durationMs = 0L)

        // Normal target parity: no known incoming duration -> no fallback.
        assertNull(CupertinoAutoMixBridge.planWithFallback(outgoing, incoming, catalog, currentOutgoingPositionMs = 0L, core = PlannerCore.CORE27))
        assertNull(CupertinoAutoMixBridge.fallbackPlan(outgoing, incoming, catalog, core = PlannerCore.CORE26, currentOutgoingPositionMs = 0L))

        // Emergency path: style 1 only needs the incoming first 2 s, so a nominal 2 s is enough.
        val decision = CupertinoAutoMixBridge.fallbackPlan(
            outgoing = outgoing,
            incoming = incoming,
            catalog = catalog,
            core = PlannerCore.CORE26,
            currentOutgoingPositionMs = 0L,
            allowUnknownIncoming = true,
        )!!

        assertEquals(CupertinoAutoMixSource.FallbackCrossfade, decision.source)
        assertEquals(118_000L, decision.plan.outgoingStartMs)
        assertEquals(0L, decision.plan.incomingStartMs)
        assertEquals(2_000L, decision.plan.durationMs)
        assertEquals(2_000L, decision.incomingEndMs)
        assertEquals(1.118, decision.score, 1e-12)
    }

    @Test
    fun core26EmergencyFallbackHandlesAShortSongAndUnknownIncomingDuration() {
        val outgoing = CupertinoTrack(apple = null, genreIds = emptySet(), durationMs = 45_000L)
        val decision = CupertinoAutoMixBridge.fallbackPlan(
            outgoing = outgoing,
            incoming = outgoing.copy(durationMs = 0L),
            catalog = catalog,
            core = PlannerCore.CORE26,
            currentOutgoingPositionMs = 44_500L,
            allowUnknownIncoming = true,
            allowLateStart = true,
        )!!
        assertEquals(CupertinoAutoMixSource.FallbackCrossfade, decision.source)
        assertEquals(44_500L, decision.plan.outgoingStartMs)
        assertEquals(0L, decision.plan.incomingStartMs)
        assertEquals(500L, decision.plan.durationMs)
        assertEquals(45_000L, decision.outgoingEndMs)
        assertEquals(500L, decision.incomingEndMs)
    }

    @Test
    fun fallbackPlanTruncatesALateCrossfadeToTheCurrentPosition() {
        val outgoing = track(120_000L, genres = emptySet())
        val incoming = track(90_000L, genres = emptySet())

        // Target parity still rejects a late candidate.
        assertNull(CupertinoAutoMixBridge.planWithFallback(outgoing, incoming, catalog, currentOutgoingPositionMs = 119_000L, core = PlannerCore.CORE27))
        assertNull(CupertinoAutoMixBridge.fallbackPlan(outgoing, incoming, catalog, core = PlannerCore.CORE26, currentOutgoingPositionMs = 119_000L))

        val decision = CupertinoAutoMixBridge.fallbackPlan(
            outgoing = outgoing,
            incoming = incoming,
            catalog = catalog,
            core = PlannerCore.CORE26,
            currentOutgoingPositionMs = 119_000L,
            allowLateStart = true,
        )!!

        assertEquals(CupertinoAutoMixSource.FallbackCrossfade, decision.source)
        assertEquals(119_000L, decision.plan.outgoingStartMs)
        assertEquals(0L, decision.plan.incomingStartMs)
        assertEquals(1_000L, decision.plan.durationMs)
        assertEquals(1_000L, decision.incomingEndMs)
        assertEquals(1.119, decision.score, 1e-12)
        val gains = decision.plan.styleGains!!
        assertEquals(1.0, gainAt(gains, 0.0).first, 1e-12)
        assertEquals(sqrt(0.5), gainAt(gains, 0.5).first, 1e-12)
        assertEquals(sqrt(0.5), gainAt(gains, 0.5).second, 1e-12)
        assertEquals(0.0, gainAt(gains, 1.0).first, 1e-12)

        // Nothing is left once the song has ended.
        assertNull(
            CupertinoAutoMixBridge.fallbackPlan(
                outgoing, incoming, catalog, core = PlannerCore.CORE26, currentOutgoingPositionMs = 120_000L, allowLateStart = true,
            )
        )
    }

    @Test
    fun fallbackPlanTruncatesALateDeadAirRegionToTheCurrentPosition() {
        val outgoing = trackWithLoudness(120_000L, genres = emptySet()) { seconds ->
            if (seconds < 117.0) -20f else -60f
        }
        val incoming = trackWithLoudness(90_000L, genres = emptySet()) { seconds ->
            if (seconds < 1.5) -60f else -20f
        }

        // At 119 s both strict candidates are behind the playhead: DeadAir [116.98,120] and
        // Fallback [118,120]. The emergency path truncates DeadAir (outer order) to [119,120]
        // and the incoming lane to [1.5, 2.5].
        val decision = CupertinoAutoMixBridge.fallbackPlan(
            outgoing = outgoing,
            incoming = incoming,
            catalog = catalog,
            core = PlannerCore.CORE26,
            currentOutgoingPositionMs = 119_000L,
            allowLateStart = true,
        )!!

        assertEquals(CupertinoAutoMixSource.FallbackDeadAir, decision.source)
        assertEquals(0, decision.styleId)
        assertEquals(119_000L, decision.plan.outgoingStartMs)
        assertEquals(1_500L, decision.plan.incomingStartMs)
        assertEquals(1_000L, decision.plan.durationMs)
        assertEquals(120_000L, decision.outgoingEndMs)
        assertEquals(2_500L, decision.incomingEndMs)
        assertEquals(2.1175, decision.score, 1e-12)
        // The truncated region keeps the tag-0 fade over its last 0.3 s and unity on incoming.
        val gains = decision.plan.styleGains!!
        assertEquals(1.0, gainAt(gains, 0.7).first, 1e-12)
        assertEquals(sqrt(0.6), gainAt(gains, 0.82).first, 1e-12)
        assertEquals(0.0, gainAt(gains, 1.0).first, 1e-12)
        assertTrue(gains.points.all { it.incomingGain == 1.0 })
    }

    @Test
    fun inputSummaryReportsAppleStructureVocalGridAndLoudnessSources() {
        // Real flexml sections every 8 bars -> struct=flex; Apple beats/bars -> grid=apple.
        val flex = track(120_000L)
        assertEquals(
            "struct=flex/flex vocals=none/none grid=apple/apple genres=1/1 beats=240/240 bars=60/60 loud=none/none",
            CupertinoAutoMixBridge.inputSummary(flex, flex),
        )
        // Apple beats/bars without flexml -> struct=bars (the bar-domain fallback).
        val bars = track(120_000L, apple = appleGrid(120_000L))
        assertEquals(
            "struct=bars/bars vocals=none/none grid=apple/apple genres=1/1 beats=240/240 bars=60/60 loud=none/none",
            CupertinoAutoMixBridge.inputSummary(bars, bars),
        )
        // Apple vocalActivity -> vocals=apple on that side only.
        val withVocals = track(
            120_000L,
            apple = appleFlexGrid(120_000L).copy(
                vocalActivity = listOf(AppleVocalRegion(5_000L, 9_000L, "high")),
            ),
        )
        assertEquals(
            "struct=flex/flex vocals=apple/none grid=apple/apple genres=1/1 beats=240/240 bars=60/60 loud=none/none",
            CupertinoAutoMixBridge.inputSummary(withVocals, flex),
        )
        // No Apple analysis at all -> every source is none/zero.
        val local = CupertinoTrack(apple = null, genreIds = emptySet(), durationMs = 120_000L)
        assertEquals(
            "struct=none/none vocals=none/none grid=none/none genres=0/0 beats=0/0 bars=0/0 loud=none/none",
            CupertinoAutoMixBridge.inputSummary(local, local),
        )
        // A whole-song 50 fps Apple loudnessCurve is reported by source and sample count.
        val loud = trackWithLoudness(120_000L) { -20f }
        assertEquals(
            "struct=flex/flex vocals=none/none grid=apple/apple genres=1/1 beats=240/180 bars=60/45 loud=apple:6000/none",
            CupertinoAutoMixBridge.inputSummary(loud, track(90_000L)),
        )
        // An on-device curve is reported as local:<samples> when Apple has no curve.
        val localLoud = local.copy(localLoudness = localLoudness(120_000L) { -20f })
        assertEquals(
            "struct=none/none vocals=none/none grid=none/none genres=0/0 beats=0/0 bars=0/0 loud=local:6000/none",
            CupertinoAutoMixBridge.inputSummary(localLoud, local),
        )
    }

    @Test
    fun beatsPerBarComesFromTheAnalysisInsteadOfFour() {
        val beatMs = 500L
        val beats = (0 until 240).map { it * beatMs }
        val bars = (0 until 80).map { it * 3 * beatMs }
        val threeFour = AppleAudioAnalysis(
            bpm = 120.0,
            bpmBeginning = 120.0,
            bpmEnding = 120.0,
            beatsMs = beats.toLongArray(),
            barsMs = bars.toLongArray(),
            key = "D minor",
        )
        assertEquals(3, CupertinoAutoMixBridge.transitionInfo(track(120_000L, apple = threeFour)).beatsPerBar)
        assertEquals(4, CupertinoAutoMixBridge.transitionInfo(track(120_000L)).beatsPerBar)
    }

    @Test
    fun decisionCarriesTheEffectiveWindowEnds() {
        val decision = CupertinoAutoMixBridge.plan(track(120_000L), track(95_000L), catalog, core = PlannerCore.CORE27)!!
        assertEquals(decision.plan.outgoingStartMs + decision.plan.durationMs, decision.outgoingEndMs)
        assertTrue(decision.incomingEndMs > decision.plan.incomingStartMs)
    }
}
