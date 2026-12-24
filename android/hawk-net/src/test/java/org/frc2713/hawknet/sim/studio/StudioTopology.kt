package org.frc2713.hawknet.sim.studio

import org.frc2713.hawknet.sim.PlacedTopology
import org.frc2713.hawknet.sim.SimPosition
import org.frc2713.hawknet.sim.fast.FastTopology

/**
 * [PlacedTopology] over Peers that are added, moved and removed while the run goes on. Only the links of a Peer
 * that has moved at least [MOVE_M] since they were last computed are recomputed.
 */
internal class StudioTopology(
    seed: Long,
    private val links: FastTopology.Explicit = FastTopology.Explicit(),
) : FastTopology by links {
    private val positions = ArrayList<SimPosition>()
    private val placed = PlacedTopology(positions, seed = seed)
    private val live = LinkedHashSet<Int>()

    fun add(index: Int, at: SimPosition) {
        require(index == positions.size) { "Peers are added in index order" }
        positions.add(at)
        live.add(index)
        relink(index)
    }

    fun move(index: Int, to: SimPosition) {
        if (positions[index].distanceTo(to) < MOVE_M) return
        positions[index] = to
        relink(index)
    }

    fun remove(index: Int) {
        live.remove(index)
        for (j in live) links.removeLink(index, j)
    }

    private fun relink(i: Int) {
        for (j in live) {
            if (i == j) continue
            val rssi = if (positions[i].distanceTo(positions[j]) > MAX_RANGE_M) null else placed.rssi(i, j)
            if (rssi == null) links.removeLink(i, j) else links.setLink(i, j, rssi)
        }
    }

    private companion object {
        const val MOVE_M = 0.25

        /** Past this, even +4.9 sigma of shadowing leaves a link under the scanner's sensitivity. */
        const val MAX_RANGE_M = 100.0
    }
}
