package dev.amautomix.automix.native

import kotlin.math.abs
import kotlin.math.ln

/**
 * Standalone, exact Kotlin port of the target And-Mix Apple-schedule planner helpers in
 * `apple-schedule/tempo_relationship.c` (macOS Tahoe 25G83, 26.6.2).
 *
 * Nothing here depends on the existing `planner` or `model` packages, so the reference math
 * can be unit-tested and wired in later. Every function names the C symbol it mirrors and
 * preserves that symbol's invalid-input behaviour.
 *
 * Input-model mapping assumptions (our `TransitionInfo` model -> native structs):
 *  - `AmAppleDownbeat.bar_index` is the downbeat's BAR ordinal (0-based), not its event/beat
 *    ordinal. [NativeDownbeat.barIndex] carries that value; [NativeDownbeat.beat] carries the
 *    full event ordinal and the song-local time in seconds.
 *  - `AmAppleBeatPoint.ordinal` is the event position in analysis order and `.seconds` is
 *    song-local time. All lists are consumed in the order given, exactly like the C arrays;
 *    these functions never sort or de-duplicate.
 *  - `AmAppleStableBeatRange` maps to [NativeStableBeatRange]: [first] is the downbeat at the
 *    start of the stable range and [lastBarIndex] is the bar index of the last downbeat inside
 *    it. The app derives `beatStabilityMap` from tempo segments (one full-duration range for
 *    Apple's single analysis BPM) and snaps those ranges to downbeat bounds before calling.
 *  - `AmAppleCandidateRange.bounds[0..1]` maps to [NativeCandidateRange.start] / [end].
 *  - `AmAppleBeatSpan` maps to [NativeBeatSpan]; its fields are already-resolved candidate
 *    beat spans, not raw analysis points.
 *  - `AmAppleBarCompatibility` maps to [NativeBarCompatibility]. Its `has*` flags are kept
 *    because Style 8 distinguishes "not supplied" from a supplied zero value. `candidateBars`
 *    never sets `barScore`; that field exists for the Java bridge, which passes an already
 *    normalised Style 8 bar score (`bars / 8.0`). Native generation leaves it unset and
 *    Style 8 divides `barCount` by 8.0 instead.
 *  - Tempo tags use the low byte of the Apple enum: 0 HALF, 1 SAME, 2 DOUBLE; bit 0x80 marks a
 *    stretched match and 0xFC is incompatible. Style predicates mask the tag with `& 0xff`.
 *  - C out-parameters become Kotlin return values: `null` means the C function returned 0
 *    (or left its output untouched), and a non-null result means it returned 1.
 *    `candidateMeanBpm` returns the BPM or `null`. `buildCandidateRanges` returns the accepted
 *    ranges or `null` when C would fail (negative lookback, invalid nominal range, or capacity
 *    overflow), discarding earlier output exactly as C does.
 */

/** Tempo relationship tags and shared constants from `apple_schedule.h` / the C helpers. */
object NativeTempo {
    // AM_APPLE_TEMPO_* (low byte of the Apple enum).
    const val HALF: Int = 0
    const val SAME: Int = 1
    const val DOUBLE: Int = 2
    const val STRETCHED: Int = 128
    const val INCOMPATIBLE: Int = 252

    // am_apple_tempo_relationship thresholds.
    const val TIGHT_THRESHOLD: Double = 0.16
    const val EXPANDED_THRESHOLD: Double = 0.287

    // am_apple_candidate_intervals_stable tolerance (0.031 s).
    const val INTERVAL_TOLERANCE_SECONDS: Double = 0.031

    // Style 9 / Style 12 require matched_bars > 7.
    const val MATCHED_BARS_MINIMUM: Long = 8L

    // am_apple_style8_score: raw adjusted incoming bar count is divided by 8.0.
    const val STYLE8_BARS: Double = 8.0
    const val STYLE8_BASE_WEIGHT: Double = 10.0
    const val STYLE9_BASE_WEIGHT: Double = 15.0
    const val STYLE12_BASE_WEIGHT: Double = 10.0
}

