package dev.amautomix.automix.bridge

import dev.amautomix.automix.catalog.StyleCatalog
import dev.amautomix.automix.catalog.StyleDef
import dev.amautomix.automix.dsp.Core27StereoDsp
import dev.amautomix.automix.model.Beat
import dev.amautomix.automix.model.FlexMarker
import dev.amautomix.automix.model.LoudnessModel
import dev.amautomix.automix.model.LoudnessSample
import dev.amautomix.automix.model.Phrase
import dev.amautomix.automix.model.Section
import dev.amautomix.automix.model.StableRange
import dev.amautomix.automix.model.TempoSegment
import dev.amautomix.automix.model.Tonality
import dev.amautomix.automix.model.TonalityCompatibility
import dev.amautomix.automix.model.TonalityMode
import dev.amautomix.automix.model.TonalityRules
import dev.amautomix.automix.model.TonalityTonic
import dev.amautomix.automix.model.TransitionInfo
import dev.amautomix.automix.model.VocalActivityRegion
import dev.amautomix.automix.model.flexSectionIntervals
import dev.amautomix.automix.model.flexTempoSegments
import dev.amautomix.automix.model.snappedFlexDownbeats
import dev.amautomix.automix.events.toFlexSequence
import dev.amautomix.automix.planner.GenreTree
import dev.amautomix.automix.planner.NaturalLogTempoCompatibility
import dev.amautomix.automix.planner.Selector
import dev.amautomix.automix.planner.TempoGateMode
import dev.amautomix.automix.planner.WeightedCandidate
import dev.amautomix.automix.scheduler.PlaybackEndState
import dev.amautomix.automix.planner.AutoMixPlanner
import dev.amautomix.automix.planner.DeadAirRegions
import dev.amautomix.automix.planner.FallbackGainRamp
import dev.amautomix.automix.planner.FallbackStyle
import dev.amautomix.automix.planner.LoudnessProvider
import dev.amautomix.automix.planner.PlannerCore
import dev.amautomix.automix.planner.PlannerInput
import dev.amautomix.automix.planner.PlannedTransition
import dev.amautomix.automix.planner.Candidate
import dev.amautomix.automix.planner.RecipeBars
import dev.amautomix.automix.planner.ScheduleAdmission
import dev.amautomix.automix.planner.SmartCrossFadePlanner
import dev.amautomix.automix.planner.StrategyFamily
import dev.amautomix.automix.planner.TimeSpan
import dev.amautomix.automix.scheduler.ClockOrigin
import dev.amautomix.automix.scheduler.LaneExpander
import dev.amautomix.automix.scheduler.ResolvedRamp
import dev.amautomix.automix.scheduler.RateSchedule
import dev.amautomix.automix.render.DspParameter
import dev.amautomix.automix.render.DualLaneMixPoint
import dev.amautomix.automix.render.LaneProgram
import dev.amautomix.automix.render.PureDataRenderer
import dev.amautomix.automix.render.RenderRequest
import dev.amautomix.automix.render.TimeRegion
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.math.sin

/**
 * One side of a planned transition: the Apple server analysis the cupertino decision
 * chain needs, plus the catalog planning data. Times in [AppleAudioAnalysis] are song-local.
 *
 * [apple] is null for local/non-catalog tracks or a song Apple has no analysis for; the bridge
 * then has no beat grid, flex structure, loudness or vocal map and can only offer the A1 fallback
 * (which needs durations alone). [localLoudness] is the on-device whole-song curve for a track
 * without an Apple loudnessCurve (decoded from the local/downloaded file): it replaces the
 * missing Apple curve for the outgoing gate, trailing-loudness ratio and DeadAir/Gapless, while
 * beat/section structure still comes from Apple only.
 */
data class CupertinoTrack(
    val apple: AppleAudioAnalysis?,
    val genreIds: Set<Int> = emptySet(),
    val durationMs: Long,
    /** Observed media/asset duration when different from the catalog planning duration. */
    val observedAssetDurationMs: Long? = null,
    /** On-device 50 fps whole-song loudness curve, used when Apple publishes no curve. */
    val localLoudness: List<LoudnessSample>? = null,
    val genreTree: GenreTree? = null,
    val supportsSmartTransitions: Boolean? = null,
    val previousEndState: PlaybackEndState? = null,
)

/** Which pass of the A1 chain produced a [CupertinoAutoMixDecision]. */
enum class CupertinoAutoMixSource {
    /** A beat-matched style won in AutoMixPlanner.plan. */
    BeatMatched,

    /** A Smart crossfade style (3, 33, 4 or 44) won before the fallback tiers. */
    Smart,

    /**
     * No beat-matched winner: the A1 fallback candidate stands in — the constant-power cross-fade
     * over the last 2 s of the outgoing and the first 2 s of the incoming.
     */
    FallbackCrossfade,

    /**
     * No beat-matched winner and both Apple loudness curves describe a dead-air region: the
     * gapless variant (outgoing fades out over the last 0.3 s of dead air, incoming stays at 1).
     */
    FallbackDeadAir,
}

/**
 * The decision the iOS-27.2.1 chain made, next to the [SmartAutoMixPlan] shape the
 * controller already consumes. [styleId]/[styleName] are carried for logging/UI.
 *
 * A beat-matched decision carries its family, relationship and matched bars; the A1 fallback
 * candidate (see [CupertinoAutoMixSource.FallbackCrossfade] / [CupertinoAutoMixSource.FallbackDeadAir])
 * has no beat-matched family, keeps a 1x relationship and carries the catalog id/name of the
 * non-beat-matched style whose gain instructions its ramps match (1 "constant-power cross-fade",
 * 0 "Gapless").
 */
data class CupertinoAutoMixDecision(
    val plan: SmartAutoMixPlan,
    override val styleId: Int,
    val styleName: String,
    /** The beat-matched strategy family; null for the A1 fallback candidate. */
    val family: StrategyFamily?,
    val relationship: Double,
    val matchedBars: Int,
    override val score: Double,
    /** Which pass produced this decision; [CupertinoAutoMixSource.BeatMatched] by default. */
    val source: CupertinoAutoMixSource = CupertinoAutoMixSource.BeatMatched,
    /** Debug-only per-side provenance: struct=model/derived vocals=apple/model instr=ok/none. */
    val inputSummary: String = "",
    /** Debug-only: effective outgoing/incoming window ends in song-local ms. */
    val outgoingEndMs: Long = 0L,
    val incomingEndMs: Long = 0L,
    val core: PlannerCore,
) : WeightedCandidate {
    /** True when the A1 fallback candidate (cross-fade or dead-air/gapless) produced this plan. */
    /** Prepare one post-pitch graph per deck off the audio thread, only for Core 27 Beat. */
    fun createStereoDsp(sampleRate: Int, outgoing: Boolean): Core27StereoDsp? {
        if (core != PlannerCore.CORE27 || source != CupertinoAutoMixSource.BeatMatched) return null
        val automation = plan.styleFilters ?: return null
        val ramps = if (outgoing) automation.outgoingRamps else automation.incomingRamps
        return Core27StereoDsp(sampleRate, ramps)
    }

    val fallback: Boolean
        get() = source == CupertinoAutoMixSource.FallbackCrossfade ||
            source == CupertinoAutoMixSource.FallbackDeadAir
}

/**
 * Bridges Apple's server analysis to the cupertino-mix decision layer.
 *
 * What comes from where (no on-device analysis model):
 *  - beats / bars / bpm: Apple audio-analysis, song-local.
 *  - flex events: real flexml-analysis videoEvents; when the optional flexml resource is absent,
 *    the target's bar-domain fallback builds the same scale 0/1/3 event table from the
 *    audio-analysis beats and bars (every 16th bar is a section marker), one tempo segment and
 *    one stable range. Without beats/bars/flexml there is no structure and Beat/Smart decline.
 *  - key -> tonalityTag, melodicness -> style 9 eligibility; vocal activity: Apple's
 *    audio-analysis vocalActivity only (missing means no vocal map, exactly like the target).
 *  - loudness: Apple audio-analysis loudnessCurve (extend=loudnessCurve) first; for local or
 *    downloaded tracks without one, the on-device 50 fps curve ([CupertinoTrack.localLoudness])
 *    stands in. Missing maps skip the outgoing gate, leave the trailing ratio at 1.0 and make
 *    Smart/DeadAir ineligible (target prerequisites).
 *  - Core 27 needs two genre trees for BeatMatched. Missing trees leave its Smart,
 *    DeadAir and Fallback policies available. The selected core stays fixed for the pair.
 */
object CupertinoAutoMixBridge {
    /** Fallback beats-per-bar when the beat/bar grid is unusable. */
    private const val DEFAULT_BEATS_PER_BAR = 4
    private const val PHRASE_BARS = 8
    /** Target fallbackTempo: every 16th bar is a raw section marker (scale 3). */
    private const val FALLBACK_SECTION_BARS = 16
    private const val CORE27_MARGIN_MS = 10_500L
    private const val MIN_RATE = 0.5
    private const val MAX_RATE = 2.0

    /** preferred_step of am_apple_build_beat_matched_steps / the smoke vectors. */
    private const val RATE_STEP_SECONDS = 0.5

    // A1 fallback: the native fallback candidate is not one of the 27.2.1 beat-matched styles. Its
    // gain ramps (ease-in-0.5 1 -> 0 / ease-out-0.5 0 -> 1, tags 0 / 64) are exactly what catalog
    // style 1 "constant-power cross-fade" renders over the same regions, and the dead-air ramps
    // (outgoing placement [1.0, -0.3]..[1.0], incoming [0.0]..[0.0, +0.3]) are catalog style 0
    // "Gapless". Those ids/names are carried for logs/UI; no beat-matched family applies.
    private const val FALLBACK_STYLE_ID = 1
    private const val FALLBACK_STYLE_NAME = "constant-power cross-fade"
    private const val DEAD_AIR_STYLE_ID = 0
    private const val DEAD_AIR_STYLE_NAME = "Gapless"

    // 25A354 lower-policy base scores (TahoeLowerPolicyScore): dead air outranks the plain fallback
    // (25G83 outer order Beat -> Smart -> DeadAir -> Fallback). The score is
    // base + 0.001 * (leadEnd - followEnd) evaluated on the algorithm's own styling regions
    // (TahoeLowerPolicyScore 5-14; TransitionDiagnostics 479-481 and 5442-5445).
    private const val FALLBACK_POLICY_SCORE = 1.0
    private const val DEAD_AIR_POLICY_SCORE = 2.0
    private const val LOWER_POLICY_ENDPOINT_WEIGHT = 0.001

    // Dead-air selection mirrors the target policy: any positive-length regions returned by
    // am_apple_dead_air_regions are a valid DeadAir candidate and DeadAir precedes Fallback in
    // the outer order (TahoeTransitionStrategy.OUTER_ORDER; TahoeTransitionPlans.deadAir only
    // requires leadEnd > leadStart and followEnd > followStart). There is no 0.3 s minimum.
    // (The app controller still floors every planned transition to 300 ms when executed.)

    /** Native render sampling period (LaneExpander.DEFAULT_SAMPLE_PERIOD_SECONDS). */
    private const val GAIN_SAMPLE_SECONDS = 0.02

    private fun enabled(a: CupertinoTrack, b: CupertinoTrack): Boolean =
        a.supportsSmartTransitions != false && b.supportsSmartTransitions != false

