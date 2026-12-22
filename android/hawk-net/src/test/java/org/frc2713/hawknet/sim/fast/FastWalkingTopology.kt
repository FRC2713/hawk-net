package org.frc2713.hawknet.sim.fast

import org.frc2713.hawknet.sim.PlacedTopology
import org.frc2713.hawknet.sim.StandsToPitLayout

/** Index stationary links once, then refresh just the edges incident to walkers. */
internal class FastWalkingTopology(
    private val layout: StandsToPitLayout,
    seed: Long,
    private val links: FastTopology.Explicit = FastTopology.Explicit(),
) : FastTopology by links {
    private val placed = PlacedTopology(layout.positions, seed = seed)

    init {
        for (i in layout.positions.indices) {
            for (j in 0 until i) placed.rssi(i, j)?.let { links.setLink(i, j, it) }
        }
    }

    fun move(nowMs: Long) {
        layout.moveWalkers(nowMs)
        for (walker in layout.walkers) {
            val i = walker.peer
            for (j in layout.positions.indices) {
                if (i == j) continue
                val rssi = placed.rssi(i, j)
                if (rssi == null) links.removeLink(i, j) else links.setLink(i, j, rssi)
            }
        }
    }
}
