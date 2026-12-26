package dev.amautomix.automix.planner

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ScorerTest {
    private val tolerance = 1e-12
    private val scorer = Scorer(TonalityGate.REQUIRE_POSITIVE)

    @Test
    fun hiphopFamilyUsesBaseOneHundredAndUnknownStylesAreUnscored() {
        // 15/18 -> 100.0 (dig-scoring.md §7)
        assertEquals(100.0, scorer.score(15, false, 1.0, 0.0, 1), tolerance)
        assertEquals(75.0, scorer.score(15, true, 1.0, 0.0, 1), tolerance)
        // styles outside the beat-matched families are not scored here
        assertEquals(0.0, scorer.score(1, false, 1.0, 0.0, 1), tolerance)
    }

    @Test
    fun styleNineFactorsIncludeMatchedBarsEligibilityCrossing() {
        // am_apple_style9_score: base 15.0 (And-Mix tempo_relationship.c)
        assertEquals(15.0, scorer.score(9, false, 1.0, 0.0, 1), tolerance)
        // matched_bars <= 7 -> zero (0x2c0b70ef8)
        assertEquals(0.0, scorer.score(9, false, 1.0, 0.0, 1, matchedBars = 7), tolerance)
        assertEquals(15.0, scorer.score(9, false, 1.0, 0.0, 1, matchedBars = 8), tolerance)
        // crossing zeroes the score
        assertEquals(0.0, scorer.score(9, false, 1.0, 0.0, 1, crossing = true), tolerance)
        // tonality gate (tag 0) zeroes the score
        assertEquals(0.0, scorer.score(9, false, 1.0, 0.0, 0), tolerance)
    }

    @Test
    fun styleEightAndTwelveUseBaseTenWithBarAndMatchedFactors() {
        // am_apple_style8_score: 10 * (bar_count / 8) -> 20 with 16 incoming bars
        assertEquals(10.0, scorer.score(8, false, 1.0, 0.0, 1), tolerance)
        assertEquals(20.0, scorer.score(8, false, 1.0, 0.0, 1, barCount = 16), tolerance)
        // am_apple_style12_score: base 10.0 * matched_bars > 7
        assertEquals(10.0, scorer.score(12, false, null, 0.0, 1), tolerance)
        assertEquals(0.0, scorer.score(12, false, null, 0.0, 1, matchedBars = 7), tolerance)
    }

    @Test
    fun styleNineIsTonalityGatedByDefault() {
        // dig-scoring.md §8.2: style 9 carries the F2 tonality result as a 0/1 factor.
        assertEquals(15.0, scorer.score(9, false, 1.0, 0.0, 1), tolerance)
        assertEquals(0.0, scorer.score(9, false, 1.0, 0.0, 0), tolerance)
        // styles 8 / 12 have no tonality constraint
        assertEquals(10.0, scorer.score(8, false, 1.0, 0.0, 0), tolerance)
        assertEquals(10.0, scorer.score(12, false, null, 0.0, 0), tolerance)
    }

    @Test
    fun barFactorFollowsRelationshipTable() {
        assertEquals(1.0, scorer.barFactor(32, 8, 1), tolerance)   // 32 beats / 4 = 8 bars / 8
        assertEquals(0.5, scorer.barFactor(32, 8, 0), tolerance)   // relationship 0 -> x0.5
        assertEquals(2.0, scorer.barFactor(32, 8, 2), tolerance)   // relationship 2 -> x2
        assertEquals(0.5, scorer.barFactor(32, 16, 1), tolerance) // targetBars 16: (32/4)/16
    }

    @Test
    fun styleSeventeenFactorModel() {
        // 75 * [tempo=1, tonality=1, vocals=1, loudness=0.8] + 0.001*2
        assertEquals(60.002, scorer.score(17, false, 0.8, 2.0, 1), tolerance)
        // vocals factor 0.75 applies on iOS (dig-scoring.md §3.4)
        assertEquals(56.25, scorer.score(17, true, null, 0.0, 1), tolerance)
        assertEquals(0.0, scorer.score(17, false, 0.8, 2.0, 0), tolerance)
        // tempo factor 0 zeroes the score
        assertEquals(0.0, scorer.score(17, false, 0.8, 2.0, 1, tempoCompatible = false), tolerance)
    }

    @Test
    fun baseTableFollowsIosBinary() {
        // And-Mix apple-schedule: styles 8/12 base 10.0, style 9 base 15.0 (the rest unchanged)
        assertEquals(10.0, scorer.baseOf(8), tolerance)
        assertEquals(15.0, scorer.baseOf(9), tolerance)
        assertEquals(10.0, scorer.baseOf(12), tolerance)
        assertEquals(75.0, scorer.baseOf(17), tolerance)
        assertEquals(17.0, scorer.baseOf(19), tolerance)
        assertEquals(100.0, scorer.baseOf(15), tolerance)
        assertEquals(100.0, scorer.baseOf(18), tolerance)
        assertEquals(50.0, scorer.baseOf(16), tolerance)
        assertEquals(50.0, scorer.baseOf(20), tolerance)
    }

    @Test
    fun styleNineteenUsesVocalsOnly() {
        assertEquals(12.748, scorer.score(19, true, 0.1, -2.0, 0), tolerance)
        assertEquals(17.0, scorer.score(19, false, 0.1, 0.0, 0), tolerance)
    }

    @Test
    fun negativeProductSkipsEndpointBonus() {
        // style 15 has base 100.0; loudness -1 -> product -100, no +0.001*overlap
        assertEquals(-100.0, scorer.score(15, false, -1.0, 5.0, 1), tolerance)
    }

    @Test
    fun candidateBarsFollowsTheNativeScaleTable() {
        val same = scorer.candidateBars(16, 16, 1)
        assertTrue(same.matchingEightBars)
        assertEquals(16, same.barCount)
        assertEquals(1.0, same.scaledRatio, tolerance)
        val half = scorer.candidateBars(16, 16, 0)   // relationship 0: incoming / 2
        assertEquals(8, half.barCount)
        assertEquals(0.5, half.scaledRatio, tolerance)
        assertTrue(half.matchingEightBars)
        val doubled = scorer.candidateBars(16, 16, 2) // relationship 2: incoming * 2
        assertEquals(32, doubled.barCount)
        assertEquals(2.0, doubled.scaledRatio, tolerance)
        assertFalse(scorer.candidateBars(16, 8, 0).matchingEightBars) // 8 -> 4 bars
    }

    // ---- macOS 26B131 (27.2.1) scoring, TahoePlanner27.scoreStyle27 ----

    private val scorer27 = Scorer(TonalityGate.REQUIRE_POSITIVE, core = PlannerCore.CORE27)

    @Test
    fun core27BaseTableFollows26B131() {
        // TahoePlanner27.scoreStyle27: 8/12 -> 20, 9 -> 50, Hip-Hop 100, Pop 50.
        assertEquals(20.0, scorer27.baseOf(8), tolerance)
        assertEquals(50.0, scorer27.baseOf(9), tolerance)
        assertEquals(20.0, scorer27.baseOf(12), tolerance)
        assertEquals(100.0, scorer27.baseOf(15), tolerance)
        assertEquals(100.0, scorer27.baseOf(18), tolerance)
        assertEquals(50.0, scorer27.baseOf(16), tolerance)
        assertEquals(50.0, scorer27.baseOf(20), tolerance)
        assertEquals(75.0, scorer27.baseOf(17), tolerance)
        assertEquals(17.0, scorer27.baseOf(19), tolerance)
        assertEquals(0.0, scorer27.baseOf(1), tolerance)
    }

    @Test
    fun core27ScoreIsBaseVocalsLoudnessPlusEndpoint() {
        // 26B131 combineScore: base * vocals * loudness + 0.001 * endpoint when positive.
        assertEquals(20.0, scorer27.score(8, false, 1.0, 0.0, 1), tolerance)
        assertEquals(16.002, scorer27.score(8, false, 0.8, 2.0, 1), tolerance)
        assertEquals(30.002, scorer27.score(9, true, 0.8, 2.0, 1), tolerance) // 50 * 0.75 * 0.8 + 0.002
        assertEquals(20.0, scorer27.score(12, false, null, 0.0, 1), tolerance)
        assertEquals(100.0, scorer27.score(15, false, 1.0, 0.0, 1), tolerance)
        assertEquals(75.0, scorer27.score(18, true, 1.0, 0.0, 1), tolerance)
        assertEquals(25.0, scorer27.score(16, false, 0.5, 0.0, 1), tolerance)
        assertEquals(50.0, scorer27.score(20, false, 1.0, 0.0, 1), tolerance)
        // the endpoint term is added only while the product is positive
        assertEquals(0.0, scorer27.score(8, false, 0.0, 5.0, 1), tolerance)
        assertEquals(-20.0, scorer27.score(8, false, -1.0, 5.0, 1), tolerance)
        // styles outside the beat-matched scorer stay unscored
        assertEquals(0.0, scorer27.score(1, false, 1.0, 0.0, 1), tolerance)
    }

    @Test
    fun core27EnforcesStyleSpecificMatchedBarsAndCrossing() {
        // Matched bars, vocal crossing, bar count and tempo are gates in 26B131, not score factors.
        assertEquals(
            20.0,
            scorer27.score(
                8, false, 1.0, 0.0, 1,
                tempoCompatible = false, matchedBars = 1, crossing = true, barCount = 16
            ),
            tolerance
        )
        assertEquals(
            0.0,
            scorer27.score(
                9, false, 1.0, 0.0, 1,
                tempoCompatible = false, matchedBars = 7, crossing = true, barCount = 16
            ),
            tolerance
        )
        assertEquals(
            0.0,
            scorer27.score(
                12, false, 1.0, 0.0, 1,
                tempoCompatible = false, matchedBars = 7, crossing = true, barCount = 16
            ),
            tolerance
        )
        // contrast: the CORE26 scorer zeroes style 9 on crossing / matched_bars <= 7
        assertEquals(0.0, scorer.score(9, false, 1.0, 0.0, 1, crossing = true), tolerance)
        assertEquals(0.0, scorer.score(9, false, 1.0, 0.0, 1, matchedBars = 7), tolerance)
    }

    @Test
    fun core27TonalityGatesStylesNineAndSeventeen() {
        assertEquals(0.0, scorer27.score(9, false, 1.0, 0.0, 0), tolerance)
        assertEquals(50.0, scorer27.score(9, false, 1.0, 0.0, 1), tolerance)
        assertEquals(0.0, scorer27.score(17, false, 0.8, 2.0, 0), tolerance)
        assertEquals(60.002, scorer27.score(17, false, 0.8, 2.0, 2), tolerance)
        // 8 / 12 / 19 carry no tonality constraint
        assertEquals(20.0, scorer27.score(8, false, 1.0, 0.0, 0), tolerance)
        assertEquals(20.0, scorer27.score(12, false, 1.0, 0.0, 0), tolerance)
        assertEquals(17.0, scorer27.score(19, false, 1.0, 0.0, 0), tolerance)
    }

    @Test
    fun core27StyleSeventeenUsesLoudnessOnlyAndStyleNineteenUsesVocalsOnly() {
        // style 17: 75 * loudness + endpoint, leading vocals ignored
        assertEquals(60.002, scorer27.score(17, true, 0.8, 2.0, 2), tolerance)
        assertEquals(75.0, scorer27.score(17, false, null, 0.0, 2), tolerance)
        // contrast: CORE26 style 17 multiplies the 0.75 vocal factor
        assertEquals(45.002, scorer.score(17, true, 0.8, 2.0, 1), tolerance)
        // style 19: 17 * (leadingVocals ? 0.75 : 1.0) + endpoint, loudness and tempo ignored
        assertEquals(12.748, scorer27.score(19, true, 0.1, -2.0, 0), tolerance)
        assertEquals(17.0, scorer27.score(19, false, 0.1, 0.0, 0), tolerance)
        assertEquals(17.0, scorer27.score(19, false, 0.1, 0.0, 1, tempoCompatible = false), tolerance)
        // contrast: CORE26 style 19 still applies the tempo factor in the score
        assertEquals(0.0, scorer.score(19, false, 0.1, 0.0, 1, tempoCompatible = false), tolerance)
    }

    @Test
    fun styleNineAcceptsMelodicnessEligibilityWhenTheKeyGateFails() {
        // 25G83 TahoeMusicalInput.eligibleWith: compatible key OR melodicness outside [0.25,1].
        // The raw tag is 0 (incompatible/missing), but the planner supplied musicEligible=true.
        assertEquals(15.0, scorer.score(9, false, 1.0, 0.0, 0, musicEligible = true), tolerance)
        assertEquals(0.0, scorer.score(9, false, 1.0, 0.0, 0, musicEligible = false), tolerance)
    }

    @Test
    fun core27IgnoresTheInjectableTonalityGateAndUsesTheRawTag() {
        val permissive = Scorer(TonalityGate { true }, core = PlannerCore.CORE27)
        assertEquals(0.0, permissive.score(9, false, 1.0, 0.0, 0), tolerance)
        assertEquals(0.0, permissive.score(17, false, 1.0, 0.0, 0), tolerance)
        assertEquals(50.0, permissive.score(9, false, 1.0, 0.0, 1), tolerance)
    }
}
