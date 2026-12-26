package dev.amautomix.automix.planner

/** Catalog ordering selects the first non-root genre as the main genre. */
class GenreTree private constructor(
    val rootId: Int?,
    val mainId: Int?,
    val ancestorIds: Set<Int>,
    val descendantIds: Set<Int>,
    val significantIds: Set<Int>,
) {
    val allowed: Boolean
        get() {
            if (significantIds.none { it in StrategyFamily.FILTERED_DENIED }) return true
            val allowed = StrategyFamily.FILTERED_ALLOWED
            return mainId in allowed || descendantIds.any { it in allowed }
        }

    companion object {
        fun build(orderedIds: List<Int>, parentById: Map<Int, Int>): GenreTree? {
            val ids = orderedIds.toSet()
            if (ids.any { it <= 0 } || parentById.any { (id, p) -> id !in ids || p !in ids }) return null
            val root = ids.singleOrNull { it !in parentById } ?: return null
            val main = ids.firstOrNull { it != root } ?: root
            val descendants = mutableSetOf<Int>()
            val ancestors = mutableSetOf<Int>()
            for (id in ids) {
                var node = id
                val visited = mutableSetOf<Int>()
                while (node != root) {
                    if (!visited.add(node)) return null
                    node = parentById.getValue(node)
                    if (node == main) descendants.add(id)
                    if (id == main) ancestors.add(node)
                }
            }
            return GenreTree(root, main, ancestors, descendants, if (ids.size == 1) ids else ids - root)
        }

        // Flat IDs are only for direct planner calls. Catalog BeatMatched requires a built tree.
        internal fun flat(ids: Set<Int>): GenreTree? =
            if (ids.isEmpty()) null else GenreTree(null, null, emptySet(), emptySet(), ids)
    }
}
