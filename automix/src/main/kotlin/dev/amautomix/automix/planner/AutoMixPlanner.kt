package dev.amautomix.automix.planner

import dev.amautomix.automix.catalog.StyleCatalog
import dev.amautomix.automix.model.Downbeat
import dev.amautomix.automix.model.LoudnessSample
import dev.amautomix.automix.model.LoudnessModel
import dev.amautomix.automix.model.TempoMap
import dev.amautomix.automix.model.TransitionInfo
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
    val minOutgoingStart: Double = 0.0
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
 * The A1 fallback strategy (dedicated Fallback Cross-Fade + dead-air/gapless gain ramps) is
 * modelled separately in [FallbackStyle] and exposed through [fallbackPlan] / [planWithFallback];
 * it is not wired into the bridge/controller yet. Not modelled here: the 25G83 policy layer and
 * complexity arbitration, and the live playback state machine.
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
        ignoreGenreGate: Boolean = false,
    ): PlannedTransition? {
        val winners = evaluate(input, diagnostics, families, ignoreGenreGate)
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
        ignoreGenreGate: Boolean = false,
    ): List<PlannedTransition> {
        val outgoingDuration = planningDuration(input.outgoing, input.outgoingPlanningSeconds)
        val incomingDuration = planningDuration(input.incoming, input.incomingPlanningSeconds)
        val winners = ArrayList<PlannedTransition>()
        val matchedFamilies = ArrayList<String>()
        // Schedule admission needs the full event/downbeat view of both songs. Building it
        // once per evaluate keeps the per-candidate check cheap while using the same target
        // index domain as candidate generation (see ScheduleAdmission.SongView).
        val outgoingSong = scheduleSongView(input.outgoing)
        val incomingSong = scheduleSongView(input.incoming)

        // CORE26 (25G83) runs only the filtered cross-fade family (styles 8/9/12).
        // CORE27 (26B131) keeps every requested family (all four by default).
        val activeFamilies = families.filter { it in core.families }
        for (family in activeFamilies) {
            // 25G83 recipe ranking is genre-independent (TahoeBeatRecipeScoring takes no
            // genres); only the 26B131 TahoePlanner27 families gate on genres.
            if (core == PlannerCore.CORE27 && !ignoreGenreGate &&
                !StrategyFamily.matches(family, input.outgoingGenres, input.incomingGenres)
            ) continue
            matchedFamilies += if (core == PlannerCore.CORE27 && ignoreGenreGate) family.key + "(ungated)" else family.key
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
                    val outgoingStartBpm = TempoMap.candidateBpm(input.outgoing, outgoing.startSec)
                    val outgoingBpm = if (outgoingStartBpm > 0.0) outgoingStartBpm else outgoingMeanBpm
                    for (incoming in incomingCandidates) {
                        if (!stability.isUsable(input.incoming, incoming.startSec, incoming.endSec)) {
                            rejectedStability++
                            continue
                        }
                        val incomingMeanBpm = TempoMap.candidateMeanBpm(
                            input.incoming, incoming.startSec, incoming.endSec
                        )
                        val incomingStartBpm = TempoMap.candidateBpm(input.incoming, incoming.startSec)
                        val incomingBpm = if (incomingStartBpm > 0.0) incomingStartBpm else incomingMeanBpm
                        // Native meanTempoMultiplier chooses exactly one relationship from the
                        // candidate mean BPMs; it does not try all three multipliers.
                        // TahoePlanner27: meanTempoMultiplier receives the candidate mean when
                        // available, otherwise the candidate-start/song BPM fallback.
                        val outForMultiplier = if (outgoingMeanBpm > 0.0) outgoingMeanBpm else outgoingBpm
                        val inForMultiplier = if (incomingMeanBpm > 0.0) incomingMeanBpm else incomingBpm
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
                            // 26B131 TahoePlanner27 gates with pair/expanded relationship tags,
                            // independent of the mean-BPM multiplier; 25G83 recipe ranking uses
                            // the tight gate (and style 12's tight-before/expanded-after rule).
                            // 26B131 gates on the raw candidate BPMs before transformation
                            // (TahoePlanner27 tightTag/expandedTag). 25G83 has no pre-gate here:
                            // its recipe score is evaluated on the scaled incoming BPM below.
                            val tempoOk = if (core == PlannerCore.CORE27) {
                                val tightTag = tempoCompatibility.relationshipTag(
                                    outgoingBpm, incomingBpm, TempoGateMode.TIGHT
                                )
                                val expandedTag = tempoCompatibility.relationshipTag(
                                    outgoingBpm, incomingBpm, TempoGateMode.EXPANDED
                                )
                                when {
                                    styleId == 12 -> tightTag > 251 && expandedTag <= 251
                                    family == StrategyFamily.BEAT_MATCHED_HIPHOP ||
                                        family == StrategyFamily.BEAT_MATCHED_POP -> expandedTag <= 251
                                    else -> tightTag <= 251
                                }
                            } else {
                                true
                            }
                            if (!tempoOk) {
                                rejectedTempo++
                                continue
                            }
                            // TahoeDuration.prepareBeatPairFromStructure (+ TahoePlanner27's
                            // style 12 span, shiftBars offsets below): the outgoing window is
                            // trimmed to its last recipeBars bars, then the incoming window is
                            // trimmed to the beat span that matches it under the relationship.
                            val trimmedOutgoing = trimOutgoing(outgoing, recipeBars, input.outgoing)
                            if (trimmedOutgoing == null) {
                                rejectedTrim++
                                continue
                            }
                            var effectiveOutgoing = trimmedOutgoing
                            // 25G83 style 12 shifts the prepared/truncated incoming (baseIncoming);
                            // 26B131 style 12 shifts the raw incoming candidate. Keep the target
                            // distinction; both still require prepareBeatPair to succeed.
                            val preparedIncoming = trimIncoming(
                                effectiveOutgoing, incoming, relationshipIndex,
                                input.outgoing, input.incoming
                            )
                            if (preparedIncoming == null) {
                                rejectedTrim++
                                continue
                            }
                            var effectiveIncoming = if (styleId == 12) {
                                if (core == PlannerCore.CORE26) {
                                    // 25G83 shifts full event ordinals by 32/16/8 from the prepared
                                    // (truncated) incoming; 26B131 uses the barRange shift below.
                                    styleTwelveIncomingEvents(
                                        preparedIncoming, relationshipIndex, input.incoming
                                    )
                                } else {
                                    styleTwelveIncoming(effectiveOutgoing, incoming, relationshipIndex, input.incoming)
                                }
                            } else {
                                preparedIncoming
                            }
                            if (effectiveIncoming == null) {
                                rejectedTrim++
                                continue
                            }
                            // 26B131 style bar shifts: 15 out+1/in+1, 16 in+1, 20 out+2.
                            val outgoingShift = if (styleId == 15) 1 else if (styleId == 20) 2 else 0
                            val incomingShift = if (styleId == 15 || styleId == 16) 1 else 0
                            if (outgoingShift != 0) {
                                val shifted = shiftBars(effectiveOutgoing, outgoingShift, input.outgoing)
                                if (shifted == null) {
                                    rejectedTrim++
                                    continue
                                }
                                effectiveOutgoing = shifted
                            }
                            if (incomingShift != 0) {
                                val shifted = shiftBars(effectiveIncoming, incomingShift, input.incoming)
                                if (shifted == null) {
                                    rejectedTrim++
                                    continue
                                }
                                effectiveIncoming = shifted
                            }
                            // 25G83 anchors (TransitionDiagnostics:4574-4588): leadBpm is the
                            // trimmed outgoing, baseBpm the prepared/truncated incoming, followBpm
                            // the executed (style-12 shifted) incoming. Missing anchors offer 0;
                            // there is no mean-BPM substitute for the tags.
                            if (core == PlannerCore.CORE26) {
                                val leadBpm = TempoMap.candidateBpm(input.outgoing, effectiveOutgoing.startSec)
                                val baseBpm = TempoMap.candidateBpm(input.incoming, preparedIncoming.startSec)
                                val followBpm = TempoMap.candidateBpm(input.incoming, effectiveIncoming.startSec)
                                if (!(leadBpm > 0.0 && baseBpm > 0.0 && followBpm > 0.0)) {
                                    rejectedTempo++
                                    continue
                                }
                                val tightBefore = tempoCompatibility.relationshipTag(
                                    leadBpm, baseBpm, TempoGateMode.TIGHT
                                )
                                val tightAfter = tempoCompatibility.relationshipTag(
                                    leadBpm, followBpm, TempoGateMode.TIGHT
                                )
                                val expandedAfter = tempoCompatibility.relationshipTag(
                                    leadBpm, followBpm, TempoGateMode.EXPANDED
                                )
                                val recipeTempoOk = if (styleId == 12) {
                                    tightBefore > 251 && expandedAfter <= 251
                                } else {
                                    tightAfter <= 251
                                }
                                if (!recipeTempoOk) {
                                    rejectedTempo++
                                    continue
                                }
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
                                    effectiveOutgoing,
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
                            val matchedBars = matchedBars(effectiveOutgoing, effectiveIncoming, multiplier)
                            // 25G83 has no matched-bars admission gate before scoring: style 8's
                            // bar factor can still score and styles 9/12 zero themselves at <= 7.
                            if (core == PlannerCore.CORE27 &&
                                !satisfiesMatchedBars(family, recipeBars, effectiveOutgoing, matchedBars)
                            ) {
                                rejectedBars++
                                continue
                            }
                            // TahoePlanner27.scheduleRecipe (beta34): numeric admission before a
                            // candidate may replace bestForStyle. Non-HipHop/Pop families require
                            // scaled incoming bars == outgoing bars; HipHop/Pop require only
                            // scaledInBars <= outBars and a ratio >= 1e-4. The helper also applies
                            // the target lane-ramp compatibility (TIME_STRETCHING/ts_rate 1->2 out,
                            // 2->1 in, linear, aligned windows) and alignedBeatSchedule27
                            // feasibility. A missing style definition leaves the ramp part
                            // undecided and keeps the numeric-only result, preserving fixtures
                            // built on StyleCatalog.EMPTY.
                            var pairAdmission: ScheduleAdmission.Result? = null
                            if (core == PlannerCore.CORE27) {
                                val admission = ScheduleAdmission.scheduleRecipe(
                                    family = family,
                                    style = styleDef,
                                    outgoing = effectiveOutgoing,
                                    incoming = effectiveIncoming,
                                    relationshipIndex = relationshipIndex,
                                    outgoingSong = outgoingSong,
                                    incomingSong = incomingSong
                                )
                                if (admission.outcome == ScheduleAdmission.Outcome.REJECTED) {
                                    rejectedSchedule++
                                    continue
                                }
                                pairAdmission = admission
                            }
                            // TahoePlanner27.scoreStyle27 / TahoeVocalActivity.leading: leading vocals
                            // are evaluated per incoming candidate (four events before its first beat),
                            // not once for the whole song; the pair-level flag stands in without a
                            // vocal map.
                            val leadingVocals = leadingVocalsFor(input, effectiveIncoming)
                            // 0x2c0b71200 (TahoeClassificationOverlap.sequence/test): style 9's vocal
                            // crossing compares the per-beat vocal strengths of both candidates.
                            val crossing = if (styleId == 9) {
                                vocalCrossingFor(input, effectiveOutgoing, effectiveIncoming, relationshipIndex)
                            } else {
                                false
                            }
                            // 26B131 scoreStyle27 passes hasVocals = followVocals non-empty; 25G83
                            // passes pending.vocals() != null. Without that precondition native
                            // trailingLoudnessRatio returns unavailable (factor 1.0).
                            val hasLoudnessVocals = if (core == PlannerCore.CORE27) {
                                input.followVocals.isNotEmpty()
                            } else {
                                input.followVocalMapKnown
                            }
                            val loudnessRatio = if (!hasLoudnessVocals) {
                                null
                            } else {
                                loudness.trailingLoudnessRatio(
                                    incoming = input.incoming,
                                    startSec = effectiveIncoming.startSec,
                                    endSec = effectiveIncoming.endSec,
                                    leadingVocals = leadingVocals
                                )
                            } ?: input.trailingLoudnessRatio
                            // 25G83 TahoeDuration.style8BarCount(executed, multiplier): the bar
                            // count is taken from the already-prepared/scaled incoming region with
                            // the relationship applied once. (The old extra scaledCandidate here
                            // double-scaled it for relationship 0/2.)
                            val bars = scorer.candidateBars(
                                effectiveOutgoing.bars, effectiveIncoming.bars, relationshipIndex
                            )
                            val score = scorer.score(
                                styleId = styleId,
                                leadingVocals = leadingVocals,
                                trailingLoudnessRatio = loudnessRatio,
                                endpointDifference = effectiveOutgoing.endSec - effectiveIncoming.endSec,
                                tonalityTag = input.tonalityTag,
                                musicEligible = style9Eligible(input),
                                matchedBars = matchedBars,
                                crossing = crossing,
                                barCount = bars.barCount
                            )
                            if (!score.isFinite() || score <= 0.0) {
                                rejectedScore++
                                continue
                            }
                            if (best == null || score > best.score) {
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
                                    outgoingBpm = if (core == PlannerCore.CORE26) {
                                        TempoMap.candidateBpm(input.outgoing, effectiveOutgoing.startSec)
                                    } else outgoingBpm,
                                    incomingBpm = if (core == PlannerCore.CORE26) {
                                        TempoMap.candidateBpm(input.incoming, effectiveIncoming.startSec)
                                    } else incomingBpm,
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
     *  - last-section families: outgoing on the four-bar phase of the last section from 0.4 * D,
     *    incoming on a section boundary inside bars 1..10 and before 0.6 * D
     *    (TahoePlanner27.outgoingCandidatesLastSection / incomingCandidatesLastSection).
     *
     * When the structure yields no native candidate (e.g. no early section boundary for
     * Hiphop/Pop), the older grid (anchor + [recipeBars] bars) is kept so the pair still plans;
     * evaluate() decides both sides together so the two grids are never mixed.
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
        return nativeCandidates(info, family, incoming, info.planningDurationSeconds)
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
            if (!durationSeconds.isFinite() || durationSeconds <= 0.0) return emptyList()
            return if (incoming) lastSectionIncoming(downbeats, durationSeconds)
            else lastSectionOutgoing(downbeats, durationSeconds)
        }
        // TahoeDuration.candidateTimeLimit: generic (non-lastSection) outgoing ends use
        // minimumOutgoingStart and incoming ends use maximumIncomingEnd, for both cores. Only
        // the 27 lastSection families use the 0.4/0.6 windows (lastSection* below).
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

    /** Target TahoeFlexEvent.firstPhraseDownbeat + TahoeDuration.candidatePhraseBar. */
    private fun targetPhraseBar(downbeats: List<Downbeat>): Int {
        var firstBoundary = -1
        var previousBoundary = -1
        for (index in downbeats.indices) {
            if (!downbeats[index].sectionBoundary) continue
            if (firstBoundary < 0) firstBoundary = index
            if (previousBoundary >= 0 && (index - previousBoundary) % 4 == 0) {
                firstBoundary = previousBoundary
                break
            }
            previousBoundary = index
        }
        if (firstBoundary < 0) return 0
        val target = downbeats[firstBoundary].barIndex % 4
        // Target selects the downbeat whose nonShortOrdinal == firstBoundary.nonShortOrdinal % 4.
        return downbeats.indices.firstOrNull { downbeats[it].barIndex == target } ?: 0
    }

    /** am_apple_outgoing_end_downbeats: later bars, same four-bar phase, time >= earliest. */
    private fun phraseGridEndCandidates(
        info: TransitionInfo,
        downbeats: List<Downbeat>,
        earliest: Double
    ): List<Candidate> {
        // Target candidatePhraseBar: firstPhraseDownbeat is built from snapped section-boundary
        // downbeats (first boundary of the first 4-bar-spaced section pair), and falls back to
        // bar 0 when no phrase can be found. It never uses TransitionInfo.phrases.
        val phraseIndex = targetPhraseBar(downbeats)
        val ends = downbeats.indices.filter { end ->
            end > phraseIndex &&
                (end and 3) == (phraseIndex and 3) &&
                downbeats[end].time >= earliest
        }
        return candidateRanges(info, downbeats, ends)
    }

    /**
     * am_apple_incoming_end_downbeats: section boundaries at or before [latest]; the first
     * surviving section is dropped while it sits before bar 16 (minimumBars = lookback).
     */
    private fun sectionEndCandidates(
        info: TransitionInfo,
        downbeats: List<Downbeat>,
        latest: Double
    ): List<Candidate> {
        val ends = ArrayList<Int>()
        var first = true
        for (end in downbeats.indices) {
            if (!downbeats[end].sectionBoundary) continue
            if (downbeats[end].time > latest) continue
            val discard = first && end < LOOKBACK_BARS
            first = false
            if (discard) continue
            ends.add(end)
        }
        return candidateRanges(info, downbeats, ends)
    }

    /** TahoePlanner27.outgoingCandidatesLastSection: last-section phase, from 0.4 * D. */
    private fun lastSectionOutgoing(downbeats: List<Downbeat>, durationSeconds: Double): List<Candidate> {
        val lastSection = downbeats.indexOfLast { it.sectionBoundary }
        if (lastSection < 0) return emptyList()
        val phase = lastSection and 3
        val earliest = durationSeconds * 0.4
        val ends = downbeats.indices.filter { end ->
            (end and 3) == phase && downbeats[end].time >= earliest
        }
        return candidateRanges(null, downbeats, ends)
    }

    /** TahoePlanner27.incomingCandidatesLastSection: section boundary in bars 1..10, <= 0.6 * D. */
    private fun lastSectionIncoming(downbeats: List<Downbeat>, durationSeconds: Double): List<Candidate> {
        val latest = durationSeconds * 0.6
        val lastBar = minOf(10, downbeats.size - 1)
        val ends = ArrayList<Int>()
        for (end in 1..lastBar) {
            if (!downbeats[end].sectionBoundary) continue
            if (downbeats[end].time > latest + EPSILON) continue
            ends.add(end)
        }
        return candidateRanges(null, downbeats, ends)
    }

    /**
     * Turns end bars into [start, end] windows. The start is the first downbeat at least
     * [LOOKBACK_BARS] bars before the end (am_apple_candidate_nominal_range; max(0, endBar - 16)
     * on a regular bar grid). For non-last-section families the window then runs
     * am_apple_candidate_stable_suffix: with a stability map present the end must fall inside one
     * of its ranges, the start is pulled forward to that range's first downbeat, and the beat
     * spacing inside the window must stay within 0.031 s of the mean
     * (am_apple_candidate_intervals_stable). Without a stability map the nominal window is kept.
     */
    private fun candidateRanges(
        info: TransitionInfo?,
        downbeats: List<Downbeat>,
        ends: List<Int>
    ): List<Candidate> {
        val result = ArrayList<Candidate>(ends.size)
        for (end in ends) {
            val threshold = downbeats[end].barIndex - LOOKBACK_BARS
            var start = end
            for (index in downbeats.indices) {
                if (downbeats[index].barIndex >= threshold) {
                    start = index
                    break
                }
            }
            if (start >= end) continue
            if (!(downbeats[end].time > downbeats[start].time)) continue
            val stableStart = if (info != null) stableSuffix(info, downbeats, start, end) else start
            if (stableStart == null) continue
            result.add(Candidate(stableStart, end, downbeats[stableStart].time, downbeats[end].time))
        }
        return result
    }

    /** Returns the adjusted start bar, or null when the window has to be dropped. */
    private fun stableSuffix(
        info: TransitionInfo,
        downbeats: List<Downbeat>,
        start: Int,
        end: Int
    ): Int? {
        val ranges = info.beatStabilityMap
        // Target TahoeDuration.candidates returns no candidates when stability ranges are empty.
        if (ranges.isEmpty()) return null
        val startBar = downbeats[start].barIndex
        val endBar = downbeats[end].barIndex
        for (range in ranges) {
            val firstBar = downbeats.indexOfFirst { it.time >= range.startTime - EPSILON }
            if (firstBar < 0) continue
            val lastBar = downbeats.indexOfLast { it.time <= range.endTime + EPSILON }
            if (lastBar < 0) continue
            if (endBar < downbeats[firstBar].barIndex || endBar > downbeats[lastBar].barIndex) continue
            var stableStart = start
            if (downbeats[firstBar].barIndex >= startBar && downbeats[firstBar].barIndex <= endBar) {
                stableStart = firstBar
            }
            if (!intervalsStable(info, downbeats[stableStart].time, downbeats[end].time)) return null
            return stableStart
        }
        return null
    }

    /** am_apple_candidate_intervals_stable: beat spacing within 0.031 s of the window mean. */
    private fun intervalsStable(info: TransitionInfo, startSec: Double, endSec: Double): Boolean {
        if (!(endSec > startSec)) return false
        val beats = info.beats
        val firstIndex = beats.indexOfFirst { it.time >= startSec - EPSILON }
        val lastIndex = beats.indexOfLast { it.time <= endSec + EPSILON }
        if (firstIndex < 0 || lastIndex <= firstIndex) return true
        val mean = (endSec - startSec) / (lastIndex - firstIndex)
        var previous: Double? = null
        for (index in firstIndex..lastIndex) {
            val time = beats[index].time
            if (previous != null && kotlin.math.abs((time - previous) - mean) > INTERVAL_TOLERANCE) return false
            previous = time
        }
        return true
    }

    /** Old anchor + [recipeBars] grid, used only when the native rules yield nothing. */
    private fun fallbackCandidates(
        info: TransitionInfo,
        family: StrategyFamily,
        recipeBars: Int,
        incoming: Boolean
    ): List<Candidate> {
        val downbeats = info.downbeatList
        if (downbeats.size < 2) return emptyList()
        val span = recipeBars.coerceIn(1, config.maximumCandidateBars)
        if (incoming && !family.usesLastSection) {
            val boundaries = sectionBoundaryCandidates(info, downbeats, span)
            if (boundaries.isNotEmpty()) return boundaries
        }
        val anchor = anchorIndex(downbeats, info, family)
        val result = ArrayList<Candidate>()
        for (end in (anchor + 1) until downbeats.size) {
            val start = (end - span).coerceAtLeast(0)
            if (start >= end) continue
            val startSec = downbeats[start].time
            val endSec = downbeats[end].time
            if (!(endSec > startSec)) continue
            result.add(Candidate(start, end, startSec, endSec))
        }
        return result
    }

    /** Incoming windows ending on a section boundary, at most [span] bars long (old grid). */
    private fun sectionBoundaryCandidates(
        info: TransitionInfo,
        downbeats: List<Downbeat>,
        span: Int
    ): List<Candidate> {
        val duration = info.planningDurationSeconds
        val limit = if (duration.isFinite() && duration > 0.0) duration + 1e-9 else Double.MAX_VALUE
        val result = ArrayList<Candidate>()
        for (end in 1 until downbeats.size) {
            if (!downbeats[end].sectionBoundary) continue
            if (downbeats[end].time > limit) continue
            val start = (end - span).coerceAtLeast(0)
            if (start >= end) continue
            val startSec = downbeats[start].time
            val endSec = downbeats[end].time
            if (!(endSec > startSec)) continue
            result.add(Candidate(start, end, startSec, endSec))
        }
        return result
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

    /**
     * TahoePlanner27.scoreStyle27: event = incoming.firstBeat() - 4 in the FULL event stream,
     * leadingVocals = followEvents[event].scale() != 0 && vocalCount > 0 &&
     * TahoeVocalActivity.leading(vocalMap, time(event)). No vocal map means false; there is no
     * pair-level fallback. The candidate's bar index maps to the event ordinal of its downbeat.
     */
    private fun leadingVocalsFor(input: PlannerInput, incoming: Candidate): Boolean {
        val regions = input.followVocals
        if (regions.isEmpty()) return false
        val sequence = input.incoming.toFlexSequence()
        val downbeat = sequence.downbeats.getOrNull(incoming.firstIndex) ?: return false
        val eventOrdinal = downbeat.eventOrdinal - 4
        if (eventOrdinal < 0) return false
        val event = sequence.events.getOrNull(eventOrdinal) ?: return false
        if (event.scale == 0) return false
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
     * matching TahoePlanner27: if (scaledIn == null) scaledIn = effIn). Our candidates carry
     * downbeat indices only, so the double case snaps to the downbeat at or before that beat.
     */
    internal fun scaledIncoming(incoming: Candidate, relationshipIndex: Int, info: TransitionInfo): Candidate? {
        val downbeats = info.downbeatList
        return when (relationshipIndex) {
            0 -> {
                val end = incoming.lastIndex.toLong()
                val scaled = minOf(incoming.bars.toLong() * 2, end)
                val target = end - scaled
                val index = downbeats.indexOfFirst { it.barIndex.toLong() == target }
                if (index < 0) null else incoming.copy(firstIndex = index, startSec = downbeats[index].time)
            }
            2 -> {
                val beats = info.beats
                val firstBeat = beats.indexOfFirst { it.time >= incoming.startSec - EPSILON }
                val lastBeat = beats.indexOfLast { it.time <= incoming.endSec + EPSILON }
                if (firstBeat < 0 || lastBeat <= firstBeat) return null
                val target = lastBeat - (lastBeat - firstBeat) / 2
                if (target <= firstBeat) return incoming
                val time = beats[target].time
                val index = downbeats.indexOfLast { it.time <= time + EPSILON }
                if (index < 0) null else incoming.copy(firstIndex = index, startSec = downbeats[index].time)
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

    /**
     * TahoeDuration.prepareBeatPair: trim the incoming window to the beat span matching the
     * trimmed outgoing window. The native code measures the span in event ordinals; this model
     * approximates it as bars * beatsPerBar per side (each side's own beatsPerBar).
     */
    internal fun trimIncoming(
        outgoing: Candidate,
        incoming: Candidate,
        relationshipIndex: Int,
        outgoingInfo: TransitionInfo,
        incomingInfo: TransitionInfo = outgoingInfo
    ): Candidate? {
        // TahoeDuration.prepareBeatPair (b9db4): spans are FULL event ordinals. The outgoing
        // window's event span is scaled by the relationship; the incoming starts at the event
        // that many ordinals before its end. If that exact event is a scale-0 beat, target
        // returns null rather than snapping to the next downbeat.
        val outSeq = outgoingInfo.toFlexSequence()
        val inSeq = incomingInfo.toFlexSequence()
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
        val firstBar = inSeq.downbeats.indexOfFirst { it.eventOrdinal == first }
        if (firstBar < 0) return null
        val downbeat = inSeq.downbeats[firstBar]
        return incoming.copy(firstIndex = firstBar, startSec = downbeat.time)
    }

    /**
     * 25G83 TahoeDuration.styleTwelveIncoming: add 32/16/8 FULL event ordinals to the prepared
     * incoming and require both resulting events to be non-short. Returns the matching candidate
     * with the new non-short ordinals. (26B131's version shifts bars; see styleTwelveIncoming.)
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

    /** TahoePlanner27.styleTwelveIncoming: style 12's own shifted span. */
    internal fun styleTwelveIncoming(
        outgoing: Candidate,
        incoming: Candidate,
        relationshipIndex: Int,
        info: TransitionInfo
    ): Candidate? {
        val bars = outgoing.bars.toLong()
        val span = when (relationshipIndex) {
            0 -> bars * 2
            2 -> bars / 2
            else -> bars
        }
        val start = maxOf(incoming.firstIndex.toLong(), incoming.lastIndex - span)
        val shift = when (relationshipIndex) {
            0 -> 8L
            2 -> 2L
            else -> 4L
        }
        return barRange(start + shift, start + shift + span, info.downbeatList)
    }

    /** TahoePlanner27.shiftBars: the 15/16/20 recipe bar offsets. */
    internal fun shiftBars(candidate: Candidate, shift: Int, info: TransitionInfo): Candidate? =
        barRange(candidate.firstIndex.toLong() + shift, candidate.lastIndex.toLong() + shift, info.downbeatList)

    private fun barRange(start: Long, end: Long, downbeats: List<Downbeat>): Candidate? {
        if (start < 0 || end <= start || end >= downbeats.size) return null
        val first = downbeats[start.toInt()]
        val last = downbeats[end.toInt()]
        return Candidate(start.toInt(), end.toInt(), first.time, last.time)
    }

    private fun gateModeFor(family: StrategyFamily, styleId: Int): TempoGateMode =
        if (family == StrategyFamily.BEAT_MATCHED_HIPHOP ||
            family == StrategyFamily.BEAT_MATCHED_POP
        ) {
            TempoGateMode.EXPANDED
        } else {
            TempoGateMode.TIGHT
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

    private fun satisfiesMatchedBars(
        family: StrategyFamily,
        recipeBars: Int,
        outgoing: Candidate,
        matchedBars: Int
    ): Boolean {
        if (family == StrategyFamily.BEAT_MATCHED_HIPHOP ||
            family == StrategyFamily.BEAT_MATCHED_POP
        ) {
            if (outgoing.bars <= 0) return false
            return matchedBars.toDouble() / outgoing.bars >= config.minimumMatchedBarRatio
        }
        return matchedBars >= minOf(recipeBars, config.minimumMatchedBars)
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
        outgoing: Candidate,
        incoming: Candidate,
        input: PlannerInput,
        outgoingDuration: Double,
        incomingDuration: Double
    ): Boolean {
        val outgoingBounds = SongTimingBounds.fromPlanningDuration(outgoingDuration)
        val incomingBounds = SongTimingBounds.fromPlanningDuration(incomingDuration)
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
    private fun scheduleSongView(info: TransitionInfo): ScheduleAdmission.SongView {
        val downbeats = info.toFlexSequence().downbeats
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
private const val INTERVAL_TOLERANCE = 0.031