    private fun beatEligible(a: CupertinoTrack, b: CupertinoTrack, left: TransitionInfo, right: TransitionInfo): Boolean {
        fun acceptable(analysis: AppleAudioAnalysis?): Boolean = analysis != null &&
            analysis.acousticness?.let { it < 0.85 || it > 1.0 } != false &&
            analysis.danceability?.let { it in 0.3..1.0 } != false
        if (!acceptable(a.apple) || !acceptable(b.apple)) return false
        fun signature(track: TransitionInfo): Int? {
            val beats = track.toFlexSequence().downbeats
            if (beats.size < 2) return null
            return (beats[1].eventOrdinal - beats[0].eventOrdinal - 1).takeIf { it > 0 }
        }
        val x = signature(left)
        val y = signature(right)
        if (x != null && y != null && x != y) return false
        val lead = left.tempoSegments.singleOrNull()?.bpm ?: return true
        val follow = right.tempoSegments.firstOrNull()?.bpm ?: return true
        return NaturalLogTempoCompatibility().relationshipTag(lead, follow, TempoGateMode.EXPANDED) <= 251
    }

    fun plan(
        outgoing: CupertinoTrack,
        incoming: CupertinoTrack,
        catalog: StyleCatalog,
        core: PlannerCore = PlannerCore.CORE27,
        currentOutgoingPositionMs: Long? = null,
        logger: ((String) -> Unit)? = null,
    ): CupertinoAutoMixDecision? {
        if (outgoing.durationMs <= 1_000L || incoming.durationMs <= 1_000L) {
            logger?.invoke(
                "cupertino decline: track too short out=" + outgoing.durationMs + " in=" + incoming.durationMs,
            )
            return null
        }
        if (!enabled(outgoing, incoming)) return null
        if (core == PlannerCore.CORE27 && (outgoing.genreTree == null || incoming.genreTree == null)) {
            logger?.invoke("cupertino decline: missing catalog genres")
            return null
        }
        val outgoingInfo = transitionInfo(outgoing)
        val incomingInfo = transitionInfo(incoming)
        if (outgoingInfo.downbeatList.size < 2 || incomingInfo.downbeatList.size < 2) {
            logger?.invoke(
                "cupertino decline: downbeats out=" + outgoingInfo.downbeatList.size +
                    " in=" + incomingInfo.downbeatList.size + " beats=" + outgoingInfo.beats.size +
                    "/" + incomingInfo.beats.size + " apple=" + (outgoing.apple != null) +
                    "/" + (incoming.apple != null) + " " + inputSummary(outgoing, incoming),
            )
            return null
        }

        if (core == PlannerCore.CORE27 && !beatEligible(outgoing, incoming, outgoingInfo, incomingInfo)) return null
        val planner = AutoMixPlanner(
            catalog = catalog,
            loudness = loudnessProvider(outgoing, incoming),
            core = core,
        )
        val input = PlannerInput(
            outgoing = outgoingInfo,
            incoming = incomingInfo,
            outgoingGenres = outgoing.genreIds,
            incomingGenres = incoming.genreIds,
            outgoingTree = outgoing.genreTree,
            incomingTree = incoming.genreTree,
            outgoingPrevious = outgoing.previousEndState,
            incomingPrevious = incoming.previousEndState,
            tonalityTag = if (core == PlannerCore.CORE27) tonalityBits(outgoing.apple, incoming.apple)
                else tonalityTag(outgoing.apple, incoming.apple),
            leadMelodicness = outgoing.apple?.melodicness,
            followMelodicness = incoming.apple?.melodicness,
            leadMusicKnown = outgoing.apple != null,
            followMusicKnown = incoming.apple != null,
            // Apple audio-analysis is the only vocal map source: a song without it has no
            // resolved vocal map (target vocalCount == 0).
            leadVocalMapKnown = if (core == PlannerCore.CORE27) outgoing.apple?.vocalMapKnown == true else outgoing.apple != null,
            followVocalMapKnown = if (core == PlannerCore.CORE27) incoming.apple?.vocalMapKnown == true else incoming.apple != null,
            leadVocals = vocalRegions(outgoing),
            followVocals = vocalRegions(incoming),
            // 26B131 TahoePlanner27 passes max(0, current) + 10.5 s as its minimum outgoing
            // start; 25G83 only requires the candidate at/after the current position.
            minOutgoingStart = currentOutgoingPositionMs?.let {
                val now = it.coerceAtLeast(0L) / 1_000.0
                now + if (core == PlannerCore.CORE27) CORE27_MARGIN_MS / 1000.0 else 0.0
            } ?: 0.0,
        )
        val diagnostics = ArrayList<String>()
        var decision = planner.plan(input, diagnostics)
        if (decision == null) {
            logger?.invoke(
                "cupertino decline: planner " + diagnostics.joinToString(" | ") +
                    " " + inputSummary(outgoing, incoming),
            )
            return null
        }
        // Field-debug dump: the winning style's candidate grid and the effective windows the
        // planner picked (after trim/shift), so a device log can be replayed offline.
        if (core == PlannerCore.CORE27 && decision.scheduleAdmission?.schedule == null) return null
        val gridFamily = decision.family
        if (logger != null) {
            val recipeBars = RecipeBars.forStyle(decision.styleId, catalog, core)
            logger.invoke(
                "cupertino grid: style=" + decision.styleId +
                    " out=[" + candidateSummary(planner.generateCandidates(outgoingInfo, gridFamily, recipeBars, false)) + "]" +
                    " in=[" + candidateSummary(planner.generateCandidates(incomingInfo, gridFamily, recipeBars, true)) + "]" +
                    " effOut=[" + candidateSummary(listOf(decision.outgoing)) + "]" +
                    " effIn=[" + candidateSummary(listOf(decision.incoming)) + "]",
            )
        }
        val rates = tempoRideRates(
            outgoingIntervals = beatIntervals(outgoingInfo, decision.outgoing.startSec, decision.outgoing.endSec),
            incomingIntervals = beatIntervals(incomingInfo, decision.incoming.startSec, decision.incoming.endSec),
            outgoingSpan = decision.outgoing.endSec - decision.outgoing.startSec,
            incomingSpan = decision.incoming.endSec - decision.incoming.startSec,
            incomingStartSec = decision.incoming.startSec,
            incomingEndSec = decision.incoming.endSec,
            multiplier = decision.relationship
        )
        val summary = inputSummary(outgoing, incoming)
        // Core 26 resolves each lane separately. Core 27 shares the outgoing
        // region tempo and the exact beat-domain ramps from schedule admission.
        val outgoingStyleBpm = nativeRegionBpm(
            outgoingInfo, decision.outgoing.startSec, decision.outgoing.endSec, decision.outgoingBpm,
        )
        val incomingStyleBpm = if (core == PlannerCore.CORE27) outgoingStyleBpm else nativeRegionBpm(
            incomingInfo, decision.incoming.startSec, decision.incoming.endSec, decision.incomingBpm,
        )
        return toDecision(decision, catalog.byId(decision.styleId), rates, outgoingStyleBpm, incomingStyleBpm, core)
            .copy(inputSummary = summary)
    }

    /**
     * Production entry. Every tier uses the same [core], including duration-only transitions.
     * The rate limit applies only to Core 26. Core 27 draws Smart and DeadAir together.
     */
    fun planWithFallback(
        outgoing: CupertinoTrack,
        incoming: CupertinoTrack,
        catalog: StyleCatalog,
        core: PlannerCore = PlannerCore.CORE27,
        currentOutgoingPositionMs: Long? = null,
        logger: ((String) -> Unit)? = null,
        maxTempoStretchRatio: Double = Double.POSITIVE_INFINITY,
    ): CupertinoAutoMixDecision? {
        if (!enabled(outgoing, incoming)) return null
        if (core == PlannerCore.CORE27) {
            if (outgoing.genreTree?.allowed == false || incoming.genreTree?.allowed == false) return null
            val duration = outgoing.observedAssetDurationMs ?: outgoing.durationMs
            if (currentOutgoingPositionMs != null && currentOutgoingPositionMs !in 0..(duration - CORE27_MARGIN_MS)) return null
            plan(outgoing, incoming, catalog, core, currentOutgoingPositionMs, logger)?.let { return it }
            val earliest = currentOutgoingPositionMs?.let { it + CORE27_MARGIN_MS }
            val smart = smartDecision(outgoing, incoming, catalog, earliest, logger, core)
            val lower = fallbackDecision(outgoing, incoming, catalog, earliest, core = core)
            val seed = Selector.pairSelectorSeed(outgoing.durationMs / 1000.0, incoming.durationMs / 1000.0)
            val deadAir = lower?.takeIf { it.source == CupertinoAutoMixSource.FallbackDeadAir }
            return Selector.select(seed, listOfNotNull(smart, deadAir)) ?: lower
        }
        val beat = plan(outgoing, incoming, catalog, core, currentOutgoingPositionMs, logger)
            ?.takeUnless { decision ->
                exceedsTempoStretchLimit(decision.plan, maxTempoStretchRatio).also { exceeded ->
                    if (exceeded) {
                        logger?.invoke(
                            "cupertino decline: rate limit style=${decision.styleId} " +
                                "rateA=${decision.plan.outgoingEndRate} rateB=${decision.plan.incomingStartRate} " +
                                "maxRatio=$maxTempoStretchRatio",
                        )
                    }
                }
            }
        return beat
            ?: smartDecision(outgoing, incoming, catalog, currentOutgoingPositionMs, logger, core)
            ?: fallbackDecision(outgoing, incoming, catalog, currentOutgoingPositionMs, core = core)
    }

    internal fun exceedsTempoStretchLimit(plan: SmartAutoMixPlan, maxRatio: Double): Boolean {
        if (!maxRatio.isFinite() || maxRatio <= 1.0) return false
        val minRate = 1.0 / maxRatio
        fun outOfBounds(rate: Float): Boolean = !rate.isFinite() || rate < minRate || rate > maxRatio
        if (outOfBounds(plan.outgoingEndRate) || outOfBounds(plan.incomingStartRate)) return true
        if (plan.outgoingRateLane?.steps?.any { outOfBounds(it.rate) } == true) return true
        if (plan.incomingRateLane?.steps?.any { outOfBounds(it.rate) } == true) return true
        return false
    }

    /**
     * The A1 fallback tier alone (DeadAir/Gapless when both loudness maps show dead air, else the
     * constant-power cross-fade from durations). The controller uses this emergency entry only
     * for Core 26 when analysis missed the planned start.
     *
     * [allowUnknownIncoming] lets a duration-only style 1 candidate run when the incoming
     * duration is not known yet: the fallback incoming region is always its first 2 s, so a
     * nominal 2 s is enough; DeadAir still requires a known incoming duration. [allowLateStart]
     * truncates a candidate whose outgoing region start has already passed the playhead to start
     * at the current position instead of rejecting the whole pair. Both flags default to false so
     * the normal target-parity path is unchanged.
     */
    fun fallbackPlan(
        outgoing: CupertinoTrack,
        incoming: CupertinoTrack,
        catalog: StyleCatalog,
        currentOutgoingPositionMs: Long? = null,
        allowUnknownIncoming: Boolean = false,
        allowLateStart: Boolean = false,
        core: PlannerCore = PlannerCore.CORE27,
    ): CupertinoAutoMixDecision? =
        fallbackDecision(
            outgoing = outgoing,
            incoming = incoming,
            catalog = catalog,
            currentOutgoingPositionMs = currentOutgoingPositionMs,
            allowUnknownIncoming = allowUnknownIncoming,
            allowLateStart = allowLateStart,
            core = core,
        )

