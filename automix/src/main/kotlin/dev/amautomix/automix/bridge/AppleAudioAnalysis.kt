package dev.amautomix.automix.bridge

/**
 * Apple Music's audio analysis of a catalog song: tempo, beat and bar times, key, loudness,
 * vocal activity, flexml events, and loudness curve.
 */
data class AppleAudioAnalysis(
    val bpm: Double,
    val bpmBeginning: Double? = null,
    val bpmEnding: Double? = null,
    val percentDeviation: Double? = null,
    val beatsMs: LongArray = LongArray(0),
    val barsMs: LongArray = LongArray(0),
    /** Tonic and mode of the main section, for example "C minor". */
    val key: String? = null,
    val loudness: Double? = null,
    val energy: Double? = null,
    val danceability: Double? = null,
    val acousticness: Double? = null,
    val melodicness: Double? = null,
    val valence: Double? = null,
    /** Tonic and mode of the opening / closing section; Apple reports three key snapshots. */
    val keyBeginning: String? = null,
    val keyEnding: String? = null,
    val loudnessBeginning: Double? = null,
    val loudnessEnding: Double? = null,
    /** Vocal-activity regions; Apple publishes these alongside the beat grid. */
    val vocalActivity: List<AppleVocalRegion> = emptyList(),
    /**
     * Real flexml-analysis videoEvents (scale 0 beat, 1 bar, 2 segment, 3 section), when the
     * optional flexml endpoint answered. Empty means callers must use the beats/bars fallback.
     */
    val flexEvents: List<AppleFlexEvent> = emptyList(),
    /** Host AudioAnalysis.loudnessCurve (Float[] values), available with extend=loudnessCurve. */
    val loudnessCurve: List<Double> = emptyList(),
    /** An observed empty array is meaningful for Style 9. */
    val vocalMapKnown: Boolean = vocalActivity.isNotEmpty(),
)

/** One decoded flexml-analysis videoEvents marker. */
data class AppleFlexEvent(
    val time: Double,
    val scale: Int,
    val amplitude: Double = 0.0,
)

/** One vocal-activity region from Apple's analysis (times in ms, strength bucket as published). */
data class AppleVocalRegion(
    val startMs: Long,
    val endMs: Long,
    val strength: String?,
) {
    /** 0..4 for very-low..very-high; null for a bucket this build does not know. */
    val strengthRank: Int?
        get() = when (strength?.lowercase()) {
            "very-low", "verylow" -> 0
            "low" -> 1
            "medium" -> 2
            "high" -> 3
            "very-high", "veryhigh" -> 4
            else -> null
        }
}
