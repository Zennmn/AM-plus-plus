package dev.amautomix.automix.planner

import dev.amautomix.automix.model.Beat
import dev.amautomix.automix.model.Downbeat
import dev.amautomix.automix.model.LoudnessSample
import dev.amautomix.automix.model.Section
import dev.amautomix.automix.model.TransitionInfo
import dev.amautomix.automix.planner.SmartCrossFadePlanner.AfterPlacement
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Smart Cross-Fade styles 3/33/4/44, ported from And-Mix TahoeSmartCrossFade and the Smart
 * candidate branch of TransitionDiagnostics.probeLoudnessRegions (25G83).
 *
 * Synthetic defaults: outgoing last section [30, 40] at -10 dB with a tail after 40 s; incoming
 * first section [0, 10]. A -20 dB tail is 10 dB below the section (a falling outgoing trend); a
 * flat -20 dB incoming curve gives the neutral tag 0x80; a -20 dB sample at 0 followed by -5 dB
 * gives a +13.6 dB rise (consistent -> incoming tag 0).
 */
class SmartCrossFadePlannerTest {
    private val tolerance = 1e-12

    private fun uniform(
        start: Double,
        end: Double,
        step: Double,
        level: Double
    ): List<LoudnessSample> {
        val result = ArrayList<LoudnessSample>()
        var time = start
        while (time <= end + 1e-9) {
            result.add(LoudnessSample(level, time))
            time += step
        }
        return result
    }

    private fun samples(vararg points: Pair<Double, Double>): List<LoudnessSample> =
        points.map { (time, level) -> LoudnessSample(level, time) }

    private fun track(
        duration: Double,
        sections: List<Pair<Double, Double>>,
        downbeats: List<Double> = emptyList(),
        beats: List<Double> = emptyList()
    ): TransitionInfo = TransitionInfo(
        beats = beats.mapIndexed { index, time -> Beat(time = time, index = index) },
        downbeats = downbeats.mapIndexed { index, time -> Downbeat(time = time, barIndex = index) },
        sections = sections.mapIndexed { index, (start, end) -> Section(start, end, index) },
        expectedStereoDuration = duration
    )

    private fun outgoingTrack(duration: Double = 50.0): TransitionInfo =
        track(duration, listOf(0.0 to 30.0, 30.0 to 40.0))

    private fun incomingTrack(duration: Double = 20.0): TransitionInfo =
        track(duration, listOf(0.0 to 10.0, 10.0 to 20.0))

    /**
     * Target providerComplete requires a known current position: catalogProjection is UNKNOWN
     * without outgoingUs and only an ALLOWED projection arms Smart (stage2 5345-5349, 5367,
     * 5412). Tests that exercise region/score logic therefore pass a current position of 0 s
     * (the target's natural late-to-early placement); placement tests override it explicitly.
     */
    private fun planForTest(
        outgoing: TransitionInfo,
        outgoingLoudness: List<LoudnessSample>,
        outgoingDurationSeconds: Double,
        incoming: TransitionInfo,
        incomingLoudness: List<LoudnessSample>,
        incomingDurationSeconds: Double,
        currentOutgoingPositionSeconds: Double? = 0.0,
        lateToEarly: Boolean = true,
        observedOutgoingDurationSeconds: Double? = null,
        observedIncomingDurationSeconds: Double? = null,
    ): SmartCrossFadeDecision? = SmartCrossFadePlanner.plan(
        outgoing = outgoing,
        outgoingLoudness = outgoingLoudness,
        outgoingDurationSeconds = outgoingDurationSeconds,
        incoming = incoming,
        incomingLoudness = incomingLoudness,
        incomingDurationSeconds = incomingDurationSeconds,
        currentOutgoingPositionSeconds = currentOutgoingPositionSeconds,
        lateToEarly = lateToEarly,
        observedOutgoingDurationSeconds = observedOutgoingDurationSeconds,
        observedIncomingDurationSeconds = observedIncomingDurationSeconds,
    )

    /** 50 s outgoing with a 10 s non-silent tail at -20 dB: falling trend, 10 s run, stable 0 s. */
    private fun longTailOutgoing(): List<LoudnessSample> =
        uniform(0.0, 39.0, 1.0, -10.0) + uniform(40.0, 50.0, 1.0, -20.0)

    /**
     * 50 s outgoing: 4 s of -20 dB tail then -60 dB -> 4 s non-silent run and a 4 s stable prefix
     * (the smoothed tail starts fading at 44 s, which moves the Smart region to [44, 50]).
     */
    private fun shortTailOutgoing(): List<LoudnessSample> =
        uniform(0.0, 39.0, 1.0, -10.0) +
            uniform(40.0, 44.0, 1.0, -20.0) +
            uniform(45.0, 50.0, 1.0, -60.0)

    /** First incoming section [0, 10]: -20 dB at 0 then -5 dB -> strong consistent rise -> tag 0. */
    private fun risingIncoming(): List<LoudnessSample> =
        listOf(LoudnessSample(-20.0, 0.0)) + uniform(1.0, 20.0, 1.0, -5.0)

    /** Flat -20 dB incoming curve -> neutral tag 0x80 and non-silent start 0. */
    private fun neutralIncoming(): List<LoudnessSample> = uniform(0.0, 20.0, 1.0, -20.0)

    /** First incoming section [0, 10]: -10 dB at 0 then -30 dB -> strong consistent fall -> 0x42. */
    private fun fallingIncoming(): List<LoudnessSample> =
        listOf(LoudnessSample(-10.0, 0.0)) + uniform(1.0, 20.0, 1.0, -30.0)

    @Test
    fun constantsMatchTheTarget() {
        assertEquals(1.0, SmartCrossFadePlanner.WINDOW_SECONDS, tolerance)
        assertEquals(-30.0, SmartCrossFadePlanner.MIN_AVG_LOUDNESS, tolerance)
        assertEquals(1.0, SmartCrossFadePlanner.MAX_FADE_RATE, tolerance)
        assertEquals(6.0, SmartCrossFadePlanner.TREND_DELTA_DB, tolerance)
        assertEquals(1.0, SmartCrossFadePlanner.TREND_DEADBAND_DB, tolerance)
        assertEquals(0x80, SmartCrossFadePlanner.TREND_NEUTRAL)
        assertEquals(0xFE, SmartCrossFadePlanner.TREND_UNAVAILABLE)
        assertEquals(5.0, SmartCrossFadePlanner.MAX_OUTGOING_SECONDS, tolerance)
        assertEquals(5.0, SmartCrossFadePlanner.LONG_TAIL_SECONDS, tolerance)
        assertEquals(2.0, SmartCrossFadePlanner.MIN_TRUNCATED_SECONDS, tolerance)
        assertEquals(3.0, SmartCrossFadePlanner.BASE_STYLE_SCORE, tolerance)
        assertEquals(0.001, SmartCrossFadePlanner.END_TIME_SCORE_WEIGHT, tolerance)
    }

    // ---- style choice: 3 vs 33 (tail length), 3/33 vs 4/44 (incoming tag) ----