/** `AmAppleTimeRange`: song-local seconds. */
data class NativeTimeRange(val start: Double, val end: Double)

/** `AmAppleBeatPoint`: event ordinal in analysis order plus its time in song-local seconds. */
data class NativeBeatPoint(val ordinal: Long, val seconds: Double)

/** `AmAppleDownbeat`: a downbeat event with its 0-based bar ordinal. */
data class NativeDownbeat(val beat: NativeBeatPoint, val barIndex: Long)

/**
 * `AmAppleStableBeatRange`: [first] is the downbeat where the stable range starts and
 * [lastBarIndex] is the bar index of the last downbeat inside the range.
 */
data class NativeStableBeatRange(val first: NativeDownbeat, val lastBarIndex: Long)

/** `AmAppleCandidateRange`: `bounds[0]` is the start downbeat, `bounds[1]` the end downbeat. */
data class NativeCandidateRange(val start: NativeDownbeat, val end: NativeDownbeat)

/** `AmAppleBeatSpan`: resolved candidate beat span used by candidate mean BPM. */
data class NativeBeatSpan(
    val firstBeatSeconds: Double,
    val lastBeatSeconds: Double,
    val beatIntervals: Long,
)

/**
 * `AmAppleBarCompatibility`. Flags mirror the C `has_*` fields; defaults are the all-zero
 * result returned for invalid `candidateBars` input.
 */
data class NativeBarCompatibility(
    val scaledRatio: Double = 0.0,
    val hasRatio: Boolean = false,
    val matchingEightBars: Boolean = false,
    val barCount: Double = 0.0,
    val hasBarCount: Boolean = false,
    val barScore: Double = 0.0,
    val hasBarScore: Boolean = false,
)

/**
 * Mirrors `am_apple_tempo_relationship` / its static `tempo_relationship` core.
 *
 * [lead] and [follow] are BPM, or seconds per beat when [leadIsPeriod] / [followIsPeriod] is
 * true. [naturalLog] is the injectable `natural_log` function pointer; `null` reproduces the
 * C null guard (returns [NativeTempo.INCOMPATIBLE]). [expanded] selects the 0.287 threshold
 * instead of 0.16.
 *
 * Ties resolve to the first of HALF, SAME, DOUBLE because only a strictly smaller distance
 * replaces the current best. A best candidate whose distance is within the threshold yields
 * `best | STRETCHED`, except when the comparable lead/follow values are exactly equal, which
 * yields the bare tag.
 */
fun tempoRelationship(
    lead: Double,
    leadIsPeriod: Boolean,
    follow: Double,
    followIsPeriod: Boolean,
    expanded: Boolean,
    naturalLog: ((Double) -> Double)? = { ln(it) },
): Int = resolveTempoRelationship(
    lead = lead,
    leadIsPeriod = leadIsPeriod,
    follow = follow,
    followIsPeriod = followIsPeriod,
    expanded = expanded,
    nearestOnly = false,
    naturalLog = naturalLog,
)

/**
 * Mirrors `am_apple_nearest_tempo_multiplier`: the nearest multiplier tag for two valid BPMs,
 * or [NativeTempo.INCOMPATIBLE] for invalid input (the C function returns 0xFC before it
 * reaches the nearest-only early return when the operands are invalid).
 */
fun nearestTempoMultiplier(
    leadBpm: Double,
    followBpm: Double,
    naturalLog: ((Double) -> Double)? = { ln(it) },
): Int = resolveTempoRelationship(
    lead = leadBpm,
    leadIsPeriod = false,
    follow = followBpm,
    followIsPeriod = false,
    expanded = false,
    nearestOnly = true,
    naturalLog = naturalLog,
)