    /**
     * Section intervals between consecutive markers (no final tail), as the Smart provider needs.
     *
     * With real flexml events this is the target TahoeFlexEvent.songStructure sections view:
     * intervals between consecutive raw scale-3 markers. Keeping the raw path explicit matters
     * because a two-marker stream has one valid section interval, which the starts-based
     * fallback below would drop. Without real flex events the existing start-interval
     * reconstruction is preserved.
     */
    private fun smartSections(info: TransitionInfo): TransitionInfo {
        if (info.flexEvents.isNotEmpty()) {
            return info.copy(sections = flexSectionIntervals(info.flexEvents))
        }
        val starts = info.sections.map { it.startTime }.filter { it.isFinite() }.distinct().sorted()
        if (starts.size < 2) return info.copy(sections = emptyList())
        val intervals = starts.zipWithNext().mapIndexed { index, (start, end) ->
            Section(start, end, index)
        }
        return info.copy(sections = intervals)
    }

    /**
     * Smart crossfade decision: the 25G83 styles 3/33 (overlap, optional reverb tail) and 4/44
     * (ease-in ring-out, optional reverb tail), selected before DeadAir/Fallback. The regions are
     * built from the last outgoing section's stable tail and the first incoming section's
     * non-silent/rhythmic start; the incoming lane starts silent for 4/44 and both lanes overlap
     * at unity for 3/33, exactly like TahoeSmartCrossFade / TahoeNativeWindowBridge.
     */
    private fun smartDecision(
        outgoing: CupertinoTrack,
        incoming: CupertinoTrack,
        catalog: StyleCatalog,
        currentOutgoingPositionMs: Long?,
        logger: ((String) -> Unit)? = null,
        core: PlannerCore,
    ): CupertinoAutoMixDecision? {
        if (outgoing.durationMs <= 1_000L || incoming.durationMs <= 1_000L) return null
        // Tahoe Smart uses the intervals between consecutive section markers (the last marker
        // ends the last section); our TransitionInfo sections normally extend the final section
        // to the track end for candidate grids. Rebuild the marker intervals for Smart so the
        // last outgoing section ends at the last marker, exactly as TahoeFlexEvent.songStructure.
        val outgoingInfo = smartSections(transitionInfo(outgoing))
        val incomingInfo = smartSections(transitionInfo(incoming))
        if (outgoingInfo.sections.isEmpty() || incomingInfo.sections.isEmpty()) {
            logger?.invoke("cupertino smart decline: no sections")
            return null
        }
        val outgoingLoudness = songLoudnessSamples(outgoing)
        val incomingLoudness = songLoudnessSamples(incoming)
        if (outgoingLoudness.isNullOrEmpty() || incomingLoudness.isNullOrEmpty()) {
            logger?.invoke("cupertino smart decline: no loudness map")
            return null
        }
        val smart = SmartCrossFadePlanner.plan(
            outgoing = outgoingInfo,
            outgoingLoudness = outgoingLoudness,
            outgoingDurationSeconds = outgoing.durationMs / 1_000.0,
            incoming = incomingInfo,
            incomingLoudness = incomingLoudness,
            incomingDurationSeconds = incoming.durationMs / 1_000.0,
            currentOutgoingPositionSeconds = currentOutgoingPositionMs?.let { it / 1_000.0 },
            lateToEarly = true,
            core = core,
            observedOutgoingDurationSeconds = outgoing.observedAssetDurationMs?.let { it / 1_000.0 },
            observedIncomingDurationSeconds = incoming.observedAssetDurationMs?.let { it / 1_000.0 },
        )
        if (smart == null) {
            logger?.invoke("cupertino smart decline: " + inputSummary(outgoing, incoming))
            return null
        }
        val style = catalog.byId(smart.styleId) ?: return null
        val duration = smart.regions.outgoingEnd - smart.regions.outgoingStart
        if (!(duration > 0.0)) return null
        val outgoingStyleBpm = nativeRegionBpm(
            outgoingInfo, smart.regions.outgoingStart, smart.regions.outgoingEnd, outgoingInfo.averageTempo,
        )
        val incomingStyleBpm = nativeRegionBpm(
            incomingInfo, smart.regions.incomingStart, smart.regions.incomingEnd, incomingInfo.averageTempo,
        )
        val render = styleRender(
            style,
            smart.regions.outgoingStart,
            smart.regions.outgoingEnd,
            smart.regions.incomingStart,
            smart.regions.incomingEnd,
            duration,
            outgoingStyleBpm,
            incomingStyleBpm,
        )
        val gains = smartStyleGains(smart.styleId, duration)
        val summary = inputSummary(outgoing, incoming)
        logger?.invoke(
            "cupertino smart plan: style=" + smart.styleId + " (" + style.name + ") score=" +
                smart.score + " outgoingStartMs=" + (smart.regions.outgoingStart * 1_000).roundToLong() +
                " incomingStartMs=" + (smart.regions.incomingStart * 1_000).roundToLong() +
                " durationMs=" + (duration * 1_000).roundToLong() + " tag=" + smart.incomingTag +
                " nonSilent=" + smart.outgoingNonSilentSeconds + " " + summary,
        )
        return CupertinoAutoMixDecision(
            plan = SmartAutoMixPlan(
                outgoingStartMs = (smart.regions.outgoingStart * 1_000).roundToLong(),
                incomingStartMs = (smart.regions.incomingStart * 1_000).roundToLong(),
                durationMs = (duration * 1_000).roundToLong(),
                incomingSpanMs = ((smart.regions.incomingEnd - smart.regions.incomingStart) * 1_000).roundToLong(),
                outgoingEndRate = 1f,
                incomingStartRate = 1f,
                confidence = smart.score,
                styleId = smart.styleId,
                styleName = style.name,
                styleGains = gains,
                styleFilters = render?.filters,
                rateRampStart = 0f,
                rateRampEnd = 1f,
                styleEffects = smartStyleEffects(smart.styleId, render?.effects),
                outgoingRateLane = null,
                incomingRateLane = null,
            ),
            styleId = smart.styleId,
            styleName = style.name,
            family = null,
            relationship = 1.0,
            matchedBars = 0,
            core = core,
            score = smart.score,
            source = CupertinoAutoMixSource.Smart,
            inputSummary = summary,
            outgoingEndMs = (smart.regions.outgoingEnd * 1_000).roundToLong(),
            incomingEndMs = (smart.regions.incomingEnd * 1_000).roundToLong(),
        )
    }

    /**
     * Smart gain envelope. Tahoe's Smart path keeps the outgoing lane at unity for the whole
     * overlap (the outgoing only stops at the region end); style 3/33 also keeps incoming at unity,
     * while style 4/44 rings the incoming in over the first 2 s with the target bridge's linear
     * 0 -> 1 interpolation of the out_gain SmartAutomation. A style gain envelope is always
     * supplied so AutoMixController does not fall back to its equal-power crossfade for Smart
     * plans.
     */
    private fun smartStyleGains(styleId: Int, durationSeconds: Double): AutoMixStyleGains {
        val points = ArrayList<DualLaneMixPoint>()
        val step = GAIN_SAMPLE_SECONDS
        var time = 0.0
        while (time < durationSeconds - 1e-9) {
            points.add(DualLaneMixPoint(time, 1.0, smartIncomingGain(styleId, time)))
            time += step
        }
        points.add(DualLaneMixPoint(durationSeconds, 1.0, smartIncomingGain(styleId, durationSeconds)))
        return AutoMixStyleGains(points = points, usesOutgoing = true, usesIncoming = true)
    }

    private fun smartIncomingGain(styleId: Int, elapsedSeconds: Double): Double {
        if (styleId != 4 && styleId != 44) return 1.0
        // Target TahoeNativeWindowBridge.gain (SMART, lane 1) interpolates the out_gain
        // SmartAutomation linearly over its 2 s incoming window:
        // clamp(first + (last - first) * x). The catalog curve tag 64 is not applied by the
        // bridge; the ring-in is a linear 0 -> 1 ramp over 2 s.
        return (elapsedSeconds / 2.0).coerceIn(0.0, 1.0)
    }

