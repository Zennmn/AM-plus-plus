package dev.amautomix.automix.model

/**
 * Target TahoeFlexEvent phrase-grid section snapping over TransitionInfo's flex views.
 *
 * The target works on the raw flexml-analysis videoEvents stream: every non-short event
 * (scale 1 bar, scale 2 segment, scale 3 section) is a downbeat, and raw scale-3 events are the
 * candidate section boundaries. `TahoeFlexEvent.downbeats` then snaps those candidates onto the
 * four-bar phrase grid anchored at the first phrase downbeat and returns a new downbeat list
 * whose `sectionBoundary` flags sit on the snapped bars. The raw event list itself stays
 * untouched, because Smart's `incomingRhythmicStart` scans its raw scale-3 marker.
 *
 * In this projection a [Downbeat.barIndex] is the target `nonShortOrdinal`: the index among
 * non-short flex events. The full event ordinal is derived by FlexEvents and does not take part
 * in the snapping arithmetic.
 */

/** Target TahoeFlexEvent.SNAP_TIE_EPSILON (26B131 0x2b5f304d0 = -1e-9). */
private const val SNAP_TIE_EPSILON = 1e-9

/**
 * Target TahoeFlexEvent.snapSectionsToPhraseGrid.
 *
 * [downbeats] are the non-short flex events in target stream order, with
 * [Downbeat.barIndex] == nonShortOrdinal and [Downbeat.sectionBoundary] set for raw scale-3
 * markers. Returns copies whose [Downbeat.sectionBoundary] is true only on the snapped,
 * strictly increasing phrase-grid bars (the raw scale-3 marker bars are not preserved as
 * boundaries). With no raw section boundary, no phrase anchor, or an empty phrase grid the
 * input is returned unchanged, exactly like the target.
 */
fun snapSectionsToPhraseGrid(downbeats: List<Downbeat>): List<Downbeat> {
    if (downbeats.isEmpty()) return downbeats
    val anchor = firstPhraseBar(downbeats) ?: return downbeats
    val anchorBar = anchor.barIndex
    val phraseGrid = downbeats.filter { bar ->
        val offset = bar.barIndex - anchorBar
        offset >= 0 && (offset and 3) == 0
    }
    if (phraseGrid.isEmpty()) return downbeats
    val snappedBars = HashSet<Int>()
    var lastSnappedBar = Int.MIN_VALUE
    for (bar in downbeats) {
        if (!bar.sectionBoundary) continue
        val time = bar.time
        var previous: Downbeat? = null
        var next: Downbeat? = null
        for (gridBar in phraseGrid) {
            if (gridBar.time <= time) previous = gridBar
            if (next == null && gridBar.time >= time) next = gridBar
        }
        // Target tie rule: the earlier grid bar wins only when it is strictly closer by more
        // than 1e-9 s; an exact or within-epsilon midpoint goes to the later grid bar.
        val chosen = when {
            previous != null && next != null ->
                if (time - previous.time < (next.time - time) - SNAP_TIE_EPSILON) previous else next
            previous != null -> previous
            else -> next
        }
        // Strictly increasing dedupe: duplicates and backward snaps are dropped.
        if (chosen != null && chosen.barIndex > lastSnappedBar) {
            lastSnappedBar = chosen.barIndex
            snappedBars.add(lastSnappedBar)
        }
    }
    return downbeats.map { bar -> bar.copy(sectionBoundary = snappedBars.contains(bar.barIndex)) }
}

/**
 * Target TahoeFlexEvent.firstPhraseDownbeat over bar markers.
 *
 * Scans section-boundary bars in order. The first boundary is the initial candidate; when two
 * consecutive boundaries differ by a multiple of four bars the earlier one wins and the scan
 * stops. The result is the first downbeat whose [Downbeat.barIndex] has the same remainder
 * modulo four as that boundary's (or null when there is no section boundary). Callers with
 * real flex markers run this over the snapped downbeats returned by [snapSectionsToPhraseGrid].
 */
fun firstPhraseBar(downbeats: List<Downbeat>): Downbeat? {
    var firstBoundary: Downbeat? = null
    var previousBoundary: Downbeat? = null
    for (bar in downbeats) {
        if (!bar.sectionBoundary) continue
        if (firstBoundary == null) firstBoundary = bar
        if (previousBoundary != null && (bar.barIndex - previousBoundary.barIndex) % 4 == 0) {
            firstBoundary = previousBoundary
            break
        }
        previousBoundary = bar
    }
    val first = firstBoundary ?: return null
    val target = first.barIndex % 4
    return downbeats.firstOrNull { it.barIndex == target }
}

/**
 * Target TahoeFlexEvent.downbeats over raw flexml markers: every non-short marker in time order
 * (scale 1 bar, scale 2 segment, scale 3 section), with raw scale-3 section flags, snapped to the
 * phrase grid by [snapSectionsToPhraseGrid]. [Downbeat.barIndex] is the nonShortOrdinal.
 *
 * This is the single snapped view shared by [TransitionInfo.downbeatList], FlexEvents and the
 * bridge's TransitionInfo.downbeats. The raw [FlexMarker] list itself is never modified.
 */
fun snappedFlexDownbeats(flexEvents: List<FlexMarker>): List<Downbeat> {
    val raw = flexEvents
        .withIndex()
        .filter { it.value.scale.coerceIn(0, 3) >= 1 }
        .sortedBy { it.value.time }
        .mapIndexed { index, indexed ->
            val marker = indexed.value
            Downbeat(
                time = marker.time,
                barIndex = index,
                sectionBoundary = marker.scale.coerceIn(0, 3) == 3,
            )
        }
    return snapSectionsToPhraseGrid(raw)
}

/**
 * Target TahoeFlexEvent.songStructure sections: intervals between consecutive raw scale-3
 * markers in stream order. The final section has no tail (it ends at the final marker), and
 * scale 0/1/2 events are skipped. Fewer than two raw section markers yield an empty list,
 * matching the target's intervals(events, 3). The markers are used raw, not snapped: Smart and
 * its rhythmic-start scan read this same songStructure view.
 */
fun flexSectionIntervals(flexEvents: List<FlexMarker>): List<Section> {
    val sections = ArrayList<Section>()
    var previous: FlexMarker? = null
    for (marker in flexEvents) {
        if (marker.scale.coerceIn(0, 3) < 3) continue
        if (previous != null) sections.add(Section(previous.time, marker.time, sections.size))
        previous = marker
    }
    return sections
}