private fun resolveTempoRelationship(
    lead: Double,
    leadIsPeriod: Boolean,
    follow: Double,
    followIsPeriod: Boolean,
    expanded: Boolean,
    nearestOnly: Boolean,
    naturalLog: ((Double) -> Double)?,
): Int {
    if (!(lead > 0.0) || !(follow > 0.0) || !lead.isFinite() || !follow.isFinite()) {
        return NativeTempo.INCOMPATIBLE
    }
    val log = naturalLog ?: return NativeTempo.INCOMPATIBLE
    val leadBpm = if (leadIsPeriod) 60.0 / lead else lead
    val leadLog = log(leadBpm)
    var best = 0
    var bestDistance = Double.POSITIVE_INFINITY
    var matched = follow
    val multipliers = doubleArrayOf(0.5, 1.0, 2.0)
    for (tag in 0..2) {
        val ratio = multipliers[tag]
        val candidate = when {
            tag == 1 -> follow
            followIsPeriod -> follow / ratio
            else -> follow * ratio
        }
        val bpm = if (followIsPeriod) 60.0 / candidate else candidate
        val distance = abs(log(bpm) - leadLog)
        if (tag == 0 || distance < bestDistance) {
            best = tag
            bestDistance = distance
            matched = candidate
        }
    }
    if (nearestOnly) return best
    // The equality path converts only the period operand when units differ.
    val comparableLead = if (leadIsPeriod && !followIsPeriod) leadBpm else lead
    val comparableFollow = if (followIsPeriod && !leadIsPeriod) 60.0 / matched else matched
    if (comparableLead == comparableFollow) return best
    val threshold = if (expanded) NativeTempo.EXPANDED_THRESHOLD else NativeTempo.TIGHT_THRESHOLD
    return if (bestDistance <= threshold) best or NativeTempo.STRETCHED else NativeTempo.INCOMPATIBLE
}

/**
 * Mirrors `am_apple_candidate_bars`.
 *
 * HALF divides the incoming bar count by 2 (integer division), DOUBLE doubles it (rejecting
 * overflow like C's `LLONG_MAX / 2` guard), and SAME leaves it unchanged. [NativeTempo.SAME]
 * is the only non-scaling relationship; any other relationship value (including the stretched
 * and incompatible tags) yields the all-zero result.
 *
 * `barCount` is the raw adjusted incoming count and is set whenever the inputs are valid,
 * even when it is zero and even when `hasRatio` is false. `barScore` is never set here.
 */
fun candidateBars(outgoing: Long, incoming: Long, relationship: Int): NativeBarCompatibility {
    if (outgoing < 0L || incoming < 0L || relationship !in 0..2) {
        return NativeBarCompatibility()
    }
    var adjusted = incoming
    when (relationship) {
        NativeTempo.HALF -> adjusted /= 2L
        NativeTempo.DOUBLE -> {
            if (adjusted > Long.MAX_VALUE / 2L) return NativeBarCompatibility()
            adjusted *= 2L
        }
    }
    val matching = minOf(outgoing, adjusted)
    val hasRatio = outgoing > 0L && adjusted > 0L
    val scaledRatio = if (hasRatio) adjusted.toDouble() / outgoing.toDouble() else 0.0
    return NativeBarCompatibility(
        scaledRatio = scaledRatio,
        hasRatio = hasRatio,
        matchingEightBars = matching >= NativeTempo.MATCHED_BARS_MINIMUM,
        barCount = adjusted.toDouble(),
        hasBarCount = true,
        barScore = 0.0,
        hasBarScore = false,
    )
}

/**
 * Mirrors `am_apple_candidate_mean_bpm`: the unweighted mean of `60 / period` over the
 * resolved candidate spans. Returns `null` for an empty list, any span with a non-positive
 * or non-finite elapsed time or non-positive beat interval, or a non-finite sum.
 */