    /**
     * A1 fallback candidate for a pair the beat-matched chain declined. Everything geometric comes
     * from the pure FallbackStyle functions through [AutoMixPlanner.fallbackPlan]:
     *
     *  - DeadAir/gapless (catalog style 0): when BOTH Apple audio-analysis loudnessCurves are
     *    present (the native DeadAir prerequisite is leadLoudness && followLoudness; there is no
     *    local loudness fallback) and the dead-air regions
     *    from FallbackStyle.deadAirRegions have positive length, the transition runs over those
     *    regions: outgoing fades 1 -> 0 (tag 0) over the last 0.3 s of dead air (clamped to the
     *    region), incoming holds 1 (tag 64) for its first 0.3 s. Target DeadAir precedes Fallback
     *    and has no minimum region length (TahoeTransitionStrategy.OUTER_ORDER;
     *    TahoeTransitionPlans.deadAir), so dead air wins whenever it yields positive regions.
     *  - Fallback cross-fade (catalog style 1): otherwise the last 2 s of the outgoing cross-fade
     *    with the first 2 s of the incoming (1 -> 0 tag 0 / 0 -> 1 tag 64 over the whole window).
     *    Target fallbackCandidateDurations -> am_apple_fallback_duration sizes this candidate from
     *    the observed asset duration when known, otherwise catalog; DeadAir regions keep the
     *    catalog durations because probeLoudnessRegions passes leadMs/followMs.
     *  - Placement: both lower algorithms are published through target candidateBounds
     *    (TahoePolicyRequest): the observed outgoing asset duration (catalog fallback when absent)
     *    must contain the current position, the region must not start before it, and the incoming
     *    end must fit the observed incoming asset duration when that is known.
     *  - Score: TahoeLowerPolicyScore = base (DeadAir 2.0, Fallback 1.0) + 0.001 * (leadEnd -
     *    followEnd) on the algorithm's own regions.
     *
     * Mapping onto [SmartAutoMixPlan]: the regions become outgoingStartMs/incomingStartMs, the
     * outgoing region length becomes durationMs, and the FallbackStyle gain ramps become
     * [AutoMixStyleGains] sampled at the native 0.02 s render period on both lanes (so the
     * controller's deck.volume envelope uses the native ramps instead of the generic fadeCurve).
     * No tempo ride (rates stay 1x, no rate lanes) and no filters/effects: styles 0/1 carry only
     * RECEIVE_MIXER out_gain instructions.
     */
    private fun fallbackDecision(
        outgoing: CupertinoTrack,
        incoming: CupertinoTrack,
        catalog: StyleCatalog,
        currentOutgoingPositionMs: Long? = null,
        allowUnknownIncoming: Boolean = false,
        allowLateStart: Boolean = false,
        core: PlannerCore,
    ): CupertinoAutoMixDecision? {
        if (!enabled(outgoing, incoming)) return null
        if (core == PlannerCore.CORE27 && (outgoing.genreTree?.allowed == false || incoming.genreTree?.allowed == false)) return null
        val catalogOutgoingSeconds = outgoing.durationMs / 1000.0
        val catalogIncomingSeconds = incoming.durationMs / 1000.0
        val observedOutgoingSeconds = outgoing.observedAssetDurationMs
            ?.takeIf { it > 0L }?.let { it / 1_000.0 }
        val observedIncomingSeconds = incoming.observedAssetDurationMs
            ?.takeIf { it > 0L }?.let { it / 1_000.0 }
        // The normal target path needs a known incoming duration. The controller's emergency
        // fallback may run before the incoming duration is known: style 1 only uses the incoming
        // first 2 s, so a nominal 2 s is enough; DeadAir still requires the real duration below.
        val incomingKnown = catalogIncomingSeconds.isFinite() && catalogIncomingSeconds > 0.0
        val incomingUnknown = !incomingKnown && observedIncomingSeconds == null
        if (incomingUnknown && !allowUnknownIncoming) return null
        // Target fallbackCandidateDurations -> am_apple_fallback_duration: observed asset when
        // known and positive, else catalog. DeadAir keeps the catalog durations separately.
        val outgoingSeconds = FallbackStyle.fallbackDuration(
            catalogOutgoingSeconds, observedOutgoingSeconds ?: 0.0, observedOutgoingSeconds != null
        )
        val incomingSeconds = if (incomingUnknown) {
            FallbackStyle.MIN_FALLBACK_SECONDS
        } else {
            FallbackStyle.fallbackDuration(
                catalogIncomingSeconds, observedIncomingSeconds ?: 0.0, observedIncomingSeconds != null
            )
        }
        val outgoingLoudness = songLoudnessSamples(outgoing)
        val incomingLoudness = songLoudnessSamples(incoming)
        // Dead air is a pair property: both target loudness maps must be present. Target
        // probeLoudnessRegions calls deadAirRegions(leadMap, leadMs, followMap, followMs) with the
        // catalog milliseconds (not the observed asset durations), and DeadAir/Fallback are
        // independent providers.
        val pairLoudness = !outgoingLoudness.isNullOrEmpty() && !incomingLoudness.isNullOrEmpty()
        val deadAir = if (pairLoudness &&
            catalogOutgoingSeconds.isFinite() && catalogOutgoingSeconds > 0.0 &&
            catalogIncomingSeconds.isFinite() && catalogIncomingSeconds > 0.0
        ) {
            FallbackStyle.deadAirRegions(
                outgoingLoudness.orEmpty(), catalogOutgoingSeconds,
                incomingLoudness.orEmpty(), catalogIncomingSeconds
            )
        } else {
            null
        }
        val gapless = deadAir?.let { FallbackStyle.gaplessGainRamps(it) }
        // TahoeTransitionPlans.deadAir accepts any positive regions; target DeadAir has no minimum
        // length and precedes Fallback in OUTER_ORDER, so short dead-air regions still select it.
        val deadAirChoice = if (
            deadAir != null && gapless != null && gapless.size == 2 &&
            deadAir.outgoing.end > deadAir.outgoing.start &&
            deadAir.incoming.end > deadAir.incoming.start
        ) {
            deadAir to gapless
        } else {
            null
        }
        // Fallback cross-fade candidate: target fallbackCandidateDurations -> am_apple_fallback_duration
        // (observed asset when known, else catalog) and fallbackRegions require both sides >= 2 s.
        val planner = AutoMixPlanner(catalog = catalog, core = core)
        val input = PlannerInput(
            outgoing = TransitionInfo(expectedStereoDuration = outgoingSeconds),
            incoming = TransitionInfo(expectedStereoDuration = incomingSeconds),
        )
        val fallback = if (outgoingSeconds >= 2.0 && incomingSeconds >= 2.0) {
            planner.fallbackPlan(
                input = input,
                leadSeconds = outgoingSeconds,
                followSeconds = incomingSeconds,
            )
        } else {
            null
        }
        // Target publishes DeadAir and Fallback as separate providers (publishPolicyCandidates
        // filters each by candidateBounds). DeadAir wins by outer order when its own candidate is
        // eligible; if its placement is INELIGIBLE, Fallback can still be selected.
        val deadAirCandidate = if (deadAirChoice != null) {
            val regions = deadAirChoice.first
            LowerPolicyCandidate(
                outgoingRegion = regions.outgoing,
                incomingRegion = regions.incoming,
                ramps = deadAirChoice.second,
                styleId = DEAD_AIR_STYLE_ID,
                styleName = catalog.byId(DEAD_AIR_STYLE_ID)?.name ?: DEAD_AIR_STYLE_NAME,
                source = CupertinoAutoMixSource.FallbackDeadAir,
                score = (if (core == PlannerCore.CORE27) 1.0 else DEAD_AIR_POLICY_SCORE) + LOWER_POLICY_ENDPOINT_WEIGHT *
                    (regions.outgoing.end - regions.incoming.end),
            )
        } else {
            null
        }
        val fallbackCandidate = if (fallback != null) {
            LowerPolicyCandidate(
                outgoingRegion = fallback.regions.outgoing,
                incomingRegion = fallback.regions.incoming,
                ramps = fallback.crossfadeGains,
                styleId = FALLBACK_STYLE_ID,
                styleName = catalog.byId(FALLBACK_STYLE_ID)?.name ?: FALLBACK_STYLE_NAME,
                source = CupertinoAutoMixSource.FallbackCrossfade,
                score = FALLBACK_POLICY_SCORE + LOWER_POLICY_ENDPOINT_WEIGHT *
                    (fallback.regions.outgoing.end - fallback.regions.incoming.end),
            )
        } else {
            null
        }
        fun eligible(candidate: LowerPolicyCandidate): Boolean =
            candidate.ramps.size == 2 &&
                candidate.outgoingRegion.end > candidate.outgoingRegion.start &&
                candidate.incomingRegion.end > candidate.incomingRegion.start &&
                lowerPolicyPlacementAllowed(
                    outgoingRegion = candidate.outgoingRegion,
                    incomingRegion = candidate.incomingRegion,
                    currentOutgoingPositionMs = currentOutgoingPositionMs,
                    catalogOutgoingSeconds = catalogOutgoingSeconds,
                    observedOutgoingSeconds = observedOutgoingSeconds,
                    observedIncomingSeconds = observedIncomingSeconds,
                )
        val candidates = listOfNotNull(deadAirCandidate, fallbackCandidate)
        var chosen = candidates.firstOrNull(::eligible)
        if (chosen == null && allowLateStart && currentOutgoingPositionMs != null &&
            currentOutgoingPositionMs >= 0L
        ) {
            // The playhead has already entered (or passed the start of) the lower-policy region:
            // clamp the outgoing start to the current position and shorten both lanes to the
            // remaining window instead of leaving the song with no transition at all.
            val currentSeconds = currentOutgoingPositionMs / 1_000.0
            chosen = candidates
                .mapNotNull { candidate ->
                    truncateLowerPolicyCandidate(candidate, currentSeconds, observedIncomingSeconds, core)
                }
                .firstOrNull(::eligible)
        }
        if (chosen == null) return null
        val outgoingRegion = chosen.outgoingRegion
        val incomingRegion = chosen.incomingRegion
        val ramps = chosen.ramps
        val styleId = chosen.styleId
        val styleName = chosen.styleName
        val source = chosen.source
        val score = chosen.score
        val outgoingSpan = outgoingRegion.end - outgoingRegion.start
        val incomingSpan = incomingRegion.end - incomingRegion.start
        return CupertinoAutoMixDecision(
            plan = SmartAutoMixPlan(
                // Round rather than truncate: the 50 fps song grid (0.02 s steps) is not exact
                // in binary floating point, and 4.02 * 1000 truncates to 4019 ms.
                outgoingStartMs = (outgoingRegion.start * 1_000).roundToLong(),
                incomingStartMs = (incomingRegion.start * 1_000).roundToLong(),
                durationMs = (outgoingSpan * 1_000).roundToLong(),
                // The fallback gain ramps are authored on the transition clock (elapsed within
                // each region), so they keep progress-based sampling: incomingSpanMs stays 0.
                outgoingEndRate = 1f,
                incomingStartRate = 1f,
                confidence = score,
                styleId = styleId,
                styleName = styleName,
                styleGains = lowerPolicyGains(styleId, outgoingRegion, incomingRegion, ramps),
                styleFilters = null,
                rateRampStart = 0f,
                rateRampEnd = 1f,
                styleEffects = null,
                outgoingRateLane = null,
                incomingRateLane = null,
            ),
            styleId = styleId,
            styleName = styleName,
            family = null,
            relationship = 1.0,
            matchedBars = 0,
            core = core,
            score = score,
            source = source,
            inputSummary = inputSummary(outgoing, incoming),
            outgoingEndMs = (outgoingRegion.end * 1_000).roundToLong(),
            incomingEndMs = (incomingRegion.end * 1_000).roundToLong(),
        )
    }

    /** One lower-policy candidate (DeadAir or Fallback) with its own regions, gains and score. */
    private data class LowerPolicyCandidate(
        val outgoingRegion: TimeSpan,
        val incomingRegion: TimeSpan,
        val ramps: List<FallbackGainRamp>,
        val styleId: Int,
        val styleName: String,
        val source: CupertinoAutoMixSource,
        val score: Double,
    )

    /**
     * Shortens a lower-policy candidate whose outgoing region has already started: the outgoing
     * start moves to [currentSeconds], both lanes keep the same remaining length (bounded by the
     * incoming region), and DeadAir gain ramps are rebuilt over the truncated regions. Used only
     * by the controller's emergency fallback ([allowLateStart]); the target-parity path rejects
     * late candidates instead.
     */
    private fun truncateLowerPolicyCandidate(
        candidate: LowerPolicyCandidate,
        currentSeconds: Double,
        observedIncomingSeconds: Double?,
        core: PlannerCore,
    ): LowerPolicyCandidate? {
        val start = max(candidate.outgoingRegion.start, currentSeconds)
        if (!(start < candidate.outgoingRegion.end)) return null
        val outgoingRemaining = candidate.outgoingRegion.end - start
        val incomingSpan = candidate.incomingRegion.end - candidate.incomingRegion.start
        val length = min(outgoingRemaining, incomingSpan)
        if (!(length > 0.0) || !length.isFinite()) return null
        val outgoing = TimeSpan(start, start + length)
        val incoming = TimeSpan(candidate.incomingRegion.start, candidate.incomingRegion.start + length)
        if (observedIncomingSeconds != null && incoming.end > observedIncomingSeconds + 1e-9) return null
        val ramps = if (candidate.styleId == DEAD_AIR_STYLE_ID) {
            FallbackStyle.gaplessGainRamps(DeadAirRegions(outgoing, incoming)) ?: return null
        } else {
            candidate.ramps
        }
        val base = if (candidate.styleId == DEAD_AIR_STYLE_ID && core == PlannerCore.CORE26) DEAD_AIR_POLICY_SCORE else FALLBACK_POLICY_SCORE
        return candidate.copy(
            outgoingRegion = outgoing,
            incomingRegion = incoming,
            ramps = ramps,
            score = base + LOWER_POLICY_ENDPOINT_WEIGHT * (outgoing.end - incoming.end),
        )
    }

