package dev.amautomix.automix.catalog

/**
 * Placement time: either an absolute endpoint (relative == 1) or a fraction of
 * a region, plus a seconds offset.
 *
 * Native formula (And-Mix TahoeStyleCatalog27.RelativeTime):
 *   relative == 1 -> end + offsetSeconds
 *   otherwise     -> start + (end - start) * relative + offsetSeconds
 */
data class RelativeTime(
    val relative: Double = 0.0,
    val offsetSeconds: Double = 0.0
) {
    fun resolve(start: Double, end: Double): Double =
        if (relative == 1.0) {
            end + offsetSeconds
        } else {
            start + (end - start) * relative + offsetSeconds
        }
}

/** Instruction placement, resolved against one lane's candidate region. */
data class Placement(
    val start: RelativeTime = RelativeTime(0.0, 0.0),
    val end: RelativeTime = RelativeTime(1.0, 0.0)
) {
    fun resolveStart(regionStartSec: Double, regionEndSec: Double): Double =
        start.resolve(regionStartSec, regionEndSec)

    fun resolveEnd(regionStartSec: Double, regionEndSec: Double): Double =
        end.resolve(regionStartSec, regionEndSec)
}

/**
 * Scalar automation value. Either a literal default or a tempo-derived
 * parameter (bpm / beat_length / dynamic_beat_length).
 *
 * BPM validity window is 20..300 (exclusive), otherwise 120, matching
 * TahoeStyleCatalog27.ScalarSpec.resolve.
 */
data class ScalarSpec(
    val defaultValue: Double = 0.0,
    val parameterName: String? = null
) {
    fun resolve(bpm: Double, dynamicBeatLengthSec: Double): Double {
        if (parameterName.isNullOrEmpty()) return defaultValue
        val safeBpm = if (bpm.isFinite() && bpm > 20.0 && bpm < 300.0) bpm else 120.0
        return when (parameterName) {
            "bpm" -> safeBpm
            "beat_length" -> 60.0 / safeBpm
            "dynamic_beat_length" ->
                if (dynamicBeatLengthSec.isFinite() && dynamicBeatLengthSec > 0.05) {
                    dynamicBeatLengthSec
                } else {
                    60.0 / safeBpm
                }
            else -> defaultValue
        }
    }
}

/** One parameter ramp inside an instruction. */
data class Automation(
    val parameterId: String,
    val startTime: RelativeTime = RelativeTime(0.0, 0.0),
    val endTime: RelativeTime = RelativeTime(1.0, 0.0),
    val startValue: ScalarSpec = ScalarSpec(0.0, null),
    val endValue: ScalarSpec = ScalarSpec(0.0, null),
    val curve: Curve = Curve.LINEAR
)

/** One named DSP instruction (RECEIVE_MIXER, TIME_STRETCHING, AUX_REVERB...). */
data class Instruction(
    val name: String,
    val placement: Placement = Placement(),
    val automations: List<Automation> = emptyList()
)

/**
 * One of the 24 transition styles. [durationBars] is the JSON duration field
 * (null for non beat-matched styles); the planner falls back to RecipeBars when
 * it is missing.
 */
data class StyleDef(
    val id: Int,
    val name: String,
    val durationBars: Int? = null,
    val offset: RelativeTime? = null,
    val outgoing: List<Instruction> = emptyList(),
    val incoming: List<Instruction> = emptyList()
) {
    fun lane(outgoingLane: Boolean): List<Instruction> =
        if (outgoingLane) outgoing else incoming

    fun usesInstruction(outgoingLane: Boolean, instructionName: String): Boolean =
        lane(outgoingLane).any { it.name == instructionName }

    fun usesAnyDspEffect(): Boolean =
        outgoing.any { it.name == "AUX_DELAY" || it.name == "REMIX_FX" } ||
            incoming.any { it.name == "AUX_DELAY" || it.name == "REMIX_FX" }
}