    @Test
    fun aLongOutgoingTailAndIncomingTagZeroSelectStyle3() {
        val decision = planForTest(
            outgoing = outgoingTrack(),
            outgoingLoudness = longTailOutgoing(),
            outgoingDurationSeconds = 50.0,
            incoming = incomingTrack(),
            incomingLoudness = risingIncoming(),
            incomingDurationSeconds = 20.0
        )
        assertNotNull(decision)
        decision!!
        assertEquals(3, decision.styleId)
        assertEquals(0, decision.incomingTag)
        assertEquals(10.0, decision.outgoingNonSilentSeconds, tolerance)
        assertEquals(3.04, decision.score, tolerance)
        assertEquals(SmartCrossFadeRegions(40.0, 50.0, 0.0, 10.0), decision.regions)
    }

    @Test
    fun aShortOutgoingTailSelectsStyle33EvenWhenTheTrendStillFalls() {
        val decision = planForTest(
            outgoingTrack(), shortTailOutgoing(), 50.0,
            incomingTrack(), risingIncoming(), 20.0
        )!!
        assertEquals(33, decision.styleId)
        assertEquals(0, decision.incomingTag)
        assertEquals(4.0, decision.outgoingNonSilentSeconds, tolerance)
        assertEquals(3.044, decision.score, tolerance)
        assertEquals(SmartCrossFadeRegions(44.0, 50.0, 0.0, 6.0), decision.regions)
        assertEquals(
            0x42,
            SmartCrossFadePlanner.sectionTrendTag(shortTailOutgoing(), Section(30.0, 40.0), true)
        )
    }

    @Test
    fun aNonZeroIncomingTrendSelectsStyle4Or44ByTheOutgoingTailLength() {
        val long = planForTest(
            outgoingTrack(), longTailOutgoing(), 50.0,
            incomingTrack(), neutralIncoming(), 20.0
        )!!
        assertEquals(4, long.styleId)
        assertEquals(SmartCrossFadePlanner.TREND_NEUTRAL, long.incomingTag)
        assertEquals(3.04, long.score, tolerance)
        assertEquals(SmartCrossFadeRegions(40.0, 50.0, 0.0, 10.0), long.regions)

        val short = planForTest(
            outgoingTrack(), shortTailOutgoing(), 50.0,
            incomingTrack(), neutralIncoming(), 20.0
        )!!
        assertEquals(44, short.styleId)
        assertEquals(SmartCrossFadePlanner.TREND_NEUTRAL, short.incomingTag)
        assertEquals(3.044, short.score, tolerance)
        assertEquals(SmartCrossFadeRegions(44.0, 50.0, 0.0, 6.0), short.regions)

        // A falling incoming tag is also non-zero -> 4 (the long outgoing tail wins).
        val falling = planForTest(
            outgoingTrack(), longTailOutgoing(), 50.0,
            incomingTrack(), fallingIncoming(), 20.0
        )!!
        assertEquals(4, falling.styleId)
        assertEquals(0x42, falling.incomingTag)
    }

    @Test
    fun anExactlyFiveSecondNonSilentRunIsALongTail() {
        // Raw tail: 6 s at -20 dB (40..45 s) then -60 dB. The smoothed tail starts fading at
        // 45 s -> stable 5 s, region [45, 50]; the 5.0 s non-silent run uses the inclusive >= 5 s
        // threshold -> style 3 rather than 33.
        val outgoingLoudness = uniform(0.0, 39.0, 1.0, -10.0) +
            uniform(40.0, 45.0, 1.0, -20.0) +
            uniform(46.0, 50.0, 1.0, -60.0)
        val decision = planForTest(
            outgoingTrack(), outgoingLoudness, 50.0,
            incomingTrack(), risingIncoming(), 20.0
        )!!
        assertEquals(5.0, SmartCrossFadePlanner.outgoingNonSilentDuration(outgoingLoudness, 40.0), tolerance)
        assertEquals(
            5.0,
            SmartCrossFadePlanner.outgoingStableDuration(outgoingLoudness, Section(30.0, 40.0)),
            tolerance
        )
        assertEquals(3, decision.styleId)
        assertEquals(0, decision.incomingTag)
        assertEquals(5.0, decision.outgoingNonSilentSeconds, tolerance)
        assertEquals(SmartCrossFadeRegions(45.0, 50.0, 0.0, 5.0), decision.regions)
        assertEquals(3.045, decision.score, tolerance)
    }

    @Test
    fun preferredStyleFollowsTheIncomingTrendCodeAndOutgoingTailLength() {
        // Only incoming tag 0 selects 3/33; the reference code returns 0 for a strong consistent rise.
        assertEquals(3, SmartCrossFadePlanner.preferredStyleFromTrend(0, 5.0))
        assertEquals(33, SmartCrossFadePlanner.preferredStyleFromTrend(0, 4.999))
        assertEquals(33, SmartCrossFadePlanner.preferredStyleFromTrend(0, 0.0))
        // Every non-zero code selects 4/44: neutral, unavailable, falling and inconsistent-rise bits.
        for (tag in listOf(
            SmartCrossFadePlanner.TREND_NEUTRAL,
            SmartCrossFadePlanner.TREND_UNAVAILABLE,
            0x41,
            0x42,
            1,
            2
        )) {
            assertEquals(4, SmartCrossFadePlanner.preferredStyleFromTrend(tag, 5.0))
            assertEquals(44, SmartCrossFadePlanner.preferredStyleFromTrend(tag, 4.999))
        }
    }

    @Test
    fun lateToEarlyFlagOnlyControlsTheEndpointTerm() {
        val withEndpoint = planForTest(
            outgoingTrack(), longTailOutgoing(), 50.0,
            incomingTrack(), risingIncoming(), 20.0
        )!!
        val withoutEndpoint = planForTest(
            outgoingTrack(), longTailOutgoing(), 50.0,
            incomingTrack(), risingIncoming(), 20.0,
            lateToEarly = false
        )!!
        assertEquals(3, withoutEndpoint.styleId)
        assertEquals(3.0, withoutEndpoint.score, tolerance)
        assertEquals(SmartCrossFadeRegions(40.0, 50.0, 0.0, 10.0), withoutEndpoint.regions)
        assertEquals(3.04, withEndpoint.score, tolerance)
    }

    @Test
    fun planSortsLoudnessSamplesBySongTime() {
        val decision = planForTest(
            outgoingTrack(), longTailOutgoing().reversed(), 50.0,
            incomingTrack(), risingIncoming().reversed(), 20.0
        )!!
        assertEquals(3, decision.styleId)
        assertEquals(3.04, decision.score, tolerance)
        assertEquals(SmartCrossFadeRegions(40.0, 50.0, 0.0, 10.0), decision.regions)
        assertEquals(10.0, decision.outgoingNonSilentSeconds, tolerance)
    }

    // ---- section trend tags and consistency bit ----

