package org.frc2713.hawknet.sim

/**
 * Who can hear whom, and at what base RSSI. The channel model (#67) layers loss and latency on top.
 * A placement-based topology (2D stand grid with path loss) implements this same interface.
 */
internal interface SimTopology {
    /** Base RSSI in dBm of the link [from] -> [to], or null when [to] is out of range of [from]. */
    fun rssi(from: SimPeer, to: SimPeer): Int?

    /** Every Peer hears every other Peer at [rssi]. */
    class FullMesh(private val rssi: Int = -55) : SimTopology {
        override fun rssi(from: SimPeer, to: SimPeer): Int = rssi
    }

    /** Only links added with [setLink] exist. Links are symmetric. */
    class Explicit : SimTopology {
        private val links = HashMap<Pair<Int, Int>, Int>()

        fun setLink(a: SimPeer, b: SimPeer, rssi: Int = -55) {
            links[a.index to b.index] = rssi
            links[b.index to a.index] = rssi
        }

        fun removeLink(a: SimPeer, b: SimPeer) {
            links.remove(a.index to b.index)
            links.remove(b.index to a.index)
        }

        override fun rssi(from: SimPeer, to: SimPeer): Int? = links[from.index to to.index]
    }
}
