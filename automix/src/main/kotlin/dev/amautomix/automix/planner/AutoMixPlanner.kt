package dev.amautomix.automix.planner

import dev.amautomix.automix.catalog.StyleCatalog
import dev.amautomix.automix.model.Downbeat
import dev.amautomix.automix.model.LoudnessSample
import dev.amautomix.automix.model.LoudnessModel
import dev.amautomix.automix.model.TempoMap
import dev.amautomix.automix.model.TransitionInfo
import dev.amautomix.automix.events.FlexSequence
import dev.amautomix.automix.scheduler.PlaybackEndState
import dev.amautomix.automix.events.firstPhraseDownbeat
import dev.amautomix.automix.events.toFlexSequence
import dev.amautomix.automix.native.NativeBeatPoint
import dev.amautomix.automix.native.NativeDownbeat
import dev.amautomix.automix.native.NativeStableBeatRange
import dev.amautomix.automix.native.buildCandidateRanges
import dev.amautomix.automix.native.incomingEndDownbeats
import dev.amautomix.automix.native.outgoingEndDownbeats
import dev.amautomix.automix.model.VocalActivityRegion

/**
 * Everything the planner needs for one outgoing/incoming pair.
 *
 * Genres are Apple Music genre ids; empty sets mean "unknown" and therefore no
 * beat-matched family can match (TahoePlanner27.matchesAllowedDenied requires
 * both sides non-empty).
 */
data class PlannerInput(
    val outgoing: TransitionInfo,
    val incoming: TransitionInfo,
    val outgoingGenres: Set<Int> = emptySet(),
    val incomingGenres: Set<Int> = emptySet(),
    val tonalityTag: Int = 0,
    // 25G83 style 9 eligibility (TahoeMusicalInput.eligibleWith): a compatible tonality OR a
    // melodicness outside the inclusive [0.25, 1.0] band. Null melodicness never qualifies.
    val leadMelodicness: Double? = null,
    val followMelodicness: Double? = null,
    // Target style 9 requires both musical inputs and both vocal maps resolved. Defaults keep
    // pure planner fixtures working; the bridge supplies the actual analysis presence.
    val leadMusicKnown: Boolean = true,
    val followMusicKnown: Boolean = true,
    val leadVocalMapKnown: Boolean = true,
    val followVocalMapKnown: Boolean = true,
    val leadingVocals: Boolean = false,
    val trailingLoudnessRatio: Double? = null,
    val outgoingPlanningSeconds: Double? = null,
    val incomingPlanningSeconds: Double? = null,
    // TahoeVocalActivity / TahoeClassificationOverlap: when the analysis carries vocal intervals,
    // leadingVocals is evaluated per incoming candidate and style 9's vocal crossing is computed
    // from both candidates' beat sequences; without them the pair-level flag above stands in.
    val leadVocals: List<VocalActivityRegion> = emptyList(),
    val followVocals: List<VocalActivityRegion> = emptyList(),
    // Earliest allowed outgoing start in song-local seconds (26B131 minOutgoingStart =
    // current playback position + 10.5 s; 25G83 only requires the start to be at/after the
    // current position, applied by the bridge as a smaller value).
    val minOutgoingStart: Double = 0.0,
    val outgoingTree: GenreTree? = null,
    val incomingTree: GenreTree? = null,
    val outgoingPrevious: PlaybackEndState? = null,
    val incomingPrevious: PlaybackEndState? = null,
)

/** Outcome of [AutoMixPlanner.planWithFallback]: the beat-matched winner or the A1 fallback. */
data class AutoMixPlanResult(
    val transition: PlannedTransition? = null,
    val fallback: FallbackPlan? = null
)

/**
 * Pure JVM implementation of the beat-matched half of the 27.2.1 AutoMix
 * decision chain:
 *
 *   four family genre gates
 *     -> downbeat-grid candidate generation (firstPhraseStartDownbeat /
 *        lastSection, max 16 bars, recipe bars per style)
 *     -> tempo gate (tight 0.16 / expanded 0.287)
 *     -> matched-bar constraints
 *     -> placement bounds
 *     -> score
 *     -> best candidate per style
 *     -> DJB2-seeded millipoint weighted selection
 *
 * [core] selects the planning surface: [PlannerCore.CORE27] (default, macOS 26B131)
 * runs all four strategy families with the 26B131 score table; [PlannerCore.CORE26]
 * (macOS 25G83) runs only the filtered cross-fade family (styles 8/9/12) with the
 * 25G83 recipe and scoring semantics.
 *
 * The bridge arbitrates Beat, Smart, DeadAir and Fallback after candidate selection.
 */