    @Test
    fun incomingTrendCodesAndConsistencyBitMatchTheReference() {
        val section = Section(10.0, 20.0)

        // Consistent strong rise: head 0..10 at -30 dB, section 11..20 at -10 dB -> delta +18.2 dB.
        val consistentRise = uniform(0.0, 10.0, 1.0, -30.0) + uniform(11.0, 20.0, 1.0, -10.0)
        assertEquals(0, SmartCrossFadePlanner.sectionTrendTag(consistentRise, section, false))
        assertTrue(SmartCrossFadePlanner.acceptsSectionTrend(consistentRise, section, false))

        // Alternating head: two direction changes -> inconsistent -> consistency bit 1 (rise tag 1).
        val inconsistentRise = samples(
            0.0 to -40.0, 1.0 to -10.0, 2.0 to -40.0, 3.0 to -10.0, 4.0 to -40.0, 5.0 to -10.0,
            6.0 to -40.0, 7.0 to -10.0, 8.0 to -40.0, 9.0 to -10.0, 10.0 to -40.0
        ) + uniform(11.0, 20.0, 1.0, -10.0)
        assertEquals(1, SmartCrossFadePlanner.sectionTrendTag(inconsistentRise, section, false))

        // Flat -20 dB -> neutral 0x80.
        assertEquals(
            SmartCrossFadePlanner.TREND_NEUTRAL,
            SmartCrossFadePlanner.sectionTrendTag(uniform(0.0, 20.0, 1.0, -20.0), section, false)
        )

        // Strong falls: consistent -> 0x42, alternating head -> 0x41.
        val consistentFall = uniform(0.0, 10.0, 1.0, -10.0) + uniform(11.0, 20.0, 1.0, -30.0)
        assertEquals(0x42, SmartCrossFadePlanner.sectionTrendTag(consistentFall, section, false))
        val inconsistentFall = samples(
            0.0 to -10.0, 1.0 to -20.0, 2.0 to -10.0, 3.0 to -20.0, 4.0 to -10.0, 5.0 to -20.0,
            6.0 to -10.0, 7.0 to -20.0, 8.0 to -10.0, 9.0 to -20.0, 10.0 to -10.0
        ) + uniform(11.0, 20.0, 1.0, -30.0)
        assertEquals(0x41, SmartCrossFadePlanner.sectionTrendTag(inconsistentFall, section, false))

        // 0xFE paths: empty map, no section samples, and no head sample (section starts at 0 but
        // the first loudness sample is at 1 s).
        assertEquals(
            SmartCrossFadePlanner.TREND_UNAVAILABLE,
            SmartCrossFadePlanner.sectionTrendTag(emptyList(), section, false)
        )
        assertEquals(
            SmartCrossFadePlanner.TREND_UNAVAILABLE,
            SmartCrossFadePlanner.sectionTrendTag(
                uniform(0.0, 30.0, 1.0, -20.0), Section(40.0, 50.0), false
            )
        )
        assertEquals(
            SmartCrossFadePlanner.TREND_UNAVAILABLE,
            SmartCrossFadePlanner.sectionTrendTag(
                uniform(1.0, 20.0, 1.0, -20.0), Section(0.0, 10.0), false
            )
        )

        // 1 dB deadband: inside it the bit is 1 regardless of sign and consistency.
        assertEquals(1, SmartCrossFadePlanner.consistencyBit(-0.5, consistent = true))
        assertEquals(1, SmartCrossFadePlanner.consistencyBit(0.5, consistent = false))
        // Consistent signs: fall -> 2, rise -> 0; inconsistent outside the deadband -> 1.
        assertEquals(2, SmartCrossFadePlanner.consistencyBit(-6.0, consistent = true))
        assertEquals(2, SmartCrossFadePlanner.consistencyBit(-1.0, consistent = true))
        assertEquals(0, SmartCrossFadePlanner.consistencyBit(6.0, consistent = true))
        assertEquals(0, SmartCrossFadePlanner.consistencyBit(1.0, consistent = true))
        assertEquals(1, SmartCrossFadePlanner.consistencyBit(-6.0, consistent = false))
        assertEquals(1, SmartCrossFadePlanner.consistencyBit(6.0, consistent = false))
    }

    @Test
    fun outgoingSectionTrendRequiresAStrongFallAndATail() {
        val section = Section(30.0, 40.0)
        val falling = uniform(30.0, 39.0, 1.0, -10.0) + uniform(40.0, 50.0, 1.0, -20.0)
        assertEquals(0x42, SmartCrossFadePlanner.sectionTrendTag(falling, section, true))
        assertTrue(SmartCrossFadePlanner.acceptsSectionTrend(falling, section, true))

        // Alternating tail: two direction changes -> consistency bit 1 (0x41), still a fall.
        val inconsistent = uniform(30.0, 39.0, 1.0, -10.0) + samples(
            40.0 to -10.0, 41.0 to -30.0, 42.0 to -10.0, 43.0 to -30.0, 44.0 to -10.0,
            45.0 to -30.0, 46.0 to -10.0, 47.0 to -30.0, 48.0 to -10.0, 49.0 to -30.0,
            50.0 to -10.0
        )
        assertEquals(0x41, SmartCrossFadePlanner.sectionTrendTag(inconsistent, section, true))
        assertTrue(SmartCrossFadePlanner.acceptsSectionTrend(inconsistent, section, true))

        // A sample exactly at the section end belongs to the tail; without a tail sample there
        // is no fall (tailStart == count -> -1).
        assertEquals(
            0x42,
            SmartCrossFadePlanner.sectionTrendTag(
                uniform(30.0, 39.0, 1.0, -10.0) + listOf(LoudnessSample(-20.0, 40.0)),
                section,
                true
            )
        )
        assertFalse(
            SmartCrossFadePlanner.acceptsSectionTrend(
                uniform(30.0, 39.0, 1.0, -10.0), section, true
            )
        )

        // Neutral and rising sections are not accepted (Smart needs a fading outgoing end).
        assertFalse(
            SmartCrossFadePlanner.acceptsSectionTrend(
                uniform(30.0, 50.0, 1.0, -10.0), section, true
            )
        )
        val rising = uniform(30.0, 39.0, 1.0, -20.0) + uniform(40.0, 50.0, 1.0, -10.0)
        assertEquals(-1, SmartCrossFadePlanner.sectionTrendTag(rising, section, true))

        // The 6 dB threshold is inclusive: delta -6.0 accepts, -5.999 does not.
        val sectionOnly = uniform(30.0, 39.0, 1.0, -10.0)
        assertEquals(
            0x42,
            SmartCrossFadePlanner.sectionTrendTag(
                sectionOnly + uniform(40.5, 49.5, 1.0, -16.0), section, true
            )
        )
        assertEquals(
            -1,
            SmartCrossFadePlanner.sectionTrendTag(
                sectionOnly + uniform(40.5, 49.5, 1.0, -15.999), section, true
            )
        )
    }

    // ---- regions, truncation and placement ----

