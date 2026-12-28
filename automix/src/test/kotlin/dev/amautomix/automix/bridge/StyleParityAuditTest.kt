package dev.amautomix.automix.bridge
import dev.amautomix.automix.dsp.*

import dev.amautomix.automix.catalog.Automation
import dev.amautomix.automix.catalog.Curve
import dev.amautomix.automix.catalog.Placement
import dev.amautomix.automix.catalog.RelativeTime
import dev.amautomix.automix.catalog.StyleCatalog
import dev.amautomix.automix.model.Beat
import dev.amautomix.automix.model.Downbeat
import dev.amautomix.automix.model.LoudnessSample
import dev.amautomix.automix.model.Phrase
import dev.amautomix.automix.model.Section
import dev.amautomix.automix.model.StableRange
import dev.amautomix.automix.model.TempoSegment
import dev.amautomix.automix.model.TransitionInfo
import dev.amautomix.automix.planner.AutoMixPlanner
import dev.amautomix.automix.planner.FallbackStyle
import dev.amautomix.automix.planner.PlannedTransition
import dev.amautomix.automix.planner.PlannerCore
import dev.amautomix.automix.planner.PlannerInput
import dev.amautomix.automix.planner.RecipeBars
import dev.amautomix.automix.planner.Scorer
import dev.amautomix.automix.planner.SmartCrossFadePlanner
import dev.amautomix.automix.planner.SmartCrossFadeRegions
import dev.amautomix.automix.planner.StrategyFamily
import dev.amautomix.automix.planner.TempoCompatibility
import dev.amautomix.automix.planner.TempoGateMode
import dev.amautomix.automix.planner.TimeSpan
import dev.amautomix.automix.planner.TonalityGate
import dev.amautomix.automix.render.PureDataRenderer
import dev.amautomix.automix.render.RenderRequest
import dev.amautomix.automix.render.TimeRegion
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sqrt
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Independent, target-derived parity audit for the reachable 27.2.1 / 26B131 transition styles.
 *
 * Oracle: /tmp/and-mix-eval/stage2/android/src/TahoePlanner27.java (26B131 commit 609425f),
 * TahoeSmartCrossFade.java, TahoeStyleCatalog27.java, TahoeDsp27.java and the beta34 APK
 * decompilation (/tmp/andmix-decomp) where noted (schedule admission equality, Smart 33/44
 * reverb parameters). Expected tables and windows below are hard-coded from those sources, not
 * derived from production tables, so a production typo fails here.
 *
 * Covers: reachable style ids, genre/tonality/matched-bar gates, CORE27 score table, bar shifts
 * and style 12 span, Smart 3/4/33/44 selection/scoring/regions and the F10 open item, fallback
 * 0/1 regions and curves, and style 15-20 effect mapping + DSP behaviour (AUX_DELAY,
 * repeater carry-over/2 ms splice, LFO always-advance, style 20 reverb, Smart reverb engine).
 */
private data class SmartFixture(
    val expectedStyle: Int,
    val outgoingStartMs: Long,
    val incomingStartMs: Long,
    val durationMs: Long,
    val score: Double,
)

class StyleParityAuditTest {
    private val catalog: StyleCatalog by lazy {
        val stream = javaClass.classLoader!!.getResourceAsStream("automix/TransitionStyles.json")
            ?: error("test resource automix/TransitionStyles.json is missing")
        stream.bufferedReader(Charsets.UTF_8).use { StyleCatalog.parse(it.readText()) }
    }

    private fun style(id: Int) = catalog.byId(id) ?: error("catalog is missing style " + id)

    // ---------------------------------------------------------------------------------------------
    // 1. Reachable style ids vs the catalog
    // ---------------------------------------------------------------------------------------------

    @Test
    fun reachableStyleIdsMatchTargetTablesAndCatalogOnlyStylesAreUnreachable() {
        // TahoePlanner27.StrategyFamily style arrays, in declaration order.
        assertEquals(
            mapOf(
                StrategyFamily.BEAT_MATCHED_DANCE to listOf(17, 19),
                StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE to listOf(8, 9, 12),
                StrategyFamily.BEAT_MATCHED_HIPHOP to listOf(15, 18),
                StrategyFamily.BEAT_MATCHED_POP to listOf(16, 20),
            ),
            StrategyFamily.values().associateWith { it.styleIds },
        )
        assertEquals(
            setOf(17, 19, 8, 9, 12, 15, 18, 16, 20),
            StrategyFamily.values().flatMap { it.styleIds }.toSet(),
        )

        // Only CORE26's frozen Filtered family is allowed on the 25G83 surface; CORE27 runs all four.
        assertEquals(listOf(StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE), PlannerCore.CORE26.families)
        assertEquals(StrategyFamily.values().toList(), PlannerCore.CORE27.families)

        // Target Smart selection can only emit 3/33/4/44; fallback/dead-air only 0/1.
        assertEquals(
            listOf(3, 33, 4, 44),
            SmartCrossFadePlanner.scoreCandidates(
                SmartCrossFadeRegions(10.0, 20.0, 30.0, 35.0), 0, 5.0, lateToEarly = true,
            ).map { it.style },
        )
        val smartOutputs = listOf(0, 0x80, 0xFE, 0x42, 0x41, 0x82).flatMap { tag ->
            listOf(4.999, 5.0, 9.0).map { tail -> SmartCrossFadePlanner.preferredStyleFromTrend(tag, tail) }
        }.toSet()
        assertEquals(setOf(3, 4, 33, 44), smartOutputs)

        // Target recipe bars (TahoePlanner27.recipeBars / JSON duration) for the reachable BM styles.
        assertEquals(8, RecipeBars.forStyle(8, catalog, PlannerCore.CORE27))
        assertEquals(8, RecipeBars.forStyle(9, catalog, PlannerCore.CORE27))
        assertEquals(16, RecipeBars.forStyle(12, catalog, PlannerCore.CORE27))
        assertEquals(4, RecipeBars.forStyle(15, catalog, PlannerCore.CORE27))
        assertEquals(4, RecipeBars.forStyle(16, catalog, PlannerCore.CORE27))
        assertEquals(16, RecipeBars.forStyle(17, catalog, PlannerCore.CORE27))
        assertEquals(4, RecipeBars.forStyle(18, catalog, PlannerCore.CORE27))
        assertEquals(8, RecipeBars.forStyle(19, catalog, PlannerCore.CORE27))
        assertEquals(4, RecipeBars.forStyle(20, catalog, PlannerCore.CORE27))

        // The 24-style target catalog; 21 is absent. Catalog-only ids must be present in the catalog
        // (so they are only unreachable because no target selection path names them).
        assertEquals(
            setOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 22, 33, 44),
            catalog.styleIds(),
        )
        val catalogOnly = setOf(2, 5, 6, 7, 10, 11, 13, 14, 22)
        val reachable = setOf(17, 19, 8, 9, 12, 15, 18, 16, 20) + setOf(3, 4, 33, 44) + setOf(0, 1)
        assertEquals(
            setOf(0, 1, 3, 4, 8, 9, 12, 15, 16, 17, 18, 19, 20, 33, 44),
            reachable,
        )
        assertTrue(catalogOnly.all { it in catalog.styleIds() }, "catalog-only styles must exist in the catalog")
        assertTrue(catalogOnly.none { it in reachable }, "catalog-only styles must not be reachable")