fun candidateMeanBpm(spans: List<NativeBeatSpan>): Double? {
    if (spans.isEmpty()) return null
    var sum = 0.0
    for (span in spans) {
        val elapsed = span.lastBeatSeconds - span.firstBeatSeconds
        if (!(elapsed > 0.0) || !elapsed.isFinite() || span.beatIntervals <= 0L) return null
        val period = elapsed / span.beatIntervals.toDouble()
        sum += 60.0 / period
    }
    if (!sum.isFinite()) return null
    return sum / spans.size.toDouble()
}

/**
 * Mirrors `am_apple_scaled_incoming_boundary`. Returns the index of the first boundary equal
 * to the derived target ordinal, or `null` when C would return 0 (invalid relationship,
 * invalid operand, or no exact match).
 *
 * HALF doubles [span] and clamps the result to [available] (both must be non-negative; a
 * doubling overflow is rejected). DOUBLE halves [span] using integer division and ignores
 * [available]. SAME and every other relationship are rejected.
 */
fun scaledIncomingBoundary(
    relationship: Int,
    endOrdinal: Long,
    span: Long,
    available: Long,
    boundaries: List<Long>,
): Int? {
    if (endOrdinal < 0L || span < 0L) return null
    val scaled: Long = when (relationship) {
        NativeTempo.HALF -> {
            if (available < 0L || span > Long.MAX_VALUE / 2L) return null
            var value = span * 2L
            if (available < value) value = available
            value
        }
        NativeTempo.DOUBLE -> span / 2L
        else -> return null
    }
    val target = endOrdinal - scaled
    for (index in boundaries.indices) {
        if (boundaries[index] == target) return index
    }
    return null
}

/**
 * Mirrors `am_apple_outgoing_end_downbeats`.
 *
 * [firstPhraseBar] is the phrase downbeat's bar ordinal; `null` reproduces a null
 * `first_phrase_bar` pointer (success with no output). The bar must exist in [downbeats];
 * otherwise the result is empty. Surviving ends are later downbeats on the same four-bar
 * phase whose time is at or after [earliest], in input order. Returns `null` if more than
 * [capacity] ends would be written (the C capacity failure).
 */
fun outgoingEndDownbeats(
    firstPhraseBar: Long?,
    downbeats: List<NativeDownbeat>,
    earliest: Double,
    capacity: Int = Int.MAX_VALUE,
): List<NativeDownbeat>? {
    if (firstPhraseBar == null) return emptyList()
    var match = 0
    while (match < downbeats.size && downbeats[match].barIndex != firstPhraseBar) match++
    if (match == downbeats.size) return emptyList()
    val selected = ArrayList<NativeDownbeat>()
    for (downbeat in downbeats) {
        if (downbeat.barIndex <= firstPhraseBar ||
            (downbeat.barIndex and 3L) != (firstPhraseBar and 3L) ||
            downbeat.beat.seconds < earliest
        ) {
            continue
        }
        if (selected.size == capacity) return null
        selected.add(downbeat)
    }
    return selected
}

/**
 * Mirrors `am_apple_incoming_end_downbeats`.
 *
 * [sections] are section-boundary downbeats in input order. Sections later than [latest] are
 * skipped. Only the first section that survives that time filter is discarded when its bar
 * index is below [minimumBars]; every later section is kept regardless of [minimumBars].
 * Returns `null` on capacity overflow.
 */
fun incomingEndDownbeats(
    sections: List<NativeDownbeat>,
    latest: Double,
    minimumBars: Long,
    capacity: Int = Int.MAX_VALUE,
): List<NativeDownbeat>? {
    val selected = ArrayList<NativeDownbeat>()
    var first = true
    for (section in sections) {
        if (latest < section.beat.seconds) continue
        val discard = first && section.barIndex < minimumBars
        first = false
        if (discard) continue
        if (selected.size == capacity) return null
        selected.add(section)
    }
    return selected
}

/**
 * Mirrors `am_apple_candidate_nominal_range`.
 *
 * The start is the first downbeat (in input order) whose bar index is at least
 * `end.barIndex - lookbackBars`; when none matches, the start stays [end]. Returns `null`
 * for a negative end bar index or negative lookback, as C returns 0.
 */