class AutoMixPlanner(
    private val catalog: StyleCatalog,
    private val tempoCompatibility: TempoCompatibility = NaturalLogTempoCompatibility(),
    private val tonality: TonalityGate = TonalityGate.REQUIRE_POSITIVE,
    private val loudness: LoudnessProvider = LoudnessProvider.NONE,
    private val stability: StabilityFilter = StabilityFilter.ALLOW_ALL,
    private val config: PlannerConfig = PlannerConfig(),
    // 26B131 is the target default; CORE26 keeps the frozen 25G83 planner surface.
    val core: PlannerCore = PlannerCore.CORE27
) {
    private val scorer = Scorer(tonality, core = core)

    /**
     * Runs selection and returns the winning transition, or null. [diagnostics], when given,
     * receives one line per family/style with the reject counters of every gate plus the
     * genre/family summary; the bridge logs it when the pair declines.
     */
    fun plan(
        input: PlannerInput,
        diagnostics: MutableList<String>? = null,
        families: Collection<StrategyFamily> = StrategyFamily.values().toList(),
    ): PlannedTransition? {
        val winners = evaluate(input, diagnostics, families)
        if (winners.isEmpty()) return null
        // 25G83 TahoeBeatRanking.select(): highest score, first in style order on ties.
        // 26B131 TahoePlanner27.selectWeighted(): DJB2-seeded millipoint draw.
        if (core == PlannerCore.CORE26) {
            var best: PlannedTransition? = null
            for (winner in winners) {
                if (best == null || winner.score > best.score) best = winner
            }
            return best
        }
        val outgoingSeconds = planningDuration(input.outgoing, input.outgoingPlanningSeconds)
        val incomingSeconds = planningDuration(input.incoming, input.incomingPlanningSeconds)
        val seed = Selector.pairSelectorSeed(seedSeconds(outgoingSeconds), seedSeconds(incomingSeconds))
        return Selector.select(seed, winners)
    }

    /**
     * A1 fallback: the dedicated native Fallback Cross-Fade candidate for a pair whose
     * beat-matched families produced no winner (TahoeDuration.fallbackRegions +
     * am_apple_fallback_gain_ramps, fallback_style.c:165), with the gapless variant
     * (am_apple_dead_air_regions + am_apple_gapless_gain_ramps) when the two loudness curves are
     * supplied.
     *
     * [leadSeconds]/[followSeconds] are the per-track durations for the dedicated fallback
     * candidate (target `fallbackCandidateDurations` -> `am_apple_fallback_duration`
     * = FallbackStyle.fallbackDuration: observed asset when known positive, else catalog); they
     * default to the pair's planning durations. [deadAirLeadSeconds]/[deadAirFollowSeconds] are
     * the separate catalog/planning durations used by the dead-air scan: target
     * `probeLoudnessRegions` calls `deadAirRegions(leadMap, leadMs, followMap, followMs)` with the
     * catalog milliseconds, not the observed asset durations. They default to the fallback
     * durations. Both loudness maps are required for dead air because target
     * `providerComplete = leadMap != null && followMap != null`. Returns null when a track is
     * shorter than the 2 s fallback window (native rejects too).
     */
    fun fallbackPlan(
        input: PlannerInput,
        leadSeconds: Double? = null,
        followSeconds: Double? = null,
        outgoingLoudness: List<LoudnessSample> = emptyList(),
        incomingLoudness: List<LoudnessSample> = emptyList(),
        deadAirLeadSeconds: Double? = null,
        deadAirFollowSeconds: Double? = null
    ): FallbackPlan? {
        val lead = leadSeconds ?: input.outgoingPlanningSeconds ?: input.outgoing.planningDurationSeconds
        val follow = followSeconds ?: input.incomingPlanningSeconds ?: input.incoming.planningDurationSeconds
        if (!lead.isFinite() || lead <= 0.0 || !follow.isFinite() || follow <= 0.0) return null
        val regions = FallbackStyle.fallbackRegions(lead, follow) ?: return null
        val crossfade = FallbackStyle.fallbackGainRamps(lead, follow) ?: return null
        val deadLead = deadAirLeadSeconds ?: lead
        val deadFollow = deadAirFollowSeconds ?: follow
        val deadAir = if (outgoingLoudness.isNotEmpty() && incomingLoudness.isNotEmpty() &&
            deadLead.isFinite() && deadLead > 0.0 && deadFollow.isFinite() && deadFollow > 0.0
        ) {
            FallbackStyle.deadAirRegions(outgoingLoudness, deadLead, incomingLoudness, deadFollow)
        } else {
            null
        }
        val gapless = deadAir?.let { FallbackStyle.gaplessGainRamps(it) }
        return FallbackPlan(
            outgoingSeconds = lead,
            incomingSeconds = follow,
            regions = regions,
            crossfadeGains = crossfade,
            deadAir = deadAir,
            gaplessGains = gapless
        )
    }

    /**
     * Planner-side hook for the A1 ordering: run the beat-matched chain first and fall back to the
     * native fallback candidate when it declines the pair. (Bridge/controller wiring is still
     * pending — they keep their legacy fallback for now.)
     */
    fun planWithFallback(
        input: PlannerInput,
        leadSeconds: Double? = null,
        followSeconds: Double? = null,
        outgoingLoudness: List<LoudnessSample> = emptyList(),
        incomingLoudness: List<LoudnessSample> = emptyList()
    ): AutoMixPlanResult {
        plan(input)?.let { return AutoMixPlanResult(transition = it) }
        return AutoMixPlanResult(
            fallback = fallbackPlan(input, leadSeconds, followSeconds, outgoingLoudness, incomingLoudness)
        )
    }

    /**
     * Returns the best candidate for every matching (family, style) pair, in a
     * deterministic order. Useful for diagnostics and selection tests.
     */
    fun evaluate(
        input: PlannerInput,
        diagnostics: MutableList<String>? = null,
        families: Collection<StrategyFamily> = StrategyFamily.values().toList(),
    ): List<PlannedTransition> {
        val input = if (core == PlannerCore.CORE27) input.copy(
            outgoing = input.outgoing.withImpliedDownbeat(),
            incoming = input.incoming.withImpliedDownbeat(),
        ) else input
        val leadGenres = input.outgoingTree ?: GenreTree.flat(input.outgoingGenres)
        val followGenres = input.incomingTree ?: GenreTree.flat(input.incomingGenres)
        val outgoingDuration = planningDuration(input.outgoing, input.outgoingPlanningSeconds)
        val incomingDuration = planningDuration(input.incoming, input.incomingPlanningSeconds)
        val winners = ArrayList<PlannedTransition>()
        val matchedFamilies = ArrayList<String>()
        // Schedule admission needs the full event/downbeat view of both songs. Building it
        // once per evaluate keeps the per-candidate check cheap while using the same target
        // index domain as candidate generation (see ScheduleAdmission.SongView).
        val leadGrid = input.outgoing.toFlexSequence()
        val followGrid = input.incoming.toFlexSequence()
        val outgoingSong = scheduleSongView(leadGrid)
        val incomingSong = scheduleSongView(followGrid)

        // CORE26 (25G83) runs only the filtered cross-fade family (styles 8/9/12).
        // CORE27 (26B131) keeps every requested family (all four by default).
        val activeFamilies = families.filter { it in core.families }
        for (family in activeFamilies) {
            // 25G83 recipe ranking is genre-independent (TahoeBeatRecipeScoring takes no
            // genres); only the 26B131 TahoePlanner27 families gate on genres.
            if (core == PlannerCore.CORE27 && !StrategyFamily.matches(family, leadGenres, followGenres)) continue
            matchedFamilies += family.key
            // Target rankPreparedBeatRecipes returns immediately when either native candidate
            // grid is empty; it does not substitute an old anchor+recipe grid.
            val outgoingCandidates = nativeCandidates(input.outgoing, family, false, outgoingDuration)
            val incomingCandidates = nativeCandidates(input.incoming, family, true, incomingDuration)
            for (styleId in family.styleIds) {
                val styleDef = catalog.byId(styleId)
                val styleName = styleDef?.name ?: ("style-" + styleId)
                val recipeBars = RecipeBars.forStyle(styleId, catalog, core)
                if (outgoingCandidates.isEmpty() || incomingCandidates.isEmpty()) {
                    diagnostics?.add(
                        "style=" + styleId + " " + family.key + " no-candidates out=" +
                            outgoingCandidates.size + " in=" + incomingCandidates.size +
                            " core=" + core.name,
                    )
                    continue
                }
                var rejectedStability = 0
                var rejectedTempo = 0
                var rejectedTrim = 0
                var rejectedSchedule = 0
                var rejectedPlacement = 0
                var rejectedLoudness = 0
                var rejectedBars = 0
                var rejectedScore = 0

                var best: PlannedTransition? = null
                for (outgoing in outgoingCandidates) {
                    if (!stability.isUsable(input.outgoing, outgoing.startSec, outgoing.endSec)) {
                        rejectedStability++
                        continue
                    }
                    // Target 25G83 filters raw outgoing candidates with the loudness gate, and
                    // 26B131 TahoePlanner27 checks the raw outCand (before trimming).
                    if (!loudness.outgoingLoudnessPasses(
                            input.outgoing, outgoing.startSec, outgoing.endSec
                        )
                    ) {
                        rejectedLoudness++
                        continue
                    }
                    // TahoePlanner27: candidate gates use the candidate-start tempo
                    // (leadTempos.at(candidate)); meanTempoMultiplier uses the candidate mean.
                    val outgoingMeanBpm = TempoMap.candidateMeanBpm(
                        input.outgoing, outgoing.startSec, outgoing.endSec
                    )
                    val outForMultiplier = if (outgoingMeanBpm > 0.0 || core == PlannerCore.CORE27) outgoingMeanBpm
                        else TempoMap.candidateBpm(input.outgoing, outgoing.startSec)
                    for (incoming in incomingCandidates) {
                        if (!stability.isUsable(input.incoming, incoming.startSec, incoming.endSec)) {
                            rejectedStability++
                            continue
                        }
                        val incomingMeanBpm = TempoMap.candidateMeanBpm(
                            input.incoming, incoming.startSec, incoming.endSec
                        )
                        val inForMultiplier = if (incomingMeanBpm > 0.0 || core == PlannerCore.CORE27) incomingMeanBpm
                            else TempoMap.candidateBpm(input.incoming, incoming.startSec)
                        val nearest = tempoCompatibility.nearestMultiplier(
                            outForMultiplier, inForMultiplier
                        )
                        if (nearest < 0) {
                            rejectedTempo++
                            continue
                        }
                        for (multiplier in config.rateMultipliers) {
                            if (!(multiplier > 0.0)) continue
                            val relationshipIndex = relationshipIndex(multiplier)
                            if (relationshipIndex != nearest) continue
                            // Filtered/Dance expand the incoming beat domain before trimming.
                            val baseIn = if (core == PlannerCore.CORE27 && !family.usesLastSection)
                                scaledIncoming(incoming, relationshipIndex, input.incoming) ?: incoming else incoming
                            val trimmed = trimOutgoing(outgoing, recipeBars, input.outgoing)
                            val prepared = trimmed?.let {
                                trimIncoming(it, baseIn, relationshipIndex, leadGrid, followGrid)
                            }
                            if (trimmed == null || prepared == null) {
                                rejectedTrim++
                                continue
                            }
                            val outgoingShift = when (styleId) {
                                15 -> 1
                                20 -> 2
                                else -> 0
                            }
                            val incomingShift = when (styleId) {
                                16 -> 2
                                15, 20 -> 1
                                else -> 0
                            }
                            val effectiveOutgoing = if (outgoingShift == 0) trimmed
                                else shiftBeats(trimmed, outgoingShift * 4, leadGrid)
                            val effectiveIncoming = when {
                                styleId == 12 -> styleTwelveIncomingEvents(prepared, relationshipIndex, input.incoming)
                                incomingShift == 0 -> prepared
                                else -> shiftBeats(prepared, incomingShift * (8 shr relationshipIndex), followGrid)
                            }
                            if (effectiveOutgoing == null || effectiveIncoming == null) {
                                rejectedTrim++
                                continue
                            }
                            val leadBpm = if (core == PlannerCore.CORE27) regionBpm(input.outgoing, leadGrid, effectiveOutgoing)
                                else TempoMap.candidateBpm(input.outgoing, effectiveOutgoing.startSec)
                            val followBpm = if (core == PlannerCore.CORE27) regionBpm(input.incoming, followGrid, effectiveIncoming)
                                else TempoMap.candidateBpm(input.incoming, effectiveIncoming.startSec)
                            val before = if (core == PlannerCore.CORE26) TempoMap.candidateBpm(input.incoming, prepared.startSec)
                                else followBpm
                            val tight = tempoCompatibility.relationshipTag(leadBpm, before, TempoGateMode.TIGHT)
                            val expanded = tempoCompatibility.relationshipTag(leadBpm, followBpm, TempoGateMode.EXPANDED)
                            val tempoOk = when {
                                styleId == 12 -> tight > 251 && expanded <= 251
                                family.usesLastSection -> expanded <= 251
                                else -> tight <= 251
                            }
                            if (!tempoOk || !(leadBpm > 0 && before > 0 && followBpm > 0)) {
                                rejectedTempo++
                                continue
                            }
                            val placementOk = if (core == PlannerCore.CORE26) {
                                fitsCore26Placement(
                                    effectiveOutgoing,
                                    effectiveIncoming,
                                    input,
                                    outgoingDuration,
                                    incomingDuration
                                )
                            } else {
                                fitsPlacement(
                                    styleId, effectiveOutgoing,
                                    effectiveIncoming,
                                    input,
                                    outgoingDuration,
                                    incomingDuration
                                )
                            }
                            if (!placementOk) {
                                rejectedPlacement++
                                continue
                            }
                            val outBars = effectiveOutgoing.bars
                            val first = effectiveIncoming.firstBeat
                            val last = effectiveIncoming.lastBeat
                            val scaledBars = if (first != null && last != null &&
                                (followGrid.events[first].scale == 0 || followGrid.events[last].scale == 0)
                            ) {
                                Math.scalb((last - first).toDouble(), relationshipIndex - 1).toInt() / 4
                            } else Math.scalb(effectiveIncoming.bars.toDouble(), relationshipIndex - 1).toInt()
                            val matchedBars = matchedBars(effectiveOutgoing, effectiveIncoming, multiplier)
                            if (core == PlannerCore.CORE27) {
                                val barsOk = when (family) {
                                    StrategyFamily.BEAT_MATCHED_HIPHOP, StrategyFamily.BEAT_MATCHED_POP ->
                                        outBars > 0 && scaledBars.toDouble() / outBars >= config.minimumMatchedBarRatio &&
                                            (family != StrategyFamily.BEAT_MATCHED_POP || outBars == recipeBars &&
                                                loudness.outgoingPopPasses(effectiveOutgoing.startSec, effectiveOutgoing.endSec))
                                    else -> if (styleId == 8) outBars > 0 && scaledBars > 0
                                        else scaledBars == outBars && matchedBars >= config.minimumMatchedBars
                                }
                                if (!barsOk || styleId == 9 && (!input.leadVocalMapKnown || !input.followVocalMapKnown)) {
                                    rejectedBars++
                                    continue
                                }
                            }
                            // TahoePlanner27.scoreStyle27 / TahoeVocalActivity.leading: leading vocals
                            // are evaluated per incoming candidate (four events before its first beat),
                            // not once for the whole song.
                            val leadingVocals = leadingVocalsFor(input, effectiveIncoming, followGrid)
                            // 0x2c0b71200 (TahoeClassificationOverlap.sequence/test): style 9's vocal
                            // crossing compares the per-beat vocal strengths of both candidates.
                            val crossing = if (styleId == 9) {
                                vocalCrossingFor(input, effectiveOutgoing, effectiveIncoming, relationshipIndex)
                            } else {
                                false
                            }
                            val offset = if (core == PlannerCore.CORE27) -0.25 * incomingShift * effectiveIncoming.durationSeconds else 0.0
                            val loudnessRatio = if (core == PlannerCore.CORE26 && !input.followVocalMapKnown) null
                                else loudness.trailingLoudnessRatio(
                                    input.incoming, effectiveIncoming.startSec + offset, effectiveIncoming.endSec + offset, leadingVocals
                                ) ?: input.trailingLoudnessRatio
                            // 25G83 TahoeDuration.style8BarCount(executed, multiplier): the bar
                            // count is taken from the already-prepared/scaled incoming region with
                            // the relationship applied once. (The old extra scaledCandidate here
                            // double-scaled it for relationship 0/2.)
                            val barCount = if (core == PlannerCore.CORE26) {
                                scorer.candidateBars(outBars, effectiveIncoming.bars, relationshipIndex).barCount
                            } else null
                            val score = scorer.score(
                                styleId = styleId,
                                leadingVocals = leadingVocals,
                                trailingLoudnessRatio = loudnessRatio,
                                endpointDifference = effectiveOutgoing.endSec - effectiveIncoming.endSec,
                                tonalityTag = input.tonalityTag,
                                musicEligible = style9Eligible(input),
                                matchedBars = matchedBars,
                                crossing = crossing,
                                barRatio = scaledBars.toDouble() / recipeBars,
                                barCount = barCount,
                            )
                            if (!score.isFinite() || score <= 0.0) {
                                rejectedScore++
                                continue
                            }
                            if (best == null || score > best.score) {
                                var pairAdmission: ScheduleAdmission.Result? = null
                                if (core == PlannerCore.CORE27) {
                                    val admission = ScheduleAdmission.scheduleRecipe(
                                        family = family,
                                        style = styleDef,
                                        outgoing = effectiveOutgoing,
                                        incoming = effectiveIncoming,
                                        relationshipIndex = relationshipIndex,
                                        outgoingSong = outgoingSong,
                                        incomingSong = incomingSong,
                                        outgoingPrevious = input.outgoingPrevious,
                                        incomingPrevious = input.incomingPrevious,
                                    )
                                    if (admission.outcome == ScheduleAdmission.Outcome.REJECTED) {
                                        rejectedSchedule++
                                        continue
                                    }
                                    pairAdmission = admission
                                }
                                best = PlannedTransition(
                                    family = family,
                                    styleId = styleId,
                                    styleName = styleName,
                                    score = score,
                                    outgoing = effectiveOutgoing,
                                    incoming = effectiveIncoming,
                                    relationship = multiplier,
                                    recipeBars = recipeBars,
                                    matchedBars = matchedBars,
                                outgoingBpm = leadBpm,
                                incomingBpm = followBpm,
                                    scheduleAdmission = pairAdmission,
                                )
                            }
                        }
                    }
                }
                if (best != null) winners.add(best)
                diagnostics?.add(
                    "style=" + styleId + " " + family.key + " stability=" + rejectedStability +
                        " tempo=" + rejectedTempo + " trim=" + rejectedTrim +
                        " schedule=" + rejectedSchedule + " place=" + rejectedPlacement + " loud=" + rejectedLoudness +
                        " bars=" + rejectedBars + " score=" + rejectedScore +
                        " best=" + (best != null) + " core=" + core.name,
                )
            }
        }
        diagnostics?.add(
            "families=" + matchedFamilies + " outGenres=" + input.outgoingGenres +
                " inGenres=" + input.incomingGenres + " tonality=" + input.tonalityTag +
                " trailingLoudness=" + input.trailingLoudnessRatio + " core=" + core.name,
        )
        return winners
    }

    /**
     * Generates the outgoing/incoming candidate windows for a family.
     *
     * The native grids (And-Mix apple-schedule/tempo_relationship.c and TahoePlanner27.java)
     * replace the earlier "every downbeat after an anchor" model:
     *
     *  - non-last-section families: outgoing ends are downbeats later than the first phrase
     *    downbeat on the same four-bar phase, at or after `minimumOutgoingStart`
     *    (am_apple_outgoing_end_downbeats); incoming ends are section boundaries at or before
     *    `maximumIncomingEnd`, the first surviving section being dropped while it sits before
     *    bar 16 (am_apple_incoming_end_downbeats). Windows start 16 bars before the end
     *    (am_apple_candidate_nominal_range, lookback = 16).
     *  - last-section families: four-bar windows on the final section phase, restricted
     *    to stable spans. Incoming endpoints must be section boundaries within bars 1..10.
     */
    fun generateCandidates(
        info: TransitionInfo,
        family: StrategyFamily,
        recipeBars: Int,
        incoming: Boolean = false
    ): List<Candidate> {
        // Target TahoeDuration.candidates returns an empty list when the grid/stability cannot
        // produce candidates; the planner skips that family instead of inventing windows from
        // another grid. The bridge supplies the stable map; fixtures must do the same.
        val song = if (core == PlannerCore.CORE27) info.withImpliedDownbeat() else info
        return nativeCandidates(song, family, incoming, info.planningDurationSeconds)
    }

    /** Native candidate windows for one side; empty when the structure cannot supply them. */
    internal fun nativeCandidates(
        info: TransitionInfo,
        family: StrategyFamily,
        incoming: Boolean,
        durationSeconds: Double
    ): List<Candidate> {
        val downbeats = info.downbeatList
        if (downbeats.size < 2) return emptyList()
        if (family.usesLastSection) {
            return sectionCandidates(info, incoming, durationSeconds, family.styleIds.maxOf { RecipeBars.forStyle(it, catalog, core) })
        }
        val bounds = SongTimingBounds.fromPlanningDuration(durationSeconds)
        return genericCandidates(info, incoming, bounds)
    }

    /**
     * Generic (non-lastSection) target candidates through the exact Kotlin port of
     * am_apple_outgoing/incoming_end_downbeats + am_apple_build_candidate_ranges. This replaces
     * the bar-index approximations with full event ordinals while keeping the bridge's
     * beatStabilityMap as the stable-range source.
     */
    private fun genericCandidates(
        info: TransitionInfo,
        incoming: Boolean,
        bounds: SongTimingBounds
    ): List<Candidate> {
        val sequence = info.toFlexSequence()
        val downbeats = sequence.downbeats
        if (downbeats.size < 2) return emptyList()
        val nativeDownbeats = downbeats.map {
            NativeDownbeat(
                NativeBeatPoint(it.eventOrdinal.toLong(), it.time),
                it.barIndex.toLong(),
            )
        }
        val nativeBeats = sequence.beatPoints.map {
            NativeBeatPoint(it.ordinal.toLong(), it.seconds)
        }
        val stable = ArrayList<NativeStableBeatRange>()
        for (range in info.beatStabilityMap) {
            val first = downbeats.indexOfFirst { it.time >= range.startTime - EPSILON }
            val last = downbeats.indexOfLast { it.time <= range.endTime + EPSILON }
            if (first < 0 || last < first) continue
            stable.add(NativeStableBeatRange(nativeDownbeats[first], nativeDownbeats[last].barIndex))
        }
        if (stable.isEmpty()) return emptyList()
        val ends = if (incoming) {
            val sections = ArrayList<NativeDownbeat>()
            for (index in downbeats.indices) {
                if (downbeats[index].sectionBoundary) sections.add(nativeDownbeats[index])
            }
            incomingEndDownbeats(
                sections, bounds.maximumIncomingEnd, LOOKBACK_BARS.toLong()
            ) ?: return emptyList()
        } else {
            // Real flexml events carry their own snapped section boundaries; fall back to bar 0
            // when no phrase anchor exists (TahoeDuration.candidatePhraseBar).
            val phraseBar = firstPhraseDownbeat(downbeats)?.barIndex?.toLong() ?: 0L
            outgoingEndDownbeats(
                phraseBar, nativeDownbeats, bounds.minimumOutgoingStart
            ) ?: return emptyList()
        }
        val ranges = buildCandidateRanges(
            ends, LOOKBACK_BARS.toLong(), nativeDownbeats, stable, nativeBeats
        ) ?: return emptyList()
        return ranges.mapNotNull { range ->
            val first = downbeats.indexOfFirst { it.eventOrdinal == range.start.beat.ordinal.toInt() }
            val last = downbeats.indexOfFirst { it.eventOrdinal == range.end.beat.ordinal.toInt() }
            if (first < 0 || last < 0) null
            else Candidate(first, last, range.start.beat.seconds, range.end.beat.seconds)
        }
    }

    private fun sectionCandidates(info: TransitionInfo, incoming: Boolean, duration: Double, lookback: Int): List<Candidate> {
        val bars = info.downbeatList
        val sections = bars.indices.filter { bars[it].sectionBoundary }
        val lastSection = sections.takeLast(2).firstOrNull() ?: return emptyList()
        val bounds = SongTimingBounds.fromPlanningDuration(duration)
        val ends = if (incoming) sections.filter { it in 1..10 && bars[it].time <= bounds.maximumIncomingEnd }
            else (lastSection..bars.lastIndex step 4).filter { bars[it].time >= bounds.minimumOutgoingStart }
        return ends.mapNotNull { end ->
            val start = (end - lookback).coerceAtLeast(0)
            val stable = info.beatStabilityMap.any {
                it.startTime <= bars[start].time + EPSILON && it.endTime >= bars[end].time - EPSILON
            }
            if (start >= end || !stable) null else Candidate(start, end, bars[start].time, bars[end].time)
        }
    }

    internal fun shiftBeats(candidate: Candidate, shift: Int, sequence: FlexSequence): Candidate? {
        val first = sequence.downbeats[candidate.firstIndex].eventOrdinal + shift
        val last = sequence.downbeats[candidate.lastIndex].eventOrdinal + shift
        if (last >= sequence.events.size) return null
        fun index(at: Int) = sequence.downbeats.indexOfLast { it.eventOrdinal <= at }.coerceAtLeast(0)
        return Candidate(index(first), index(last), sequence.events[first].time, sequence.events[last].time,
            firstBeat = first, lastBeat = last)
    }

    private fun regionBpm(info: TransitionInfo, grid: FlexSequence, candidate: Candidate): Double {
        val anchor = grid.downbeats[candidate.firstIndex].time
        val index = info.beatStabilityMap.indexOfFirst { it.contains(anchor) }
        return info.tempoSegments.getOrNull(index)?.bpm ?: 0.0
    }

    /** firstPhraseStartDownbeat for Dance/Filtered, lastSection for HipHop/Pop. */
    fun anchorIndex(
        downbeats: List<Downbeat>,
        info: TransitionInfo,
        family: StrategyFamily
    ): Int {
        if (downbeats.isEmpty()) return 0
        if (family.usesLastSection) {
            val boundary = downbeats.indexOfLast { it.sectionBoundary }
            if (boundary >= 0) return boundary
            val sectionStart = info.lastSectionStartTime
            if (sectionStart != null) {
                val index = downbeats.indexOfFirst { it.time >= sectionStart - 1e-9 }
                if (index >= 0) return index
            }
            return 0
        }
        val phraseStart = info.firstPhraseStartTime ?: return 0
        val index = downbeats.indexOfFirst { it.time >= phraseStart - 1e-9 }
        return if (index >= 0) index else 0
    }

    /** TahoeMusicalInput.eligibleWith: compatible key OR melodicness outside [0.25, 1.0]. */
    private fun style9Eligible(input: PlannerInput): Boolean {
        if (!input.leadMusicKnown || !input.followMusicKnown) return false
        if (!input.leadVocalMapKnown || !input.followVocalMapKnown) return false
        return input.tonalityTag > 0 ||
            melodicnessOutside(input.leadMelodicness) ||
            melodicnessOutside(input.followMelodicness)
    }

    private fun melodicnessOutside(value: Double?): Boolean =
        value != null && (value < 0.25 || value > 1.0)

    /** Evaluate leading vocals four full events before the actual incoming entrance. */
    private fun leadingVocalsFor(input: PlannerInput, incoming: Candidate, sequence: FlexSequence): Boolean {
        val regions = input.followVocals
        if (regions.isEmpty()) return false
        val downbeat = sequence.downbeats.getOrNull(incoming.firstIndex) ?: return false
        val eventOrdinal = (incoming.firstBeat ?: downbeat.eventOrdinal) - 4
        if (eventOrdinal < 0) return false
        val event = sequence.events.getOrNull(eventOrdinal) ?: return false
        if (core == PlannerCore.CORE26 && event.scale == 0) return false
        return LoudnessModel.leadingVocals(regions, event.time)
    }

    /**
     * 0x2c0b71200 (TahoeClassificationOverlap.sequence + test): the lead keeps every second
     * downbeat under a double relationship and the follow under a half one; the resulting
     * per-beat strength sequences are crossed (positions at the 5 sentinel skipped, the maximum of
     * the element-wise minimum decides). An unresolved vocal map keeps crossing false (factor 1.0)
     * instead of zeroing style 9.
     */
    private fun vocalCrossingFor(
        input: PlannerInput,
        lead: Candidate,
        follow: Candidate,
        relationshipIndex: Int
    ): Boolean {
        if (input.leadVocals.isEmpty() || input.followVocals.isEmpty()) return false
        val leadSequence = LoudnessModel.vocalActivitySequence(
            downbeatTimes(input.outgoing, lead), relationshipIndex >= 2, input.leadVocals
        )
        val followSequence = LoudnessModel.vocalActivitySequence(
            downbeatTimes(input.incoming, follow), relationshipIndex == 0, input.followVocals
        )
        return LoudnessModel.vocalCrossing(leadSequence, followSequence)
    }

    private fun downbeatTimes(info: TransitionInfo, candidate: Candidate): List<Double> {
        if (core == PlannerCore.CORE27) {
            val sequence = info.toFlexSequence()
            val first = candidate.firstBeat ?: sequence.downbeats[candidate.firstIndex].eventOrdinal
            val last = candidate.lastBeat ?: sequence.downbeats[candidate.lastIndex].eventOrdinal
            return sequence.events.subList(first, last + 1).map { it.time }
        }
        val downbeats = info.downbeatList
        if (downbeats.isEmpty()) return emptyList()
        val first = candidate.firstIndex.coerceIn(0, downbeats.size - 1)
        val last = candidate.lastIndex.coerceIn(first, downbeats.size - 1)
        return downbeats.subList(first, last + 1).map { it.time }
    }

    private fun relationshipIndex(multiplier: Double): Int = when {
        multiplier < 1.0 -> 0
        multiplier > 1.0 -> 2
        else -> 1
    }

    /**
     * TahoeDuration.BoundaryTable.scaledCandidate (with am_apple_scaled_incoming_boundary): the
     * incoming start is snapped to the incoming boundary grid scaled by the relationship:
     *   SAME   -> unchanged
     *   HALF   -> new start = endBar - min(2 * bars, endBar) on the downbeat grid
     *   DOUBLE -> new start = endBeat - spanBeats / 2 on the beat grid
     * Returns null when that boundary does not exist (the caller keeps the prepared candidate,
     * matching the original BoundaryTable fallback).
     */
    internal fun scaledIncoming(incoming: Candidate, relationshipIndex: Int, info: TransitionInfo): Candidate? {
        val downbeats = info.downbeatList
        return when (relationshipIndex) {
            0 -> {
                val index = (incoming.lastIndex - incoming.bars * 2).coerceAtLeast(0)
                incoming.copy(firstIndex = index, startSec = downbeats[index].time)
            }
            2 -> {
                val seq = info.toFlexSequence()
                val first = seq.downbeats[incoming.firstIndex].eventOrdinal
                val last = seq.downbeats[incoming.lastIndex].eventOrdinal
                val beat = seq.events[last - (last - first) / 2]
                if (beat.scale == 0) null else incoming.copy(firstIndex = beat.nonShortOrdinal, startSec = beat.time)
            }
            else -> incoming
        }
    }

    /** TahoeDuration.prepareBeatPair: trim the outgoing window to its last [recipeBars] bars. */
    internal fun trimOutgoing(candidate: Candidate, recipeBars: Int, info: TransitionInfo): Candidate? {
        val downbeats = info.downbeatList
        val target = maxOf(candidate.lastIndex - recipeBars, candidate.firstIndex).coerceAtLeast(0)
        if (target >= candidate.lastIndex) return candidate
        if (target >= downbeats.size) return null
        return candidate.copy(firstIndex = target, startSec = downbeats[target].time)
    }

    internal fun trimIncoming(
        outgoing: Candidate, incoming: Candidate, relationshipIndex: Int,
        outgoingInfo: TransitionInfo, incomingInfo: TransitionInfo = outgoingInfo,
    ): Candidate? = trimIncoming(outgoing, incoming, relationshipIndex, outgoingInfo.toFlexSequence(), incomingInfo.toFlexSequence())

    private fun trimIncoming(
        outgoing: Candidate, incoming: Candidate, relationshipIndex: Int, outSeq: FlexSequence, inSeq: FlexSequence,
    ): Candidate? {
        val outFirst = outSeq.downbeats.getOrNull(outgoing.firstIndex)?.eventOrdinal ?: return null
        val outLast = outSeq.downbeats.getOrNull(outgoing.lastIndex)?.eventOrdinal ?: return null
        val inFirst = inSeq.downbeats.getOrNull(incoming.firstIndex)?.eventOrdinal ?: return null
        val inLast = inSeq.downbeats.getOrNull(incoming.lastIndex)?.eventOrdinal ?: return null
        val span = outLast - outFirst
        if (span < 0) return null
        val requested = when (relationshipIndex) {
            0 -> span * 2
            2 -> span / 2
            else -> span
        }
        val available = inLast - inFirst
        if (available < 0) return null
        val first = inLast - minOf(available, requested)
        if (first < 0 || first >= inSeq.events.size) return null
        // am_apple_prepare: the first event must be non-short; a scale-0 landing is a rejection.
        val event = inSeq.events[first]
        if (event.scale == 0) return null
        val firstBar = event.nonShortOrdinal
        if (firstBar < 0) return null
        val downbeat = inSeq.downbeats[firstBar]
        return incoming.copy(firstIndex = firstBar, startSec = downbeat.time)
    }

    /**
     * TahoeDuration.styleTwelveIncoming: add 32/16/8 FULL event ordinals to the prepared
     * incoming and require both resulting events to be non-short. Returns the matching candidate
     * with the new non-short ordinals.
     */
    internal fun styleTwelveIncomingEvents(
        incoming: Candidate,
        relationshipIndex: Int,
        info: TransitionInfo
    ): Candidate? {
        val seq = info.toFlexSequence()
        val firstBar = seq.downbeats.getOrNull(incoming.firstIndex) ?: return null
        val lastBar = seq.downbeats.getOrNull(incoming.lastIndex) ?: return null
        val shift = when (relationshipIndex) {
            0 -> 32
            2 -> 8
            else -> 16
        }
        val first = firstBar.eventOrdinal + shift
        val last = lastBar.eventOrdinal + shift
        if (first < 0 || last < first || last >= seq.events.size) return null
        if (seq.events[first].scale == 0 || seq.events[last].scale == 0) return null
        val newFirst = seq.downbeats.indexOfFirst { it.eventOrdinal == first }
        val newLast = seq.downbeats.indexOfFirst { it.eventOrdinal == last }
        if (newFirst < 0 || newLast < 0) return null
        return Candidate(
            firstIndex = newFirst,
            lastIndex = newLast,
            startSec = seq.events[first].time,
            endSec = seq.events[last].time
        )
    }

    /** TahoeDuration.matchedBarCount: integer scaling (half -> /2, double -> *2), min with outgoing. */
    private fun matchedBars(outgoing: Candidate, incoming: Candidate, multiplier: Double): Int {
        val follow = when {
            multiplier < 1.0 -> incoming.bars / 2
            multiplier > 1.0 -> incoming.bars * 2
            else -> incoming.bars
        }
        return minOf(outgoing.bars, follow).coerceAtLeast(0)
    }

    /**
     * 25G83 TransitionPlanner duration/complexity gates: `fitsOutgoing`/`fitsIncoming` cap a
     * lane span at min(song, 60 s); `fitsPreferred` caps the scaled incoming span at the shorter
     * preferred transition (D >= 60 ? (D-30)/2 : min(D,2)). The recipe's outgoing start must also
     * be at/after the current playhead (TahoePolicyRequest.outgoingAfter).
     */
    private fun fitsCore26Placement(
        outgoing: Candidate,
        incoming: Candidate,
        input: PlannerInput,
        outgoingDuration: Double,
        incomingDuration: Double,
    ): Boolean {
        fun fitsSpan(duration: Double, maximum: Double, candidate: Candidate): Boolean {
            if (!duration.isFinite() || !maximum.isFinite()) return true
            if (!(candidate.endSec > candidate.startSec)) return false
            return candidate.endSec - candidate.startSec <= maximum + 1e-9
        }
        val outgoingMaximum = if (outgoingDuration.isFinite()) minOf(outgoingDuration, 60.0) else Double.NaN
        val incomingMaximum = if (incomingDuration.isFinite()) minOf(incomingDuration, 60.0) else Double.NaN
        val preferredMaximum = if (!incomingDuration.isFinite()) Double.NaN else if (incomingDuration >= 60.0) {
            maxOf(0.0, incomingDuration - 30.0) * 0.5
        } else {
            minOf(incomingDuration, 2.0)
        }
        if (!fitsSpan(outgoingDuration, outgoingMaximum, outgoing)) return false
        if (!fitsSpan(incomingDuration, incomingMaximum, incoming)) return false
        if (!fitsSpan(incomingDuration, preferredMaximum, incoming)) return false
        if (outgoing.startSec < input.minOutgoingStart - 1e-9) return false
        if (incoming.startSec < 0.0) return false
        if (incomingDuration.isFinite() && incoming.endSec > incomingDuration + 1e-9) return false
        return true
    }

    private fun fitsPlacement(
        styleId: Int,
        outgoing: Candidate,
        incoming: Candidate,
        input: PlannerInput,
        outgoingDuration: Double,
        incomingDuration: Double
    ): Boolean {
        val outgoingBounds = SongTimingBounds.fromPlanningDuration(outgoingDuration)
        val incomingBounds = SongTimingBounds.fromPlanningDuration(incomingDuration, if (styleId == 17) 90.0 else 60.0)
        val minimumStart = maxOf(
            config.minimumOutgoingStart,
            input.minOutgoingStart,
            outgoingBounds.minimumOutgoingStart
        )
        if (outgoing.startSec < minimumStart) return false
        if (outgoing.endSec < outgoingBounds.minimumOutgoingEnd) return false
        if (outgoing.endSec > outgoingDuration) return false
        if (incoming.startSec < -1e-9) return false
        val maximumEnd = minOf(
            incomingDuration,
            incomingBounds.maximumIncomingEnd,
            config.maximumIncomingEnd
        )
        return incoming.endSec <= maximumEnd
    }

    /**
     * Target event view for schedule admission: downbeat song times and full event ordinals
     * (the same sequence candidate generation uses in [nativeCandidates] / [trimIncoming]).
     */
    private fun scheduleSongView(grid: FlexSequence): ScheduleAdmission.SongView {
        val downbeats = grid.downbeats
        return ScheduleAdmission.SongView(
            downbeatTimes = downbeats.map { it.time },
            eventOrdinals = downbeats.map { it.eventOrdinal.toLong() }
        )
    }

    private fun planningDuration(info: TransitionInfo, override: Double?): Double {
        val value = override ?: info.planningDurationSeconds
        return if (value.isFinite() && value > 0.0) value else Double.MAX_VALUE
    }

    private fun seedSeconds(durationSeconds: Double): Double =
        if (durationSeconds == Double.MAX_VALUE) 0.0 else durationSeconds
}

private const val LOOKBACK_BARS = 16
private const val EPSILON = 1e-9