        // App selection paths on a spread of genre pairs never name a catalog-only style.
        val planner = AutoMixPlanner(catalog = catalog, core = PlannerCore.CORE27)
        val produced = listOf(17, 15, 14, 8, 3, 5, 22, 999).flatMap { genre ->
            planner.evaluate(plannerInput(outgoingGenre = genre, tonalityTag = 1)).map { it.styleId }
        }
        assertTrue(produced.all { it in reachable }, "app planner emitted " + produced)
        assertTrue(produced.none { it in catalogOnly }, "app planner emitted a catalog-only style: " + produced)
    }

    // ---------------------------------------------------------------------------------------------
    // 2. Genre tables and family gates (TahoePlanner27.matchesAllowedDenied / planBeatMatched)
    // ---------------------------------------------------------------------------------------------

    private val targetFilteredAllowed: Set<Int> = setOf(
        4, 6, 7, 100007, 8, 14, 15, 17, 18, 19, 24, 27, 29, 41, 42, 44, 45, 50, 52, 53,
        1032, 1054, 1096, 1097, 1100, 1116, 1117, 1119, 100000, 1174, 1176, 1177, 1178,
        1185, 1229, 1286, 100018, 100019, 100020, 100033, 100035, 100036, 100039, 100040,
        100041, 100042, 100049, 100050, 100051, 100053, 100054, 100055,
    )

    private val targetFilteredDenied: Set<Int> = setOf(
        3, 5, 11, 1160, 1169, 22, 23, 28, 30, 1003, 1005, 1016, 1290, 1067, 1079, 1081,
        1082, 1083, 1084, 1088, 1090, 1092, 1106, 1107, 1108, 1109, 1110, 1112, 1113,
        1114, 1120, 1125, 1126, 1127, 1128, 1129, 1130, 1131, 1140, 1158, 1163, 1165,
        1166, 1168, 1172, 1180, 1181, 1189, 1191, 1192, 1196, 1197, 1198, 1199, 1200,
        1201, 1202, 1203, 1204, 1205, 1206, 1232, 1243, 1257, 1262, 1271, 1275, 1282,
        1283, 1288, 1291, 1293, 1295, 1296, 1297, 1298, 1299, 1300, 100021, 100022,
        100023, 100029, 100032, 100082, 100083, 100084, 100103, 50000061, 50000063,
    )

    @Test
    fun genreTablesAndFamilyGatesMatchTahoePlanner27() {
        assertEquals(setOf(17), StrategyFamily.DANCE_ALLOWED)
        assertEquals(setOf(15, 18), StrategyFamily.HIPHOP_ALLOWED)
        assertEquals(setOf(14), StrategyFamily.POP_ALLOWED)
        assertEquals(52, targetFilteredAllowed.size)
        assertEquals(89, targetFilteredDenied.size)
        assertEquals(targetFilteredAllowed, StrategyFamily.FILTERED_ALLOWED)
        assertEquals(targetFilteredDenied, StrategyFamily.FILTERED_DENIED)

        // Dance: genre 17 on both sides only.
        assertTrue(StrategyFamily.matches(StrategyFamily.BEAT_MATCHED_DANCE, setOf(17), setOf(17)))
        assertFalse(StrategyFamily.matches(StrategyFamily.BEAT_MATCHED_DANCE, setOf(17), setOf(14)))
        assertFalse(StrategyFamily.matches(StrategyFamily.BEAT_MATCHED_DANCE, setOf(18), setOf(17)))
        assertFalse(StrategyFamily.matches(StrategyFamily.BEAT_MATCHED_DANCE, emptySet(), setOf(17)))

        // Filtered: allowed/denied union gate; a pure Pop pair is handed to BeatMatchedPop only,
        // while a mixed Pop/non-Pop pair is allowed.
        assertTrue(StrategyFamily.matches(StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE, setOf(8), setOf(8)))
        assertTrue(StrategyFamily.matches(StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE, setOf(17), setOf(14)))
        assertTrue(StrategyFamily.matches(StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE, setOf(14), setOf(17)))
        assertTrue(StrategyFamily.matches(StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE, setOf(15), setOf(18)))
        assertFalse(StrategyFamily.matches(StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE, setOf(14), setOf(14)))
        assertFalse(StrategyFamily.matches(StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE, setOf(8), setOf(3)))
        assertFalse(StrategyFamily.matches(StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE, setOf(22), setOf(4)))
        assertFalse(StrategyFamily.matches(StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE, setOf(8), setOf(5)))

        // HipHop / Pop: exact allowed sets on both sides.
        assertTrue(StrategyFamily.matches(StrategyFamily.BEAT_MATCHED_HIPHOP, setOf(15), setOf(18)))
        assertTrue(StrategyFamily.matches(StrategyFamily.BEAT_MATCHED_HIPHOP, setOf(18), setOf(15)))
        assertFalse(StrategyFamily.matches(StrategyFamily.BEAT_MATCHED_HIPHOP, setOf(15), setOf(14)))
        assertFalse(StrategyFamily.matches(StrategyFamily.BEAT_MATCHED_HIPHOP, setOf(14), setOf(15)))
        assertTrue(StrategyFamily.matches(StrategyFamily.BEAT_MATCHED_POP, setOf(14), setOf(14)))
        assertFalse(StrategyFamily.matches(StrategyFamily.BEAT_MATCHED_POP, setOf(14), setOf(15)))
        assertFalse(StrategyFamily.matches(StrategyFamily.BEAT_MATCHED_POP, setOf(15), setOf(14)))

        // Integration: the 120 s / 120 BPM pair exercises each family exactly as the table predicts.
        val planner = AutoMixPlanner(catalog = catalog, core = PlannerCore.CORE27)
        fun genreStyles(genre: Int): Set<Int> =
            planner.evaluate(plannerInput(outgoingGenre = genre, tonalityTag = 3)).map { it.styleId }.toSet()

        assertEquals(setOf(17, 19, 8, 9), genreStyles(17)) // 17 feeds Dance + Filtered; 12 fails the tight gate
        assertEquals(setOf(8, 9, 15, 18), genreStyles(15)) // HipHop genres also pass the Filtered table
        assertEquals(setOf(8, 9), genreStyles(8))
        assertEquals(setOf(16, 20), genreStyles(14)) // pure Pop: Filtered excluded
        assertTrue(genreStyles(999).isEmpty(), "denied/unknown genre must not plan")
        assertTrue(genreStyles(22).isEmpty(), "denied genre 22 must not plan")
    }

    // ---------------------------------------------------------------------------------------------
    // 3. CORE27 score table, tonality gates, planner integration
    // ---------------------------------------------------------------------------------------------

    @Test
    fun core27ScoreTableTonalityGatesAndEndpointsMatchTahoePlanner27() {
        val scorer = Scorer(core = PlannerCore.CORE27)

        // Base table: 8/12 = 20, 9 = 50, 15/16/18/20 = 100; 17 = 75 * loudness; 19 = 17 * vocals.
        assertEquals(16.01, scorer.score(8, false, 0.8, 10.0, 1), 1e-9) // 20 * 0.8 + 0.01
        assertEquals(40.01, scorer.score(9, false, 0.8, 10.0, 1), 1e-9) // 50 * 0.8 + 0.01
        assertEquals(16.01, scorer.score(12, false, 0.8, 10.0, 1), 1e-9)
        for (id in listOf(15, 16, 18, 20)) {
            assertEquals(if (id == 16 || id == 20) 40.01 else 80.01, scorer.score(id, false, 0.8, 10.0, 1), 1e-9, "style " + id)
        }
        // Leading vocals multiply 15/16/18/20 and 9 by 0.75.
        assertEquals(30.01, scorer.score(9, true, 0.8, 10.0, 1), 1e-9) // 50 * 0.75 * 0.8 + 0.01
        assertEquals(60.01, scorer.score(15, true, 0.8, 10.0, 1), 1e-9) // 100 * 0.75 * 0.8 + 0.01
        assertEquals(12.01, scorer.score(12, true, 0.8, 10.0, 1), 1e-9) // 20 * 0.75 * 0.8 + 0.01
        assertEquals(20.01, scorer.score(8, false, Double.NaN, 10.0, 1), 1e-9) // unavailable ratio = 1
        assertEquals(50.01, scorer.score(9, false, null, 10.0, 1), 1e-9)

        // Endpoint term: added only when the product is positive; can be negative.
        assertEquals(0.0, scorer.score(8, false, 0.0, 10.0, 1), 1e-9)
        assertEquals(0.0, scorer.score(17, false, 0.0, 10.0, 2), 1e-9)
        assertEquals(19.99, scorer.score(8, false, 1.0, -10.0, 1), 1e-9)

        // Style 17: 75 * trailingLoudnessRatio + endpoint; leading vocals are not a factor.
        assertEquals(60.01, scorer.score(17, false, 0.8, 10.0, 2), 1e-9)
        assertEquals(60.01, scorer.score(17, true, 0.8, 10.0, 2), 1e-9)
        assertEquals(75.0, scorer.score(17, false, Double.NaN, 0.0, 2), 1e-9)

        // Style 19: 17 * (leadingVocals ? 0.75 : 1.0) + endpoint; loudness is not a factor.
        assertEquals(12.76, scorer.score(19, true, 0.0, 10.0, 1), 1e-9) // 17 * 0.75 + 0.01
        assertEquals(17.01, scorer.score(19, false, 0.8, 10.0, 1), 1e-9) // loudness ignored
        assertEquals(17.01, scorer.score(19, false, 0.8, 10.0, 0), 1e-9) // no tonality gate

        // Tonality gates: 9 and 17 require a positive raw tag; 8/12/15/16/18/19/20 do not.
        assertEquals(0.0, scorer.score(9, false, 1.0, 0.0, 0), 1e-9)
        assertEquals(0.0, scorer.score(9, false, 1.0, 0.0, -1), 1e-9)
        assertEquals(0.0, scorer.score(17, false, 1.0, 0.0, 0), 1e-9)
        assertEquals(20.0, scorer.score(8, false, 1.0, 0.0, 0), 1e-9)
        assertEquals(20.0, scorer.score(12, false, 1.0, 0.0, 0), 1e-9)
        for (id in listOf(15, 16, 18, 20)) {
            assertEquals(if (id == 16 || id == 20) 50.0 else 100.0, scorer.score(id, false, 1.0, 0.0, 0), 1e-9, "style " + id + " tonality")
        }

        // 26B131 uses the raw tag, not an injectable gate (beta34 decomp TahoePlanner27.scoreStyle27).
        val permissive = Scorer(TonalityGate { true }, core = PlannerCore.CORE27)
        assertEquals(0.0, permissive.score(9, false, 1.0, 0.0, 0), 1e-9)
        assertEquals(0.0, permissive.score(17, false, 1.0, 0.0, 0), 1e-9)
        assertEquals(50.0, permissive.score(9, false, 1.0, 0.0, 1), 1e-9)

        // Planner integration on the 120 s / 120 BPM fixture: exact target windows and scores.
        val dance = AutoMixPlanner(catalog = catalog).evaluate(plannerInput(outgoingGenre = 17, tonalityTag = 3))
            .associateBy { it.styleId }
        assertEquals(setOf(8, 9, 17, 19), dance.keys)
        assertWindow("style 17", dance.getValue(17), 44, 60, 0, 16)
        assertEquals(75.088, dance.getValue(17).score, 1e-9) // 75 * 1 + 0.001 * (120 - 32)
        assertWindow("style 19", dance.getValue(19), 52, 60, 0, 8)
        assertEquals(17.104, dance.getValue(19).score, 1e-9)
        assertWindow("style 8", dance.getValue(8), 52, 60, 0, 8)
        assertEquals(20.104, dance.getValue(8).score, 1e-9)
        assertWindow("style 9", dance.getValue(9), 52, 60, 0, 8)
        assertEquals(50.104, dance.getValue(9).score, 1e-9)

        // tonalityTag 0 removes both gated styles (9 and 17) and keeps the rest.
        val noTonality = AutoMixPlanner(catalog = catalog)
            .evaluate(plannerInput(outgoingGenre = 17, tonalityTag = 0))
            .associateBy { it.styleId }
        assertEquals(setOf(8, 19), noTonality.keys)
        assertEquals(17.104, noTonality.getValue(19).score, 1e-9)

        // CORE26 uses the frozen 25G83 table (8/12 = 10, 9 = 15) and only runs Filtered; no 15-20.
        val core26 = AutoMixPlanner(catalog = catalog, core = PlannerCore.CORE26)
            .evaluate(plannerInput(outgoingGenre = 17, tonalityTag = 1))
            .associateBy { it.styleId }
        assertEquals(setOf(8, 9), core26.keys)
        assertEquals(10.104, core26.getValue(8).score, 1e-9)
        assertEquals(15.104, core26.getValue(9).score, 1e-9)
        assertTrue(core26.values.all { it.family == StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE })
    }

    // ---------------------------------------------------------------------------------------------
    // 4. Style bar shifts, style 12 span, and matched-bar gates
    // ---------------------------------------------------------------------------------------------

    private val expandedOnlyTempo = TempoCompatibility { _, _, multiplier, mode ->
        mode == TempoGateMode.EXPANDED && multiplier == 1.0
    }

    @Test
    fun styleShiftsStyleTwelveSpanAndMatchedBarGatesMatchTarget() {
        // TahoePlanner27 bar shifts: 15 out+1/in+1, 16 out 0/in+1, 20 out+2/in 0, 18 out 0/in 0.
        // The best raw last-section candidate is [56,60] outgoing / [4,8] incoming (see recipe above).
        val hiphop = AutoMixPlanner(catalog = catalog)
            .evaluate(plannerInput(outgoingGenre = 15)).associateBy { it.styleId }
        assertEquals(setOf(8, 9, 15, 18), hiphop.keys)
        assertWindow("style 18 (no shift)", hiphop.getValue(18), 56, 60, 4, 8)
        assertEquals(100.104, hiphop.getValue(18).score, 1e-9) // 100 + .001*(120-16)
        // 15 shifts both ends +1 bar; the raw best [56,60] would shift past bar 60, so the next
        // best outgoing candidate [52,56] -> [53,57] wins.
        assertWindow("style 15 (out+1/in+1)", hiphop.getValue(15), 53, 57, 5, 9)
        assertEquals(100.096, hiphop.getValue(15).score, 1e-9) // 100 + .001*(114-18)

        val pop = AutoMixPlanner(catalog = catalog)
            .evaluate(plannerInput(outgoingGenre = 14)).associateBy { it.styleId }
        assertEquals(setOf(16, 20), pop.keys)
        assertWindow("style 16 (in+2)", pop.getValue(16), 56, 60, 6, 10)
        assertEquals(50.100, pop.getValue(16).score, 1e-9) // 50 + .001*(120-20)
        assertWindow("style 20 (out+2/in+1)", pop.getValue(20), 54, 58, 5, 9)
        assertEquals(50.098, pop.getValue(20).score, 1e-9) // 50 + .001*(116-18)

        // Style 12: tight-incompatible, expanded-compatible; 26B131 shifts the raw incoming by
        // barRange (span = outgoing bars, shift 4 at relationship 1).
        val planner = AutoMixPlanner(catalog = catalog, tempoCompatibility = expandedOnlyTempo)
        val twelve = planner.evaluate(plannerInput(outgoingGenre = 17, tonalityTag = 1)).single()
        assertEquals(12, twelve.styleId)
        assertWindow("style 12 (26B131 span)", twelve, 44, 60, 4, 20)
        assertEquals(20.08, twelve.score, 1e-9) // 20 + .001*(120-40)
        // 25G83 shifts the matching 16-bar window by 16 events: [4,20], base 10, +.08.
        val twelve26 = AutoMixPlanner(
            catalog = catalog, tempoCompatibility = expandedOnlyTempo, core = PlannerCore.CORE26,
        ).evaluate(plannerInput(outgoingGenre = 17, tonalityTag = 1)).single()
        assertEquals(12, twelve26.styleId)
        assertWindow("style 12 (25G83 span)", twelve26, 44, 60, 4, 20)
        assertEquals(10.08, twelve26.score, 1e-9)

        // Matched-bar gate (TahoePlanner27 L386-393):
        //  - HipHop/Pop require matchedBars / outBars >= 0.75;
        //  - Style 8 admits partial bars. Other Filtered/Dance styles require at least eight matched bars.
        // Incoming candidates with section boundaries at bars 0..3 trim to a 3-bar window, so with
        // the 4-bar HipHop recipe the ratio is exactly 3/4 = 0.75 and both styles are admitted.
        val threeBarIncoming = song(90.0, boundaries = (0..3).toSet())
        val hiphopThree = AutoMixPlanner(catalog = catalog)
            .evaluate(plannerInput(outgoingGenre = 15, incoming = threeBarIncoming))
            .associateBy { it.styleId }
        assertEquals(setOf(8, 15, 18), hiphopThree.keys)
        assertEquals(3, hiphopThree.getValue(18).matchedBars)
        assertWindow("15 3-bar in", hiphopThree.getValue(15), 53, 57, 1, 4)
        assertWindow("18 3-bar in", hiphopThree.getValue(18), 56, 60, 0, 3)
        assertEquals(75.106, hiphopThree.getValue(15).score, 1e-9)
        assertEquals(75.114, hiphopThree.getValue(18).score, 1e-9)

        // Two bars cannot meet the Hip-Hop ratio gate.
        val twoBarIncoming = song(90.0, boundaries = (0..2).toSet())
        val hiphopTwo = AutoMixPlanner(catalog = catalog)
            .evaluate(plannerInput(outgoingGenre = 15, incoming = twoBarIncoming))
        assertTrue(hiphopTwo.none { it.styleId == 15 || it.styleId == 18 }, "2-bar incoming must not admit 15/18")

        // Four incoming bars qualify only for the partial Style 8 schedule.
        val fourBarIncoming = song(90.0, boundaries = (0..4).toSet())
        val danceFour = AutoMixPlanner(catalog = catalog)
            .evaluate(plannerInput(outgoingGenre = 17, incoming = fourBarIncoming))
        assertEquals(listOf(8), danceFour.map { it.styleId }, "only Style 8 accepts a partial Filtered region")
    }

    // ---------------------------------------------------------------------------------------------
    // 5. Smart: constants, trend tags, selection, scoring, regions, F10
    // ---------------------------------------------------------------------------------------------

    private fun loudnessCurveAt(durationSeconds: Double, level: (Double) -> Float): List<LoudnessSample> {
        val frames = (durationSeconds / 0.02).toInt()
        return List(frames) { index ->
            val t = index * 0.02
            LoudnessSample(level(t).toDouble(), t)
        }
    }

    private fun smartSections(starts: List<Double>): List<Section> =
        starts.zipWithNext().mapIndexed { index, (start, end) -> Section(start, end, index) }

    private val outgoingSmartSections = listOf(0.0, 16.0, 32.0, 48.0, 64.0, 80.0, 96.0, 112.0)
    private val incomingSmartSections = listOf(0.0, 16.0, 32.0, 48.0, 64.0, 80.0)

    @Test
    fun smartTrendsSelectionScoringAndRegionsMatchTahoeSmartCrossFade() {
        assertEquals(5.0, SmartCrossFadePlanner.MAX_OUTGOING_SECONDS, 0.0)
        assertEquals(5.0, SmartCrossFadePlanner.LONG_TAIL_SECONDS, 0.0)
        assertEquals(2.0, SmartCrossFadePlanner.MIN_TRUNCATED_SECONDS, 0.0)
        assertEquals(3.0, SmartCrossFadePlanner.BASE_STYLE_SCORE, 0.0)
        assertEquals(0.001, SmartCrossFadePlanner.END_TIME_SCORE_WEIGHT, 0.0)
        assertEquals(0x80, SmartCrossFadePlanner.TREND_NEUTRAL)
        assertEquals(0xFE, SmartCrossFadePlanner.TREND_UNAVAILABLE)

        // preferredStyleFromTrend (25G83 0x27ecd9860): tag 0 -> 3/33, every other tag -> 4/44;
        // outgoingNonSilentSeconds >= 5 selects the long-tail style (3/4), otherwise 33/44.
        assertEquals(3, SmartCrossFadePlanner.preferredStyleFromTrend(0, 5.0))
        assertEquals(33, SmartCrossFadePlanner.preferredStyleFromTrend(0, 4.999))
        assertEquals(4, SmartCrossFadePlanner.preferredStyleFromTrend(0x80, 5.0))
        assertEquals(44, SmartCrossFadePlanner.preferredStyleFromTrend(0x80, 4.999))
        assertEquals(4, SmartCrossFadePlanner.preferredStyleFromTrend(0xFE, 5.0))
        // Any non-zero tag selects 4/44; a long tail (>= 5 s) selects the long variant 4.
        assertEquals(4, SmartCrossFadePlanner.preferredStyleFromTrend(0xFE, 7.98))
        assertEquals(4, SmartCrossFadePlanner.preferredStyleFromTrend(0x42, 5.0))
        assertEquals(44, SmartCrossFadePlanner.preferredStyleFromTrend(0x42, 0.0))
        assertEquals(4, SmartCrossFadePlanner.preferredStyleFromTrend(1, 5.0))

        // scoreCandidates: base 3.0 + 0.001 * (outgoingEnd - incomingEnd), only for the preferred
        // style; lateToEarly=false drops the endpoint term.
        val regions = SmartCrossFadeRegions(10.0, 20.0, 30.0, 40.0)
        val preferred3 = SmartCrossFadePlanner.scoreCandidates(regions, 0, 7.0, lateToEarly = true)
        assertEquals(listOf(3, 33, 4, 44), preferred3.map { it.style })
        assertEquals(2.98, preferred3[0].score, 1e-12) // 3 + .001*(20-40)
        assertEquals(0.0, preferred3[1].score, 0.0)
        val preferred44 = SmartCrossFadePlanner.scoreCandidates(regions, 0x80, 2.0, lateToEarly = true)
        assertEquals(0.0, preferred44[2].score, 0.0)
        assertEquals(2.98, preferred44[3].score, 1e-12)
        val noEndpoint = SmartCrossFadePlanner.scoreCandidates(regions, 0, 7.0, lateToEarly = false)
        assertEquals(3.0, noEndpoint[0].score, 1e-12)
        assertTrue(SmartCrossFadePlanner.scoreCandidates(null, 0, 7.0, lateToEarly = true).isEmpty())
        assertTrue(SmartCrossFadePlanner.scoreCandidates(regions, -1, 7.0, lateToEarly = true).isEmpty())

        // consistencyBit (25G83 0x27ecaf460): deadband/uncertain -> 1; consistent fall -> 2; rise -> 0.
        assertEquals(1, SmartCrossFadePlanner.consistencyBit(0.5, true))
        assertEquals(1, SmartCrossFadePlanner.consistencyBit(-0.5, false))
        assertEquals(1, SmartCrossFadePlanner.consistencyBit(-10.0, false))
        assertEquals(2, SmartCrossFadePlanner.consistencyBit(-10.0, true))
        assertEquals(0, SmartCrossFadePlanner.consistencyBit(10.0, true))
        assertEquals(1, SmartCrossFadePlanner.consistencyBit(10.0, false))

        // Outgoing trend: section [10,15] mean -20, tail from 15 mean -30 -> delta -10, consistent
        // fall -> 0x40 | 2 = 0x42 and accepted. A -5 dB fall is inside the neutral band -> no fall.
        val strongFall = listOf(10.0, 11.0, 12.0, 13.0, 14.0, 14.5, 15.0, 15.5, 16.0, 16.5, 17.0)
            .map { t -> LoudnessSample(if (t < 15.0) -20.0 else -30.0, t) }
        val outgoingSection = Section(10.0, 15.0, 0)
        assertEquals(0x42, SmartCrossFadePlanner.sectionTrendTag(strongFall, outgoingSection, outgoing = true))
        assertTrue(SmartCrossFadePlanner.acceptsSectionTrend(strongFall, outgoingSection, outgoing = true))
        val weakFall = listOf(10.0, 11.0, 12.0, 13.0, 14.0, 14.5, 15.0, 15.5, 16.0, 16.5, 17.0)
            .map { t -> LoudnessSample(if (t < 15.0) -20.0 else -25.0, t) }
        assertEquals(-1, SmartCrossFadePlanner.sectionTrendTag(weakFall, outgoingSection, outgoing = true))
        assertFalse(SmartCrossFadePlanner.acceptsSectionTrend(weakFall, outgoingSection, outgoing = true))
        val noTail = strongFall.filter { it.songTime < 15.0 }
        assertEquals(-1, SmartCrossFadePlanner.sectionTrendTag(noTail, outgoingSection, outgoing = true))

        // Incoming trend: head 0..10 at -30, section 10..15 at -20 -> delta +10 consistent rise ->
        // tag 0 (the implementation returns the consistency bit, selecting 3/33). Strong fall ->
        // 0x40|2; flat -> 0x80; no section samples / null map -> 0xFE.
        val incomingSection = Section(10.0, 15.0, 0)
        val rise = listOf(0.0, 2.0, 4.0, 6.0, 8.0, 10.0, 11.0, 12.0, 13.0, 14.0, 14.5)
            .map { t -> LoudnessSample(if (t <= 10.0) -30.0 else -20.0, t) }
        assertEquals(0, SmartCrossFadePlanner.sectionTrendTag(rise, incomingSection, outgoing = false))
        val fallIncoming = listOf(0.0, 2.0, 4.0, 6.0, 8.0, 10.0, 11.0, 12.0, 13.0, 14.0, 14.5)
            .map { t -> LoudnessSample(if (t <= 10.0) -20.0 else -30.0, t) }
        assertEquals(0x42, SmartCrossFadePlanner.sectionTrendTag(fallIncoming, incomingSection, outgoing = false))
        val flat = listOf(0.0, 2.0, 4.0, 6.0, 8.0, 10.0, 11.0, 12.0, 13.0, 14.0, 14.5)
            .map { t -> LoudnessSample(-20.0, t) }
        assertEquals(0x80, SmartCrossFadePlanner.sectionTrendTag(flat, incomingSection, outgoing = false))
        assertEquals(0xFE, SmartCrossFadePlanner.sectionTrendTag(emptyList(), incomingSection, outgoing = false))
        assertEquals(0xFE, SmartCrossFadePlanner.sectionTrendTag(flat, Section(100.0, 110.0, 0), outgoing = false))

        // Region builders (stylingRegionsFromSections / truncateStylingRegions).
        assertEquals(regions, SmartCrossFadePlanner.stylingRegionsFromSections(10.0, 20.0, 30.0, 40.0))
        assertNull(SmartCrossFadePlanner.stylingRegionsFromSections(10.0, 20.0, 30.0, 39.9)) // incoming too short
        assertNull(SmartCrossFadePlanner.stylingRegionsFromSections(10.0, 11.999, 30.0, 40.0)) // < 2 s
        assertNull(SmartCrossFadePlanner.stylingRegionsFromSections(10.0, 20.0, -0.1, 40.0))
        assertNull(SmartCrossFadePlanner.stylingRegionsFromSections(Double.NaN, 20.0, 30.0, 40.0))
        assertEquals(
            SmartCrossFadeRegions(10.0, 20.0, 30.0, 40.0),
            SmartCrossFadePlanner.truncateStylingRegions(
                SmartCrossFadeRegions(10.0, 21.0, 30.0, 41.0), 20.0,
            ),
        )
        assertNull(SmartCrossFadePlanner.truncateStylingRegions(regions, 10.0))
        assertNull(
            SmartCrossFadePlanner.truncateStylingRegions(SmartCrossFadeRegions(10.0, 21.0, 30.0, 41.0), 11.5),
        )

        // outgoingAfterPlacement: validates position against duration first, then region membership.
        assertEquals(
            SmartCrossFadePlanner.AfterPlacement.UNKNOWN,
            SmartCrossFadePlanner.outgoingAfterPlacement(regions, null, 50.0),
        )
        // Planner API takes song seconds (the target request carries outgoingUs; the bridge
        // converts once at the boundary).
        assertEquals(
            SmartCrossFadePlanner.AfterPlacement.INVALID_REQUEST,
            SmartCrossFadePlanner.outgoingAfterPlacement(regions, -1.0, 50.0),
        )
        assertEquals(
            SmartCrossFadePlanner.AfterPlacement.INVALID_REQUEST,
            SmartCrossFadePlanner.outgoingAfterPlacement(regions, 50.000001, 50.0),
        )
        assertEquals(
            SmartCrossFadePlanner.AfterPlacement.NO_REGIONS,
            SmartCrossFadePlanner.outgoingAfterPlacement(null, 5.0, 50.0),
        )
        assertEquals(
            SmartCrossFadePlanner.AfterPlacement.ALLOWED,
            SmartCrossFadePlanner.outgoingAfterPlacement(regions, 9.0, 50.0),
        )
        assertEquals(
            SmartCrossFadePlanner.AfterPlacement.ALLOWED,
            SmartCrossFadePlanner.outgoingAfterPlacement(regions, 10.0, 50.0),
        )
        assertEquals(
            SmartCrossFadePlanner.AfterPlacement.TOO_EARLY,
            SmartCrossFadePlanner.outgoingAfterPlacement(regions, 10.5, 50.0),
        )
    }

    // Smart bridge fixtures: 120 s outgoing with 16-bar sections ending at [96,112]; 90 s incoming
    // with first section [0,16]. The short outgoing fades to -60 dB at 116 s (3.98 s non-silent
    // tail, stable 3 s -> region [115,120]); the long outgoing falls from -5 to -20 dB at 112 s
    // (7.98 s tail, stable 0 -> region [112,120]).
    // TahoeNativeWindowBridge.gain at 932c2a3 evaluates the catalog curve for Smart 4/44.
    private fun appleGrid(durationMs: Long, bpm: Double = 120.0): AppleAudioAnalysis {
        val beatStep = (60_000.0 / bpm).toLong()
        val barStep = beatStep * 4
        return AppleAudioAnalysis(
            bpm = bpm,
            bpmBeginning = bpm,
            bpmEnding = bpm,
            beatsMs = (0 until (durationMs / beatStep).toInt()).map { it * beatStep }.toLongArray(),
            barsMs = (0 until (durationMs / barStep).toInt()).map { it * barStep }.toLongArray(),
            key = "D minor",
        )
    }

    /**
     * Apple-only Smart fixture: the Apple grid plus real flexml section markers (raw scale-3
     * events at each section start) and the 50 fps loudnessCurve values. The bridge rebuilds
     * Smart's sections from the raw markers, matching the target songStructure view.
     */
    private fun smartTrack(
        durationMs: Long,
        sections: List<Double>,
        loudness: List<LoudnessSample>,
    ): CupertinoTrack = CupertinoTrack(
        apple = appleGrid(durationMs).copy(
            flexEvents = sections.map { start -> AppleFlexEvent(time = start, scale = 3) },
            loudnessCurve = loudness.map { it.value },
        ),
        genreIds = emptySet(),
        durationMs = durationMs,
    )

    private fun smartDecision(
        outgoingLoudness: List<LoudnessSample>,
        incomingLoudness: List<LoudnessSample>,
    ): CupertinoAutoMixDecision? {
        val outgoing = smartTrack(120_000L, outgoingSmartSections, outgoingLoudness)
        val incoming = smartTrack(90_000L, incomingSmartSections, incomingLoudness)
        return CupertinoAutoMixBridge.planWithFallback(
            outgoing = outgoing,
            incoming = incoming,
            catalog = catalog,
            core = PlannerCore.CORE26,
            currentOutgoingPositionMs = 0L,
        )
    }

    private fun incomingGainAt(gains: AutoMixStyleGains, timeSeconds: Double): Double =
        gains.points.minByOrNull { abs(it.timeSec - timeSeconds) }!!.incomingGain

    @Test
    fun smartBridgeSelectsAllFourStylesWithTargetRegionsRingInAndReverbSplit() {
        val shortOutgoing = loudnessCurveAt(120.0) { if (it < 116.0) -20f else -60f }
        val longOutgoing = loudnessCurveAt(120.0) { if (it < 112.0) -5f else -20f }
        val neutralIncoming = loudnessCurveAt(90.0) { -20f }
        // One -28 dB sample at t=0 and -10 dB afterwards: incoming section head mean is far below
        // the section mean -> consistent strong rise -> tag 0 (3/33); non-silent start is 0 s.
        val risingIncoming = loudnessCurveAt(90.0) { if (it < 0.01) -28f else -10f }

        val fixtures = listOf(
            "short+rising" to (risingIncoming to SmartFixture(33, 115_000L, 0L, 5_000L, 3.115)),
            "short+neutral" to (neutralIncoming to SmartFixture(44, 115_000L, 0L, 5_000L, 3.115)),
            "long+rising" to (risingIncoming to SmartFixture(3, 112_000L, 0L, 8_000L, 3.112)),
            "long+neutral" to (neutralIncoming to SmartFixture(4, 112_000L, 0L, 8_000L, 3.112)),
        )
        for ((name, pair) in fixtures) {
            val (incomingLoudness, expected) = pair
            val outgoingLoudness = if (expected.outgoingStartMs == 112_000L) longOutgoing else shortOutgoing
            val decision = smartDecision(outgoingLoudness, incomingLoudness)
                ?: error("$name: Smart should win before fallback")
            assertEquals(CupertinoAutoMixSource.Smart, decision.source, "$name source")
            assertEquals(expected.expectedStyle, decision.styleId, "$name style")
            val plan = decision.plan
            assertEquals(expected.outgoingStartMs, plan.outgoingStartMs, "$name outgoingStartMs")
            assertEquals(expected.incomingStartMs, plan.incomingStartMs, "$name incomingStartMs")
            assertEquals(expected.durationMs, plan.durationMs, "$name durationMs")
            assertEquals(expected.durationMs, plan.incomingSpanMs, "$name incomingSpanMs")
            assertEquals(expected.score, decision.score, 1e-9, "$name score")
            // Smart 33/44 carry the outgoing reverb on the Smart PCM engine, not as a duplicated
            // JSON AUX_REVERB chain; 3/4 carry no effects at all.
            assertNull(plan.styleEffects, "$name styleEffects must not duplicate Smart reverb")

            val gains = plan.styleGains ?: error("$name gains")
            assertTrue(gains.points.all { abs(it.outgoingGain - 1.0) < 1e-12 }, "$name outgoing stays at unity")
            val ringIn = expected.expectedStyle == 4 || expected.expectedStyle == 44
            if (ringIn) {
                for (progress in listOf(0.0, 0.25, 0.5, 0.75, 1.0)) {
                    assertEquals(sqrt(progress), incomingGainAt(gains, 2.0 * progress), 1e-9, "$name tag 64 at $progress")
                }
                assertEquals(1.0, gains.points.last().incomingGain, 1e-12, "$name incoming holds unity")
            } else {
                assertTrue(gains.points.all { abs(it.incomingGain - 1.0) < 1e-12 }, "$name 3/33 incoming stays at unity")
            }
        }

        // Reverb split in the catalog: only 33/44 have an AUX_REVERB outgoing instruction with the
        // target ramp endpoints (high .001->6, low .001->5, min .008->.9, wet 0->100, send 0->0.75
        // over 2 s, fx_mixer_wet 0->1); 3/4 have no AUX_REVERB.
        for (id in listOf(3, 4)) {
            assertFalse(style(id).usesInstruction(true, "AUX_REVERB"), "style $id must not carry AUX_REVERB")
        }
        for (id in listOf(33, 44)) {
            assertTrue(style(id).usesInstruction(true, "AUX_REVERB"), "style $id must carry AUX_REVERB")
            val high = automation(id, outgoing = true, "fx_reverb_high_frequency_decay_time")
            assertEquals(0.001, high.startValue.defaultValue, 1e-12)
            assertEquals(6.0, high.endValue.defaultValue, 1e-12)
            val low = automation(id, outgoing = true, "fx_reverb_low_frequency_decay_time")
            assertEquals(0.001, low.startValue.defaultValue, 1e-12)
            assertEquals(5.0, low.endValue.defaultValue, 1e-12)
            val minDelay = automation(id, outgoing = true, "fx_reverb_min_delay_time")
            assertEquals(0.008, minDelay.startValue.defaultValue, 1e-12)
            assertEquals(0.9, minDelay.endValue.defaultValue, 1e-12)
            val wet = automation(id, outgoing = true, "fx_reverb_dry_wet")
            assertEquals(0.0, wet.startValue.defaultValue, 1e-12)
            assertEquals(100.0, wet.endValue.defaultValue, 1e-12)
            val send = automation(id, outgoing = true, "send_mixer_gain")
            assertEquals(0.0, send.startValue.defaultValue, 1e-12)
            assertEquals(0.75, send.endValue.defaultValue, 1e-12)
            assertEquals(0.0, send.endTime.relative, 1e-12)
            assertEquals(2.0, send.endTime.offsetSeconds, 1e-12)
            val wetMixer = automation(id, outgoing = true, "fx_mixer_wet")
            assertEquals(0.0, wetMixer.startValue.defaultValue, 1e-12)
            assertEquals(1.0, wetMixer.endValue.defaultValue, 1e-12)
        }
        // 4/44 incoming ring-in is an out_gain 0 -> 1 over the first 2 s in the catalog.
        for (id in listOf(4, 44)) {
            val ringIn = automation(id, outgoing = false, "out_gain")
            assertEquals(0.0, ringIn.startValue.defaultValue, 1e-12)
            assertEquals(1.0, ringIn.endValue.defaultValue, 1e-12)
            assertEquals(1.0, ringIn.endTime.relative, 1e-12)
            val ringWindow = style(id).incoming.first { it.name == "RECEIVE_MIXER" }.placement.end
            assertEquals(0.0, ringWindow.relative, 1e-12)
            assertEquals(2.0, ringWindow.offsetSeconds, 1e-12)
        }
        assertTrue(style(3).outgoing.isEmpty(), "style 3 has no outgoing instructions")
    }

    @Test
    fun smartRingInUsesTheResolvedCatalogCurveAndWindow() {
        val ringIn = style(44).incoming.single { it.name == "RECEIVE_MIXER" }
        val shifted = ringIn.copy(
            placement = Placement(RelativeTime(0.0, 0.4), RelativeTime(0.0, 1.2)),
            automations = ringIn.automations.map { it.copy(curve = Curve.EASE_IN_2) },
        )
        val outgoingLoudness = loudnessCurveAt(120.0) { if (it < 116.0) -20f else -60f }
        // Cross the non-silent threshold at 6 s while keeping the section trend neutral.
        val incomingLoudness = loudnessCurveAt(90.0) { if (it < 6.0) -32f else -28f }
        val decision = CupertinoAutoMixBridge.planWithFallback(
            outgoing = smartTrack(120_000L, outgoingSmartSections, outgoingLoudness),
            incoming = smartTrack(90_000L, listOf(6.0, 22.0), incomingLoudness),
            catalog = StyleCatalog.of(listOf(style(44).copy(incoming = listOf(shifted)))),
            core = PlannerCore.CORE26,
            currentOutgoingPositionMs = 0L,
        )!!
        assertEquals(CupertinoAutoMixSource.Smart, decision.source)
        assertEquals(44, decision.styleId)
        assertEquals(6_000L, decision.plan.incomingStartMs)
        val gains = decision.plan.styleGains!!
        assertEquals(0.0, incomingGainAt(gains, 0.4), 1e-12)
        assertEquals(0.0625, incomingGainAt(gains, 0.6), 1e-12)
        assertEquals(0.25, incomingGainAt(gains, 0.8), 1e-12)
        assertEquals(0.5625, incomingGainAt(gains, 1.0), 1e-12)
        assertEquals(1.0, incomingGainAt(gains, 1.2), 1e-12)
    }

    @Test
    fun smartIncomingStartUsesTheResolvedF10MaxPolicy() {
        // F10 (resolved): the target Smart module helper TahoeSmartCrossFade.stylingRegionsAt
        // (beta34 decomp 439-455) is nonSilent-only, but the live policy path
        // TransitionDiagnostics.probeLoudnessRegions uses max(nonSilent, rhythmic). The fuller
        // beta34 JADX probe confirms this at
        // /tmp/jadx-probe/sources/dev/amautomix/diagnostics/TransitionDiagnostics.java:
        //   :25932 nonSilentStart = incomingNonSilentStart(...)
        //   :25950 rhythmicStart = incomingRhythmicStart(...)
        //   :25956-25960 incomingStart = Math.max(nonSilentStart, rhythmicStart) when both finite
        //   :25996-26018 emits nonSilentStartSeconds / rhythmicStartSeconds / incomingStartSeconds
        // This fixture makes the two helpers diverge: non-silent start 1.0 s, rhythmic start 6.0 s
        // (first incoming section at 10 s, one preceding bar at 6 s within the 5 s outgoing span).
        val outgoingInfo = TransitionInfo(
            sections = smartSections(outgoingSmartSections),
            averageTempo = 120.0,
            beatsPerBar = 4,
            expectedStereoDuration = 120.0,
        )
        val incomingInfo = TransitionInfo(
            downbeats = listOf(Downbeat(6.0, 3, sectionBoundary = false)),
            sections = listOf(Section(10.0, 20.0, 0)),
            averageTempo = 120.0,
            beatsPerBar = 4,
            expectedStereoDuration = 60.0,
        )
        val outgoingLoudness = loudnessCurveAt(120.0) { if (it < 116.0) -20f else -60f }
        val incomingLoudness = loudnessCurveAt(60.0) { if (it < 1.0) -60f else -20f }

        val nonSilentStart = SmartCrossFadePlanner.incomingNonSilentStart(incomingLoudness, incomingInfo.sections.first())
        assertEquals(1.0, nonSilentStart, 1e-9)
        assertEquals(6.0, SmartCrossFadePlanner.incomingRhythmicStart(incomingInfo, 5.0), 1e-9)

        // Missing current position -> catalogProjection UNKNOWN -> providerComplete false, so the
        // target policy does not arm Smart (TransitionDiagnostics :5343-5367).
        assertNull(
            SmartCrossFadePlanner.plan(
                outgoing = outgoingInfo,
                outgoingLoudness = outgoingLoudness,
                outgoingDurationSeconds = 120.0,
                incoming = incomingInfo,
                incomingLoudness = incomingLoudness,
                incomingDurationSeconds = 60.0,
            ),
        )
        // A known current position (0 s) arms Smart; catalog duration 120 s is the projection.
        val decision = SmartCrossFadePlanner.plan(
            outgoing = outgoingInfo,
            outgoingLoudness = outgoingLoudness,
            outgoingDurationSeconds = 120.0,
            incoming = incomingInfo,
            incomingLoudness = incomingLoudness,
            incomingDurationSeconds = 60.0,
            currentOutgoingPositionSeconds = 0.0,
        ) ?: error("F10 fixture should produce a Smart decision")
        assertEquals(44, decision.styleId) // short outgoing tail + neutral incoming trend
        assertEquals(0x80, decision.incomingTag)
        assertEquals(3.98, decision.outgoingNonSilentSeconds, 1e-9)
        assertEquals(115.0, decision.regions.outgoingStart, 1e-9)
        assertEquals(120.0, decision.regions.outgoingEnd, 1e-9)
        // Resolved policy = max(1.0, 6.0); the nonSilent-only module helper would give 1.0 and
        // regions [1.0, 6.0].
        assertEquals(6.0, decision.regions.incomingStart, 1e-9)
        assertEquals(11.0, decision.regions.incomingEnd, 1e-9)
    }

    // ---------------------------------------------------------------------------------------------
    // 6. Fallback 0/1 selection, regions and curves
    // ---------------------------------------------------------------------------------------------

    /** A track with no Apple server analysis: no grid, sections or loudness, fallback-only. */
    private fun plainTrack(durationMs: Long) = CupertinoTrack(
        apple = null,
        genreIds = emptySet(),
        durationMs = durationMs,
    )

    /**
     * A 120 bpm Apple analysis with a whole-song 50 fps loudnessCurve (sample i at i * 0.02 s).
     * The plain beats/bars grid produces the bar-domain fallback structure; the fixtures below
     * stay below the Smart trend gate, so DeadAir remains the selected tier.
     */
    private fun loudnessTrack(
        durationMs: Long,
        loudnessDb: (Double) -> Float,
    ): CupertinoTrack {
        val beatStep = 500L
        val barStep = beatStep * 4
        val frames = (durationMs / 1_000.0 / 0.02).toInt()
        val apple = AppleAudioAnalysis(
            bpm = 120.0,
            bpmBeginning = 120.0,
            bpmEnding = 120.0,
            beatsMs = (0 until (durationMs / beatStep).toInt()).map { it * beatStep }.toLongArray(),
            barsMs = (0 until (durationMs / barStep).toInt()).map { it * barStep }.toLongArray(),
            key = "D minor",
            loudnessCurve = List(frames) { index -> loudnessDb(index * 0.02).toDouble() },
        )
        return CupertinoTrack(apple = apple, genreIds = emptySet(), durationMs = durationMs)
    }

    @Test
    fun fallbackAndDeadAirSelectionRegionsAndCurvesMatchTarget() {
        // FallbackStyle.fallbackRegions: both durations >= 2 s; outgoing [D-2, D], incoming [0, 2].
        val regions = FallbackStyle.fallbackRegions(10.0, 10.0)!!
        assertEquals(TimeSpan(8.0, 10.0), regions.outgoing)
        assertEquals(TimeSpan(0.0, 2.0), regions.incoming)
        assertNull(FallbackStyle.fallbackRegions(1.999, 2.0))
        assertNull(FallbackStyle.fallbackRegions(2.0, 1.999))
        assertNull(FallbackStyle.fallbackRegions(Double.NaN, 2.0))
        assertTrue(FallbackStyle.fallbackGainRamps(10.0, 10.0)!!.let { ramps ->
            ramps.size == 2 && ramps[0].curveTag == 0 && ramps[1].curveTag == 64
        })
        // am_apple_fallback_gain_ramps uses tag 0 for outgoing and tag 64 for incoming.
        assertEquals(1.0, FallbackStyle.fallbackGain(10.0, 10.0, 0, 8.0)!!, 1e-12)
        assertEquals(sqrt(0.5), FallbackStyle.fallbackGain(10.0, 10.0, 0, 9.0)!!, 1e-12)
        assertEquals(0.0, FallbackStyle.fallbackGain(10.0, 10.0, 0, 10.0)!!, 1e-12)
        assertEquals(0.0, FallbackStyle.fallbackGain(10.0, 10.0, 1, 0.0)!!, 1e-12)
        assertEquals(sqrt(0.5), FallbackStyle.fallbackGain(10.0, 10.0, 1, 1.0)!!, 1e-12)
        assertEquals(1.0, FallbackStyle.fallbackGain(10.0, 10.0, 1, 2.0)!!, 1e-12)

        // Bridge fallback 1: no genres / no Smart structure -> constant-power cross-fade over the
        // last 2 s of the outgoing and the first 2 s of the incoming.
        val crossfade = CupertinoAutoMixBridge.planWithFallback(
            outgoing = plainTrack(120_000L),
            incoming = plainTrack(90_000L),
            catalog = catalog,
            core = PlannerCore.CORE27,
            currentOutgoingPositionMs = 0L,
        ) ?: error("crossfade fallback should be planned")
        assertEquals(CupertinoAutoMixSource.FallbackCrossfade, crossfade.source)
        assertEquals(1, crossfade.styleId)
        assertEquals("constant-power cross-fade", crossfade.styleName)
        assertEquals(118_000L, crossfade.plan.outgoingStartMs)
        assertEquals(0L, crossfade.plan.incomingStartMs)
        assertEquals(2_000L, crossfade.plan.durationMs)
        // TahoeLowerPolicyScore: base 1.0 + 0.001 * (outgoingEnd 120 - incomingEnd 2)
        assertEquals(1.118, crossfade.score, 1e-9)
        val crossGains = crossfade.plan.styleGains!!
        // TahoeNativeWindowBridge.gain evaluates both lanes over the same 2 s window.
        for (progress in listOf(0.0, 0.25, 0.5, 0.75, 1.0)) {
            val point = crossGains.points.first { abs(it.timeSec - 2.0 * progress) < 1e-9 }
            assertEquals(sqrt(1.0 - progress), point.outgoingGain, 1e-9)
            assertEquals(sqrt(progress), point.incomingGain, 1e-9)
        }

        // Bridge fallback 0 (dead air/gapless): outgoing quiet from 117 s, incoming quiet until 1.5 s.
        // Dead air [116.98, 120] / [1.5, 4.52] (3.02 s); gapless outgoing fades over the last 0.3 s,
        // incoming holds unity.
        val deadAir = CupertinoAutoMixBridge.planWithFallback(
            outgoing = loudnessTrack(120_000L) { seconds -> if (seconds < 117.0) -20f else -60f },
            incoming = loudnessTrack(90_000L) { seconds -> if (seconds < 1.5) -60f else -20f },
            catalog = catalog,
            core = PlannerCore.CORE27,
            currentOutgoingPositionMs = 0L,
        ) ?: error("dead-air fallback should be planned")
        assertEquals(CupertinoAutoMixSource.FallbackDeadAir, deadAir.source)
        assertEquals(0, deadAir.styleId)
        assertEquals("Gapless", deadAir.styleName)
        assertEquals(116_980L, deadAir.plan.outgoingStartMs)
        assertEquals(1_500L, deadAir.plan.incomingStartMs)
        assertEquals(3_020L, deadAir.plan.durationMs)
        // TahoeLowerPolicyScore: base 1.0 + 0.001 * (outgoingEnd 120 - incomingEnd 4.52)
        assertEquals(1.11548, deadAir.score, 1e-9)
        val deadGains = deadAir.plan.styleGains!!
        val atMiddle = deadGains.points.minByOrNull { abs(it.timeSec - 1.51) }!!
        assertEquals(1.0, atMiddle.outgoingGain, 1e-9) // still inside dead air, before the 0.3 s fade
        assertEquals(1.0, atMiddle.incomingGain, 1e-9)
        // TahoeTransitionPlans.gain retains tag 0 over the outgoing fade at 2.72..3.02 s.
        for (elapsed in listOf(2.72, 2.80, 2.86, 2.94)) {
            val point = deadGains.points.first { abs(it.timeSec - elapsed) < 1e-9 }
            assertEquals(sqrt(1.0 - (elapsed - 2.72) / 0.3), point.outgoingGain, 1e-9)
            assertEquals(1.0, point.incomingGain, 1e-9)
        }
        assertEquals(0.0, deadGains.points.last().outgoingGain, 1e-9)
        assertEquals(1.0, deadGains.points.last().incomingGain, 1e-9)

        // Both ids are reachable and outside the BeatMatched families.
        assertTrue(setOf(0, 1).all { it in reachableIds() })
    }

    private fun reachableIds(): Set<Int> =
        StrategyFamily.values().flatMap { it.styleIds }.toSet() + setOf(3, 4, 33, 44) + setOf(0, 1)

    // ---------------------------------------------------------------------------------------------
    // 7. Effect mapping: styles 15/16 AUX_DELAY
    // ---------------------------------------------------------------------------------------------

    private fun renderEffects(styleId: Int, bars: Int, bpm: Double = 120.0): AutoMixStyleEffects {
        val def = style(styleId)
        val duration = bars * 4.0 * 60.0 / bpm
        val dynamic = CupertinoAutoMixBridge.dynamicBeatLengthSec(bpm)
        val program = PureDataRenderer().render(
            RenderRequest(
                style = def,
                outgoingRegion = TimeRegion(0.0, duration),
                incomingRegion = TimeRegion(0.0, duration),
                outgoingBpm = bpm,
                incomingBpm = bpm,
                transitionSeconds = duration,
                outgoingDynamicBeatLengthSec = dynamic,
                incomingDynamicBeatLengthSec = dynamic,
            ),
        )
        val outgoing = CupertinoAutoMixBridge.laneEffect(program.outgoing)
        val incoming = CupertinoAutoMixBridge.laneEffect(program.incoming)
        return AutoMixStyleEffects(durationSeconds = duration, outgoing = outgoing, incoming = incoming)
    }

    private fun outgoingEffect(effects: AutoMixStyleEffects, progress: Float): AutoMixEffectSettings =
        autoMixEffectAt(progress, effects, effects.outgoing) ?: error("no outgoing effect at " + progress)

    private fun automation(styleId: Int, outgoing: Boolean, parameterId: String): Automation =
        style(styleId).lane(outgoing).flatMap { it.automations }.first { it.parameterId == parameterId }

    private fun automations(styleId: Int, outgoing: Boolean, parameterId: String): List<Automation> =
        style(styleId).lane(outgoing).flatMap { it.automations }.filter { it.parameterId == parameterId }

    @Test
    fun hiphopAndPopDelayMappingsResolveDynamicAndBeatLength() {
        // Target DSPGraph / TahoeDsp27 AUX_DELAY defaults: 1.0 s delay, 50 % feedback, 2500 Hz LP.
        val defaults = AutoMixEffectSettings()
        assertEquals(1.0f, defaults.delaySeconds, 0.0f)
        assertEquals(0.5f, defaults.delayFeedback, 0.0f)
        assertEquals(2500f, defaults.delayLowPassHz, 0.0f)
        assertEquals(0f, defaults.delayDryWet, 0.0f)
        assertEquals(1f, defaults.dryGain, 0.0f)
        assertEquals(0f, defaults.wetGain, 0.0f)
        assertEquals(1f, defaults.sendGain, 0.0f)

        // Catalog facts (TahoePlanner27 + transition_styles_27.json): 15 is Hiphop Delay (feedback
        // 35 %, LP 3000 Hz, dynamic_beat_length); 16 is Pop Delay (feedback 60 %, LP 3500 Hz,
        // beat_length).
        val delay15 = automation(15, true, "fx_delay_delay_time")
        assertEquals("dynamic_beat_length", delay15.startValue.parameterName)
        assertEquals("dynamic_beat_length", delay15.endValue.parameterName)
        assertEquals(35.0, automation(15, true, "fx_delay_feedback").startValue.defaultValue, 1e-12)
        assertEquals(35.0, automation(15, true, "fx_delay_feedback").endValue.defaultValue, 1e-12)
        assertEquals(3000.0, automation(15, true, "fx_delay_lp_cutoff_frequency").startValue.defaultValue, 1e-12)
        assertEquals(3000.0, automation(15, true, "fx_delay_lp_cutoff_frequency").endValue.defaultValue, 1e-12)

        val delay16 = automation(16, true, "fx_delay_delay_time")
        assertEquals("beat_length", delay16.startValue.parameterName)
        assertEquals("beat_length", delay16.endValue.parameterName)
        assertEquals(60.0, automation(16, true, "fx_delay_feedback").startValue.defaultValue, 1e-12)
        assertEquals(3500.0, automation(16, true, "fx_delay_lp_cutoff_frequency").startValue.defaultValue, 1e-12)

        // Style 15 at 120 BPM (4 bars = 8 s): dynamic beat length is 0.5 s.
        val effects15 = renderEffects(15, 4, 120.0)
        assertEquals(0f, outgoingEffect(effects15, 0f).delayDryWet, 1e-6f)
        assertEquals(0.5f, outgoingEffect(effects15, 0f).delaySeconds, 1e-5f)
        assertEquals(0.35f, outgoingEffect(effects15, 0f).delayFeedback, 1e-6f)
        assertEquals(3000f, outgoingEffect(effects15, 0f).delayLowPassHz, 1e-3f)
        assertEquals(1f, outgoingEffect(effects15, 0f).dryGain, 1e-6f)
        assertEquals(0f, outgoingEffect(effects15, 0f).wetGain, 1e-6f)
        assertEquals(1f, outgoingEffect(effects15, 0f).sendGain, 1e-6f)
        // AUX_DELAY dry/wet opens linearly-ish (ease-out-2) over the 1 s after the midpoint.
        assertEquals(0.96f, outgoingEffect(effects15, 0.6f).delayDryWet, 1e-3f) // u=0.8 -> 1-(0.2)^2
        assertEquals(1f, outgoingEffect(effects15, 0.625f).delayDryWet, 1e-3f)
        val late15 = outgoingEffect(effects15, 0.7f)
        assertEquals(0f, late15.sendGain, 1e-6f) // send 1 -> 0 over 0.1 s
        // fx_mixer_wet/fx_mixer_dry sit in a zero-length RECEIVE_MIXER placement at relative 0.5
        // (t = 4 s): at .4 they are 0/1, and from the midpoint on they are 1/0.
        val beforeMid15 = outgoingEffect(effects15, 0.4f)
        assertEquals(0f, beforeMid15.wetGain, 1e-6f)
        assertEquals(1f, beforeMid15.dryGain, 1e-6f)
        assertEquals(1f, late15.wetGain, 1e-6f)
        assertEquals(0f, late15.dryGain, 1e-6f)
        assertEquals(1f, late15.inputGain, 1e-6f) // style 15 has no player_gain track
        assertTrue(effects15.incoming.isEmpty, "style 15 incoming lane has no effect mapping")

        // Style 16 at 120 BPM: beat_length = 0.5 s; its dry/wet step is at region start (endValue 100).
        val effects16 = renderEffects(16, 4, 120.0)
        assertTrue(effects16.incoming.isEmpty, "style 16 incoming lane has no effect mapping")
        val start16 = outgoingEffect(effects16, 0f)
        assertEquals(1f, start16.delayDryWet, 1e-6f)
        assertEquals(0.5f, start16.delaySeconds, 1e-5f)
        assertEquals(0.6f, start16.delayFeedback, 1e-6f)
        assertEquals(3500f, start16.delayLowPassHz, 1e-3f)
        assertEquals(0f, start16.sendGain, 1e-6f)
        assertEquals(1f, start16.inputGain, 1e-6f) // player_gain starts at 1
        val mid16 = outgoingEffect(effects16, 0.5f)
        assertEquals(0.5f, mid16.sendGain, 1e-3f) // send 0 -> 0.5 over the first quarter
        // fx_mixer_wet sits in a zero-length RECEIVE_MIXER placement at relative 0: the step is
        // at region start (endValue 1), so wet stays 1 through the transition.
        assertEquals(1f, mid16.wetGain, 1e-6f)
        assertEquals(1f, outgoingEffect(effects16, 1f).wetGain, 1e-6f)
        val beforeDrop16 = outgoingEffect(effects16, 0.2f)
        assertEquals(1f, beforeDrop16.inputGain, 1e-6f)
        val afterDrop16 = outgoingEffect(effects16, 0.3f)
        assertEquals(0f, afterDrop16.inputGain, 1e-6f) // player_gain step at relative 0.25

        // At 130 BPM, style 15 resolves dynamic_beat_length through the half-tempo rule
        // (60 / (130 * 0.5) = 0.923077 s) while style 16 resolves beat_length (60 / 130 = 0.461538 s).
        val effects15Fast = renderEffects(15, 4, 130.0)
        assertEquals(60.0 / 65.0, outgoingEffect(effects15Fast, 0f).delaySeconds.toDouble(), 1e-5)
        val effects16Fast = renderEffects(16, 4, 130.0)
        assertEquals(60.0 / 130.0, outgoingEffect(effects16Fast, 0f).delaySeconds.toDouble(), 1e-6)
    }

    // ---------------------------------------------------------------------------------------------
    // 8. AUX_DELAY DSP: smoothed fractional read (TahoeDsp27 L346-357 / L513-525)
    // ---------------------------------------------------------------------------------------------

    @Test
    fun auxDelayDspUsesSmoothedFractionalRead() {
        val sampleRate = 48_000
        val alpha = 1.0 - exp(-2.0 * PI * 20_000.0 / sampleRate)
        // Target readFrac at delay 480.5 samples: the impulse lands half on frames 480 and 481,
        // then the 1-pole LP (20 kHz) scales each. An integer read gives 0 at 480 and alpha at 481.
        val fractional = AutoMixEffectSettings(
            dryGain = 0f,
            wetGain = 1f,
            sendGain = 1f,
            delayDryWet = 1f,
            delaySeconds = 480.5f / sampleRate.toFloat(),
            delayFeedback = 0f,
            delayLowPassHz = 20_000f,
        )
        val dsp = AutoMixEffectDsp()
        dsp.configure(sampleRate, 1)
        dsp.apply(fractional)
        val out = FloatArray(700) { index -> dsp.process(if (index == 0) 1f else 0f, 0) }
        assertEquals(0.0, out[0].toDouble(), 1e-6)
        val firstEcho = 0.5 * alpha
        val secondEcho = 0.5 * alpha + (0.5 - 0.5 * alpha) * alpha
        assertEquals(firstEcho, out[480].toDouble(), 0.08, "fractional echo at 480")
        assertEquals(secondEcho, out[481].toDouble(), 0.08, "fractional echo at 481")

        // Target auxDelayTimeSmoothed += (target - smoothed) * 0.002 per sample (first use snaps to
        // the target). Change 480 -> 960 samples at frame 2400 and feed a second impulse. The
        // echo arrives when writeIndex - smoothed(t) reaches 2400, around frame 3276; with an
        // instant/unsmoothed delay it would arrive at 3360 instead.
        val base = AutoMixEffectSettings(
            dryGain = 0f,
            wetGain = 1f,
            sendGain = 1f,
            delayDryWet = 1f,
            delaySeconds = 0.01f,
            delayFeedback = 0f,
            delayLowPassHz = 20_000f,
        )
        val smoothDsp = AutoMixEffectDsp()
        smoothDsp.configure(sampleRate, 1)
        smoothDsp.apply(base)
        val smoothed = FloatArray(3_401)
        for (index in 0..3_400) {
            if (index == 2_400) smoothDsp.apply(base.copy(delaySeconds = 0.02f))
            smoothed[index] = smoothDsp.process(if (index == 0 || index == 2_400) 1f else 0f, 0)
        }
        assertTrue(smoothed[480] > 0.3f, "initial echo at 480 should exist")
        val earlyEcho = (3_200..3_330).maxOf { smoothed[it].toDouble() }
        assertTrue(earlyEcho > 0.2, "smoothed echo should arrive well before the 3360 instant position")
        assertTrue(abs(smoothed[3_360]) < 0.05f, "instant-delay echo must not sit at 3360: " + smoothed[3_360])
    }

    // ---------------------------------------------------------------------------------------------
    // 9. REMIX_FX mapping: 17/18/19/20 (transition_styles_27.json -> AutoMixEffectSettings)
    // ---------------------------------------------------------------------------------------------

    @Test
    fun remixEffectMappingsMatchStyles17To20AndTargetJson() {
        // ---- Style 18 Hiphop Looping: repeater on at 0.5, rate 2 throughout, mix 1. ----
        val on18 = automations(18, true, "remixfx_repeater_on").single()
        assertEquals(0.5, on18.startTime.relative, 1e-12)
        assertEquals(0.5, on18.endTime.relative, 1e-12)
        assertEquals(0.0, on18.startValue.defaultValue, 1e-12)
        assertEquals(1.0, on18.endValue.defaultValue, 1e-12)
        assertEquals(2.0, automation(18, true, "remixfx_repeater_rate").startValue.defaultValue, 1e-12)
        assertEquals(2.0, automation(18, true, "remixfx_repeater_rate").endValue.defaultValue, 1e-12)
        assertEquals(1.0, automation(18, true, "remixfx_lfo_phase_sync").endValue.defaultValue, 1e-12)

        val effects18 = renderEffects(18, 4, 120.0)
        val before18 = outgoingEffect(effects18, 0.49f)
        assertFalse(before18.repeaterOn)
        val at18 = outgoingEffect(effects18, 0.5f)
        assertTrue(at18.repeaterOn)
        assertEquals(2f, at18.repeaterRate, 1e-6f)
        assertEquals(1f, at18.repeaterMix, 1e-6f)
        assertTrue(at18.lfoPhaseSync)
        assertEquals(0f, at18.delayDryWet, 1e-6f) // style 18 has no AUX_DELAY
        assertIncomingRemixIsInert(effects18, "style 18")
        // Style 18's incoming REMIX_FX lane carries lfo_phase_sync=1 + beats_per_minute; the sync
        // flag is inert without an effect, but it is visible in the sampled settings.
        val in18 = autoMixEffectAt(0.5f, effects18, effects18.incoming)!!
        assertEquals(120f, in18.beatsPerMinute, 1e-6f)

        // ---- Style 17 Dance Repeater: repeater at 0.5 with rate steps 1..5; flanger at 0.75;
        // reverb at 0.7188/time 6/send 0->0.56/wet 0.7; LFO sync 1. ----
        val flanger17 = automation(17, true, "remixfx_flanger_on")
        assertEquals(0.75, flanger17.startTime.relative, 1e-12)
        assertEquals(0.75, flanger17.endTime.relative, 1e-12)
        assertEquals(0.0, flanger17.startValue.defaultValue, 1e-12)
        assertEquals(1.0, flanger17.endValue.defaultValue, 1e-12)
        val repOn17 = automations(17, true, "remixfx_repeater_on")
        assertEquals(2, repOn17.size)
        assertEquals(0.5, repOn17[0].startTime.relative, 1e-12)
        assertEquals(1.0, repOn17[0].endValue.defaultValue, 1e-12)
        assertEquals(1.0, repOn17[1].startTime.relative, 1e-12)
        assertEquals(0.0, repOn17[1].endValue.defaultValue, 1e-12)
        assertEquals(6.0, automation(17, true, "remixfx_reverb_time").startValue.defaultValue, 1e-12)
        assertEquals(0.56, automation(17, true, "remixfx_reverb_send").endValue.defaultValue, 1e-12)
        assertEquals(0.7, automation(17, true, "remixfx_reverb_wet").startValue.defaultValue, 1e-12)

        val effects17 = renderEffects(17, 16, 120.0)
        val before17 = outgoingEffect(effects17, 0.49f)
        assertFalse(before17.repeaterOn)
        assertFalse(before17.flangerOn)
        assertFalse(before17.reverbOn)
        // The exact 16 s (0.5 * 32 s) step is missed by the 20 ms LaneTrack grid (see the mapping
        // precision note in agent-notes/style-audit.md); 16.02 s = 0.500625 is the first on point.
        val at17 = outgoingEffect(effects17, 0.51f)
        assertTrue(at17.repeaterOn)
        assertEquals(1f, at17.repeaterRate, 1e-6f)
        assertEquals(1f, at17.repeaterMix, 1e-6f)
        assertFalse(at17.flangerOn) // style 17 flanger_on is 0 until relative 0.75
        assertFalse(outgoingEffect(effects17, 0.74f).flangerOn, "style 17 flanger turns on at 0.75")
        // 20 ms LaneTrack sampling: the exact 24 s step lands at 24.02 s (~0.7506); by 0.76 it is on.
        assertTrue(outgoingEffect(effects17, 0.76f).flangerOn, "style 17 flanger turns on at 0.75")
        // style 17 reverb_on steps 0->1 at relative 0.7188 (23.0016 s of 32 s): .71 is off, .73 on.
        assertFalse(outgoingEffect(effects17, 0.71f).reverbOn)
        assertTrue(outgoingEffect(effects17, 0.73f).reverbOn)
        val at17Late = outgoingEffect(effects17, 0.98f)
        assertEquals(2f, outgoingEffect(effects17, 0.8f).repeaterRate, 1e-6f)
        assertEquals(3f, outgoingEffect(effects17, 0.9f).repeaterRate, 1e-6f)
        assertEquals(4f, outgoingEffect(effects17, 0.95f).repeaterRate, 1e-6f)
        assertEquals(5f, at17Late.repeaterRate, 1e-6f)
        assertEquals(2f, outgoingEffect(effects17, 0.8f).flangerRate, 1e-6f)
        assertEquals(0.52f, outgoingEffect(effects17, 0.8f).flangerFeedback, 1e-5f)
        assertEquals(0.32f, outgoingEffect(effects17, 0.8f).flangerDepth, 1e-5f)
        assertEquals(0.51f, outgoingEffect(effects17, 0.8f).flangerCenter, 1e-5f)
        assertTrue(outgoingEffect(effects17, 0.8f).flangerMix > 0f)
        assertEquals(6f, at17Late.reverbSeconds, 1e-3f)
        assertEquals(0.56f, at17Late.reverbSend, 1e-3f)
        assertEquals(0.7f, at17Late.reverbWet, 1e-3f)
        assertEquals(1f, at17Late.reverbDry, 1e-3f)
        assertTrue(outgoingEffect(effects17, 0f).lfoPhaseSync, "style 17 lfo sync")
        // All four REMIX_FX styles carry remixfx_beats_per_minute on the incoming lane (and style 18
        // also lfo_phase_sync), so the incoming effect lane is not empty; none of its remix
        // switches or the wet branch are active.
        assertIncomingRemixIsInert(effects17, "style 17")

        // ---- Style 19 Dance Any Key: repeater at 0.25, gater at 0.375, flanger at 0.46875,
        // reverb at 0.5 with time 18/wet 0.815, LFO sync 1. ----
        assertEquals(0.25, automation(19, true, "remixfx_repeater_on").startTime.relative, 1e-12)
        assertEquals(2.0, automation(19, true, "remixfx_repeater_rate").startValue.defaultValue, 1e-12)
        assertEquals(0.375, automation(19, true, "remixfx_gater_on").startTime.relative, 1e-12)
        assertEquals(0.375, automation(19, true, "remixfx_gater_on").endTime.relative, 1e-12)
        assertEquals(7.0, automation(19, true, "remixfx_gater_rate").startValue.defaultValue, 1e-12)
        assertEquals(0.46875, automation(19, true, "remixfx_flanger_on").startTime.relative, 1e-12)
        assertEquals(0.46875, automation(19, true, "remixfx_flanger_on").endTime.relative, 1e-12)
        assertEquals(18.0, automation(19, true, "remixfx_reverb_time").startValue.defaultValue, 1e-12)
        assertEquals(0.815, automation(19, true, "remixfx_reverb_wet").startValue.defaultValue, 1e-12)

        val effects19 = renderEffects(19, 8, 120.0)
        assertFalse(outgoingEffect(effects19, 0.24f).repeaterOn)
        assertTrue(outgoingEffect(effects19, 0.25f).repeaterOn)
        assertEquals(2f, outgoingEffect(effects19, 0.5f).repeaterRate, 1e-6f)
        assertEquals(1f, outgoingEffect(effects19, 0.5f).repeaterMix, 1e-6f) // default RXpm 1 (no ramp)
        assertFalse(outgoingEffect(effects19, 0.374f).gaterOn)
        // Exact 6 s (0.375 * 16 s) step is on a 20 ms sample grid; 6.02 s = 0.37625 is the first on.
        assertTrue(outgoingEffect(effects19, 0.376f).gaterOn)
        assertEquals(7f, outgoingEffect(effects19, 0.4f).gaterRateHz, 1e-6f)
        assertEquals(0.36f, outgoingEffect(effects19, 0.4f).gaterDepth, 1e-2f) // ease-out-2 u=0.2
        assertFalse(outgoingEffect(effects19, 0.468f).flangerOn)
        assertTrue(outgoingEffect(effects19, 0.47f).flangerOn)
        assertEquals(2f, outgoingEffect(effects19, 0.6f).flangerRate, 1e-6f)
        assertEquals(0.5f, outgoingEffect(effects19, 0.6f).flangerFeedback, 1e-5f)
        assertEquals(0.3f, outgoingEffect(effects19, 0.6f).flangerDepth, 1e-5f)
        assertEquals(0.5f, outgoingEffect(effects19, 0.6f).flangerCenter, 1e-5f)
        assertEquals(0.4725f, outgoingEffect(effects19, 0.75f).flangerMix, 1e-3f) // ease-out-2 u=0.5, 0.63*-.25
        assertFalse(outgoingEffect(effects19, 0.49f).reverbOn)
        assertTrue(outgoingEffect(effects19, 0.51f).reverbOn)
        assertEquals(18f, outgoingEffect(effects19, 0.75f).reverbSeconds, 1e-3f)
        assertEquals(0.815f, outgoingEffect(effects19, 0.75f).reverbWet, 1e-3f)
        assertEquals(0f, outgoingEffect(effects19, 0.4f).reverbSend, 1e-4f)
        assertEquals(1f, outgoingEffect(effects19, 0.75f).reverbSend, 1e-3f)
        assertTrue(outgoingEffect(effects19, 0f).lfoPhaseSync)
        assertIncomingRemixIsInert(effects19, "style 19")

        // ---- Style 20 Pop Reverb: reverb on at 0.3125, time 6 s, send 0 -> 1 over 0.3125..0.525,
        // wet 0.8, dry 1; no AUX_DELAY and no flanger/gater/repeater. ----
        assertEquals(0.3125, automation(20, true, "remixfx_reverb_on").startTime.relative, 1e-12)
        assertEquals(0.3125, automation(20, true, "remixfx_reverb_send").startTime.relative, 1e-12)
        assertEquals(0.525, automation(20, true, "remixfx_reverb_send").endTime.relative, 1e-12)
        assertEquals(0.0, automation(20, true, "remixfx_reverb_send").startValue.defaultValue, 1e-12)
        assertEquals(1.0, automation(20, true, "remixfx_reverb_send").endValue.defaultValue, 1e-12)
        assertEquals(6.0, automation(20, true, "remixfx_reverb_time").startValue.defaultValue, 1e-12)
        assertEquals(6.0, automation(20, true, "remixfx_reverb_time").endValue.defaultValue, 1e-12)
        assertEquals(0.8, automation(20, true, "remixfx_reverb_wet").startValue.defaultValue, 1e-12)
        assertEquals(0.8, automation(20, true, "remixfx_reverb_wet").endValue.defaultValue, 1e-12)

        val effects20 = renderEffects(20, 4, 120.0)
        assertIncomingRemixIsInert(effects20, "style 20")
        val before20 = outgoingEffect(effects20, 0.30f)
        assertFalse(before20.reverbOn)
        assertEquals(0f, before20.reverbSend, 1e-6f)
        assertEquals(0.8f, before20.reverbWet, 1e-6f)
        assertEquals(6f, before20.reverbSeconds, 1e-6f)
        assertEquals(0f, before20.delayDryWet, 1e-6f)
        val on20 = outgoingEffect(effects20, 0.3125f)
        assertTrue(on20.reverbOn)
        assertEquals(0f, on20.reverbSend, 1e-6f)
        val mid20 = outgoingEffect(effects20, 0.5f) // t=4 s -> (4.0-2.5)/(4.2-2.5)
        assertEquals(0.8823529f, mid20.reverbSend, 1e-4f)
        assertEquals(1f, outgoingEffect(effects20, 0.525f).reverbSend, 1e-4f)
        assertEquals(1f, outgoingEffect(effects20, 1f).reverbSend, 1e-4f)
        assertEquals(6f, on20.reverbSeconds, 1e-6f)
        assertEquals(0.8f, on20.reverbWet, 1e-6f)
        assertEquals(1f, on20.reverbDry, 1e-6f)
        assertTrue(outgoingEffect(effects20, 0f).lfoPhaseSync)
    }

    // ---------------------------------------------------------------------------------------------
    // 10. Repeater carry-over and 2 ms splice (TahoeDsp27.updateRepeater + repeater block)
    // ---------------------------------------------------------------------------------------------

    @Test
    fun repeaterSpliceAtLoopWrapAndRateChangeCarryOverMatchTahoeDsp27() {
        val sampleRate = 48_000
        // 120 BPM, repeater rate index 3 -> REPEATER_BEATS[3] = 1 beat = 24 000 frames.
        val base = AutoMixEffectSettings(
            repeaterOn = true,
            repeaterRate = 3f,
            repeaterMix = 1f,
            beatsPerMinute = 120f,
        )

        // (a) 2 ms raised-cosine splice: loop buffer has an impulse at position 0 and zeros elsewhere.
        // xfadeSamples = min(loopLen/4, sr*0.002) = 96; at remain=48 the splice weight is 0.5, at
        // remain=1 it is ~1. Without the splice this whole tail plays silence until the next wrap.
        val spliceDsp = AutoMixEffectDsp()
        spliceDsp.configure(sampleRate, 1)
        spliceDsp.apply(base)
        val spliceOut = FloatArray(48_010) { index ->
            val input = if (index == 0) 1f else 0f
            spliceDsp.process(input, 0)
        }
        assertTrue(spliceOut[24_000] > 0.9f, "captured impulse replays at loop start")
        assertEquals(0.0, spliceOut[47_904].toDouble(), 1e-5, "no splice begins before the last 96 samples")
        // frame 24000 + position 23952, remain = 48 -> w = 0.5 -> 0.5 of loop start
        assertEquals(0.5, spliceOut[47_952].toDouble(), 0.03)
        // frame 24000 + position 23999, remain = 1 -> ~1.0 of loop start
        assertEquals(1.0, spliceOut[47_999].toDouble(), 0.02)

        // (b) Rate-change carry-over: capture a unique impulse at loop position 1000, play it once
        // (loop starts at frame 24000), then shrink the loop to rate 4 (12 000 frames) at frame
        // 25 000. Target keeps the buffer and repLoopPos %= newLen = 1000, so the impulse comes
        // back immediately; the old app behaviour cleared buffers and recaptured live silence.
        val carryDsp = AutoMixEffectDsp()
        carryDsp.configure(sampleRate, 1)
        carryDsp.apply(base)
        val carryOut = FloatArray(25_001)
        for (index in 0..25_000) {
            if (index == 25_000) carryDsp.apply(base.copy(repeaterRate = 4f))
            carryOut[index] = carryDsp.process(if (index == 1_000) 1f else 0f, 0)
        }
        assertTrue(carryOut[25_000] > 0.9f, "rate change must carry the captured buffer and loop position: " + carryOut[25_000])
    }

    // ---------------------------------------------------------------------------------------------
    // 11. Gater/flanger LFO always-advance (TahoeDsp27 L386-394 / L453-470)
    // ---------------------------------------------------------------------------------------------

    @Test
    fun gaterAndFlangerLfoPhasesAdvanceWhileTheEffectIsSwitchedOff() {
        val sampleRate = 48_000
        // Both styles that switch gater/flanger on mid-transition carry remixfx_lfo_phase_sync=1;
        // the target still advances gaterPhase/flangerPhase every frame, so at the switch-on frame
        // the phase equals the elapsed song time, not zero.
        // rate index 7 -> LFO_BEATS[7] = 1 beat = 24 000 frames at 120 BPM. After 6000 idle frames
        // the phase is pi/2 (sin = 1), so the gate at pw 0.5 is fully open (gain 1.0), not 0.5.
        val remixIdle = AutoMixEffectSettings(
            gaterOn = false,
            gaterRateHz = 7f,
            gaterDepth = 1f,
            gaterPulseWidth = 0.5f,
            flangerOn = false,
            flangerRate = 7f,
            flangerDepth = 1f,
            flangerCenter = 0f,
            flangerFeedback = 0f,
            flangerMix = 1f,
            beatsPerMinute = 120f,
            lfoPhaseSync = true,
        )

        val gaterDsp = AutoMixEffectDsp()
        gaterDsp.configure(sampleRate, 1)
        gaterDsp.apply(remixIdle)
        repeat(6_000) { gaterDsp.process(0f, 0) }
        gaterDsp.apply(remixIdle.copy(gaterOn = true))
        val gated = gaterDsp.process(1f, 0)
        assertEquals(1.0, gated.toDouble(), 1e-4, "gater phase at switch-on")

        // Flanger: at phase pi/2 and depth=1, centre=0, the tap is ~2.35 ms (113 samples) away, so
        // the first 50 samples after switching on are still silent and by 200 samples it passes.
        // A phase that starts at zero would use the ~0.6 ms tap and pass the step at sample 50.
        val flangerDsp = AutoMixEffectDsp()
        flangerDsp.configure(sampleRate, 1)
        flangerDsp.apply(remixIdle)
        repeat(6_000) { flangerDsp.process(0f, 0) }
        flangerDsp.apply(remixIdle.copy(flangerOn = true))
        val flangeOut = FloatArray(220) { flangerDsp.process(1f, 0) }
        assertTrue(abs(flangeOut[50]) < 0.01f, "flanger tap after phase advance must still be empty at +50: " + flangeOut[50])
        assertTrue(flangeOut[200] > 0.9f, "flanger tap after phase advance passes the step by +200: " + flangeOut[200])
    }

    // ---------------------------------------------------------------------------------------------
    // 12. Smart 33/44 reverb engine parameters (beta34 tables) and style 3/4/33/44 split
    // ---------------------------------------------------------------------------------------------

    @Test
    fun smartReverbEngineAndStateMatchStyles33And44() {
        // The Smart 33/44 engine replaces the JSON AUX_REVERB chain (bridge suppresses it). Target
        // beta34 tables: fixed post-step high 6 s / low 5 s / min 0.9 s / max 0.05 s / wet 100 /
        // gain 1 dB / seed 1, with only the send ramp 0 -> 0.75 over the first 2 s.
        val smart33 = KotlinSmartPcm(33, 48_000, 0.0, 5.0, 0.0, 5.0)
        val defaults33 = smart33.currentReverbSample.reverb
        assertEquals(6.0f, defaults33.highDecay, 1e-6f)
        assertEquals(5.0f, defaults33.lowDecay, 1e-6f)
        assertEquals(0.9f, defaults33.minimumDelay, 1e-6f)
        assertEquals(0.05f, defaults33.maximumDelay, 1e-6f)
        assertEquals(100.0f, defaults33.wetPercent, 1e-6f)
        assertEquals(1.0f, defaults33.gainDb, 1e-6f)
        assertEquals(1.0f, defaults33.seed, 1e-6f)
        assertEquals(0.75f, smart33.currentReverbSample.sendGain, 1e-6f)
        assertEquals(1.0f, smart33.currentReverbSample.returnGain, 1e-6f)
        assertEquals(0.0f, smart33.sendGainAt(0.0), 1e-6f)
        assertEquals(0.375f, smart33.sendGainAt(1.0), 1e-6f)
        assertEquals(0.75f, smart33.sendGainAt(2.0), 1e-6f)
        assertEquals(0.75f, smart33.sendGainAt(4.0), 1e-6f)
        // 33 and 44 use the same outgoing reverb; 44 adds the incoming 2 s ring-in in the bridge.
        val smart44 = KotlinSmartPcm(44, 48_000, 0.0, 5.0, 0.0, 5.0)
        assertEquals(6.0f, smart44.currentReverbSample.reverb.highDecay, 1e-6f)
        assertEquals(0.75f, smart44.sendGainAt(2.0), 1e-6f)

        // Smart PCM is armed only for 33/44: 3/4 are plain overlap / ring-in with no reverb.
        val state = AutoMixSmartState()
        for (id in listOf(3, 4)) {
            state.activate(id, 0.0, 5.0, 0.0, 5.0)
            assertFalse(state.active, "style $id must not arm Smart PCM")
        }
        for (id in listOf(33, 44)) {
            state.activate(id, 0.0, 5.0, 0.0, 5.0)
            assertTrue(state.active, "style $id must arm Smart PCM")
        }

        // Style 3 carries no outgoing/incoming instructions; style 4's only automation is its 2 s
        // incoming out_gain ring-in; 33/44 add AUX_REVERB + SEND_MIXER/RECEIVE_MIXER.
        assertTrue(style(3).outgoing.isEmpty() && style(3).incoming.isEmpty())
        assertTrue(style(4).outgoing.isEmpty())
        assertEquals(1, style(4).incoming.size)
        assertEquals("RECEIVE_MIXER", style(4).incoming.single().name)
        assertEquals("out_gain", style(4).incoming.single().automations.single().parameterId)
        assertTrue(style(33).incoming.isEmpty())
        assertEquals("RECEIVE_MIXER", style(44).incoming.single().name)
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    /**
     * Styles 17-20 carry a REMIX_FX incoming lane with only remixfx_beats_per_minute (and style 18
     * lfo_phase_sync). Nothing in that lane is an active effect: every remix switch, delay and wet
     * branch track must be absent, and the sampled settings must be a dry pass-through.
     */
    private fun assertIncomingRemixIsInert(effects: AutoMixStyleEffects, label: String) {
        val lane = effects.incoming
        assertNull(lane.delayDryWet, "$label incoming delayDryWet")
        assertNull(lane.delayTime, "$label incoming delayTime")
        assertNull(lane.wetGain, "$label incoming wetGain")
        assertNull(lane.repeaterOn, "$label incoming repeaterOn")
        assertNull(lane.flangerOn, "$label incoming flangerOn")
        assertNull(lane.gaterOn, "$label incoming gaterOn")
        assertNull(lane.reverbOn, "$label incoming reverbOn")
        assertNull(lane.auxReverbDryWet, "$label incoming auxReverbDryWet")
        assertFalse(lane.isEmpty, "$label incoming lane should not be empty")
        val sampled = autoMixEffectAt(0.5f, effects, lane) ?: error("$label incoming should sample")
        assertFalse(sampled.repeaterOn)
        assertFalse(sampled.flangerOn)
        assertFalse(sampled.gaterOn)
        assertFalse(sampled.reverbOn)
        assertEquals(1f, sampled.dryGain, 1e-6f)
        assertEquals(0f, sampled.wetGain, 1e-6f)
        assertEquals(0f, sampled.delayDryWet, 1e-6f)
        assertEquals(120f, sampled.beatsPerMinute, 1e-6f)
    }

    private fun assertWindow(
        label: String,
        transition: PlannedTransition,
        outStart: Int,
        outEnd: Int,
        inStart: Int,
        inEnd: Int,
    ) {
        assertEquals(outStart, transition.outgoing.firstIndex, "$label outgoing.firstIndex")
        assertEquals(outEnd, transition.outgoing.lastIndex, "$label outgoing.lastIndex")
        assertEquals(inStart, transition.incoming.firstIndex, "$label incoming.firstIndex")
        assertEquals(inEnd, transition.incoming.lastIndex, "$label incoming.lastIndex")
    }

    private fun song(
        durationSeconds: Double = 120.0,
        bpm: Double = 120.0,
        boundaries: Set<Int>? = null,
    ): TransitionInfo {
        val barSeconds = 60.0 / bpm * 4.0
        val barCount = (durationSeconds / barSeconds).toInt()
        val sectionBars = boundaries ?: (0..barCount).filter { it % 8 == 0 }.toSet()
        val downbeats = (0..barCount).map { index ->
            Downbeat(
                time = index * barSeconds,
                barIndex = index,
                sectionBoundary = index in sectionBars,
            )
        }
        val beats = (0 until (durationSeconds / (barSeconds / 4.0)).toInt()).map { index ->
            Beat(time = index * barSeconds / 4.0, index = index)
        }
        return TransitionInfo(
            beats = beats,
            downbeats = downbeats,
            phrases = listOf(Phrase(0.0, durationSeconds, 0)),
            sections = emptyList(),
            beatStabilityMap = listOf(StableRange(0.0, durationSeconds)),
            averageTempo = bpm,
            beatsPerBar = 4,
            expectedStereoDuration = durationSeconds,
            tempoSegments = listOf(TempoSegment(0.0, durationSeconds, bpm)),
        )
    }

    private fun plannerInput(
        outgoingGenre: Int,
        incomingGenre: Int = outgoingGenre,
        tonalityTag: Int = 1,
        outgoing: TransitionInfo = song(),
        incoming: TransitionInfo = song(),
    ): PlannerInput = PlannerInput(
        outgoing = outgoing,
        incoming = incoming,
        outgoingGenres = setOf(outgoingGenre),
        incomingGenres = setOf(incomingGenre),
        tonalityTag = tonalityTag,
    )
}
