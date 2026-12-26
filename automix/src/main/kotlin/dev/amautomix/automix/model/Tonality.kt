package dev.amautomix.automix.model

/**
 * Tonality model — reconstructed from iOS 27.2.1 (see dig-tonality.md).
 *
 *  - Tonality = (tonic, mode); tonic has 12 cases (flats only), mode is
 *    major(0) / minor(1) / neutral(2).
 *  - TonalityMap is a per-song segment map { start?, main, end? }, NOT a
 *    compatibility matrix (it is shaped like MelodicnessMap / LoudnessMap).
 *  - Relationship is decided through two 12-entry circle-of-fifths tables
 *    (major / minor) that were exported byte-for-byte from __AUTH_CONST.
 *  - identical(0) < similar(1) < compatible(2) < incompatible(3)
 *      similar     = relative major/minor (same circle position)
 *      compatible  = same mode and adjacent circle position (+-1 mod 12)
 *      same-tonic parallel major/minor is INCOMPATIBLE; neutral never is.
 */
enum class TonalityMode(val raw: Int) {
    MAJOR(0), MINOR(1), NEUTRAL(2)
}

enum class TonalityTonic(val raw: Int) {
    A_FLAT(0), A(1), B_FLAT(2), B(3), C(4), D_FLAT(5),
    D(6), E_FLAT(7), E(8), F(9), G_FLAT(10), G(11)
}

data class Tonality(val tonic: TonalityTonic, val mode: TonalityMode)

enum class TonalityCompatibility(val level: Int) {
    IDENTICAL(0), SIMILAR(1), COMPATIBLE(2), INCOMPATIBLE(3)
}

object TonalityRules {
    /** Circle-of-fifths position per tonic, minor table (A E B F# C# G# D# A# F C G D). */
    val MINOR_CIRCLE: IntArray = intArrayOf(1, 8, 3, 10, 5, 0, 7, 2, 9, 4, 11, 6)

    /** Circle-of-fifths position per tonic, major table (C G D A E B F# C# G# D# A# F). */
    val MAJOR_CIRCLE: IntArray = intArrayOf(4, 11, 6, 1, 8, 3, 10, 5, 0, 7, 2, 9)

    fun circlePosition(t: Tonality): Int? = when (t.mode) {
        TonalityMode.MAJOR -> MAJOR_CIRCLE[t.tonic.raw]
        TonalityMode.MINOR -> MINOR_CIRCLE[t.tonic.raw]
        TonalityMode.NEUTRAL -> null
    }

    fun relationship(a: Tonality, b: Tonality): TonalityCompatibility {
        if (a == b) return TonalityCompatibility.IDENTICAL
        if (a.mode == TonalityMode.NEUTRAL || b.mode == TonalityMode.NEUTRAL) {
            return TonalityCompatibility.INCOMPATIBLE
        }
        val pa = circlePosition(a) ?: return TonalityCompatibility.INCOMPATIBLE
        val pb = circlePosition(b) ?: return TonalityCompatibility.INCOMPATIBLE
        if (a.mode != b.mode) {
            return if (pa == pb) TonalityCompatibility.SIMILAR else TonalityCompatibility.INCOMPATIBLE
        }
        val delta = Math.floorMod(pa - pb, 12)
        return if (delta == 1 || delta == 11) TonalityCompatibility.COMPATIBLE
        else TonalityCompatibility.INCOMPATIBLE
    }

    /** Gate used by the scorer: compatible when relationship is not incompatible. */
    fun isCompatible(a: Tonality, b: Tonality, melodicnessInsignificant: Boolean = false): Boolean =
        melodicnessInsignificant || relationship(a, b) != TonalityCompatibility.INCOMPATIBLE
}

/**
 * tonalityTag encoding (dig-tonality.md §4, high confidence).
 *   packed field = tonic | (mode << 8);  0x0300 marks "absent".
 *   tag > 0 -> compatible, 0 -> missing, < 0 -> incompatible.
 */
object TonalityTag {
    const val ABSENT_FIELD: Int = 0x0300

    fun fieldOf(t: Tonality): Int = t.tonic.raw or (t.mode.raw shl 8)

    fun tonalityOf(field: Int): Tonality? {
        if (field == ABSENT_FIELD) return null
        val tonic = TonalityTonic.values().firstOrNull { it.raw == (field and 0xff) } ?: return null
        val mode = TonalityMode.values().firstOrNull { it.raw == ((field shr 8) and 0xff) } ?: return null
        return Tonality(tonic, mode)
    }

    fun gateValue(relationship: TonalityCompatibility, melodicnessInsignificant: Boolean): Int = when {
        relationship == TonalityCompatibility.INCOMPATIBLE && !melodicnessInsignificant -> -1
        else -> 1
    }
}