    @Test
    fun stylingRegionsTakeTheOutgoingDurationAndRequireIncomingRoom() {
        // Incoming side aligns to the outgoing span; a 20 s incoming track is ample.
        assertEquals(
            SmartCrossFadeRegions(40.0, 50.0, 0.0, 10.0),
            SmartCrossFadePlanner.stylingRegionsFromSections(40.0, 50.0, 0.0, 20.0)
        )
        // Exactly 2 s is accepted (the minimum); the incoming start shifts the aligned end.
        assertEquals(
            SmartCrossFadeRegions(40.0, 42.0, 0.0, 2.0),
            SmartCrossFadePlanner.stylingRegionsFromSections(40.0, 42.0, 0.0, 2.0)
        )
        assertEquals(
            SmartCrossFadeRegions(40.0, 50.0, 5.0, 15.0),
            SmartCrossFadePlanner.stylingRegionsFromSections(40.0, 50.0, 5.0, 15.0)
        )

        // Shorter than 2 s, ending at/behind the start, negative starts, non-positive track, or
        // an incoming remainder shorter than the span all decline.
        assertNull(SmartCrossFadePlanner.stylingRegionsFromSections(40.0, 41.999, 0.0, 20.0))
        assertNull(SmartCrossFadePlanner.stylingRegionsFromSections(40.0, 40.0, 0.0, 20.0))
        assertNull(SmartCrossFadePlanner.stylingRegionsFromSections(40.0, 30.0, 0.0, 20.0))
        assertNull(SmartCrossFadePlanner.stylingRegionsFromSections(-1.0, 50.0, 0.0, 20.0))
        assertNull(SmartCrossFadePlanner.stylingRegionsFromSections(40.0, 50.0, -1.0, 20.0))
        assertNull(SmartCrossFadePlanner.stylingRegionsFromSections(40.0, 50.0, 0.0, 0.0))
        assertNull(SmartCrossFadePlanner.stylingRegionsFromSections(40.0, 50.0, 5.0, 14.999))
        assertNull(SmartCrossFadePlanner.stylingRegionsFromSections(Double.NaN, 50.0, 0.0, 20.0))
        assertNull(
            SmartCrossFadePlanner.stylingRegionsFromSections(
                40.0, Double.POSITIVE_INFINITY, 0.0, 20.0
            )
        )
        assertNull(SmartCrossFadePlanner.stylingRegionsFromSections(40.0, 50.0, 0.0, Double.NaN))
    }

    @Test
    fun truncateClampsTheOutgoingEndAndKeepsTheIncomingSideAligned() {
        val regions = SmartCrossFadeRegions(40.0, 50.0, 0.0, 10.0)
        assertEquals(
            SmartCrossFadeRegions(40.0, 46.0, 0.0, 6.0),
            SmartCrossFadePlanner.truncateStylingRegions(regions, 46.0)
        )
        assertEquals(
            SmartCrossFadeRegions(40.0, 42.0, 0.0, 2.0),
            SmartCrossFadePlanner.truncateStylingRegions(regions, 42.0)
        )
        // The incoming start is preserved and the incoming end shrinks with the clamped duration.
        assertEquals(
            SmartCrossFadeRegions(40.0, 47.0, 5.0, 12.0),
            SmartCrossFadePlanner.truncateStylingRegions(
                SmartCrossFadeRegions(40.0, 50.0, 5.0, 15.0), 47.0
            )
        )
        // A clamp shorter than 2 s, a start at/after the track, null input and a NaN track decline.
        assertNull(SmartCrossFadePlanner.truncateStylingRegions(regions, 41.5))
        assertNull(SmartCrossFadePlanner.truncateStylingRegions(regions, 40.0))
        assertNull(SmartCrossFadePlanner.truncateStylingRegions(regions, 39.0))
        assertNull(SmartCrossFadePlanner.truncateStylingRegions(null, 46.0))
        assertNull(SmartCrossFadePlanner.truncateStylingRegions(regions, Double.NaN))
    }

    @Test
    fun outgoingAfterPlacementValidatesTheRequestBeforeTheRegion() {
        val regions = SmartCrossFadeRegions(40.0, 50.0, 0.0, 10.0)
        assertEquals(
            AfterPlacement.UNKNOWN,
            SmartCrossFadePlanner.outgoingAfterPlacement(regions, null, 50.0)
        )
        assertEquals(
            AfterPlacement.UNKNOWN,
            SmartCrossFadePlanner.outgoingAfterPlacement(null, null, 50.0)
        )

        // Out-of-track positions are invalid requests even when the regions are missing.
        for (position in listOf(-0.001, 50.001, Double.NaN, Double.POSITIVE_INFINITY)) {
            assertEquals(
                AfterPlacement.INVALID_REQUEST,
                SmartCrossFadePlanner.outgoingAfterPlacement(regions, position, 50.0)
            )
            assertEquals(
                AfterPlacement.INVALID_REQUEST,
                SmartCrossFadePlanner.outgoingAfterPlacement(null, position, 50.0)
            )
        }
        assertEquals(
            AfterPlacement.NO_REGIONS,
            SmartCrossFadePlanner.outgoingAfterPlacement(null, 30.0, 50.0)
        )

        // The region is allowed only while the song has not passed its outgoing start.
        assertEquals(
            AfterPlacement.ALLOWED,
            SmartCrossFadePlanner.outgoingAfterPlacement(regions, 0.0, 50.0)
        )
        assertEquals(
            AfterPlacement.ALLOWED,
            SmartCrossFadePlanner.outgoingAfterPlacement(regions, 39.9, 50.0)
        )
        assertEquals(
            AfterPlacement.ALLOWED,
            SmartCrossFadePlanner.outgoingAfterPlacement(regions, 40.0, 50.0)
        )
        assertEquals(
            AfterPlacement.TOO_EARLY,
            SmartCrossFadePlanner.outgoingAfterPlacement(regions, 40.1, 50.0)
        )
        assertEquals(
            AfterPlacement.TOO_EARLY,
            SmartCrossFadePlanner.outgoingAfterPlacement(regions, 49.9, 50.0)
        )
        assertEquals(
            AfterPlacement.TOO_EARLY,
            SmartCrossFadePlanner.outgoingAfterPlacement(regions, 50.0, 50.0)
        )
    }

    @Test
    fun planRequiresAllowedPlacementWhenTheOutgoingPositionIsKnown() {
        fun decide(position: Double?): Int? = planForTest(
            outgoingTrack(), longTailOutgoing(), 50.0,
            incomingTrack(), risingIncoming(), 20.0,
            currentOutgoingPositionSeconds = position,
            observedOutgoingDurationSeconds = 50.0
        )?.styleId

        // A known asset duration with an unknown position is UNKNOWN, not ALLOWED.
        assertNull(decide(null))
        assertEquals(3, decide(0.0))
        assertEquals(3, decide(39.0))
        assertEquals(3, decide(40.0))
        assertNull(decide(40.5))
        assertNull(decide(49.9))
        assertNull(decide(50.0))
        assertNull(decide(50.001))
        assertNull(decide(-0.001))
        assertNull(decide(Double.NaN))
    }

