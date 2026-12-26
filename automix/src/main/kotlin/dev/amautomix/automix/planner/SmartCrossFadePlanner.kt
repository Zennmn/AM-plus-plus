package dev.amautomix.automix.planner

import dev.amautomix.automix.model.LoudnessSample
import dev.amautomix.automix.model.Section
import dev.amautomix.automix.model.TransitionInfo
import kotlin.math.abs

/**
 * Outgoing/incoming song-time regions of a Smart Cross-Fade candidate.
 * Mirrors `TahoeSmartCrossFade.StylingRegions`.
 */
data class SmartCrossFadeRegions(
    val outgoingStart: Double,
    val outgoingEnd: Double,
    val incomingStart: Double,
    val incomingEnd: Double
)

/**
 * The Smart Cross-Fade decision for one outgoing/incoming pair.
 *
 * [styleId] is one of the target Smart styles 3 / 33 / 4 / 44: 3/33 keep the incoming lane at
 * unity over the overlap while 4/44 ring it in over its first 2 s; the 3-vs-4 split is the
 * incoming section trend tag (`incomingTag == 0` selects 3/33, every other code selects 4/44),
 * and the 33-vs-3 / 44-vs-4 split is `outgoingNonSilentSeconds >= 5 s` (short tail -> 33/44).
 *
 * [regions] are the final, truncated styling regions; [score] is the positive candidate score
 * (`3.0 + 0.001 * (outgoingEnd - incomingEnd)` for the late-to-early placement);
 * [incomingTag] is the first incoming section's trend code and [outgoingNonSilentSeconds] is the
 * contiguous non-silent run at the last outgoing section's end.
 */
data class SmartCrossFadeDecision(
    val styleId: Int,
    val score: Double,
    val regions: SmartCrossFadeRegions,
    val incomingTag: Int,
    val outgoingNonSilentSeconds: Double
)

/**
 * Pure-Kotlin port of And-Mix `TahoeSmartCrossFade` and the Smart-candidate branch of
 * `TransitionDiagnostics.probeLoudnessRegions` (25G83, reference lines 5253-5395).
 *
 * The module decision is:
 *   1. outgoing: last outgoing song section + stable tail; the section must show a falling loudness
 *      trend (outgoing tag >= 0);
 *   2. incoming: first incoming song section, its non-silent/rhythmic start and its trend tag;
 *   3. regions from [stylingRegionsFromSections], truncated to the outgoing track;
 *   4. placement check when a live outgoing position is supplied;
 *   5. outgoing non-silent duration and scores for styles 3/33/4/44; the highest strictly positive
 *      score wins.
 *
 * Not ported because the module path does not use them: `stylingRegionsAt` / `stylingRegions`
 * and the no-duration `incomingRhythmicStart(events)` overload (local diagnostic timeline path),
 * `TransitionTiming`, and `evaluateOutgoingLoudnessGate` (already ported as
 * [dev.amautomix.automix.model.LoudnessModel.outgoingLoudnessGate]).
 *
 * Input-model and policy notes:
 *  - The 0.5/0.5 tail smoothing and the direction-change consistency test are marked in the
 *    reference as unverified local heuristics; they are kept exactly as written there.
 *  - `incomingRhythmicStart` uses the real flexml scale-2/3 event stream when
 *    [TransitionInfo.flexEvents] is present; only tracks without flexml data fall back to the
 *    tempo-segment/bar reconstruction (see [incomingRhythmicStart]).
 *  - Regions and side durations use the catalog/planning durations (target leadMs/followMs).
 *    Placement uses the observed outgoing asset duration when known and falls back to the catalog
 *    duration otherwise, matching target `assetProjection = assetDurationUs == null ?
 *    catalogProjection : outgoingAfterPlacement(..., assetDurationUs)` (TransitionDiagnostics
 *    5345-5349). When an observed incoming asset duration is supplied, `incomingEnd` must also fit
 *    inside it (target `TahoePolicyRequest.incomingInSong`).
 *  - `incomingStart` is `max(nonSilentStart, rhythmicStart)` when both are finite, matching the
 *    policy path in `TransitionDiagnostics.probeLoudnessRegions` (stage2 lines 5285-5305; beta34
 *    JADX fallback confirms the same max). `TahoeSmartCrossFade.stylingRegionsAt` is the
 *    timeline/diagnostic fallback that only reads rhythmic when nonSilent is NaN; it is not the
 *    policy input (F10 resolved, see agent-notes/style-planner.md).
 */
object SmartCrossFadePlanner {
    /** Slope window used by [stableDurationBeforeFadeOut] (TahoeSmartCrossFade.WINDOW_SECONDS). */
    const val WINDOW_SECONDS: Double = 1.0

    /** Outgoing non-silent / incoming non-silent threshold (TahoeSmartCrossFade.MIN_AVG_LOUDNESS). */
    const val MIN_AVG_LOUDNESS: Double = -30.0

    /** Fade-rate threshold in dB/s (TahoeSmartCrossFade.MAX_FADE_RATE). */
    const val MAX_FADE_RATE: Double = 1.0

