package org.frc2713.hawknet.sim.studio

import org.frc2713.hawknet.sim.PlacedTopology
import org.frc2713.hawknet.sim.SimPosition
import org.frc2713.hawknet.sim.fast.FastTopology
import kotlin.math.floor

/** Only revisit nearby pairs after a move. Keep insertion order for deterministic radio draws. */
internal class StudioTopology(
    seed: Long,
    private val links: FastTopology.Explicit = FastTopology.Explicit(),
) : FastTopology by links {
    private val positions = ArrayList<SimPosition>()
    private val placed = PlacedTopology(positions, seed = seed)
    private val cells = HashMap<Int, MutableSet<Int>>()
    private val stale = ArrayList<Int>()
    private val added = ArrayList<Int>()
    private val strengths = HashMap<Int, Int>()

    private fun cell(m: Double) = floor(m / CELL_M).toInt()
    private fun key(p: SimPosition) = cell(p.xM) * 1024 + cell(p.yM)

    fun add(index: Int, at: SimPosition) {
        require(index == positions.size) { "Peers are added in index order" }
        positions.add(at)
        cells.getOrPut(key(at)) { HashSet() }.add(index)
        relink(index)
    }

    fun move(index: Int, to: SimPosition) {
        val old = positions[index]
        if (old.distanceTo(to) < MOVE_M) return
        if (key(old) != key(to)) {
            cells.getValue(key(old)).remove(index)
            cells.getOrPut(key(to)) { HashSet() }.add(index)
        }
        positions[index] = to
        relink(index)
    }

    fun remove(index: Int) {
        cells.getValue(key(positions[index])).remove(index)
        links.forEachNeighbor(index, positions.size) { j, _ -> stale.add(j) }
        for (j in stale) links.removeLink(index, j)
        stale.clear()
    }

    private fun relink(i: Int) {
        val p = positions[i]
        for (x in cell(p.xM - MAX_RANGE_M)..cell(p.xM + MAX_RANGE_M)) {
            for (y in cell(p.yM - MAX_RANGE_M)..cell(p.yM + MAX_RANGE_M)) {
                for (j in cells[x * 1024 + y] ?: continue) {
                    if (i == j) continue
                    val dx = p.xM - positions[j].xM
                    val dy = p.yM - positions[j].yM
                    if (dx * dx + dy * dy > MAX_RANGE_M * MAX_RANGE_M) continue
                    val rssi = placed.rssi(i, j) ?: continue
                    strengths[j] = rssi
                    if (links.rssi(i, j) == null) added.add(j)
                }
            }
        }
        // A teleport can leave old neighbors entirely outside the search area.
        links.forEachNeighbor(i, positions.size) { j, old ->
            val next = strengths[j]
            if (next == null) stale.add(j) else if (next != old) links.setLink(i, j, next)
        }
        for (j in stale) links.removeLink(i, j)
        added.sort()
        for (j in added) links.setLink(i, j, strengths.getValue(j))
        stale.clear()
        added.clear()
        strengths.clear()
    }

    private companion object {
        const val MOVE_M = 0.25
        const val CELL_M = 25.0
        const val MAX_RANGE_M = 100.0
    }
}