    @Test
    fun planFallsBackToCatalogDurationWhenTheObservedAssetIsMissing() {
        // Target assetProjection = assetDurationUs == null ? catalogProjection : asset projection
        // (TransitionDiagnostics 5345-5349); Smart is armed only when that projection is ALLOWED
        // (5412). Region here is outgoing [40, 50], incoming [0, 10].
        fun decide(position: Double?, observedAsset: Double?): Int? = planForTest(
            outgoingTrack(), longTailOutgoing(), 50.0,
            incomingTrack(), risingIncoming(), 20.0,
            currentOutgoingPositionSeconds = position,
            observedOutgoingDurationSeconds = observedAsset
        )?.styleId

        // No observed asset: the catalog duration (50 s) is the projection.
        assertEquals(3, decide(0.0, null))
        assertEquals(3, decide(39.0, null))
        assertEquals(3, decide(40.0, null))
        assertNull(decide(40.5, null))
        assertNull(decide(null, null))

        // An observed asset shorter than the catalog duration is the projection and caps the
        // request validation: current 39.5 s is inside the catalog (50 s) but past the asset (39 s).
        assertEquals(3, decide(39.0, 39.0))
        assertNull(decide(39.1, 39.0))
        // A known asset with an unknown current position is UNKNOWN, not ALLOWED.
        assertNull(decide(null, 50.0))
    }

    @Test
    fun planRequiresIncomingEndInsideTheObservedIncomingAsset() {
        // Target TahoePolicyRequest.candidateBounds -> incomingInSong: incomingEnd <=
        // incomingAssetDuration. The region's incoming end is 10 s.
        fun decide(observedIncoming: Double?): Int? = planForTest(
            outgoingTrack(), longTailOutgoing(), 50.0,
            incomingTrack(), risingIncoming(), 20.0,
            observedIncomingDurationSeconds = observedIncoming
        )?.styleId

        assertEquals(3, decide(null))
        assertEquals(3, decide(10.0))
        assertNull(decide(9.99))
    }

    // ---- stable duration, non-silent start and rhythmic start ----

    @Test
    fun outgoingStableDurationSmoothsTheTailBeforeAFadeOut() {
        // Tail values: 40..42.5 s at -20 dB, then 43 s -21, 43.5 s -24, 44 s -27, ... The raw
        // 42..43 s window would already fall by 1 dB/s, but the 0.5/0.5 recursive average makes
        // the 1 s slope at 42 s only -0.5 dB/s; the first fade-out window starts at 42.5 s,
        // giving stable = 42.5 - 40 = 2.5 s.
        val outgoingLoudness = uniform(30.0, 39.5, 0.5, -10.0) + listOf(
            LoudnessSample(-20.0, 40.0),
            LoudnessSample(-20.0, 40.5),
            LoudnessSample(-20.0, 41.0),
            LoudnessSample(-20.0, 41.5),
            LoudnessSample(-20.0, 42.0),
            LoudnessSample(-20.0, 42.5),
            LoudnessSample(-21.0, 43.0),
            LoudnessSample(-24.0, 43.5),
            LoudnessSample(-27.0, 44.0),
            LoudnessSample(-30.0, 44.5),
            LoudnessSample(-33.0, 45.0),
            LoudnessSample(-36.0, 45.5)
        )
        assertEquals(
            2.5,
            SmartCrossFadePlanner.outgoingStableDuration(
                outgoingLoudness, Section(30.0, 40.0)
            ),
            tolerance
        )

        // The stable prefix shifts the outgoing region start to 42.5 s; the non-silent run fades
        // too fast and is rejected, so the neutral incoming tag selects 44 (short tail).
        val decision = planForTest(
            outgoing = manyStableOutgoingTrack(),
            outgoingLoudness = outgoingLoudness,
            outgoingDurationSeconds = 45.5,
            incoming = incomingTrack(),
            incomingLoudness = neutralIncoming(),
            incomingDurationSeconds = 20.0
        )!!
        assertEquals(44, decision.styleId)
        assertEquals(SmartCrossFadePlanner.TREND_NEUTRAL, decision.incomingTag)
        assertEquals(0.0, decision.outgoingNonSilentSeconds, tolerance)
        assertEquals(SmartCrossFadeRegions(42.5, 45.5, 0.0, 3.0), decision.regions)
        assertEquals(3.0425, decision.score, tolerance)
    }

    private fun manyStableOutgoingTrack(): TransitionInfo =
        track(45.5, listOf(0.0 to 30.0, 30.0 to 40.0))

    @Test
    fun outgoingStableDurationIsUnavailableWithoutATailOrSectionSample() {
        val section = Section(30.0, 40.0)
        assertTrue(SmartCrossFadePlanner.outgoingStableDuration(emptyList(), section).isNaN())
        // No sample at/after the section end -> NaN (firstTailSample == count in the target).
        assertTrue(
            SmartCrossFadePlanner.outgoingStableDuration(
                uniform(30.0, 39.5, 0.5, -10.0), section
            ).isNaN()
        )
        // The first sample at/after the section start is already past the section end.
        assertTrue(
            SmartCrossFadePlanner.outgoingStableDuration(
                samples(40.5 to -20.0, 41.0 to -20.0), section
            ).isNaN()
        )
        // A flat tail has no fade-out -> 0 s; one tail sample cannot fill a 1 s window -> 0 s.
        assertEquals(
            0.0,
            SmartCrossFadePlanner.outgoingStableDuration(
                uniform(30.0, 39.5, 0.5, -10.0) + uniform(40.0, 50.0, 0.5, -20.0), section
            ),
            tolerance
        )
        assertEquals(
            0.0,
            SmartCrossFadePlanner.outgoingStableDuration(
                uniform(30.0, 39.5, 0.5, -10.0) + listOf(LoudnessSample(-20.0, 40.0)),
                section
            ),
            tolerance
        )
    }

    @Test
    fun outgoingNonSilentDurationRequiresAStableRunAtTheSectionEnd() {
        assertEquals(
            10.0,
            SmartCrossFadePlanner.outgoingNonSilentDuration(longTailOutgoing(), 40.0),
            tolerance
        )
        assertEquals(
            4.0,
            SmartCrossFadePlanner.outgoingNonSilentDuration(shortTailOutgoing(), 40.0),
            tolerance
        )

        // A 1 dB/s fall is accepted (with the reference's 1e-4 slack); a 2 dB/s fall is not.
        val oneDb = samples(
            40.0 to -20.0, 41.0 to -21.0, 42.0 to -22.0, 43.0 to -23.0, 44.0 to -24.0,
            45.0 to -60.0
        )
        assertEquals(4.0, SmartCrossFadePlanner.outgoingNonSilentDuration(oneDb, 40.0), tolerance)
        val twoDb = samples(
            40.0 to -20.0, 41.0 to -22.0, 42.0 to -24.0, 43.0 to -26.0, 44.0 to -28.0,
            45.0 to -60.0
        )
        assertEquals(0.0, SmartCrossFadePlanner.outgoingNonSilentDuration(twoDb, 40.0), tolerance)

        // A single-sample run has an undefined slope; a sample at -30 dB at the end is silent.
        assertEquals(
            0.0,
            SmartCrossFadePlanner.outgoingNonSilentDuration(
                samples(40.0 to -20.0, 41.0 to -60.0), 40.0
            ),
            tolerance
        )
        assertEquals(
            0.0,
            SmartCrossFadePlanner.outgoingNonSilentDuration(
                samples(39.0 to -20.0, 40.0 to -30.0, 41.0 to -20.0), 40.0
            ),
            tolerance
        )

        // No sample at/after the section end -> 0 s; a later start measures from its first sample.
        assertEquals(
            0.0,
            SmartCrossFadePlanner.outgoingNonSilentDuration(
                samples(0.0 to -20.0, 39.0 to -20.0), 40.0
            ),
            tolerance
        )
        assertEquals(
            1.0,
            SmartCrossFadePlanner.outgoingNonSilentDuration(
                samples(41.0 to -20.0, 42.0 to -20.0, 43.0 to -60.0), 40.0
            ),
            tolerance
        )

        // A missing map is NaN in the reference; an empty list maps to that path here.
        assertTrue(SmartCrossFadePlanner.outgoingNonSilentDuration(emptyList(), 40.0).isNaN())
        assertTrue(
            SmartCrossFadePlanner.outgoingNonSilentDuration(longTailOutgoing(), Double.NaN).isNaN()
        )
    }