    /** Strong trend delta in dB (TahoeSmartCrossFade.TREND_DELTA_DB). */
    const val TREND_DELTA_DB: Double = 6.0

    /** Trend deadband in dB for the consistency bit (TahoeSmartCrossFade.TREND_DEADBAND_DB). */
    const val TREND_DEADBAND_DB: Double = 1.0

    /** Neutral incoming trend code (TahoeSmartCrossFade.TREND_NEUTRAL). */
    const val TREND_NEUTRAL: Int = 0x80

    /** Unavailable incoming trend code (TahoeSmartCrossFade.TREND_UNAVAILABLE). */
    const val TREND_UNAVAILABLE: Int = 0xFE

    /**
     * Maximum outgoing span used for the rhythmic-start look-ahead
     * (TahoeSmartCrossFade.MAX_OUTGOING_SECONDS and the literal 5.0 in TransitionDiagnostics).
     */
    const val MAX_OUTGOING_SECONDS: Double = 5.0

    /** `outgoingNonSilentSeconds >= 5` selects styles 3/4; shorter tails select 33/44. */
    const val LONG_TAIL_SECONDS: Double = 5.0

    /** Minimum Smart region duration (TahoeSmartCrossFade.MIN_TRUNCATED_SECONDS). */
    const val MIN_TRUNCATED_SECONDS: Double = 2.0

    /** Base Smart candidate score (TahoeSmartCrossFade.BASE_STYLE_SCORE). */
    const val BASE_STYLE_SCORE: Double = 3.0

    /** Endpoint weight on `outgoingEnd - incomingEnd` (TahoeSmartCrossFade.END_TIME_SCORE_WEIGHT). */
    const val END_TIME_SCORE_WEIGHT: Double = 0.001

    /** Slack on the non-silent run fade-rate check (TahoeSmartCrossFade.outgoingNonSilentDuration). */
    private const val NON_SILENT_FADE_RATE_EPSILON: Double = 1e-4

    private const val BEAT_SCALE: Int = 0
    private const val BAR_SCALE: Int = 1
    private const val SEGMENT_SCALE: Int = 2
    private const val SECTION_SCALE: Int = 3

    /** One scored Smart style; mirrors `TahoeSmartCrossFade.CandidateScore`. */
    data class CandidateScore(val style: Int, val score: Double)

    /** `TahoeSmartCrossFade.AfterPlacement`: outcome of the live outgoing-position check. */
    enum class AfterPlacement { UNKNOWN, INVALID_REQUEST, NO_REGIONS, TOO_EARLY, ALLOWED }

