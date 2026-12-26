package dev.amautomix.automix.planner

/**
 * Deterministic score-weighted selection copied from And-Mix
 * TahoePlanner27.djb2Hash / pairSelectorSeed / selectWeighted.
 *
 * Seed: DJB2(round(outExpectedMs) concatenated with round(inExpectedMs)),
 * starting at 5381, h = h * 33 + byte.
 *
 * Draw: candidates sorted by score descending; total = sum(round(score*1000));
 * draw = unsigned(seed) mod total; subtract each candidate's millipoints and
 * pick the first negative remainder.
 */
object Selector {
    private const val DJB2_INITIAL = 5381L

    fun djb2(input: String): Long {
        var hash = DJB2_INITIAL
        for (byte in input.toByteArray(Charsets.UTF_8)) {
            hash = (hash shl 5) + hash + (byte.toLong() and 0xFFL)
        }
        return hash
    }

    fun pairSelectorSeed(outgoingExpectedSeconds: Double, incomingExpectedSeconds: Double): Long {
        val outgoingMs = Math.rint(outgoingExpectedSeconds * 1000.0).toLong()
        val incomingMs = Math.rint(incomingExpectedSeconds * 1000.0).toLong()
        return djb2(outgoingMs.toString() + incomingMs.toString())
    }

    fun <T : WeightedCandidate> select(seed: Long, candidates: List<T>): T? {
        val ordered = candidates
            .filter { it.score.isFinite() && it.score > 0.0 }
            .sortedWith(compareByDescending<T> { it.score }.thenBy { it.styleId })
        if (ordered.isEmpty()) return null
        // 26B131 TahoePlanner27.selectWeighted: truncate each score*1000 with a Java
        // (long) cast; do not round. The endpoint term makes most scores fractional.
        var total = 0L
        for (candidate in ordered) {
            total += (candidate.score * 1000.0).toLong()
        }
        if (total <= 0L) return ordered.first()
        var draw = java.lang.Long.remainderUnsigned(seed, total)
        for (candidate in ordered) {
            draw -= (candidate.score * 1000.0).toLong()
            if (draw < 0L) return candidate
        }
        return ordered.last()
    }
}