    @Test
    fun incomingNonSilentStartScansBackFromTheSectionStart() {
        val section = Section(10.0, 20.0)
        assertEquals(
            9.0,
            SmartCrossFadePlanner.incomingNonSilentStart(
                samples(
                    8.0 to -50.0, 9.0 to -20.0, 9.5 to -20.0, 10.0 to -20.0, 11.0 to -20.0
                ),
                section
            ),
            tolerance
        )
        // A sample exactly at the section start is the anchor; -30 dB or below stops the run.
        assertTrue(
            SmartCrossFadePlanner.incomingNonSilentStart(
                samples(9.0 to -20.0, 10.0 to -30.0), section
            ).isNaN()
        )
        // No sample at the start: the last sample before the start anchors the backward scan.
        assertEquals(
            9.0,
            SmartCrossFadePlanner.incomingNonSilentStart(
                samples(9.0 to -20.0, 9.5 to -20.0, 11.0 to -20.0), section
            ),
            tolerance
        )
        // The first sample at/after the section start lies past the section end -> NaN.
        assertTrue(
            SmartCrossFadePlanner.incomingNonSilentStart(
                samples(9.0 to -20.0, 13.0 to -20.0), Section(10.0, 12.0)
            ).isNaN()
        )
        // Silent before/at the start, even with a loud sample inside the section -> NaN.
        assertTrue(
            SmartCrossFadePlanner.incomingNonSilentStart(
                samples(9.0 to -40.0, 11.0 to -20.0), section
            ).isNaN()
        )
        // The run stops at the first sample at/below -30 dB.
        assertEquals(
            8.0,
            SmartCrossFadePlanner.incomingNonSilentStart(
                samples(7.0 to -30.5, 8.0 to -20.0, 9.0 to -20.0, 10.0 to -20.0), section
            ),
            tolerance
        )
        assertEquals(
            0.0,
            SmartCrossFadePlanner.incomingNonSilentStart(
                samples(0.0 to -20.0), Section(0.0, 10.0)
            ),
            tolerance
        )
        assertTrue(SmartCrossFadePlanner.incomingNonSilentStart(emptyList(), section).isNaN())
    }

    @Test
    fun incomingRhythmicStartUsesTheLastTwoPrecedingNonBeatEvents() {
        val info = track(
            40.0,
            listOf(20.0 to 30.0),
            downbeats = listOf(15.0, 18.0),
            beats = listOf(17.0, 19.0)
        )
        // Section start 20: preceding non-beat events are 15 then 18; the earlier one is tried first.
        assertEquals(15.0, SmartCrossFadePlanner.incomingRhythmicStart(info, 5.0), tolerance)
        assertEquals(18.0, SmartCrossFadePlanner.incomingRhythmicStart(info, 4.9), tolerance)
        assertEquals(18.0, SmartCrossFadePlanner.incomingRhythmicStart(info, 2.0), tolerance)
        assertTrue(SmartCrossFadePlanner.incomingRhythmicStart(info, 1.999).isNaN())

        // Only one preceding downbeat: previous is NaN, so latest (18 s) is the fallback.
        val oneDownbeat = track(40.0, listOf(20.0 to 30.0), downbeats = listOf(18.0))
        assertEquals(
            18.0,
            SmartCrossFadePlanner.incomingRhythmicStart(oneDownbeat, 2.0),
            tolerance
        )
        assertTrue(SmartCrossFadePlanner.incomingRhythmicStart(oneDownbeat, 1.9).isNaN())

        // A downbeat at the section boundary is excluded by the >= sectionStart break.
        val boundaryDownbeat = track(
            40.0, listOf(20.0 to 30.0), downbeats = listOf(18.0, 20.0)
        )
        assertEquals(
            18.0,
            SmartCrossFadePlanner.incomingRhythmicStart(boundaryDownbeat, 5.0),
            tolerance
        )

        // First section starts at 0: no preceding events -> NaN.
        val atZero = track(40.0, listOf(0.0 to 10.0), downbeats = listOf(0.0, 2.0))
        assertTrue(SmartCrossFadePlanner.incomingRhythmicStart(atZero, 10.0).isNaN())

        // No scale-3 section boundary -> NaN even with downbeats.
        assertTrue(
            SmartCrossFadePlanner.incomingRhythmicStart(
                track(40.0, emptyList(), downbeats = listOf(15.0, 18.0)), 10.0
            ).isNaN()
        )

        // A scale-2 tempo-segment boundary before the first section participates in the
        // previous/latest scan and can become the rhythmic anchor even without a bar there.
        val segmentBoundary = track(
            40.0, listOf(20.0 to 30.0), downbeats = listOf(12.0, 16.0)
        ).copy(tempoSegments = listOf(
            dev.amautomix.automix.model.TempoSegment(0.0, 18.0, 120.0),
            dev.amautomix.automix.model.TempoSegment(18.0, 40.0, 120.0),
        ))
        assertEquals(18.0, SmartCrossFadePlanner.incomingRhythmicStart(segmentBoundary, 2.0), tolerance)

        // The first boundary is the earlier section start, not the later end marker.
        val twoSections = track(
            40.0, listOf(10.0 to 20.0, 20.0 to 30.0), downbeats = listOf(4.0, 8.0)
        )
        assertEquals(4.0, SmartCrossFadePlanner.incomingRhythmicStart(twoSections, 6.0), tolerance)
        assertEquals(8.0, SmartCrossFadePlanner.incomingRhythmicStart(twoSections, 2.0), tolerance)
    }

    @Test
    fun planUsesTheUnclampedOutgoingSpanForTheRhythmicStart() {
        val outgoingLoudness =
            uniform(0.0, 39.0, 1.0, -10.0) + uniform(40.0, 44.0, 1.0, -20.0)
        val incomingInfo = track(
            40.0,
            listOf(20.0 to 30.0),
            downbeats = listOf(15.0, 18.0),
            beats = listOf(17.0, 19.0)
        )
        val decision = planForTest(
            outgoingTrack(44.0), outgoingLoudness, 44.0,
            incomingInfo, uniform(0.0, 40.0, 1.0, -20.0), 40.0
        )!!
        // The region is [40, 44] (4 s), but the reference searches max(track, start + 5) = 5 s
        // for the rhythmic anchor, so the downbeat 5 s before the section start (15 s) wins.
        assertEquals(15.0, SmartCrossFadePlanner.incomingRhythmicStart(incomingInfo, 5.0), tolerance)
        assertEquals(18.0, SmartCrossFadePlanner.incomingRhythmicStart(incomingInfo, 4.0), tolerance)
        assertEquals(44, decision.styleId)
        assertEquals(SmartCrossFadePlanner.TREND_NEUTRAL, decision.incomingTag)
        assertEquals(4.0, decision.outgoingNonSilentSeconds, tolerance)
        assertEquals(SmartCrossFadeRegions(40.0, 44.0, 15.0, 19.0), decision.regions)
        assertEquals(3.025, decision.score, tolerance)
    }