    /**
     * Runs the target Smart candidate decision for one outgoing/incoming pair.
     *
     * Returns null whenever the target would not publish Smart: missing/empty or non-finite
     * loudness, no sections, no falling outgoing trend, a region shorter than 2 s or longer than
     * the incoming remainder, invalid/too-late placement, or no positive score.
     *
     * Durations are the caller's planning/catalog durations (the reference's leadMs/followMs),
     * used for region clamping and scoring. Placement mirrors the target arming gate:
     * `assetProjection = assetDurationUs == null ? catalogProjection : outgoingAfterPlacement(...,
     * assetDurationUs)` (stage2 TransitionDiagnostics 5345-5349), and Smart is armed only when that
     * projection is ALLOWED (5424-5429, plus `SmartRequest.withCandidate`). A known current
     * position is therefore validated against the observed asset duration when known and against
     * the catalog duration otherwise. A missing current position is UNKNOWN (catalogProjection is
     * UNKNOWN without an outgoingUs), and target providerComplete requires an ALLOWED projection
     * (stage2 5367, 5412), so it rejects the candidate even when no observed asset duration is
     * known. [observedIncomingDurationSeconds], when supplied, also requires
     * `incomingEnd <= observed incoming duration` (target `TahoePolicyRequest.incomingInSong`).
     * [lateToEarly] is forwarded to [scoreCandidates].
     */
    fun plan(
        outgoing: TransitionInfo,
        outgoingLoudness: List<LoudnessSample>,
        outgoingDurationSeconds: Double,
        incoming: TransitionInfo,
        incomingLoudness: List<LoudnessSample>,
        incomingDurationSeconds: Double,
        currentOutgoingPositionSeconds: Double? = null,
        lateToEarly: Boolean = true,
        observedOutgoingDurationSeconds: Double? = null,
        observedIncomingDurationSeconds: Double? = null,
        core: PlannerCore = PlannerCore.CORE26,
    ): SmartCrossFadeDecision? {
        // probeLoudnessRegions rejects a pair without catalog durations before reading any map.
        if (!outgoingDurationSeconds.isFinite() || !(outgoingDurationSeconds > 0.0)) return null
        if (!incomingDurationSeconds.isFinite() || !(incomingDurationSeconds > 0.0)) return null
        if (outgoingLoudness.isEmpty() || incomingLoudness.isEmpty()) return null
        // TahoeDuration.loudnessMap returns null when any level is non-finite; the module then has
        // no lead/follow map and cannot publish Smart.
        if (hasNonFiniteSample(outgoingLoudness) || hasNonFiniteSample(incomingLoudness)) return null

        // TransitionInfo.sections are expected to be the target's consecutive scale-3 marker
        // intervals (the bridge rebuilds them this way); the module reads the last outgoing and
        // the first incoming section. Sort defensively.
        val outgoingSections = outgoing.sections.sortedBy { it.startTime }
        val incomingSections = incoming.sections.sortedBy { it.startTime }
        if (outgoingSections.isEmpty() || incomingSections.isEmpty()) return null
        val lastSection = outgoingSections.last()
        val firstSection = incomingSections.first()
        if (!isUsableSection(lastSection) || !isUsableSection(firstSection)) return null

        // Target loudness maps are time-ordered; sort once so every scan below sees ascending time.
        val outgoingSamples = outgoingLoudness.sortedBy { it.songTime }
        val incomingSamples = incomingLoudness.sortedBy { it.songTime }

        // ---- Outgoing: last section end + stable tail (TransitionDiagnostics 5253-5279). ----
        val lastSectionEnd = lastSection.endTime
        val stableSeconds = outgoingStableDurationOrdered(
            outgoingSamples,
            lastSection.startTime,
            lastSectionEnd
        )
        val outgoingTrend = sectionTrendTagOrdered(
            outgoingSamples,
            lastSection.startTime,
            lastSectionEnd,
            outgoing = true, core = core,
        ) >= 0
        val stable = if (stableSeconds.isFinite()) maxOf(0.0, stableSeconds) else 0.0
        val outgoingSectionStart = lastSectionEnd + stable
        // The diagnostic computes outgoingSectionEnd = max(trackSeconds, start + 5s) and then
        // outgoingEnd = min(outgoingSectionEnd, trackSeconds). The clamp makes outgoingEnd the
        // track end, while the unclamped 5 s span is still what the incoming rhythmic search below
        // uses. Keep both values so the two roles stay distinct (the target behaves this way).
        val outgoingSectionEnd = maxOf(
            outgoingDurationSeconds,
            outgoingSectionStart + MAX_OUTGOING_SECONDS
        )
        val outgoingEnd = minOf(outgoingSectionEnd, outgoingDurationSeconds)
        val sectionMissing = !outgoingSectionStart.isFinite() ||
            !outgoingEnd.isFinite() ||
            !(outgoingEnd > outgoingSectionStart)

        // ---- Incoming: non-silent / rhythmic start and trend tag (5281-5312). ----
        val nonSilentStart = incomingNonSilentStartOrdered(
            incomingSamples,
            firstSection.startTime,
            firstSection.endTime
        )
        val outgoingSpan = outgoingSectionEnd - outgoingSectionStart
        val rhythmicStart = if (outgoingSpan.isFinite() && outgoingSpan > 0.0) {
            incomingRhythmicStart(incoming, outgoingSpan)
        } else {
            Double.NaN
        }
        val incomingStart = when {
            nonSilentStart.isFinite() && rhythmicStart.isFinite() ->
                maxOf(nonSilentStart, rhythmicStart)
            nonSilentStart.isFinite() -> nonSilentStart
            rhythmicStart.isFinite() -> rhythmicStart
            else -> Double.NaN
        }
        val incomingTag = sectionTrendTagOrdered(
            incomingSamples,
            firstSection.startTime,
            firstSection.endTime,
            outgoing = false, core = core,
        )
        val incomingTrend = if (core == PlannerCore.CORE27) incomingTag in 0..0x3f else incomingTag >= 0

        if (sectionMissing || !outgoingTrend || !incomingTrend) return null

        val styling = stylingRegionsFromSections(
            outgoingStart = outgoingSectionStart,
            outgoingEnd = outgoingEnd,
            incomingStart = incomingStart,
            incomingTrackSeconds = incomingDurationSeconds
        ) ?: return null
        // The module path already clamps outgoingEnd to the track, so this re-clamp is defensive;
        // the target still runs truncateStylingRegions before placement and scoring.
        val truncated = truncateStylingRegions(styling, outgoingDurationSeconds) ?: return null

        val outgoingNonSilentSeconds = outgoingNonSilentDurationOrdered(
            outgoingSamples,
            lastSectionEnd
        )

        // Target arming projection: assetProjection = assetDurationUs == null ? catalogProjection
        // : outgoingAfterPlacement(..., assetDurationUs) (TransitionDiagnostics 5345-5349), and
        // only ALLOWED arms Smart (5412). catalogProjection is UNKNOWN when outgoingUs is absent,
        // and providerComplete requires assetProjection != UNKNOWN (5367); a missing current
        // position therefore rejects the candidate whether or not an observed asset is known.
        // A known position uses the observed asset duration when known, catalog otherwise.
        if (currentOutgoingPositionSeconds == null) return null
        val placementDuration = observedOutgoingDurationSeconds ?: outgoingDurationSeconds
        if (outgoingAfterPlacement(
                truncated, currentOutgoingPositionSeconds, placementDuration
            ) != AfterPlacement.ALLOWED
        ) {
            return null
        }
        // Target TahoePolicyRequest.candidateBounds -> incomingInSong: the incoming region end must
        // fit inside the observed asset duration. A missing observed incoming duration is UNKNOWN
        // in the policy ledger; pure fixtures without asset information leave it unconstrained.
        if (observedIncomingDurationSeconds != null &&
            !(truncated.incomingEnd <= observedIncomingDurationSeconds)
        ) {
            return null
        }

        val scores = scoreCandidates(
            truncated,
            incomingTag,
            outgoingNonSilentSeconds,
            lateToEarly, core
        )
        var bestStyle = -1
        var bestScore = 0.0
        for (candidate in scores) {
            if (candidate.score.isFinite() && candidate.score > bestScore) {
                bestScore = candidate.score
                bestStyle = candidate.style
            }
        }
        if (bestStyle < 0) return null

        return SmartCrossFadeDecision(
            styleId = bestStyle,
            score = bestScore,
            regions = truncated,
            incomingTag = incomingTag,
            outgoingNonSilentSeconds = outgoingNonSilentSeconds
        )
    }