    /**
     * Target TahoePolicyRequest.candidateBounds for the lower (DeadAir/Fallback) algorithms:
     * outgoingAfter validates the request (current inside the observed outgoing asset, catalog
     * duration when no asset is known) and requires region start/end >= current; incomingInSong
     * requires incomingEnd <= the observed incoming asset duration when that is known. The live
     * controller always supplies a current position and observed asset durations. Pure bridge
     * fixtures that provide neither a position nor an observed outgoing asset keep the legacy
     * lower-tier behaviour (no placement request), while a known asset duration with an unknown
     * position is UNKNOWN and rejected.
     */
    private fun lowerPolicyPlacementAllowed(
        outgoingRegion: TimeSpan,
        incomingRegion: TimeSpan,
        currentOutgoingPositionMs: Long?,
        catalogOutgoingSeconds: Double,
        observedOutgoingSeconds: Double?,
        observedIncomingSeconds: Double?,
    ): Boolean {
        val placementDuration = observedOutgoingSeconds ?: catalogOutgoingSeconds
        if (currentOutgoingPositionMs != null || observedOutgoingSeconds != null) {
            if (currentOutgoingPositionMs == null) return false
            val current = currentOutgoingPositionMs / 1_000.0
            if (!(current >= 0.0 && current <= placementDuration)) return false
            if (!(outgoingRegion.start >= current && outgoingRegion.end >= current)) return false
        }
        if (observedIncomingSeconds != null &&
            !(incomingRegion.end <= observedIncomingSeconds)
        ) {
            return false
        }
        return true
    }

    /**
     * The lower-policy gain envelope as transition-relative [AutoMixStyleGains], following the
     * target playback gain provider (TahoeNativeWindowBridge.gain, stage2 L97-115) rather than
     * only the raw gapless/fallback ramp values:
     *  - FallbackCrossfade (style 1): target returns raw equal-power cos/sin over the outgoing
     *    region window (angle = x * pi/2, lane 0 cos, lane 1 sin), not the sqrt tags of
     *    am_apple_fallback_gain_ramps (those remain the FallbackStyle model, used by the native
     *    fallbackGain helper).
     *  - FallbackDeadAir (style 0): target TahoeTransitionPlans.deadAir converts the gapless
     *    outgoing ramp (tag 0) and the constant incoming ramp into the shared linear GainRamp
     *    (TahoeTransitionPlans.java:29-36), so the outgoing fade is linear 1 -> 0 over the gapless
     *    window (last 0.3 s of the region, clamped by the placement) and the incoming holds 1.
     * Sampling at the native 0.02 s render period keeps the curves without a two-point shortcut;
     * the final point always lands on the transition end.
     */
    private fun lowerPolicyGains(
        styleId: Int,
        outgoingRegion: TimeSpan,
        incomingRegion: TimeSpan,
        ramps: List<FallbackGainRamp>,
    ): AutoMixStyleGains {
        val durationSeconds = outgoingRegion.end - outgoingRegion.start
        val linearOutgoing = linearGainRamp(ramps[0])
        val linearIncoming = linearGainRamp(ramps[1])
        fun point(elapsed: Double): DualLaneMixPoint {
            if (styleId == FALLBACK_STYLE_ID) {
                val x = if (durationSeconds > 0.0) (elapsed / durationSeconds).coerceIn(0.0, 1.0) else 1.0
                val angle = x * (PI / 2.0)
                return DualLaneMixPoint(elapsed, cos(angle), sin(angle))
            }
            return DualLaneMixPoint(
                timeSec = elapsed,
                outgoingGain = linearOutgoing.value(outgoingRegion.start + elapsed).coerceIn(0.0, 1.0),
                incomingGain = linearIncoming.value(incomingRegion.start + elapsed).coerceIn(0.0, 1.0),
            )
        }
        val points = ArrayList<DualLaneMixPoint>()
        var elapsed = 0.0
        while (elapsed < durationSeconds - 1e-9) {
            points.add(point(elapsed))
            elapsed += GAIN_SAMPLE_SECONDS
        }
        points.add(point(durationSeconds))
        return AutoMixStyleGains(points = points, usesOutgoing = true, usesIncoming = true)
    }

    /** Tag 128 is Apple's linear automation curve (the tag-0/64 curves are dropped by target
     *  TahoeTransitionPlans.gain, which models the shared plan GainRamp as linear). */
    private fun linearGainRamp(ramp: FallbackGainRamp): FallbackGainRamp =
        FallbackGainRamp(ramp.startValue, ramp.endValue, ramp.startTime, ramp.endTime, 128)

    /**
     * Tempo-ride rates, ported from am_apple_beat_matched_rates (tempo_relationship.c:309 and
     * now shared with the rate schedule in RateSchedule.beatMatchedRates). The native ramp is
     * Apple's continuous automation curve tag 128, i.e. linear (ramp-reverse finding).
     */
    internal fun tempoRideRates(
        outgoingIntervals: Double,
        incomingIntervals: Double,
        outgoingSpan: Double,
        incomingSpan: Double,
        incomingStartSec: Double,
        incomingEndSec: Double,
        multiplier: Double
    ): Pair<Double, Double> {
        val relationshipIndex = when {
            multiplier < 1.0 -> 0
            multiplier > 1.0 -> 2
            else -> 1
        }
        val rates = RateSchedule.beatMatchedRates(
            outgoingStart = 0.0,
            outgoingEnd = outgoingSpan,
            incomingStart = incomingStartSec,
            incomingEnd = incomingEndSec,
            outgoingIntervals = outgoingIntervals,
            incomingIntervals = incomingIntervals,
            relationshipIndex = relationshipIndex
        ) ?: return 1.0 to 1.0
        return rates.outgoingEnd to rates.incomingStart
    }

    /**
     * Beat intervals inside a candidate region. am_apple_beat_matched_rates receives the
     * candidate's full event-ordinal span (lastBeat - firstBeat); this model counts the beats
     * that fall inside [startSec, endSec), falling back to the average tempo when the analysis
     * carries no beat grid.
     */
    private fun beatIntervals(info: TransitionInfo, startSec: Double, endSec: Double): Double {
        if (!(endSec > startSec)) return 0.0
        val count = info.beats.count { it.time >= startSec - 1e-9 && it.time < endSec - 1e-9 }
        if (count > 0) return count.toDouble()
        val bpm = if (info.averageTempo > 0.0 && info.averageTempo.isFinite()) info.averageTempo else 120.0
        val beatsPerBar = info.beatsPerBar.coerceAtLeast(1)
        val barSeconds = 60.0 / bpm * beatsPerBar
        return (endSec - startSec) / barSeconds * beatsPerBar
    }

    /** Builds the song structure the planner consumes from Apple's server analysis. */
    internal fun transitionInfo(track: CupertinoTrack): TransitionInfo {
        val durationSeconds = track.durationMs / 1000.0
        val apple = track.apple ?: return TransitionInfo()
        val realFlex = apple.flexEvents.map { FlexMarker(it.time, it.scale, it.amplitude) }
        val beatsMs = apple.beatsMs.toList()
        val barsMs = apple.barsMs.toList()
        // Target fallbackTempo: when the optional flexml resource is absent, AudioAnalysis's
        // beats/bars still build the bar-domain event table (scale 0 beats, scale 1 bars, every
        // 16th bar a raw scale-3 section marker), one tempo segment and one stable range.
        val fallback = if (realFlex.isEmpty()) barFallbackTempo(beatsMs, barsMs) else null
        val flexMarkers = if (realFlex.isNotEmpty()) realFlex else fallback?.events.orEmpty()
        if (flexMarkers.isEmpty()) return TransitionInfo()
        val downbeats = snappedFlexDownbeats(flexMarkers)
        val beats = beatsMs.mapIndexed { index, ms -> Beat(time = ms / 1000.0, index = index) }
        val bpm = fallback?.bpm ?: apple.bpm
        val resolvedTempoSegments = if (realFlex.isNotEmpty()) {
            flexTempoSegments(realFlex).orEmpty()
        } else {
            listOfNotNull(fallback?.segment)
        }
        val resolvedStability = if (realFlex.isNotEmpty()) {
            resolvedTempoSegments.map { StableRange(startTime = it.startTime, endTime = it.endTime) }
        } else {
            listOfNotNull(fallback?.stable)
        }
        return TransitionInfo(
            beats = beats,
            downbeats = downbeats,
            phrases = phrasesOf(barsMs, durationSeconds),
            // Target TahoeFlexEvent.songStructure.sections: intervals between consecutive raw
            // scale-3 markers, no final tail. Real flexml and the bar-domain fallback use the
            // same interval rule.
            sections = flexSectionIntervals(flexMarkers),
            averageTempo = bpm,
            beatsPerBar = beatsPerBarOf(beatsMs, barsMs),
            expectedStereoDuration = durationSeconds,
            tempoSegments = resolvedTempoSegments,
            beatStabilityMap = resolvedStability,
            flexEvents = flexMarkers,
        )
    }

    private data class BarFallback(
        val events: List<FlexMarker>,
        val segment: TempoSegment,
        val stable: StableRange,
        val bpm: Double,
    )

    /**
     * Target TransitionDiagnostics.fallbackTempo: Android AudioAnalysis always carries beats and
     * bars even when flexml is absent. Bars (>= 5) become scale-1 events with every 16th bar a
     * scale-3 marker; beats become scale-0 events (a bar wins at the same time). BPM comes from
     * the beat span, else from the bar span; one tempo segment and one stable range cover the
     * first..last bar.
     */
    private fun barFallbackTempo(beatsMs: List<Long>, barsMs: List<Long>): BarFallback? {
        val validBars = barsMs.filter { it >= 0 }
        if (validBars.size < 5) return null
        val times = java.util.TreeMap<Double, Int>()
        for (beat in beatsMs) {
            if (beat < 0) continue
            times.putIfAbsent(beat / 1000.0, 0)
        }
        var barCount = 0
        for (bar in validBars) {
            val scale = if (barCount > 0 && barCount % FALLBACK_SECTION_BARS == 0) 3 else 1
            times[bar / 1000.0] = scale
            barCount++
        }
        if (barCount < 5 || times.isEmpty()) return null
        val events = times.map { (time, scale) -> FlexMarker(time, scale, 0.0) }
        val firstBar = events.indexOfFirst { it.scale >= 1 }
        val lastBar = events.indexOfLast { it.scale >= 1 }
        if (firstBar < 0 || lastBar <= firstBar) return null
        var firstBeatTime = Double.NaN
        var lastBeatTime = Double.NaN
        var beatIntervals = 0
        var previousBeat = Double.NaN
        for (event in events) {
            if (event.scale != 0) continue
            if (!previousBeat.isFinite()) {
                firstBeatTime = event.time
            } else {
                lastBeatTime = event.time
                beatIntervals++
            }
            previousBeat = event.time
        }
        val bpm = if (beatIntervals > 0 && firstBeatTime.isFinite() && lastBeatTime > firstBeatTime) {
            60.0 * beatIntervals / (lastBeatTime - firstBeatTime)
        } else {
            val barsSpan = events[lastBar].time - events[firstBar].time
            if (barsSpan > 0.0) 60.0 * (lastBar - firstBar) * 4.0 / barsSpan else Double.NaN
        }
        if (!bpm.isFinite() || bpm <= 0.0) return null
        val segment = TempoSegment(events[firstBar].time, events[lastBar].time, bpm)
        val stable = StableRange(startTime = events[firstBar].time, endTime = events[lastBar].time)
        return BarFallback(events, segment, stable, bpm)
    }