    @Test
    fun planUsesTheLaterOfTheNonSilentAndRhythmicStarts() {
        // F10 (resolved): the policy path TransitionDiagnostics.probeLoudnessRegions takes
        // incomingStart = max(nonSilentStart, rhythmicStart) when both are finite (stage2
        // TransitionDiagnostics.java:5285-5305); beta34 JADX fallback confirms the same max and emits
        // incomingStartSeconds = Math.max(nonSilentStart, rhythmicStart)
        // (TransitionDiagnostics.java:25932-26018). TahoeSmartCrossFade.stylingRegionsAt only falls
        // back to rhythmic when nonSilent is NaN because its caller supplies the precomputed start;
        // it is the timeline/diagnostic helper, not the policy input. Do not change this max.
        val incomingLoudness =
            uniform(0.0, 16.0, 1.0, -40.0) + uniform(17.0, 40.0, 1.0, -20.0)
        val incomingInfo = track(
            40.0,
            listOf(20.0 to 30.0),
            downbeats = listOf(15.0, 18.0),
            beats = listOf(17.0, 19.0)
        )
        val decision = planForTest(
            outgoingTrack(), longTailOutgoing(), 50.0,
            incomingInfo, incomingLoudness, 40.0
        )!!
        // Non-silent start 17 s vs rhythmic 15 s: the module takes max -> 17 s.
        assertEquals(
            17.0,
            SmartCrossFadePlanner.incomingNonSilentStart(
                incomingLoudness, Section(20.0, 30.0)
            ),
            tolerance
        )
        assertEquals(
            15.0,
            SmartCrossFadePlanner.incomingRhythmicStart(incomingInfo, 10.0),
            tolerance
        )
        assertEquals(3, decision.styleId)
        assertEquals(0, decision.incomingTag)
        assertEquals(10.0, decision.outgoingNonSilentSeconds, tolerance)
        assertEquals(SmartCrossFadeRegions(40.0, 50.0, 17.0, 27.0), decision.regions)
        assertEquals(3.023, decision.score, tolerance)
    }

    // ---- null / decline paths ----

    @Test
    fun planDeclinesWhenSectionsLoudnessOrDurationsAreMissing() {
        val baseOutgoing = outgoingTrack()
        val baseIncoming = incomingTrack()
        val outLoud = longTailOutgoing()
        val inLoud = risingIncoming()

        assertNull(
            planForTest(
                track(50.0, emptyList()), outLoud, 50.0, baseIncoming, inLoud, 20.0
            )
        )
        assertNull(
            planForTest(
                baseOutgoing, outLoud, 50.0, track(20.0, emptyList()), inLoud, 20.0
            )
        )
        assertNull(
            planForTest(
                baseOutgoing, emptyList(), 50.0, baseIncoming, inLoud, 20.0
            )
        )
        assertNull(
            planForTest(
                baseOutgoing, outLoud, 50.0, baseIncoming, emptyList(), 20.0
            )
        )
        assertNull(
            planForTest(
                baseOutgoing, outLoud, 0.0, baseIncoming, inLoud, 20.0
            )
        )
        assertNull(
            planForTest(
                baseOutgoing, outLoud, -1.0, baseIncoming, inLoud, 20.0
            )
        )
        assertNull(
            planForTest(
                baseOutgoing, outLoud, Double.NaN, baseIncoming, inLoud, 20.0
            )
        )
        assertNull(
            planForTest(
                baseOutgoing, outLoud, 50.0, baseIncoming, inLoud, 0.0
            )
        )
        assertNull(
            planForTest(
                baseOutgoing, outLoud, 50.0, baseIncoming, inLoud, Double.POSITIVE_INFINITY
            )
        )

        // Non-finite loudness is rejected as an unavailable map (TahoeDuration.loudnessMap).
        assertNull(
            planForTest(
                baseOutgoing, outLoud + LoudnessSample(Double.NaN, 49.0), 50.0,
                baseIncoming, inLoud, 20.0
            )
        )
        assertNull(
            planForTest(
                baseOutgoing, outLoud, 50.0,
                baseIncoming, inLoud + LoudnessSample(-20.0, Double.POSITIVE_INFINITY), 20.0
            )
        )

        // A reversed last outgoing section is malformed external metadata.
        assertNull(
            planForTest(
                track(50.0, listOf(0.0 to 30.0, 40.0 to 30.0)), outLoud, 50.0,
                baseIncoming, inLoud, 20.0
            )
        )
    }

    @Test
    fun planDeclinesWithoutAFallingOutgoingTrend() {
        // Flat outgoing: no 6 dB fall from the last section to its tail.
        assertNull(
            planForTest(
                outgoingTrack(), uniform(0.0, 50.0, 1.0, -10.0), 50.0,
                incomingTrack(), risingIncoming(), 20.0
            )
        )
        // A 5 dB fall is in the neutral band (the 6 dB threshold is exclusive on the quiet side).
        val shallowFall =
            uniform(0.0, 39.0, 1.0, -10.0) + uniform(40.0, 50.0, 1.0, -15.0)
        assertNull(
            planForTest(
                outgoingTrack(), shallowFall, 50.0,
                incomingTrack(), risingIncoming(), 20.0
            )
        )
        assertEquals(
            -1,
            SmartCrossFadePlanner.sectionTrendTag(shallowFall, Section(30.0, 40.0), true)
        )
    }

    @Test
    fun planDeclinesWhenTheIncomingStartCannotBeDerived() {
        // The first section starts at 0, but the loudness map starts at 1 s: the incoming tag is
        // 0xFE and neither the non-silent nor the rhythmic start exists.
        val incomingLoudness = uniform(1.0, 20.0, 1.0, -20.0)
        val incomingInfo = incomingTrack()
        assertEquals(
            SmartCrossFadePlanner.TREND_UNAVAILABLE,
            SmartCrossFadePlanner.sectionTrendTag(incomingLoudness, Section(0.0, 10.0), false)
        )
        assertTrue(
            SmartCrossFadePlanner.incomingNonSilentStart(
                incomingLoudness, Section(0.0, 10.0)
            ).isNaN()
        )
        assertTrue(SmartCrossFadePlanner.incomingRhythmicStart(incomingInfo, 10.0).isNaN())
        assertNull(
            planForTest(
                outgoingTrack(), longTailOutgoing(), 50.0,
                incomingInfo, incomingLoudness, 20.0
            )
        )
    }