    /**
     * Section loudness trend tag (TahoeSmartCrossFade.sectionTrendTag, 25G83 0x27ecaed14 and
     * 0x27ecd7418-0x27ecd742c). [samples] are sorted by song time here.
     *
     * Outgoing: compares the mean of the section [start, end] with the mean of the tail at/after
     * the section end (samples exactly at `end` belong to the tail). Only a strong fall is
     * accepted; the returned tag is `0x40 | consistencyBit`, or -1 when no fall/fade is present.
     *
     * Incoming: compares the section mean with the mean of all samples from the start of the map
     * through the samples at `start` (the head); a strong rise returns the consistency bit
     * (0/1/2), a delta inside +/-6 dB returns [TREND_NEUTRAL], a strong fall returns
     * `0x40 | consistencyBit`, and missing section/head samples return [TREND_UNAVAILABLE].
     *
     * Reference nuance: the comment at TahoeSmartCrossFade.java:61-64 says rising is
     * `0x80|bit`, but the implementation returns `consistencyBit(delta, consistent)` for a rise.
     * A strong consistent rise therefore yields tag 0 and selects styles 3/33. This port follows
     * the implementation, not the comment.
     */
    fun sectionTrendTag(
        samples: List<LoudnessSample>,
        section: Section,
        outgoing: Boolean
    ): Int = sectionTrendTagOrdered(
        samples.sortedBy { it.songTime },
        section.startTime,
        section.endTime,
        outgoing
    )

    /** TahoeSmartCrossFade.acceptsSectionTrend: the tag exists (outgoing: a falling trend). */
    fun acceptsSectionTrend(
        samples: List<LoudnessSample>,
        section: Section,
        outgoing: Boolean
    ): Boolean = sectionTrendTag(samples, section, outgoing) >= 0

    /**
     * 25G83 0x27ecaf460: the region's continuity bit. A delta inside the 1 dB deadband, or a
     * region whose level changes direction at least twice, reports 1; otherwise a fall reports 2
     * and a rise reports 0.
     */
    fun consistencyBit(delta: Double, consistent: Boolean): Int {
        if (abs(delta) < TREND_DEADBAND_DB) return 1
        if (!consistent) return 1
        return if (delta < 0.0) 2 else 0
    }

    /**
     * 25G83 0x27ecd9860: only incoming tag 0 selects 3/33; every other code (0x80 neutral,
     * 0xFE unavailable, 0x40|bit fall and the 1/2 rise codes) selects 4/44. A non-silent
     * outgoing run of at least 5 s selects 3/4, a shorter run selects 33/44.
     */
    fun preferredStyleFromTrend(incomingTag: Int, outgoingNonSilentSeconds: Double): Int {
        val longTail = outgoingNonSilentSeconds >= LONG_TAIL_SECONDS
        if ((incomingTag and 0xFF) == 0) return if (longTail) 3 else 33
        return if (longTail) 4 else 44
    }

    /**
     * TahoeSmartCrossFade.scoreCandidates: one positive candidate score for the preferred style
     * and 0.0 for the other three. With [lateToEarly] the score carries the placement endpoint
     * term `0.001 * (outgoingEnd - incomingEnd)`; the target module always passes true.
     */
    fun scoreCandidates(
        regions: SmartCrossFadeRegions?,
        incomingTag: Int,
        outgoingNonSilentSeconds: Double,
        lateToEarly: Boolean,
        core: PlannerCore = PlannerCore.CORE26,
    ): List<CandidateScore> {
        if (regions == null || incomingTag < 0 || core == PlannerCore.CORE27 && incomingTag > 0x3f) return emptyList()
        val preferredStyle = preferredStyleFromTrend(incomingTag, outgoingNonSilentSeconds)
        val endTimeTerm = if (lateToEarly) regions.outgoingEnd - regions.incomingEnd else 0.0
        val score = (if (core == PlannerCore.CORE27) 10.0 else BASE_STYLE_SCORE) + END_TIME_SCORE_WEIGHT * endTimeTerm
        return listOf(
            CandidateScore(3, if (preferredStyle == 3) score else 0.0),
            CandidateScore(33, if (preferredStyle == 33) score else 0.0),
            CandidateScore(4, if (preferredStyle == 4) score else 0.0),
            CandidateScore(44, if (preferredStyle == 44) score else 0.0)
        )
    }

