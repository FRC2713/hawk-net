package org.frc2713.hawknet.sim.fast

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Neighbor-indexed topology for [FastPropagationSim]. Sparse topologies iterate only actual
 * neighbors in O(degree) instead of scanning all N Peers on every advertisement.
 */
internal interface FastTopology {
    /** Base RSSI in dBm of link [fromIndex] -> [toIndex], or null if out of range. */
    fun rssi(fromIndex: Int, toIndex: Int): Int?

    /** Invokes [action] for every Peer within radio range of [fromIndex] (excluding [fromIndex]). */
    fun forEachNeighbor(fromIndex: Int, peerCount: Int, action: (toIndex: Int, rssi: Int) -> Unit)

    class FullMesh(private val rssiValue: Int = -55) : FastTopology {
        override fun rssi(fromIndex: Int, toIndex: Int): Int? =
            if (fromIndex == toIndex) null else rssiValue

        override fun forEachNeighbor(fromIndex: Int, peerCount: Int, action: (toIndex: Int, rssi: Int) -> Unit) {
            for (i in 0 until peerCount) {
                if (i != fromIndex) action(i, rssiValue)
            }
        }
    }

    /**
     * Stand seating grid matching [org.frc2713.hawknet.sim.SimSeatingGrid]:
     * Peer `i` sits at `(i % columns, i / columns)` and hears Peers within Chebyshev distance [rangeSeats]
     * at RSSI `-50 - 4 * d`.
     */
    class SeatingGrid(
        val columns: Int,
        val rows: Int,
        val rangeSeats: Int,
    ) : FastTopology {
        val seats: Int get() = columns * rows

        fun indexOf(column: Int, row: Int): Int = row * columns + column

        fun seatDistance(a: Int, b: Int): Int =
            max(abs(a % columns - b % columns), abs(a / columns - b / columns))

        override fun rssi(fromIndex: Int, toIndex: Int): Int? {
            val d = seatDistance(fromIndex, toIndex)
            return if (d in 1..rangeSeats) -50 - 4 * d else null
        }

        override fun forEachNeighbor(fromIndex: Int, peerCount: Int, action: (toIndex: Int, rssi: Int) -> Unit) {
            val col = fromIndex % columns
            val row = fromIndex / columns
            val rMin = maxOf(0, row - rangeSeats)
            val rMax = minOf(rows - 1, row + rangeSeats)
            val cMin = maxOf(0, col - rangeSeats)
            val cMax = minOf(columns - 1, col + rangeSeats)
            for (r in rMin..rMax) {
                val rowBase = r * columns
                val dr = abs(r - row)
                for (c in cMin..cMax) {
                    val idx = rowBase + c
                    if (idx == fromIndex || idx >= peerCount) continue
                    val d = maxOf(dr, abs(c - col))
                    action(idx, -50 - 4 * d)
                }
            }
        }

        companion object {
            fun forPeerCount(peerCount: Int, rangeSeats: Int): SeatingGrid {
                val rows = max(3, sqrt(peerCount / 2.0).roundToInt())
                val columns = ceil(peerCount.toDouble() / rows).toInt()
                return SeatingGrid(columns, rows, rangeSeats)
            }
        }
    }

    /** Symmetric adjacency-list topology for explicit graphs (e.g. `sparse-bridge`). */
    class Explicit : FastTopology {
        private val adj = HashMap<Int, LinkedHashMap<Int, Int>>()

        fun setLink(a: Int, b: Int, rssi: Int = -55) {
            adj.getOrPut(a) { LinkedHashMap() }[b] = rssi
            adj.getOrPut(b) { LinkedHashMap() }[a] = rssi
        }

        fun removeLink(a: Int, b: Int) {
            adj[a]?.remove(b)
            adj[b]?.remove(a)
        }

        override fun rssi(fromIndex: Int, toIndex: Int): Int? = adj[fromIndex]?.get(toIndex)

        override fun forEachNeighbor(fromIndex: Int, peerCount: Int, action: (toIndex: Int, rssi: Int) -> Unit) {
            val neighbors = adj[fromIndex] ?: return
            for ((to, rssi) in neighbors) {
                if (to < peerCount) action(to, rssi)
            }
        }
    }
}