    @Test
    fun planEnforcesTheTwoSecondRegionMinimum() {
        val sectionOutgoing = uniform(0.0, 39.5, 0.5, -10.0)
        val twoSeconds = sectionOutgoing + uniform(40.0, 42.0, 0.5, -60.0)
        val decision = planForTest(
            outgoingTrack(42.0), twoSeconds, 42.0,
            incomingTrack(), neutralIncoming(), 20.0
        )!!
        assertEquals(44, decision.styleId)
        assertEquals(0.0, decision.outgoingNonSilentSeconds, tolerance)
        assertEquals(SmartCrossFadeRegions(40.0, 42.0, 0.0, 2.0), decision.regions)
        assertEquals(3.04, decision.score, tolerance)

        val tooShort = sectionOutgoing + uniform(40.0, 41.5, 0.5, -60.0)
        assertNull(
            planForTest(
                outgoingTrack(41.5), tooShort, 41.5,
                incomingTrack(), neutralIncoming(), 20.0
            )
        )
    }

    @Test
    fun planRequiresTheIncomingTrackToCoverTheOutgoingSpan() {
        // The outgoing span is 10 s from incoming start 0: exactly 10 s of incoming audio fits.
        val decision = planForTest(
            outgoingTrack(), longTailOutgoing(), 50.0,
            incomingTrack(), neutralIncoming(), 10.0
        )!!
        assertEquals(4, decision.styleId)
        assertEquals(SmartCrossFadeRegions(40.0, 50.0, 0.0, 10.0), decision.regions)

        // 8 s of incoming audio cannot cover the 10 s outgoing span.
        assertNull(
            planForTest(
                outgoingTrack(), longTailOutgoing(), 50.0,
                incomingTrack(), neutralIncoming(), 8.0
            )
        )
    }

    @Test
    fun unavailableIncomingTrendCodeIsNonZeroAndStillRoutesToStyle4() {
        // A zero-length incoming section [20, 20] has no sample at 20 in this curve, so the
        // incoming tag is TREND_UNAVAILABLE (0xFE). The target still counts it as a trend
        // (incomingTag >= 0); the rhythmic start (15 s) supplies the region anchor and the
        // non-zero tag selects 4/44.
        val incomingLoudness =
            uniform(0.0, 19.0, 1.0, -20.0) + uniform(21.0, 40.0, 1.0, -20.0)
        val incomingInfo = track(
            40.0,
            listOf(20.0 to 20.0),
            downbeats = listOf(15.0, 18.0),
            beats = listOf(17.0, 19.0)
        )
        assertEquals(
            SmartCrossFadePlanner.TREND_UNAVAILABLE,
            SmartCrossFadePlanner.sectionTrendTag(incomingLoudness, Section(20.0, 20.0), false)
        )
        assertTrue(
            SmartCrossFadePlanner.incomingNonSilentStart(
                incomingLoudness, Section(20.0, 20.0)
            ).isNaN()
        )
        assertEquals(
            15.0,
            SmartCrossFadePlanner.incomingRhythmicStart(incomingInfo, 10.0),
            tolerance
        )

        val decision = planForTest(
            outgoingTrack(), longTailOutgoing(), 50.0,
            incomingInfo, incomingLoudness, 40.0
        )!!
        assertEquals(SmartCrossFadePlanner.TREND_UNAVAILABLE, decision.incomingTag)
        assertEquals(4, decision.styleId)
        assertEquals(10.0, decision.outgoingNonSilentSeconds, tolerance)
        assertEquals(SmartCrossFadeRegions(40.0, 50.0, 15.0, 25.0), decision.regions)
        assertEquals(3.025, decision.score, tolerance)
    }

    @Test
    fun planDeclinesWhenEveryCandidateScoreIsNonPositive() {
        // Outgoing region [40, 42]; the incoming region starts at 5000 s, so the endpoint term
        // drives the preferred style 33 score to 3.0 + 0.001 * (42 - 5002) = -1.96.
        val outgoingLoudness =
            uniform(30.0, 39.0, 1.0, -10.0) + uniform(40.0, 42.0, 1.0, -60.0)
        val incomingLoudness = listOf(
            LoudnessSample(-60.0, 0.0),
            LoudnessSample(-60.0, 4999.0)
        ) + uniform(5000.0, 5010.0, 1.0, -20.0)
        val incomingInfo = track(5010.0, listOf(5000.0 to 5010.0))
        assertNull(
            planForTest(
                outgoingTrack(42.0), outgoingLoudness, 42.0,
                incomingInfo, incomingLoudness, 5010.0
            )
        )

        val regions = SmartCrossFadeRegions(40.0, 42.0, 5000.0, 5002.0)
        val scores = SmartCrossFadePlanner.scoreCandidates(regions, 0, 0.0, lateToEarly = true)
        val positiveStyle = scores.filter { it.score != 0.0 }
        assertEquals(1, positiveStyle.size)
        assertEquals(33, positiveStyle.single().style)
        assertEquals(-1.96, positiveStyle.single().score, tolerance)
    }

    // ---- scoring ----

    @Test
    fun scoreCandidatesScoresOnlyThePreferredStyleAndAddsTheEndpointTerm() {
        val regions = SmartCrossFadeRegions(40.0, 50.0, 0.0, 10.0)
        val scores = SmartCrossFadePlanner.scoreCandidates(regions, 0, 10.0, lateToEarly = true)
        assertEquals(listOf(3, 33, 4, 44), scores.map { it.style })
        assertEquals(3.04, scores[0].score, tolerance)
        assertEquals(0.0, scores[1].score, tolerance)
        assertEquals(0.0, scores[2].score, tolerance)
        assertEquals(0.0, scores[3].score, tolerance)

        // Non-zero tags score style 4 (or 44 for a short tail), including neutral and unavailable.
        val neutral = SmartCrossFadePlanner.scoreCandidates(
            regions, SmartCrossFadePlanner.TREND_NEUTRAL, 10.0, lateToEarly = true
        )
        assertEquals(3.04, neutral[2].score, tolerance)
        assertEquals(0.0, neutral[0].score, tolerance)

        val unavailable = SmartCrossFadePlanner.scoreCandidates(
            regions, SmartCrossFadePlanner.TREND_UNAVAILABLE, 10.0, lateToEarly = true
        )
        assertEquals(3.04, unavailable[2].score, tolerance)

        val shortTail = SmartCrossFadePlanner.scoreCandidates(regions, 0, 4.999, lateToEarly = true)
        assertEquals(3.04, shortTail[1].score, tolerance)

        // lateToEarly=false removes the endpoint term; a negative term still yields a positive
        // base score until it overwhelms the 3.0 base.
        val withoutEndpoint = SmartCrossFadePlanner.scoreCandidates(regions, 0, 10.0, false)
        assertEquals(3.0, withoutEndpoint[0].score, tolerance)
        val negativeTerm = SmartCrossFadePlanner.scoreCandidates(
            SmartCrossFadeRegions(0.0, 2.0, 10.0, 12.0), 0, 10.0, lateToEarly = true
        )
        assertEquals(2.99, negativeTerm[0].score, tolerance)

        // Null regions or a negative incoming tag yield no candidates at all.
        assertTrue(SmartCrossFadePlanner.scoreCandidates(null, 0, 10.0, true).isEmpty())
        assertTrue(SmartCrossFadePlanner.scoreCandidates(regions, -1, 10.0, true).isEmpty())
    }
}