    /**
     * Native Smart region builder (TahoeSmartCrossFade.stylingRegionsFromSections). The outgoing
     * span supplies the transition duration; the incoming region starts at [incomingStart] and is
     * aligned to the same duration. The outgoing end is not shortened to the incoming section
     * length and there is no 60 s cap; only the 2 s minimum and the incoming remainder apply.
     */
    fun stylingRegionsFromSections(
        outgoingStart: Double,
        outgoingEnd: Double,
        incomingStart: Double,
        incomingTrackSeconds: Double
    ): SmartCrossFadeRegions? {
        if (!outgoingStart.isFinite() || !outgoingEnd.isFinite() ||
            !incomingStart.isFinite() || !incomingTrackSeconds.isFinite() ||
            outgoingStart < 0.0 || outgoingEnd <= outgoingStart ||
            incomingStart < 0.0 || incomingTrackSeconds <= 0.0
        ) {
            return null
        }
        val duration = outgoingEnd - outgoingStart
        if (!(duration >= MIN_TRUNCATED_SECONDS)) return null
        if (incomingTrackSeconds - incomingStart < duration) return null
        return SmartCrossFadeRegions(
            outgoingStart = outgoingStart,
            outgoingEnd = outgoingEnd,
            incomingStart = incomingStart,
            incomingEnd = incomingStart + duration
        )
    }

    /**
     * TahoeSmartCrossFade.truncateStylingRegions: clamps the outgoing end to the track and keeps
     * the incoming side aligned to the resulting duration. Returns null when the outgoing start
     * is at/after the track end or the kept span is shorter than 2 s.
     */
    fun truncateStylingRegions(
        regions: SmartCrossFadeRegions?,
        outgoingTrackSeconds: Double
    ): SmartCrossFadeRegions? {
        if (regions == null || regions.outgoingStart >= outgoingTrackSeconds) return null
        val outgoingEnd = minOf(regions.outgoingEnd, outgoingTrackSeconds)
        val duration = outgoingEnd - regions.outgoingStart
        if (!(duration >= MIN_TRUNCATED_SECONDS)) return null
        return SmartCrossFadeRegions(
            outgoingStart = regions.outgoingStart,
            outgoingEnd = outgoingEnd,
            incomingStart = regions.incomingStart,
            incomingEnd = regions.incomingStart + duration
        )
    }

    /**
     * TahoeSmartCrossFade.outgoingAfterPlacement (0x2721dd674). A missing position is UNKNOWN; a
     * position outside [0, outgoingDurationSeconds] is INVALID_REQUEST and is validated before the
     * region check. Smart is ALLOWED only while the current song position has not passed the
     * outgoing region start (`outgoingStart >= current && outgoingEnd >= current`), hence TOO_EARLY
     * for a position already inside or after the region.
     */
    fun outgoingAfterPlacement(
        regions: SmartCrossFadeRegions?,
        currentOutgoingPositionSeconds: Double?,
        outgoingDurationSeconds: Double
    ): AfterPlacement {
        if (currentOutgoingPositionSeconds == null) return AfterPlacement.UNKNOWN
        val currentSeconds = currentOutgoingPositionSeconds
        // Tahoe 0x2721dd674 validates the request before checking the region.
        if (!(currentSeconds >= 0.0 && currentSeconds <= outgoingDurationSeconds)) {
            return AfterPlacement.INVALID_REQUEST
        }
        if (regions == null) return AfterPlacement.NO_REGIONS
        return if (regions.outgoingStart >= currentSeconds && regions.outgoingEnd >= currentSeconds) {
            AfterPlacement.ALLOWED
        } else {
            AfterPlacement.TOO_EARLY
        }
    }

    /**
     * TahoeSmartCrossFade.outgoingStableDuration: length of the stable prefix of the tail at and
     * after [section]'s end before a fade-out starts. The tail is smoothed with a 0.5/0.5
     * recursive average (the first smoothed value equals the first raw sample); the scan returns
     * the first time whose 1 s least-squares slope is <= -1 dB/s over a consistent trend.
     *
     * UNVERIFIED LOCAL HEURISTIC (TahoeSmartCrossFade.java:342-344): the 0.5/0.5 smoothing and the
     * direction-change consistency test are not traced to the 25G83 provider; they are what the
     * reference collects and are kept here.
     *
     * Returns NaN when there is no tail sample, no sample inside [section.startTime,
     * section.endTime], or the first sample at/after the section start is already past the
     * section end (the reference's missing-map / missing-sample paths).
     */
    fun outgoingStableDuration(samples: List<LoudnessSample>, section: Section): Double =
        outgoingStableDurationOrdered(
            samples.sortedBy { it.songTime },
            section.startTime,
            section.endTime
        )

