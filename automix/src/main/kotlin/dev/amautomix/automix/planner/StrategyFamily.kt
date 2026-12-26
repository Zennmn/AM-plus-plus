package dev.amautomix.automix.planner

/**
 * The four beat-matched strategy families exposed by the macOS 26B131 / iOS
 * 27.2.1 planner (And-Mix TahoePlanner27.StrategyFamily).
 *
 * Genre and style sets are copied verbatim from TahoePlanner27.java.
 */
enum class StrategyFamily(
    val key: String,
    val styleIds: List<Int>,
    val usesLastSection: Boolean
) {
    BEAT_MATCHED_DANCE(
        key = "beatMatchedDance",
        styleIds = listOf(17, 19),
        usesLastSection = false
    ),
    BEAT_MATCHED_FILTERED_CROSSFADE(
        key = "beatMatchedFilteredCrossFade",
        styleIds = listOf(8, 9, 12),
        usesLastSection = false
    ),
    BEAT_MATCHED_HIPHOP(
        key = "beatMatchedHipHop",
        styleIds = listOf(15, 18),
        usesLastSection = true
    ),
    BEAT_MATCHED_POP(
        key = "beatMatchedPop",
        styleIds = listOf(16, 20),
        usesLastSection = true
    );

    companion object {
        val DANCE_ALLOWED: Set<Int> = setOf(17)
        val HIPHOP_ALLOWED: Set<Int> = setOf(15, 18)
        val POP_ALLOWED: Set<Int> = setOf(14)

        /** 52 genres accepted by BeatMatchedFilteredCrossFade. */
        val FILTERED_ALLOWED: Set<Int> = setOf(
            4, 6, 7, 100007, 8, 14, 15, 17, 18, 19, 24, 27, 29, 41, 42, 44, 45, 50, 52, 53,
            1032, 1054, 1096, 1097, 1100, 1116, 1117, 1119, 100000, 1174, 1176, 1177, 1178,
            1185, 1229, 1286, 100018, 100019, 100020, 100033, 100035, 100036, 100039, 100040,
            100041, 100042, 100049, 100050, 100051, 100053, 100054, 100055
        )

        /** 89 genres rejected by BeatMatchedFilteredCrossFade. */
        val FILTERED_DENIED: Set<Int> = setOf(
            3, 5, 11, 1160, 1169, 22, 23, 28, 30, 1003, 1005, 1016, 1290, 1067, 1079, 1081,
            1082, 1083, 1084, 1088, 1090, 1092, 1106, 1107, 1108, 1109, 1110, 1112, 1113,
            1114, 1120, 1125, 1126, 1127, 1128, 1129, 1130, 1131, 1140, 1158, 1163, 1165,
            1166, 1168, 1172, 1180, 1181, 1189, 1191, 1192, 1196, 1197, 1198, 1199, 1200,
            1201, 1202, 1203, 1204, 1205, 1206, 1232, 1243, 1257, 1262, 1271, 1275, 1282,
            1283, 1288, 1291, 1293, 1295, 1296, 1297, 1298, 1299, 1300, 100021, 100022,
            100023, 100029, 100032, 100082, 100083, 100084, 100103, 50000061, 50000063
        )

        /**
         * TahoePlanner27.matchesAllowedDenied: neither side may hit a denied
         * genre, the lead needs at least one allowed genre and the follow needs
         * at least one allowed genre.
         */
        fun matchesAllowedDenied(
            leadGenres: Set<Int>,
            followGenres: Set<Int>,
            allowed: Set<Int> = emptySet(),
            denied: Set<Int> = emptySet()
        ): Boolean {
            if (leadGenres.isEmpty() || followGenres.isEmpty()) return false
            if (denied.isNotEmpty()) {
                if (leadGenres.any { it in denied }) return false
                if (followGenres.any { it in denied }) return false
            }
            if (leadGenres.none { it in allowed }) return false
            return followGenres.any { it in allowed }
        }

        /**
         * Full family gate. FilteredCrossFade keeps Pop pairs away: both ends
         * being Pop is handled exclusively by BeatMatchedPop.
         */
        fun matches(family: StrategyFamily, leadGenres: Set<Int>, followGenres: Set<Int>): Boolean =
            matches(family, GenreTree.flat(leadGenres), GenreTree.flat(followGenres))

        fun matches(family: StrategyFamily, lead: GenreTree?, follow: GenreTree?): Boolean {
            if (lead == null || follow == null || !lead.allowed || !follow.allowed) return false
            fun both(ids: Set<Int>) = matchesAllowedDenied(lead.significantIds, follow.significantIds, ids)
            return when (family) {
                BEAT_MATCHED_DANCE -> both(DANCE_ALLOWED)
                BEAT_MATCHED_FILTERED_CROSSFADE -> both(FILTERED_ALLOWED) && !both(POP_ALLOWED)
                BEAT_MATCHED_HIPHOP -> both(HIPHOP_ALLOWED)
                BEAT_MATCHED_POP -> both(POP_ALLOWED)
            }
        }
    }
}