    /**
     * Beats per bar from the analysis: Apple keeps bars as every N-th beat, so counting the beats
     * inside the first bar yields N (TahoeFlexEvent.firstTimeSignature counts beat events between
     * downbeats the same way). Falls back to 4 when the grid is unusable.
     */
    private fun beatsPerBarOf(beatsMs: List<Long>, barsMs: List<Long>): Int {
        if (barsMs.size < 2) return DEFAULT_BEATS_PER_BAR
        val from = barsMs[0]
        val to = barsMs[1]
        if (to <= from) return DEFAULT_BEATS_PER_BAR
        val count = beatsMs.count { it >= from && it < to }
        return if (count in 1..DEFAULT_BEATS_PER_BAR * 2) count else DEFAULT_BEATS_PER_BAR
    }

    private fun candidateSummary(candidates: List<Candidate>): String =
        candidates.joinToString(" ") { c ->
            ((c.startSec * 10).roundToLong() / 10.0).toString() + "-" +
                ((c.endSec * 10).roundToLong() / 10.0).toString() + "s"
        }

    private fun phrasesOf(barsMs: List<Long>, durationSeconds: Double): List<Phrase> {
        if (barsMs.isEmpty()) return emptyList()
        val starts = ArrayList<Double>()
        var index = 0
        while (index < barsMs.size) {
            starts.add(barsMs[index] / 1000.0)
            index += PHRASE_BARS
        }
        return starts.mapIndexed { i, start ->
            val end = starts.getOrNull(i + 1) ?: durationSeconds
            Phrase(startTime = start, endTime = maxOf(start, end), index = i)
        }
    }

    /** Core 27 tags are independent bits for compatible (9) and identical (17) keys. */
    internal fun tonalityBits(outgoing: AppleAudioAnalysis?, incoming: AppleAudioAnalysis?): Int {
        val lead = tonalityOf(outgoing?.key, core27 = true) ?: return 0
        val follow = tonalityOf(incoming?.key, core27 = true) ?: return 0
        if (melodicnessOutside(outgoing?.melodicness) || melodicnessOutside(incoming?.melodicness)) return 3
        return when (TonalityRules.relationship(lead, follow)) {
            TonalityCompatibility.IDENTICAL -> 3
            TonalityCompatibility.INCOMPATIBLE -> 0
            else -> 1
        }
    }

    internal fun tonalityTag(outgoing: AppleAudioAnalysis?, incoming: AppleAudioAnalysis?): Int {
        if (outgoing == null || incoming == null) return 0
        val leadKey = outgoing.key
        val followKey = incoming.key
        val lead = tonalityOf(leadKey)
        val follow = tonalityOf(followKey)
        // Target TahoeMusicalInput.read returns null (unresolved -> tag 0) when a present key
        // string cannot be parsed; a missing key string is ABSENT tonality, not unresolved.
        if ((leadKey != null && lead == null) || (followKey != null && follow == null)) return 0
        val relationship = if (lead == null || follow == null) {
            TonalityCompatibility.INCOMPATIBLE
        } else {
            TonalityRules.relationship(lead, follow)
        }
        val eligible = relationship != TonalityCompatibility.INCOMPATIBLE ||
            melodicnessOutside(outgoing.melodicness) ||
            melodicnessOutside(incoming.melodicness)
        return if (eligible) 1 else -1
    }

    /** TahoeClassificationOverlap.styleNineEligibility: outside the inclusive [0.25, 1.0] band. */
    private fun melodicnessOutside(value: Double?): Boolean =
        value != null && (value < 0.25 || value > 1.0)

    internal fun tonalityOf(key: String?, core27: Boolean = false): Tonality? {
        val tokens = key?.replace('\u266f', '#')?.replace('\u266d', 'b')?.trim()?.split(Regex("\\s+"))
            ?: return null
        if (tokens.size != 2) return null
        val note = if (core27) {
            when (val normalized = tokens[0].lowercase().replace("-flat", "b").replace("flat", "b")) {
                "cb" -> "b"
                "b#" -> "c"
                "fb" -> "e"
                "e#" -> "f"
                else -> normalized
            }
        } else tokens[0]
        val tonic = tonicOf(note) ?: return null
        val mode = when (tokens[1].lowercase()) {
            "major" -> TonalityMode.MAJOR
            "minor" -> TonalityMode.MINOR
            "neutral" -> if (core27) TonalityMode.NEUTRAL else return null
            else -> return null
        }
        return Tonality(tonic, mode)
    }

    private fun tonicOf(name: String): TonalityTonic? = when (name.trim().lowercase()) {
        "a" -> TonalityTonic.A
        "a#", "bb" -> TonalityTonic.B_FLAT
        "b" -> TonalityTonic.B
        "c" -> TonalityTonic.C
        "c#", "db" -> TonalityTonic.D_FLAT
        "d" -> TonalityTonic.D
        "d#", "eb" -> TonalityTonic.E_FLAT
        "e" -> TonalityTonic.E
        "f" -> TonalityTonic.F
        "f#", "gb" -> TonalityTonic.G_FLAT
        "g" -> TonalityTonic.G
        "g#", "ab" -> TonalityTonic.A_FLAT
        else -> null
    }

    /** Vocal regions for one side of the pair, from Apple's audio-analysis vocalActivity only. */
    internal fun vocalRegions(track: CupertinoTrack): List<VocalActivityRegion> = vocalRegions(track.apple)

    /** Field-log provenance for both sides: where structure, vocal regions and loudness came from. */
    internal fun inputSummary(outgoing: CupertinoTrack, incoming: CupertinoTrack): String {
        fun structureSource(track: CupertinoTrack): String {
            val apple = track.apple ?: return "none"
            if (apple.flexEvents.isNotEmpty()) return "flex"
            return if (barFallbackTempo(apple.beatsMs.toList(), apple.barsMs.toList()) != null) "bars" else "none"
        }
        fun vocalSource(track: CupertinoTrack): String =
            if (vocalRegions(track.apple).isNotEmpty()) "apple" else "none"
        fun gridSource(track: CupertinoTrack): String =
            if (track.apple?.beatsMs?.isNotEmpty() == true) "apple" else "none"
        fun beatsOf(track: CupertinoTrack): Int = track.apple?.beatsMs?.size ?: 0
        fun barsOf(track: CupertinoTrack): Int = track.apple?.barsMs?.size ?: 0
        fun loudnessOf(track: CupertinoTrack): String {
            val samples = songLoudnessSamples(track) ?: return "none"
            return if (appleLoudnessSamples(track) != null) "apple:" + samples.size else "local:" + samples.size
        }
        return "struct=" + structureSource(outgoing) + "/" + structureSource(incoming) +
            " vocals=" + vocalSource(outgoing) + "/" + vocalSource(incoming) +
            " grid=" + gridSource(outgoing) + "/" + gridSource(incoming) +
            " genres=" + (outgoing.genreTree?.significantIds ?: outgoing.genreIds).size + "/" +
                (incoming.genreTree?.significantIds ?: incoming.genreIds).size +
            " beats=" + beatsOf(outgoing) + "/" + beatsOf(incoming) +
            " bars=" + barsOf(outgoing) + "/" + barsOf(incoming) +
            " loud=" + loudnessOf(outgoing) + "/" + loudnessOf(incoming)
    }

    internal fun vocalRegions(apple: AppleAudioAnalysis?): List<VocalActivityRegion> =
        apple?.vocalActivity.orEmpty().mapNotNull { region ->
            val strength = region.strengthRank ?: return@mapNotNull null
            VocalActivityRegion(
                start = region.startMs / 1000.0,
                end = region.endMs / 1000.0,
                strength = strength,
            )
        }

    /**
     * Apple's host loudness curve (audio-analysis?extend=loudnessCurve), mapped from sample index
     * to song time with the target frequency inference. Missing or non-finite curves yield null
     * so the caller can try the on-device curve.
     */
    private fun appleLoudnessSamples(track: CupertinoTrack): List<LoudnessSample>? {
        val official = track.apple?.loudnessCurve.orEmpty()
        if (official.isEmpty() || official.any { !it.isFinite() }) return null
        val frequency = LoudnessModel.samplingFrequency(official.size, track.durationMs / 1_000.0)
            ?: return null
        if (frequency <= 0.0) return null
        return official.mapIndexed { index, level ->
            LoudnessSample(level, index / frequency)
        }
    }

    /**
     * On-device whole-song curve (50 fps, decoded from the local/downloaded file) used when Apple
     * has no loudnessCurve. Times are already song-local; non-finite values or a non-ascending
     * map are rejected as no map, matching the target's all-finite loudness-map contract.
     */
    private fun localLoudnessSamples(track: CupertinoTrack): List<LoudnessSample>? {
        val local = track.localLoudness.orEmpty()
        if (local.isEmpty()) return null
        if (local.any { !it.value.isFinite() || !it.songTime.isFinite() }) return null
        for (index in 1 until local.size) {
            if (local[index].songTime < local[index - 1].songTime) return null
        }
        return local
    }

    /**
     * Song loudness for the planner: Apple's official loudnessCurve first, then the on-device
     * curve for local/downloaded tracks. Missing maps mean the outgoing gate is skipped, the
     * trailing ratio is 1.0 and Smart/DeadAir are not eligible, exactly like the target's host
     * loudness-map prerequisites.
     */
    private fun songLoudnessSamples(track: CupertinoTrack): List<LoudnessSample>? =
        appleLoudnessSamples(track) ?: localLoudnessSamples(track)

    /**
     * Loudness inputs for the beat-matched planner: the incoming curve feeds trailingLoudnessRatio
     * and the outgoing curve feeds the outgoing loudness gate
     * (TahoeSmartCrossFade.evaluateOutgoingLoudnessGate, 25G83 0x27ecc9568). Both come from the
     * Apple official curve or the local fallback; a missing curve leaves the provider empty.
     */
    private fun loudnessProvider(outgoing: CupertinoTrack, incoming: CupertinoTrack): LoudnessProvider {
        val incomingSamples = songLoudnessSamples(incoming)
        val outgoingSamples = songLoudnessSamples(outgoing)
        if (incomingSamples == null && outgoingSamples == null) return LoudnessProvider.NONE
        return object : LoudnessProvider {
            override fun trailingLoudnessRatio(
                incoming: TransitionInfo,
                startSec: Double,
                endSec: Double,
                leadingVocals: Boolean,
            ): Double? {
                val samples = incomingSamples ?: return null
                val times = LoudnessModel.windowTimes(startSec, endSec)
                return LoudnessModel.trailingLoudnessRatio(samples, times[0], times[1], times[1], times[2])
            }

            override fun outgoingPopPasses(startSec: Double, endSec: Double): Boolean {
                val samples = outgoingSamples ?: return true
                return (LoudnessModel.mean(samples, startSec, endSec) ?: return false) > -15.0
            }

            override fun outgoingLoudnessPasses(
                info: TransitionInfo,
                startSec: Double,
                endSec: Double
            ): Boolean {
                val samples = outgoingSamples ?: return true
                // Target evaluateOutgoingLoudnessGate: a non-null map with no sample in the
                // candidate region fails (it is not a missing map).
                return LoudnessModel.outgoingLoudnessGate(samples, startSec, endSec)
            }
        }
    }