    /**
     * TahoeSmartCrossFade.outgoingNonSilentDuration: duration of the contiguous run of samples
     * louder than -30 dB starting at the first sample at/after [lastSectionEnd]. The run yields
     * 0.0 when its fade rate exceeds 1 dB/s in magnitude (1e-4 slack, as in the reference) or its
     * average is not above -30 dB; a single-sample run has an undefined slope and also yields 0.0.
     * Empty samples / a non-finite end map to the reference's null-map NaN.
     */
    fun outgoingNonSilentDuration(
        samples: List<LoudnessSample>,
        lastSectionEnd: Double
    ): Double = outgoingNonSilentDurationOrdered(
        samples.sortedBy { it.songTime },
        lastSectionEnd
    )

    /**
     * TahoeSmartCrossFade.incomingNonSilentStart: earliest time of the contiguous > -30 dB run
     * ending at the last sample before/at the first section's start. A sample exactly at the
     * section start replaces that anchor; a silent anchor returns NaN. The scan only requires the
     * first sample at/after the section start to be no later than the section end.
     */
    fun incomingNonSilentStart(samples: List<LoudnessSample>, firstSection: Section): Double =
        incomingNonSilentStartOrdered(
            samples.sortedBy { it.songTime },
            firstSection.startTime,
            firstSection.endTime
        )

    /**
     * TahoeSmartCrossFade.incomingRhythmicStart(events, outgoingDuration): the rhythmic anchor
     * for the incoming start section. The reference searches the last two non-beat events before
     * the first scale-3 section boundary, in their original order: the earlier one is returned if
     * it is within [outgoingDurationSeconds] of the boundary, otherwise the later one, otherwise
     * NaN. Beats (scale 0) are skipped; a missing section boundary returns NaN.
     *
     * TransitionInfo mapping: the reference's FlexTempo stream carries scale 3 = section marker,
     * 2 = segment marker, 1 = bar and 0 = beat. This port builds event lists from sections,
     * downbeats, beats and the tempo-segment boundaries (`tempoSegments` internal starts -> scale
     * 2); section markers win over segment/bar markers at the same time, and a segment marker wins
     * over a bar marker. The segment times themselves are the bridge's tempo-segment boundaries,
     * not Apple's private videoEvents, so this remains an input-model approximation for F11.
     */
    fun incomingRhythmicStart(incoming: TransitionInfo, outgoingDurationSeconds: Double): Double {
        val events = structureEvents(incoming)
        var sectionStart = Double.NaN
        for (event in events) {
            if (event.scale == SECTION_SCALE) {
                sectionStart = event.time
                break
            }
        }
        if (sectionStart.isNaN()) return Double.NaN

        var previous = Double.NaN
        var latest = Double.NaN
        for (event in events) {
            if (event.time >= sectionStart) break
            if (event.scale == BEAT_SCALE) continue
            previous = latest
            latest = event.time
        }
        // The reference checks the last two preceding non-beat events in their original order.
        if (sectionStart - previous <= outgoingDurationSeconds) return previous
        if (sectionStart - latest <= outgoingDurationSeconds) return latest
        return Double.NaN
    }

    // ---- internals ----

    private data class StructureEvent(val time: Double, val scale: Int)

    /**
     * Reconstructs the FlexTempo event stream from TransitionInfo (see
     * [incomingRhythmicStart] for the scale mapping and the scale-2 approximation). The reference
     * event for a section boundary is a single scale-3 event, so a downbeat at a section boundary
     * is not added twice.
     */
    private fun structureEvents(info: TransitionInfo): List<StructureEvent> {
        if (info.flexEvents.isNotEmpty()) {
            // Real Apple videoEvents: scale 2 segment and scale 3 section markers are exact.
            return info.flexEvents.sortedBy { it.time }.map { StructureEvent(it.time, it.scale) }
        }
        val events = ArrayList<StructureEvent>()
        val sectionBoundaries = HashSet<Double>()
        for (section in info.sections) {
            sectionBoundaries.add(section.startTime)
            sectionBoundaries.add(section.endTime)
        }
        // Target tempo segments start on non-short events; the bridge's TempoSegment boundaries
        // are our available scale-2 approximation. Section markers take precedence at the same
        // time, and a segment marker replaces the bar marker at that time (one event per time).
        val segmentBoundaries = HashSet<Double>()
        for (index in 1 until info.tempoSegments.size) {
            segmentBoundaries.add(info.tempoSegments[index].startTime)
        }
        for (beat in info.beats) {
            if (beat.time !in sectionBoundaries && beat.time !in segmentBoundaries) {
                events.add(StructureEvent(beat.time, BEAT_SCALE))
            }
        }
        for (time in segmentBoundaries) {
            if (time !in sectionBoundaries) events.add(StructureEvent(time, SEGMENT_SCALE))
        }
        for (downbeat in info.downbeatList) {
            if (downbeat.time !in sectionBoundaries && downbeat.time !in segmentBoundaries) {
                events.add(StructureEvent(downbeat.time, BAR_SCALE))
            }
        }
        for (time in sectionBoundaries) events.add(StructureEvent(time, SECTION_SCALE))
        events.sortWith(compareBy<StructureEvent> { it.time }.thenBy { it.scale })
        return events
    }

