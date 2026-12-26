package dev.amautomix.automix.model

/**
 * Per-song structure handed to the transition planner. Field names follow the
 * native TransitionInfo (automix-spec.md section 1) so that a MediaAPI /
 * offline parser can map 1:1.
 *
 * [tempoSegments] is an implementation extension: the native planner resolves
 * candidate tempo from tempo segments (And-Mix TahoeDuration.candidateTempos),
 * while the public TransitionInfo metadata only exposes averageTempo. Keeping
 * both lets callers provide either source.
 *
 * Times are song-local seconds. Nothing in this class is Android-specific.
 */
data class TransitionInfo(
    val beats: List<Beat> = emptyList(),
    val downbeats: List<Downbeat> = emptyList(),
    val phrases: List<Phrase> = emptyList(),
    val sections: List<Section> = emptyList(),
    val beatStabilityMap: List<StableRange> = emptyList(),
    val averageTempo: Double = 0.0,
    val beatsPerBar: Int = 4,
    val expectedStereoDuration: Double = 0.0,
    val expectedSpatialDuration: Double = 0.0,
    val endOffsetInMilliseconds: Double = 0.0,
    val tempoSegments: List<TempoSegment> = emptyList(),
    /**
     * Real Apple flexml-analysis videoEvents, when the caller fetched them. Preferred over the
     * beats/bars/sections reconstruction by FlexEvents and Smart's rhythmic-start scan.
     *
     * Kept raw (scale 3 stays on the original section markers): Smart's incomingRhythmicStart
     * scans these raw markers. [downbeatList] and FlexEvents expose the target phrase-grid
     * snapped view derived from them.
     */
    val flexEvents: List<FlexMarker> = emptyList()
) {
    /**
     * Song duration in seconds, preferring the stereo asset duration and
     * falling back to the spatial duration / last beat.
     */
    val planningDurationSeconds: Double
        get() {
            if (expectedStereoDuration > 0.0 && expectedStereoDuration.isFinite()) {
                return expectedStereoDuration
            }
            if (expectedSpatialDuration > 0.0 && expectedSpatialDuration.isFinite()) {
                return expectedSpatialDuration
            }
            val last = beats.maxOfOrNull { it.time }
                ?: downbeats.maxOfOrNull { it.time }
            return if (last != null && last > 0.0) last else 0.0
        }

    /**
     * Downbeats in time order. If the caller only supplied beats, downbeats are
     * derived from beat.isDownbeat so candidate generation still works.
     */
    val downbeatList: List<Downbeat>
        get() {
            // Real flexml videoEvents are the authoritative bar/segment/section stream. Their
            // non-short events define barIndex, and raw scale-3 markers are snapped to the
            // four-bar phrase grid exactly like FlexEvents (target TahoeFlexEvent.downbeats).
            // Using the shared snapped view keeps every candidate/trim/style-12 index in the
            // same bar domain as FlexEvents.downbeats.
            if (flexEvents.isNotEmpty()) {
                return snappedFlexDownbeats(flexEvents)
            }
            if (downbeats.isNotEmpty()) return downbeats.sortedBy { it.time }
            return beats.filter { it.isDownbeat }
                .sortedBy { it.time }
                .mapIndexed { index, beat -> Downbeat(beat.time, index) }
        }

    val firstPhraseStartTime: Double?
        get() = phrases.minOfOrNull { it.startTime }

    val lastSectionStartTime: Double?
        get() = sections.maxOfOrNull { it.startTime }

    /** Mean bar length derived from beatsPerBar and averageTempo. */
    val barSeconds: Double
        get() {
            val bpm = if (averageTempo > 0.0 && averageTempo.isFinite()) averageTempo else 120.0
            val perBar = if (beatsPerBar > 0) beatsPerBar else 4
            return 60.0 / bpm * perBar
        }

    fun meanBpm(startSec: Double, endSec: Double): Double =
        TempoMap.meanBpm(this, startSec, endSec)
}
