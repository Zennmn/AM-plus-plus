package dev.amautomix.automix.scheduler

/**
 * 0.2 s stepped transition-time grid, copied from And-Mix TahoeStepSchedule
 * (macOS 25G83 native boundary loop 0x27ecf437c).
 *
 * Rule: emit a grid point only while two whole steps still fit before the
 * current preferred anchor, then close that anchor when at least one step
 * remains. The final anchor is always preserved.
 *
 * Therefore anchors [0.0, 0.5] with step 0.2 expand to
 *   0.0, 0.2, 0.5
 * and [0.0, 1.0] expands to 0.0, 0.2, 0.4, 0.6, 0.8, 1.0.
 */
object StepSchedule {
    const val DEFAULT_STEP_SECONDS: Double = 0.2

    /**
     * Guard against binary floating-point drift while accumulating 0.2 s
     * steps. The reference host model compares exactly; the native loop works
     * on whole step counts, so the intended grid keeps 0.8 for a 1.0 anchor.
     */
    private const val EPSILON: Double = 1e-9

    fun boundaries(
        anchors: List<Double>,
        step: Double = DEFAULT_STEP_SECONDS,
        tolerance: Double = EPSILON,
    ): List<Double> {
        if (anchors.isEmpty() || !(step > 0.0) || !step.isFinite()) return emptyList()
        for (index in anchors.indices) {
            val value = anchors[index]
            if (!value.isFinite()) return emptyList()
            if (index > 0 && value <= anchors[index - 1]) return emptyList()
        }
        val first = anchors[0]
        val end = anchors[anchors.size - 1]
        if (end - first < step) return emptyList()

        val result = ArrayList<Double>()
        var previous = first
        result.add(previous)
        val twoSteps = step + step
        for (index in anchors.indices) {
            val anchor = anchors[index]
            var remaining = anchor - previous
            while (twoSteps <= remaining + tolerance) {
                previous += step
                result.add(previous)
                remaining = anchor - previous
            }
            if (index + 1 == anchors.size) {
                if (previous != anchor) {
                    previous = anchor
                    result.add(previous)
                }
            } else if (remaining >= step - tolerance) {
                previous = anchor
                result.add(previous)
            }
        }
        return result.toList()
    }
}