fun candidateNominalRange(
    end: NativeDownbeat,
    lookbackBars: Long,
    downbeats: List<NativeDownbeat>,
): NativeCandidateRange? {
    if (end.barIndex < 0L || lookbackBars < 0L) return null
    val threshold = end.barIndex - lookbackBars
    var start = end
    for (downbeat in downbeats) {
        if (downbeat.barIndex >= threshold) {
            start = downbeat
            break
        }
    }
    return NativeCandidateRange(start = start, end = end)
}

/**
 * Mirrors `am_apple_candidate_intervals_stable`: every consecutive beat period for ordinals
 * in `[firstOrdinal, lastOrdinal]` (inclusive, in input order) must be within 0.031 s of
 * `(region.end - region.start) / (lastOrdinal - firstOrdinal)`. Fewer than two beats in the
 * range is stable. Returns false for an invalid ordinal range or non-positive region.
 */
fun candidateIntervalsStable(
    region: NativeTimeRange,
    firstOrdinal: Long,
    lastOrdinal: Long,
    beats: List<NativeBeatPoint>,
): Boolean {
    if (firstOrdinal < 0L || lastOrdinal <= firstOrdinal || !(region.end > region.start)) {
        return false
    }
    val mean = (region.end - region.start) / (lastOrdinal - firstOrdinal).toDouble()
    var previous: NativeBeatPoint? = null
    for (beat in beats) {
        if (beat.ordinal < firstOrdinal || beat.ordinal > lastOrdinal) continue
        if (previous != null &&
            abs((beat.seconds - previous.seconds) - mean) > NativeTempo.INTERVAL_TOLERANCE_SECONDS
        ) {
            return false
        }
        previous = beat
    }
    return true
}

/**
 * Mirrors `am_apple_candidate_stable_suffix`.
 *
 * The first stable range containing the nominal end decides the result: the start is pulled
 * forward to the range's first downbeat when that downbeat lies between the nominal start
 * and end, then the interval gate runs over the resulting window. If that gate fails, the
 * function returns `null` immediately (C does not try later ranges); if no range contains the
 * end, it also returns `null`.
 */
fun candidateStableSuffix(
    nominal: NativeCandidateRange,
    ranges: List<NativeStableBeatRange>,
    beats: List<NativeBeatPoint>,
): NativeCandidateRange? {
    val end = nominal.end
    for (range in ranges) {
        if (end.barIndex < range.first.barIndex || end.barIndex > range.lastBarIndex) continue
        var start = nominal.start
        if (range.first.barIndex >= start.barIndex && range.first.barIndex <= end.barIndex) {
            start = range.first
        }
        val time = NativeTimeRange(start.beat.seconds, end.beat.seconds)
        if (!candidateIntervalsStable(time, start.beat.ordinal, end.beat.ordinal, beats)) {
            return null
        }
        return NativeCandidateRange(start = start, end = end)
    }
    return null
}

/**
 * Mirrors `am_apple_build_candidate_ranges`.
 *
 * Each end first gets its nominal window; a stable-suffix failure skips that end, while a
 * nominal-range failure aborts the whole call and returns `null` (C returns 0 and discards
 * the output). A negative lookback or more than [capacity] accepted ranges also returns
 * `null`; runs with no accepted ranges return an empty list.
 */
fun buildCandidateRanges(
    ends: List<NativeDownbeat>,
    lookbackBars: Long,
    downbeats: List<NativeDownbeat>,
    stableRanges: List<NativeStableBeatRange>,
    beats: List<NativeBeatPoint>,
    capacity: Int = Int.MAX_VALUE,
): List<NativeCandidateRange>? {
    if (lookbackBars < 0L) return null
    val selected = ArrayList<NativeCandidateRange>(ends.size)
    for (end in ends) {
        val nominal = candidateNominalRange(end, lookbackBars, downbeats) ?: return null
        val candidate = candidateStableSuffix(nominal, stableRanges, beats) ?: continue
        if (selected.size == capacity) return null
        selected.add(candidate)
    }
    return selected
}

