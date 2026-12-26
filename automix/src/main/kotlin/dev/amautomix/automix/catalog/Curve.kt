package dev.amautomix.automix.catalog

/**
 * The seven interpolation curves shipped in TransitionStyles.json.
 *
 * Math copied from And-Mix TahoeStyleCatalog27.Curve (macOS 26B131 / 27.2.1),
 * which matches the iOS JSON interpolation names:
 *
 *   linear        -> t
 *   ease-in-0.5   -> 1 - sqrt(1 - t)
 *   ease-in-2     -> t * t
 *   ease-in-4     -> t^4
 *   ease-out-0.5  -> sqrt(t)
 *   ease-out-2    -> 1 - (1 - t)^2
 *   ease-out-4    -> 1 - (1 - t)^4
 */
enum class Curve {
    LINEAR,
    EASE_IN_05,
    EASE_IN_2,
    EASE_IN_4,
    EASE_OUT_05,
    EASE_OUT_2,
    EASE_OUT_4;

    /** Evaluates the curve at normalized progress u, clamped to [0, 1]. */
    fun apply(u: Double): Double {
        val t = u.coerceIn(0.0, 1.0)
        return when (this) {
            LINEAR -> t
            EASE_IN_05 -> 1.0 - Math.sqrt(1.0 - t)
            EASE_IN_2 -> t * t
            EASE_IN_4 -> {
                val t2 = t * t
                t2 * t2
            }
            EASE_OUT_05 -> Math.sqrt(t)
            EASE_OUT_2 -> {
                val inv = 1.0 - t
                1.0 - inv * inv
            }
            EASE_OUT_4 -> {
                val inv = 1.0 - t
                val inv2 = inv * inv
                1.0 - inv2 * inv2
            }
        }
    }

    companion object {
        /** Unknown / missing names fall back to linear, matching And-Mix. */
        fun parse(raw: String?): Curve = when (raw) {
            null, "", "linear" -> LINEAR
            "ease-in-0.5" -> EASE_IN_05
            "ease-in-2" -> EASE_IN_2
            "ease-in-4" -> EASE_IN_4
            "ease-out-0.5" -> EASE_OUT_05
            "ease-out-2" -> EASE_OUT_2
            "ease-out-4" -> EASE_OUT_4
            else -> LINEAR
        }
    }
}