    /**
     * The lane's region tempo as TahoePlanner27.resolveLane derives it: the beat grid interval
     * inside [startSec, endSec) scaled to 120 and rounded to half a BPM (26B131 eae75c), falling
     * back to the song tempo when no beat grid covers the region.
     */
    internal fun nativeRegionBpm(
        info: TransitionInfo,
        startSec: Double,
        endSec: Double,
        fallback: Double,
    ): Double {
        val span = endSec - startSec
        if (!(span > 0.0)) return fallback
        val beats = beatIntervals(info, startSec, endSec)
        if (!(beats > 0.0)) return fallback
        val rounded = kotlin.math.round(120.0 * beats / span) * 0.5
        return if (rounded >= 20.0 && rounded <= 300.0) rounded else fallback
    }

    /** dynamic_beat_length: half tempo above 120 BPM (Hiphop Delay, TahoePlanner27.resolveLane). */
    internal fun dynamicBeatLengthSec(bpm: Double): Double {
        val safe = if (bpm > 20.0 && bpm < 300.0) bpm else 120.0
        return 60.0 / (if (safe > 120.0) safe * 0.5 else safe)
    }

    /**
     * Smart 33/44 are handled by AutoMixSmartPcmProcessor (pure-Kotlin KotlinSmartPcm), so the JSON
     * AUX_REVERB chain must not run a second time for those styles.
     */
    private fun smartStyleEffects(styleId: Int, effects: AutoMixStyleEffects?): AutoMixStyleEffects? =
        if (styleId == 33 || styleId == 44) null else effects

    private fun toDecision(
        decision: PlannedTransition,
        style: StyleDef?,
        rates: Pair<Double, Double>,
        outgoingStyleBpm: Double,
        incomingStyleBpm: Double,
        core: PlannerCore,
    ): CupertinoAutoMixDecision {
        val outgoingStartMs = (decision.outgoing.startSec * 1_000).toLong()
        val incomingStartMs = (decision.incoming.startSec * 1_000).toLong()
        val outgoingSpan = decision.outgoing.endSec - decision.outgoing.startSec
        val incomingSpan = (decision.incoming.endSec - decision.incoming.startSec).coerceAtLeast(0.0)
        // Target beat-matched styles carry symbolic TIME_STRETCHING ts_rate endpoints in the
        // catalog (8/9/12/15..20: outgoing 1->2, incoming 2->1) meaning "own tempo -> partner
        // tempo". CORE27 replaces them via alignedBeatSchedule27 (`scheduledLanes`); CORE26 /
        // unscheduled plans must use the BPM-matched `rates` from tempoRideRates instead of the
        // unscaled 2.0 catalog placeholder.
        val scheduledLanes = rateLanesFromAdmission(decision.scheduleAdmission)
        val outExitRate = (
            scheduledLanes?.first?.steps?.lastOrNull()?.rate?.toDouble()
                ?: rates.first
            ).coerceIn(MIN_RATE, MAX_RATE)
        val incomingStartRate = (
            scheduledLanes?.second?.steps?.firstOrNull()?.rate?.toDouble()
                ?: rates.second
            ).coerceIn(MIN_RATE, MAX_RATE)
        val styleRender = style?.let { def ->
            styleRender(
                def,
                decision.outgoing.startSec,
                decision.outgoing.endSec,
                decision.incoming.startSec,
                decision.incoming.endSec,
                outgoingSpan,
                outgoingStyleBpm,
                incomingStyleBpm,
                decision.scheduleAdmission,
            )
        }
        val ramp = style?.let { tsRampWindow(it, decision.outgoing.startSec, decision.outgoing.endSec, outExitRate) } ?: (0f to 1f)
        // CORE27 target wall-clock transition duration from alignedBeatSchedule27. It differs
        // from the outgoing song span whenever the rate ramp is non-unity (e.g. 1->2 over 16 s
        // takes 16*ln(2) = 11.09 s). Legacy/CORE26 plans keep the song span as the duration.
        val scheduledDurationMs = if (scheduledLanes != null) {
            decision.scheduleAdmission?.schedule?.durationSeconds
                ?.takeIf { it.isFinite() && it > 0.0 }
                ?.let { (it * 1_000.0).roundToLong() }
        } else {
            null
        }
        // Native rate schedule per lane: the admitted target step table when available, otherwise
        // the catalog rate ramp. The controller samples the step table at each deck's content
        // position.
        val outgoingRateLane = scheduledLanes?.first
            ?: rateLane(style, true, decision.outgoing.startSec, decision.outgoing.endSec, 1.0, outExitRate)
        val incomingRateLane = scheduledLanes?.second
            ?: rateLane(style, false, decision.incoming.startSec, decision.incoming.endSec, incomingStartRate, 1.0)
        return CupertinoAutoMixDecision(
            plan = SmartAutoMixPlan(
                outgoingStartMs = outgoingStartMs,
                incomingStartMs = incomingStartMs,
                // Wall-clock transition duration (target aligned schedule when available).
                durationMs = scheduledDurationMs ?: (outgoingSpan * 1_000.0).roundToLong(),
                // Song-time spans for style gain/filter/DSP progress, independent of the wall clock.
                outgoingSpanMs = (outgoingSpan * 1_000.0).roundToLong(),
                incomingSpanMs = (incomingSpan * 1_000.0).roundToLong(),
                outgoingEndRate = outExitRate.toFloat(),
                incomingStartRate = incomingStartRate.toFloat(),
                confidence = decision.score,
                styleId = decision.styleId,
                styleName = decision.styleName,
                styleGains = styleRender?.gains,
                styleFilters = styleRender?.filters,
                rateRampStart = ramp.first,
                rateRampEnd = ramp.second,
                styleEffects = smartStyleEffects(decision.styleId, styleRender?.effects),
                // CORE26 and CORE27 BeatMatched both run their filters and RECEIVE_MIXER out_gain
                // in the audio thread: CORE26 through the frozen 25G83 TahoeLaneDsp timeline
                // (per-frame gain ramp, filters at sub-block start), CORE27 through TahoeDsp27
                // (midpoint gain/filter values). Smart/fallback keep the controller's 20 ms filter
                // writes and deck-volume gain envelope.
                filtersInDsp = styleRender?.filters != null,
                outGainInDsp = styleRender?.filters != null,
                gainRampPerFrame = core == PlannerCore.CORE26 && styleRender?.filters != null,
                outgoingRateLane = outgoingRateLane,
                incomingRateLane = incomingRateLane,
            ),
            styleId = decision.styleId,
            styleName = decision.styleName,
            family = decision.family,
            relationship = decision.relationship,
            matchedBars = decision.matchedBars,
            core = core,
            score = decision.score,
            outgoingEndMs = (decision.outgoing.endSec * 1_000).roundToLong(),
            incomingEndMs = (decision.incoming.endSec * 1_000).roundToLong(),
        )
    }

    private class StyleRender(
        val gains: AutoMixStyleGains?,
        val filters: AutoMixStyleFilters?,
        val effects: AutoMixStyleEffects?,
    )

    /**
     * Renders the chosen style's two-lane gain envelope and LOW_PASS / HI_PASS automation. Null when
     * the style has neither (nothing to apply beyond the crossfade).
     */
    private fun styleRender(
        style: StyleDef,
        outgoingStartSec: Double,
        outgoingEndSec: Double,
        incomingStartSec: Double,
        incomingEndSec: Double,
        transitionSeconds: Double,
        outgoingBpm: Double,
        incomingBpm: Double,
        admission: ScheduleAdmission.Result? = null,
    ): StyleRender? {
        if (transitionSeconds <= 0.0) return null
        val program = PureDataRenderer().render(
            RenderRequest(
                style = style,
                outgoingRegion = TimeRegion(outgoingStartSec, outgoingEndSec),
                incomingRegion = TimeRegion(incomingStartSec, incomingEndSec),
                outgoingBpm = outgoingBpm,
                incomingBpm = incomingBpm,
                transitionSeconds = transitionSeconds,
                outgoingDynamicBeatLengthSec = dynamicBeatLengthSec(outgoingBpm),
                incomingDynamicBeatLengthSec = dynamicBeatLengthSec(incomingBpm),
            )
        )
        val gains = if (program.dualLaneMix.isEmpty()) {
            null
        } else {
            AutoMixStyleGains(
                points = program.dualLaneMix,
                usesOutgoing = program.outgoing.gainTrack() != null,
                usesIncoming = program.incoming.gainTrack() != null,
            )
        }
        val outgoingDynamic = dynamicBeatLengthSec(outgoingBpm)
        val incomingDynamic = dynamicBeatLengthSec(incomingBpm)
        // Exact absolute song-time ramps for the audio thread's 64-frame filter evaluation
        // (TahoeDsp27 evaluates the target ramps at the sub-block's song time). The sampled
        // LaneTracks above remain the 20 ms controller/legacy fallback.
        val outgoingRamps = admission?.outgoingRamps ?: LaneExpander.resolveRamps(
            style, true, outgoingStartSec, outgoingEndSec, outgoingBpm, outgoingDynamic,
        )
        val incomingRamps = admission?.incomingRamps ?: LaneExpander.resolveRamps(
            style, false, incomingStartSec, incomingEndSec, incomingBpm, incomingDynamic,
        )
        val filters = AutoMixStyleFilters(
            durationSeconds = transitionSeconds,
            outgoing = laneFilter(program.outgoing),
            incoming = laneFilter(program.incoming),
            outgoingRamps = outgoingRamps,
            incomingRamps = incomingRamps,
        ).takeIf { !it.outgoing.isEmpty || !it.incoming.isEmpty }
        val effects = AutoMixStyleEffects(
            durationSeconds = transitionSeconds,
            outgoing = laneEffect(program.outgoing),
            incoming = laneEffect(program.incoming),
        ).takeIf { !it.outgoing.isEmpty || !it.incoming.isEmpty }
        if (gains == null && filters == null && effects == null) return null
        return StyleRender(gains, filters, effects)
    }