    private fun sectionTrendTagOrdered(
        samples: List<LoudnessSample>,
        start: Double,
        end: Double,
        outgoing: Boolean,
        core: PlannerCore = PlannerCore.CORE26,
    ): Int {
        if (samples.isEmpty() || !start.isFinite() || !end.isFinite()) {
            return if (outgoing) -1 else TREND_UNAVAILABLE
        }
        val count = samples.size
        var sectionStart = 0
        while (sectionStart < count && samples[sectionStart].songTime < start) sectionStart++
        var sectionEnd = sectionStart
        while (sectionEnd < count && samples[sectionEnd].songTime <= end) sectionEnd++
        if (sectionStart == sectionEnd) return if (outgoing) -1 else TREND_UNAVAILABLE

        if (outgoing) {
            // Samples exactly at the section end belong to the tail.
            var tailStart = sectionEnd
            while (tailStart > sectionStart && samples[tailStart - 1].songTime == end) tailStart--
            if (tailStart == count) return -1
            val sectionMean = meanLevel(samples, sectionStart, sectionEnd)
            val tailMean = meanLevel(samples, tailStart, count)
            val delta = tailMean - sectionMean
            val consistent = hasConsistentTrend(samples, tailStart, count)
            if (core == PlannerCore.CORE27) {
                val slope = loudnessSlope(samples, tailStart, count, Double.POSITIVE_INFINITY)
                return if (delta <= -TREND_DELTA_DB && consistent && slope.isFinite() &&
                    slope <= -TREND_DEADBAND_DB
                ) 0x41 else -1
            }
            val consistency = consistencyBit(delta, consistent)
            val tag = when {
                delta <= -TREND_DELTA_DB -> 0x40 or consistency
                delta >= TREND_DELTA_DB -> consistency
                else -> TREND_NEUTRAL
            }
            // 25G83 0x27ecd7418-0x27ecd742c:
            // tag <= 0xFD && (tag & 0xC0) == 0x40 && (tag & 0x3F) != 0.
            val fading = delta <= -TREND_DELTA_DB &&
                (tag and 0xC0) == 0x40 &&
                (tag and 0x3F) != 0
            return if (fading) tag else -1
        }

        // headEnd is the first sample of the section after the section start.
        var headEnd = sectionStart
        while (headEnd < sectionEnd && samples[headEnd].songTime == start) headEnd++
        if (headEnd == 0) return TREND_UNAVAILABLE
        val headMean = meanLevel(samples, 0, headEnd)
        val sectionMean = meanLevel(samples, sectionStart, sectionEnd)
        val delta = sectionMean - headMean
        val consistent = hasConsistentTrend(samples, 0, headEnd)
        if (core == PlannerCore.CORE27) {
            if (delta < TREND_DELTA_DB) return TREND_NEUTRAL
            val slope = loudnessSlope(samples, 0, headEnd, Double.POSITIVE_INFINITY)
            return if (slope.isFinite() && slope >= TREND_DEADBAND_DB && consistent) 0 else 1
        }
        return when {
            delta >= TREND_DELTA_DB -> consistencyBit(delta, consistent)
            delta > -TREND_DELTA_DB -> TREND_NEUTRAL
            else -> 0x40 or consistencyBit(delta, consistent)
        }
    }

    private fun outgoingStableDurationOrdered(
        samples: List<LoudnessSample>,
        sectionStart: Double,
        sectionEnd: Double
    ): Double {
        if (samples.isEmpty() || !sectionStart.isFinite() || !sectionEnd.isFinite()) {
            return Double.NaN
        }
        val count = samples.size
        var firstSectionSample = 0
        while (firstSectionSample < count && samples[firstSectionSample].songTime < sectionStart) {
            firstSectionSample++
        }
        var firstTailSample = firstSectionSample
        while (firstTailSample < count && samples[firstTailSample].songTime < sectionEnd) {
            firstTailSample++
        }
        if (firstTailSample == count ||
            firstSectionSample == count ||
            samples[firstSectionSample].songTime > sectionEnd
        ) {
            return Double.NaN
        }
        // 0.5/0.5 tail smoothing; the first iteration averages the first raw sample with itself.
        val smoothed = ArrayList<LoudnessSample>(count - firstTailSample)
        var level = samples[firstTailSample].value
        for (index in firstTailSample until count) {
            val sample = samples[index]
            level = level * 0.5 + sample.value * 0.5
            smoothed.add(LoudnessSample(level, sample.songTime))
        }
        return stableDurationBeforeFadeOut(smoothed, 0, smoothed.size)
    }