/**
 * Mirrors `am_apple_candidate_score`: `baseWeight * product(factors)`, plus
 * `overlap * 0.001` only when the product is strictly positive. Factors are multiplied in
 * array order, as in C.
 */
fun candidateScore(overlap: Double, baseWeight: Double, factors: DoubleArray): Double {
    var score = baseWeight
    for (factor in factors) score *= factor
    return if (score > 0.0) overlap * 0.001 + score else score
}

/**
 * Mirrors `am_apple_style8_score`.
 *
 * Bar factor precedence: `hasBarScore` (Java-supplied normalised score), then
 * `hasBarCount` (`barCount / 8.0`), then `hasRatio` (`scaledRatio`), otherwise 0.0.
 * Factors multiply in C order: tempo, vocals, bar, loudness. Base weight 10.0.
 */
fun style8Score(
    overlap: Double,
    speedTag: Int,
    significantVocals: Boolean,
    bars: NativeBarCompatibility,
    trailingLoudnessRatio: Double,
    hasLoudnessRatio: Boolean,
): Double {
    val barFactor = when {
        bars.hasBarScore -> bars.barScore
        bars.hasBarCount -> bars.barCount / NativeTempo.STYLE8_BARS
        bars.hasRatio -> bars.scaledRatio
        else -> 0.0
    }
    val factors = doubleArrayOf(
        if ((speedTag and 0xff) <= 251) 1.0 else 0.0,
        if (significantVocals) 0.75 else 1.0,
        barFactor,
        if (hasLoudnessRatio) trailingLoudnessRatio else 1.0,
    )
    return candidateScore(overlap, NativeTempo.STYLE8_BASE_WEIGHT, factors)
}

/**
 * Mirrors `am_apple_style9_score` (base 15.0).
 *
 * Factors in C order: tempo tag <= 251, eligibility, `matchedBars > 7`, not crossing,
 * vocals, loudness. The crossing factor is 0.0 when crossing is true.
 */
fun style9Score(
    overlap: Double,
    speedTag: Int,
    eligibility: Boolean,
    matchedBars: Long,
    crossing: Boolean,
    significantVocals: Boolean,
    loudnessRatio: Double,
    hasLoudnessRatio: Boolean,
): Double {
    val factors = doubleArrayOf(
        if ((speedTag and 0xff) <= 251) 1.0 else 0.0,
        if (eligibility) 1.0 else 0.0,
        if (matchedBars > 7L) 1.0 else 0.0,
        if (crossing) 0.0 else 1.0,
        if (significantVocals) 0.75 else 1.0,
        if (hasLoudnessRatio) loudnessRatio else 1.0,
    )
    return candidateScore(overlap, NativeTempo.STYLE9_BASE_WEIGHT, factors)
}

/**
 * Mirrors `am_apple_style12_score` (base 10.0).
 *
 * The dual-tempo predicate is `(before & 0xff) > 251 && (after & 0xff) < 252`: the raw
 * (before) tag is incompatible while the post-transform (after) tag is compatible. Factors in
 * C order: dual tempo, `matchedBars > 7`, vocals, loudness.
 */
fun style12Score(
    overlap: Double,
    beforeSpeedTag: Int,
    afterSpeedTag: Int,
    matchedBars: Long,
    significantVocals: Boolean,
    loudnessRatio: Double,
    hasLoudnessRatio: Boolean,
): Double {
    val factors = doubleArrayOf(
        if ((beforeSpeedTag and 0xff) > 251 && (afterSpeedTag and 0xff) < 252) 1.0 else 0.0,
        if (matchedBars > 7L) 1.0 else 0.0,
        if (significantVocals) 0.75 else 1.0,
        if (hasLoudnessRatio) loudnessRatio else 1.0,
    )
    return candidateScore(overlap, NativeTempo.STYLE12_BASE_WEIGHT, factors)
}