    /**
     * The lane's AutoMix effect tracks: the send/delay chain, AURemixFX (filters, repeater, gater,
     * flanger, TapeDelay, reverb), the AUFilter peak EQ and INPUT_GAIN. A missing track stays null
     * and the DSP keeps its DSPGraph default; no current 27.2.1 style carries remixfx_delay_* or
     * the peak-EQ (FILTER) parameters, so those collections stay null in the catalog.
     */
    internal fun laneEffect(lane: LaneProgram): AutoMixLaneEffect {
        val delayDryWet = lane.track(DspParameter.FX_DELAY_DRY_WET)
        val delayTime = lane.track(DspParameter.FX_DELAY_DELAY_TIME)
        val delayFeedback = lane.track(DspParameter.FX_DELAY_FEEDBACK)
        val reverbOn = lane.track("remixfx_reverb_on")
        val reverbSend = lane.track("remixfx_reverb_send")
        val reverbWet = lane.track("remixfx_reverb_wet")
        val flangerOn = lane.track("remixfx_flanger_on")
        val flangerMix = lane.track("remixfx_flanger_mix")
        val gaterOn = lane.track("remixfx_gater_on")
        val repeaterOn = lane.track("remixfx_repeater_on")
        val auxReverbDryWet = lane.track("fx_reverb_dry_wet")
        val auxReverbHighDecay = lane.track("fx_reverb_high_frequency_decay_time")
        val auxReverbMinDelay = lane.track("fx_reverb_min_delay_time")
        val auxReverbMaxDelay = lane.track("fx_reverb_max_delay_time")
        val auxReverbRandomize = lane.track("fx_reverb_randomize_reflections")
        val auxReverbGainDb = lane.track("fx_reverb_gain")
        val playerGain = lane.track("player_gain")
        val lfoPhaseSync = lane.track("remixfx_lfo_phase_sync")
        val gaterNoiseLevel = lane.track("remixfx_gater_noise_level")
        val gaterNoiseCutoff = lane.track("remixfx_gater_noise_cutoff")
        // REMIX_FX TapeDelay (TahoeDsp27 L322-325); unreachable in the 24-style catalog.
        val tapeDelayOn = lane.track("remixfx_delay_on")
        val tapeDelayRate = lane.track("remixfx_delay_rate")
        val tapeDelayFeedback = lane.track("remixfx_delay_feedback")
        val tapeDelayLevel = lane.track("remixfx_delay_level")
        // AUFilter peak EQ (TahoeDsp27 L114/L239-242); unreachable in the 24-style catalog.
        val peakEqHz = lane.track("Fcf1")
        val peakEqGainDb = lane.track("Fcg1")
        val peakEqBandwidthOctaves = lane.track("Fbw1")
        // Target hasRemixFx = hasInstruction("REMIX_FX") (TahoeDsp27 L111). A REMIX_FX lane is
        // always a non-empty effect lane, even when it only carries bpm/filters (incoming 17-20);
        // the flag lets the DSP advance gater/flanger phases exactly where the target does.
        val remixFx = lane.tracks.any { it.instructionName == "REMIX_FX" }
        if (delayDryWet == null && delayTime == null && delayFeedback == null &&
            reverbOn == null && reverbSend == null && reverbWet == null &&
            flangerOn == null && flangerMix == null && gaterOn == null && repeaterOn == null &&
            auxReverbDryWet == null && auxReverbHighDecay == null && auxReverbMinDelay == null &&
            auxReverbMaxDelay == null && auxReverbRandomize == null && auxReverbGainDb == null &&
            playerGain == null && lfoPhaseSync == null &&
            lane.track("remixfx_beats_per_minute") == null &&
            gaterNoiseLevel == null && gaterNoiseCutoff == null &&
            tapeDelayOn == null && tapeDelayRate == null && tapeDelayFeedback == null &&
            tapeDelayLevel == null &&
            peakEqHz == null && peakEqGainDb == null && peakEqBandwidthOctaves == null &&
            !remixFx
        ) {
            return AutoMixLaneEffect()
        }
        return AutoMixLaneEffect(
            dryGain = lane.track(DspParameter.FX_MIXER_DRY),
            wetGain = lane.track(DspParameter.FX_MIXER_WET),
            sendGain = lane.track(DspParameter.SEND_MIXER_GAIN),
            delayDryWet = delayDryWet,
            delayTime = delayTime,
            delayFeedback = delayFeedback,
            delayLowPassHz = lane.track(DspParameter.FX_DELAY_LP_CUTOFF_FREQUENCY),
            reverbOn = reverbOn,
            reverbSend = reverbSend,
            reverbDry = lane.track("remixfx_reverb_dry"),
            reverbWet = reverbWet,
            reverbTime = lane.track("remixfx_reverb_time"),
            flangerOn = flangerOn,
            flangerRate = lane.track("remixfx_flanger_rate"),
            flangerDepth = lane.track("remixfx_flanger_depth"),
            flangerFeedback = lane.track("remixfx_flanger_feedback"),
            flangerCenter = lane.track("remixfx_flanger_center"),
            flangerMix = flangerMix,
            gaterOn = gaterOn,
            gaterRate = lane.track("remixfx_gater_rate"),
            gaterDepth = lane.track("remixfx_gater_depth"),
            repeaterOn = repeaterOn,
            repeaterRate = lane.track("remixfx_repeater_rate"),
            repeaterMix = lane.track("remixfx_repeater_mix"),
            beatsPerMinute = lane.track("remixfx_beats_per_minute"),
            tapeDelayOn = tapeDelayOn,
            tapeDelayRate = tapeDelayRate,
            tapeDelayFeedback = tapeDelayFeedback,
            tapeDelayLevel = tapeDelayLevel,
            peakEqHz = peakEqHz,
            peakEqGainDb = peakEqGainDb,
            peakEqBandwidthOctaves = peakEqBandwidthOctaves,
            auxReverbDryWet = auxReverbDryWet,
            auxReverbSeconds = lane.track("fx_reverb_low_frequency_decay_time"),
            auxReverbHighDecaySeconds = auxReverbHighDecay,
            auxReverbMinDelaySeconds = auxReverbMinDelay,
            auxReverbMaxDelaySeconds = auxReverbMaxDelay,
            auxReverbRandomize = auxReverbRandomize,
            auxReverbGainDb = auxReverbGainDb,
            playerGain = playerGain,
            lfoPhaseSync = lfoPhaseSync,
            gaterNoiseLevel = gaterNoiseLevel,
            gaterNoiseCutoff = gaterNoiseCutoff,
            remixFx = remixFx,
        )
    }

    /**
     * The style's ts_rate ramp window normalised to transition progress (the native ts_rate
     * anchors are relative to the region): some styles finish their tempo ride at 50% or 75%.
     */
    /**
     * Rate ramp window in transition progress (am_apple_resolve_style_rate_ramp, fallback_style.c:147):
     * the TIME_STRETCHING placement inside the candidate region first, then the ts_rate anchors
     * inside that window. The 27.2.1 styles place TIME_STRETCHING over the whole region, so the
     * window equals the old ts_rate relative anchors for the reachable styles; offset placements
     * (style 10: 0.75..1, style 11: 0.5..1) are now resolved correctly.
     */
    /**
     * Native rate schedule for one lane: RateSchedule.resolveStyleRateRamp gives the song-time
     * ramp (TIME_STRETCHING placement -> ts_rate anchors; fallback_style.c:147) and the grid from
     * RateSchedule.generateBoundaries(preferred_step = 0.5 s) is sampled with
     * RateSchedule.measureStretchedSpan; each step's rate = song span / stretched span
     * (am_apple_playback_rate).
     */
    private fun rateLane(
        style: StyleDef?,
        outgoing: Boolean,
        regionStartSec: Double,
        regionEndSec: Double,
        startRate: Double,
        endRate: Double,
    ): AutoMixRateLane? {
        val placement = RateSchedule.ratePlacement(style, outgoing) ?: return null
        val ramp = RateSchedule.resolveStyleRateRamp(
            placement, regionStartSec, regionEndSec,
            startRate,
            endRate,
        ) ?: return null
        val anchors = RateSchedule.prepareLaneAnchors(
            listOf(regionStartSec, ramp.songStart, ramp.songEnd, regionEndSec)
        ) ?: return null
        val boundaries = RateSchedule.generateBoundaries(anchors, RATE_STEP_SECONDS) ?: return null
        val origin = ClockOrigin(regionStartSec, regionStartSec, 0.0)
        val steps = ArrayList<AutoMixRateStep>(boundaries.size)
        for (index in 1 until boundaries.size) {
            val from = boundaries[index - 1]
            val to = boundaries[index]
            val stretched = RateSchedule.measureStretchedSpan(from, to, origin, ramp) ?: continue
            if (!(stretched > 0.0)) continue
            steps.add(AutoMixRateStep(from, to, ((to - from) / stretched).toFloat()))
        }
        return AutoMixRateLane(ramp.songStart, ramp.songEnd, ramp.startRate, ramp.endRate, steps)
    }

    /**
     * Converts CORE27's admitted target schedule into the controller's song-time rate lanes.
     * Each target ScheduleStep already carries the song span, stretched span and transition
     * bounds from alignedBeatSchedule27; the controller samples the rate at the deck's content
     * position. The lane envelope (ramp window and 1->2 / 2->1 endpoints) comes from the same
     * ResolvedRamp used by the admission, so the step table and the fallback law cannot drift.
     */
    private fun rateLanesFromAdmission(
        admission: ScheduleAdmission.Result?
    ): Pair<AutoMixRateLane, AutoMixRateLane>? {
        val schedule = admission?.schedule ?: return null
        val outgoing = scheduleLane(schedule.outgoing, LaneExpander.timeStretchRamp(admission.outgoingRamps))
            ?: return null
        val incoming = scheduleLane(schedule.incoming, LaneExpander.timeStretchRamp(admission.incomingRamps))
            ?: return null
        return outgoing to incoming
    }

    private fun scheduleLane(
        steps: List<ScheduleAdmission.Step>,
        ramp: ResolvedRamp?,
    ): AutoMixRateLane? {
        if (ramp == null || steps.isEmpty()) return null
        val mapped = ArrayList<AutoMixRateStep>(steps.size)
        for (step in steps) {
            val rate = step.rate
            if (!(step.songEnd > step.songStart) || !rate.isFinite() || !(rate > 0.0)) return null
            mapped.add(
                AutoMixRateStep(
                    step.songStart, step.songEnd, rate.toFloat(),
                    transitionStartSec = step.transitionStart,
                    transitionEndSec = step.transitionEnd,
                )
            )
        }
        // Actual schedule endpoints: for equal spans alignedBeatSchedule27 runs both lanes at 1x
        // even though the catalog ts_rate endpoints (validated during admission) are 1->2/2->1.
        return AutoMixRateLane(
            ramp.startSec, ramp.endSec,
            mapped.first().rate.toDouble(), mapped.last().rate.toDouble(), mapped,
        )
    }

    internal fun tsRampWindow(
        style: StyleDef,
        regionStartSec: Double,
        regionEndSec: Double,
        endRate: Double
    ): Pair<Float, Float> {
        val placement = RateSchedule.ratePlacement(style, outgoing = true) ?: return 0f to 1f
        val ramp = RateSchedule.resolveStyleRateRamp(placement, regionStartSec, regionEndSec, 1.0, endRate)
            ?: return 0f to 1f
        val span = regionEndSec - regionStartSec
        if (!(span > 0.0)) return 0f to 1f
        val start = ((ramp.songStart - regionStartSec) / span).toFloat().coerceIn(0f, 1f)
        val end = ((ramp.songEnd - regionStartSec) / span).toFloat().coerceIn(start, 1f)
        return start to end
    }

    internal fun laneFilter(lane: LaneProgram): AutoMixLaneFilter = AutoMixLaneFilter(
        lowPassHz = lane.track(DspParameter.LP_CUTOFF_FREQ),
        lowPassResonance = lane.track(DspParameter.LP_RESO),
        highPassHz = lane.track(DspParameter.HP_CUTOFF_FREQ),
        highPassResonance = lane.track("hp_reso"),
        remixFilterAOn = lane.track("remixfx_filter_a_on"),
        remixFilterAType = lane.track("remixfx_filter_a_type"),
        remixFilterACutoff = lane.track("remixfx_filter_a_cutoff"),
        remixFilterAResonance = lane.track("remixfx_filter_a_resonance"),
        remixFilterBOn = lane.track("remixfx_filter_b_on"),
        remixFilterBType = lane.track("remixfx_filter_b_type"),
        remixFilterBCutoff = lane.track("remixfx_filter_b_cutoff"),
        remixFilterBResonance = lane.track("remixfx_filter_b_resonance"),
    )
}
