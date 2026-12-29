package com.efira.app.core

/**
 * Collected eNBs and gNBs whose cells stand at several places, miles apart at times, as those of small cells and of indoor
 * antenna systems do. The person says which cells stand elsewhere: they are a part of the node with a place, a name and a
 * mast of its own ([CollectedCell.split]).
 */
object NodeSplit {
    /** The first part by hand: the ones before are [NodeParts]'. */
    const val FIRST = 5

    /** The cells of the node [home], whatever part of it they are. */
    private fun ofNode(cells: Collection<CollectedCell>, home: NodeKey) = cells.filter { it.homeKey == home }

    /**
     * A part no other cell of [home]'s number has. Counted over all masts the network has given that number ([NodeParts]):
     * a part by hand stands in the key instead of theirs, so two of them must not get the same.
     */
    private fun next(cells: Collection<CollectedCell>, home: NodeKey): Int =
        maxOf(FIRST - 1, cells.filter { it.homeKey.copy(part = 0) == home.copy(part = 0) }.maxOfOrNull { it.split } ?: 0) + 1

    /**
     * The part that [met], a cell that was not collected yet, is of: 0 while its node is whole. Of a split one nobody knows
     * where it stands, so it is a part of its own; an equal PCI is often another sector's.
     */
    fun partOf(met: CollectedCell, collected: Collection<CollectedCell>): Int = if (ofNode(collected, met.homeKey).any { it.split > 0 }) next(collected, met.homeKey) else 0

    /** What the split off cells [keys] are called until the person names them. */
    fun nameOf(collected: Map<CellKey, CollectedCell>, keys: Set<CellKey>): String =
        split(collected, keys, Double.NaN, Double.NaN).values.filter { it.key in keys }.map { it.site }.distinct().joinToString(" · ")

    /** [collected] with the cells [keys] of one mast on a mast of their own, at [lat], [lon]. */
    fun split(collected: Map<CellKey, CollectedCell>, keys: Set<CellKey>, lat: Double, lon: Double): Map<CellKey, CollectedCell> {
        // The parts given here, by eNB number: two masts of one, split in one go, must not get the same either.
        val given = HashMap<NodeKey, Int>()
        val moved = keys.mapNotNull(collected::get).groupBy { it.nodeKey }.flatMap { (node, cells) ->
            // All there is of a node goes as it is, with its name.
            if (collected.values.none { it.nodeKey == node && it.key !in keys }) return@flatMap cells
            val number = cells[0].homeKey.copy(part = 0)
            val part = given[number]?.plus(1) ?: next(collected.values, number)
            given[number] = part
            cells.map { it.inPart(part).called(null) }
        }
        val joined = moved.map { it.nodeKey }.distinct().takeIf { it.size > 1 }?.first()?.text
        val after = collected + moved.associate { it.key to it.placedAt(lat, lon, 0, joined) }
        // Those left may have been called one mast by a node that has gone.
        val left = keys.mapNotNullTo(HashSet()) { key -> collected[key]?.joined?.takeIf { it != MastJoin.ON_FILE } }
        return after + after.values.filter { it.key !in keys && it.joined != null && it.joined in left }.groupBy { it.joined }.flatMap { (was, cells) ->
            val nodes = cells.map { it.nodeKey }.distinct()
            val now = if (nodes.any { it.text == was }) was else nodes.takeIf { it.size > 1 }?.first()?.text
            cells.map { it.key to it.placedAt(it.lat, it.lon, it.accuracyM, now) }
        }
    }

    /** [collected] with the parts [nodes] at their nodes' other cells again. */
    fun whole(collected: Map<CellKey, CollectedCell>, nodes: Set<NodeKey>): Map<CellKey, CollectedCell> =
        collected + collected.values.filter { it.split > 0 && it.nodeKey in nodes }.associate { it.key to into(it, it.homeKey, collected.values) }

    /** [cell] as one of [node]'s, at its place; where that has none left, at its own. */
    private fun into(cell: CollectedCell, node: NodeKey, cells: Collection<CollectedCell>): CollectedCell =
        cells.firstOrNull { it.nodeKey == node }?.let(cell::beside) ?: cell.inPart(0).let { it.called(it.named) }

    /** [collected] with those of [nodes] that are parts of the same eNBs and gNBs as [others] made one with them. */
    fun together(collected: Map<CellKey, CollectedCell>, nodes: Set<NodeKey>, others: Set<NodeKey>): Map<CellKey, CollectedCell> {
        val homes = collected.values.filter { it.nodeKey in others }.associateBy({ it.homeKey }, { it.nodeKey })
        val met = collected.values.filter { it.nodeKey in nodes && it.homeKey in homes }
        val after = collected + met.associate { it.key to into(it, homes.getValue(it.homeKey), collected.values) }
        // Where the node's own cells have come to a part, that is the node now.
        val gone = met.map { it.homeKey }.filterTo(HashSet()) { home -> after.values.none { it.nodeKey == home } }
        return after + after.values.filter { it.homeKey in gone && it.nodeKey == homes[it.homeKey] }.associate { it.key to it.inPart(0).let { cell -> if (cell.site == nameOf(it)) cell.called(null) else cell } }
    }

    /**
     * [cells] with a part of its own for each of two masts of one number that once got the same (see [next]). Only where
     * both stand at places of their own for certain and are not joined: otherwise nothing tells that they are two.
     */
    fun apart(cells: List<CollectedCell>): List<CollectedCell> {
        val joined = cells.mapNotNullTo(HashSet()) { it.joined }
        val last = HashMap<NodeKey, Int>()
        for (cell in cells) if (cell.split > 0) last.merge(cell.nodeKey.copy(part = 0), cell.split, ::maxOf)
        val anew = HashMap<CellKey, CollectedCell>()
        for ((node, part) in cells.filter { it.split > 0 }.groupBy { it.nodeKey }) {
            val masts = part.groupBy { it.homeKey.part }.toSortedMap().values
            if (masts.size < 2 || node.text in joined || part.any { !it.exact || it.joined != null }) continue
            if (masts.any { mast -> mast.distinctBy { it.lat to it.lon }.size > 1 } || masts.distinctBy { it[0].lat to it[0].lon }.size < masts.size) continue
            for (mast in masts.drop(1)) {
                val own = last.merge(node.copy(part = 0), 1, Int::plus)!!
                for (cell in mast) anew[cell.key] = cell.inPart(own).let { if (cell.site == nameOf(cell)) it.called(null) else it }
            }
        }
        return if (anew.isEmpty()) cells else cells.map { anew[it.key] ?: it }
    }

    private fun nameOf(cell: CollectedCell) = CollectedCell.nameOf(cell.nodeKey)
}
