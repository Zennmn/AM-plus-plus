package dev.amautomix.automix.planner

import dev.amautomix.automix.model.FlexMarker
import dev.amautomix.automix.model.TransitionInfo

/** Complete the last bar without extrapolating beyond the asset, or promote its existing beat. */
internal fun TransitionInfo.withImpliedDownbeat(): TransitionInfo {
    val events = flexEvents
    val last = events.indexOfLast { it.scale > 0 }
    if (last <= 0) return this
    val previous = events.subList(0, last).indexOfLast { it.scale > 0 }
    val count = last - previous
    val target = last + count
    if (previous < 0 || count <= 1 || target > events.size) return this
    val step = (events[last].time - events[previous].time) / count
    if (!(step > 0)) return this
    val time = events.getOrNull(target)?.time ?: (events.last().time + step)
    if (!(time <= planningDurationSeconds)) return this
    val updated = events.toMutableList()
    if (target == events.size) updated.add(FlexMarker(time, 1))
    else updated[target] = updated[target].copy(scale = 1)
    return copy(
        flexEvents = updated,
        beatStabilityMap = beatStabilityMap.map {
            if (it.contains(events[last].time)) it.copy(endTime = maxOf(it.endTime, time)) else it
        },
    )
}
