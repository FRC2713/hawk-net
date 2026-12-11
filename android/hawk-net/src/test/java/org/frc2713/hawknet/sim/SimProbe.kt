package org.frc2713.hawknet.sim

import org.frc2713.hawknet.engine.InMemoryMeshLocalStore
import org.frc2713.hawknet.engine.MeshLocalStore
import org.frc2713.hawknet.engine.StoredEnvelope

/**
 * Something that watches a [MeshSimScenario] run from outside the engine: metrics ([SimMetrics]) and
 * invariant checks ([SimInvariant]). Probes see only `MeshEngine`'s external surface, the simulator's
 * [SimEvent]s (wire telemetry) and, through [wrapStore], the store each Peer's engine is given.
 *
 * A probe that also implements [SimStoreListener] is told about every Record entering or leaving each
 * Peer's store; one shared [SimStoreTap] per Peer serves all such probes.
 *
 * Call order in a run: [wrapStore] per Peer, [attach], workload install and `configure`, Peers start,
 * then [onSample] after every sample interval, then [finish] once.
 */
internal interface SimProbe {
    /** Decorate the store Peer [peerIndex] is constructed with. Must delegate every call. */
    fun wrapStore(peerIndex: Int, store: MeshLocalStore): MeshLocalStore = store

    fun attach(sim: MeshSim) {}

    fun onSample(sim: MeshSim, plan: SimWorkloadPlan) {}

    fun finish(sim: MeshSim, plan: SimWorkloadPlan) {}

    companion object {
        /**
         * A fresh in-memory store for Peer [peerIndex]: wrapped by every probe's [wrapStore] in order, then
         * (outermost, so it sees exactly what the engine does) by one [SimStoreTap] feeding every store listener.
         */
        fun wrapStore(probes: List<SimProbe>, peerIndex: Int): MeshLocalStore {
            val decorated = probes.fold(InMemoryMeshLocalStore() as MeshLocalStore) { store, probe ->
                probe.wrapStore(peerIndex, store)
            }
            val listeners = probes.filterIsInstance<SimStoreListener>()
            if (listeners.isEmpty()) return decorated
            val fanOut = if (listeners.size == 1) listeners[0] else object : SimStoreListener {
                override fun onStored(peerIndex: Int, envelope: StoredEnvelope, promoted: Boolean) =
                    listeners.forEach { it.onStored(peerIndex, envelope, promoted) }

                override fun onRemoved(peerIndex: Int, envelope: StoredEnvelope, cause: SimRemovalCause) =
                    listeners.forEach { it.onRemoved(peerIndex, envelope, cause) }
            }
            return SimStoreTap(decorated, peerIndex, fanOut)
        }
    }
}
