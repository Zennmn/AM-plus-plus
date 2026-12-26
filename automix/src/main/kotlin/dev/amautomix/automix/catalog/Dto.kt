package dev.amautomix.automix.catalog

import kotlinx.serialization.Serializable

/**
 * Wire DTOs for the shipped TransitionStyles.json / transition_styles_27.json.
 *
 * Audited shape (24 entries, 287 KB, sha256 4f3ec260... on both iOS 27.2.1 and
 * macOS 26B131):
 *
 *   top level: array of style objects
 *   style: { id, name, offset{relative, offsetInSeconds?}|null, duration:int|null,
 *            instructions{outgoing:[instruction], incoming:[instruction]} }
 *   instruction: { name, placement{start,end,(incoming sometimes)}, automations[] }
 *   automation: { parameterId, startTime, endTime, startValue, endValue, interpolation }
 *   time box: { "default": {relative, offsetInSeconds?} }
 *   scalar box: { "default": number } | { "parameterName": "bpm" | "beat_length" | "dynamic_beat_length" }
 *
 * placement has an extra "incoming" key in exactly 2 places (styles 13 and 14,
 * outgoing INPUT_GAIN); kotlinx.serialization ignores it because
 * [StyleCatalog] configures ignoreUnknownKeys.
 */
@Serializable
internal data class StyleDto(
    val id: Int,
    val name: String = "",
    val offset: RelativeTimeDto? = null,
    val duration: Int? = null,
    val instructions: InstructionsDto = InstructionsDto()
) {
    fun toDomain(): StyleDef = StyleDef(
        id = id,
        name = name,
        durationBars = duration,
        offset = offset?.toDomain(),
        outgoing = instructions.outgoing.map { it.toDomain() },
        incoming = instructions.incoming.map { it.toDomain() }
    )
}

@Serializable
internal data class InstructionsDto(
    val outgoing: List<InstructionDto> = emptyList(),
    val incoming: List<InstructionDto> = emptyList()
)

@Serializable
internal data class InstructionDto(
    val name: String = "",
    val placement: PlacementDto = PlacementDto(),
    val automations: List<AutomationDto> = emptyList()
) {
    fun toDomain(): Instruction = Instruction(
        name = name,
        placement = Placement(
            start = (placement.start ?: RelativeTimeDto()).toDomain(),
            end = (placement.end ?: RelativeTimeDto(relative = 1.0)).toDomain()
        ),
        automations = automations.map { it.toDomain() }
    )
}

@Serializable
internal data class PlacementDto(
    val start: RelativeTimeDto? = null,
    val end: RelativeTimeDto? = null
)

@Serializable
internal data class RelativeTimeDto(
    val relative: Double = 0.0,
    val offsetInSeconds: Double = 0.0
) {
    fun toDomain(): RelativeTime = RelativeTime(relative, offsetInSeconds)
}

@Serializable
internal data class TimeBoxDto(
    val default: RelativeTimeDto? = null
) {
    fun toDomain(fallbackRelative: Double): RelativeTime =
        (default ?: RelativeTimeDto(relative = fallbackRelative, offsetInSeconds = 0.0)).toDomain()
}

@Serializable
internal data class ScalarBoxDto(
    val default: Double? = null,
    val parameterName: String? = null
) {
    fun toDomain(): ScalarSpec =
        if (!parameterName.isNullOrEmpty()) {
            ScalarSpec(defaultValue = 0.0, parameterName = parameterName)
        } else {
            ScalarSpec(defaultValue = default ?: 0.0, parameterName = null)
        }
}

@Serializable
internal data class AutomationDto(
    val parameterId: String = "",
    val startTime: TimeBoxDto = TimeBoxDto(),
    val endTime: TimeBoxDto = TimeBoxDto(),
    val startValue: ScalarBoxDto = ScalarBoxDto(),
    val endValue: ScalarBoxDto = ScalarBoxDto(),
    val interpolation: String? = null
) {
    fun toDomain(): Automation = Automation(
        parameterId = parameterId,
        startTime = startTime.toDomain(0.0),
        endTime = endTime.toDomain(1.0),
        startValue = startValue.toDomain(),
        endValue = endValue.toDomain(),
        curve = Curve.parse(interpolation)
    )
}