    private fun stableDurationBeforeFadeOut(
        samples: List<LoudnessSample>,
        firstSample: Int,
        endSample: Int
    ): Double {
        if (firstSample >= endSample) return 0.0
        val start = samples[firstSample].songTime
        val lastStart = samples[endSample - 1].songTime - WINDOW_SECONDS
        for (index in firstSample until endSample) {
            val time = samples[index].songTime
            if (time > lastStart) break
            val slope = loudnessSlope(samples, index, endSample, time + WINDOW_SECONDS)
            if (slope <= -MAX_FADE_RATE && hasConsistentTrend(samples, index, endSample)) {
                return time - start
            }
        }
        return 0.0
    }

    private fun outgoingNonSilentDurationOrdered(
        samples: List<LoudnessSample>,
        lastSectionEnd: Double
    ): Double {
        if (samples.isEmpty() || !lastSectionEnd.isFinite()) return Double.NaN
        val count = samples.size
        var first = 0
        while (first < count && samples[first].songTime < lastSectionEnd) first++
        var end = first
        while (end < count && samples[end].value > MIN_AVG_LOUDNESS) end++
        if (end == first) return 0.0
        val average = meanLevel(samples, first, end)
        val fadeRate = loudnessSlope(samples, first, end, Double.POSITIVE_INFINITY)
        if (!(average > MIN_AVG_LOUDNESS) ||
            !(abs(fadeRate) <= MAX_FADE_RATE + NON_SILENT_FADE_RATE_EPSILON)
        ) {
            return 0.0
        }
        return samples[end - 1].songTime - samples[first].songTime
    }

    private fun incomingNonSilentStartOrdered(
        samples: List<LoudnessSample>,
        sectionStart: Double,
        sectionEnd: Double
    ): Double {
        if (samples.isEmpty() || !sectionStart.isFinite() || !sectionEnd.isFinite()) {
            return Double.NaN
        }
        val sampleCount = samples.size
        var index = 0
        var lastBeforeOrAtStart = -1
        while (index < sampleCount && samples[index].songTime < sectionStart) {
            lastBeforeOrAtStart = index
            index++
        }
        if (index == sampleCount || samples[index].songTime > sectionEnd) return Double.NaN
        if (samples[index].songTime == sectionStart) lastBeforeOrAtStart = index
        var start = Double.NaN
        var sample = lastBeforeOrAtStart
        while (sample >= 0) {
            if (samples[sample].value <= MIN_AVG_LOUDNESS) break
            start = samples[sample].songTime
            sample--
        }
        return start
    }

    private fun meanLevel(samples: List<LoudnessSample>, start: Int, end: Int): Double {
        var sum = 0.0
        for (index in start until end) sum += samples[index].value
        return sum / (end - start)
    }

    /**
     * Least-squares slope in dB/s over samples [start, end) whose songTime is <= [lastTime];
     * NaN when the time variance is zero (TahoeSmartCrossFade.loudnessSlope).
     */
    private fun loudnessSlope(
        samples: List<LoudnessSample>,
        start: Int,
        end: Int,
        lastTime: Double
    ): Double {
        var sumTime = 0.0
        var sumLevel = 0.0
        var sumTimeSquared = 0.0
        var sumTimeLevel = 0.0
        var count = 0
        for (index in start until end) {
            val time = samples[index].songTime
            if (time > lastTime) break
            val level = samples[index].value
            sumTime += time
            sumLevel += level
            sumTimeSquared += time * time
            sumTimeLevel += time * level
            count++
        }
        val denominator = count * sumTimeSquared - sumTime * sumTime
        return if (denominator == 0.0) {
            Double.NaN
        } else {
            (count * sumTimeLevel - sumTime * sumLevel) / denominator
        }
    }

    /**
     * UNVERIFIED LOCAL HEURISTIC (TahoeSmartCrossFade.java:392-394): direction-change counting
     * over [start, end). Fewer than four samples are consistent by definition; from four up, two
     * changes of direction are inconsistent.
     */
    private fun hasConsistentTrend(samples: List<LoudnessSample>, start: Int, end: Int): Boolean {
        if (end - start < 4) return true
        var hasDirection = false
        var rising = false
        var changes = 0
        for (index in start + 1 until end) {
            val difference = samples[index].value - samples[index - 1].value
            if (difference == 0.0) continue
            val nextRising = difference > 0.0
            if (hasDirection && rising != nextRising && ++changes == 2) return false
            rising = nextRising
            hasDirection = true
        }
        return true
    }

    private fun hasNonFiniteSample(samples: List<LoudnessSample>): Boolean =
        samples.any { !it.value.isFinite() || !it.songTime.isFinite() }

    /**
     * TransitionInfo is external metadata; a non-finite or reversed section cannot come from the
     * target's songStructure (consecutive ordered scale-3 markers). Decline rather than mirror
     * undefined native behaviour.
     */
    private fun isUsableSection(section: Section): Boolean =
        section.startTime.isFinite() &&
            section.endTime.isFinite() &&
            section.endTime >= section.startTime
}
