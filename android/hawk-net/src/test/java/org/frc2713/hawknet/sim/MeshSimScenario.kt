package org.frc2713.hawknet.sim

import kotlinx.coroutines.flow.first
import org.frc2713.hawknet.RecordTypes
import org.frc2713.hawknet.engine.MeshEngineConfig
import org.frc2713.hawknet.protocol.HawkNetProtocol

/**
 * Scenario entry point: seed, Peer count, topology, virtual duration and a workload.
 * `MeshSimScenario(seed = 7, peerCount = 50, durationMs = 600_000).run()`.
 */
internal data class MeshSimScenario(
    val seed: Long,
    val peerCount: Int,
    val topology: SimTopology = SimTopology.FullMesh(),
    val durationMs: Long,
    val workload: SimWorkload = SimWorkload.SharedChannel(),
    val radioModel: SimRadioModel = IdealRadioModel(),
    /** Seeded faults. WIPE churn is not supported here (nothing re-joins the Channel); use a venue scenario. */
    val faults: SimFaultSchedule = SimFaultSchedule.NONE,
    val engineConfig: MeshEngineConfig = MeshEngineConfig(),
    /** How often (virtual ms) the run samples State Digests for convergence. */
    val sampleIntervalMs: Long = 1_000L,
    /** Extra set-up after Peers exist and before they start: faults, observers, telemetry. */
    val configure: (MeshSim) -> Unit = {},
    /** Metrics and invariant checks attached to the run (#69). See [SimProbe]. */
    val probes: List<SimProbe> = emptyList(),
) {
    fun run(): MeshSimResult {
        val wallStart = System.nanoTime()
        val faultRuntime = SimFaultRuntime(faults, topology, radioModel)
        val faulty = faults.faults.isNotEmpty()
        val sim = if (faulty) MeshSim(seed, faultRuntime.topology, faultRuntime.radioModel) else MeshSim(seed, topology, radioModel)
        sim.use {
            repeat(peerCount) { i -> sim.addPeer(config = engineConfig, store = SimProbe.wrapStore(probes, i)) }
            probes.forEach { it.attach(sim) }
            val plan = workload.install(sim)
            if (faulty) {
                faultRuntime.install(sim, object : SimFaultHooks {
                    override fun freshStore(peer: SimPeer) = SimProbe.wrapStore(probes, peer.index)
                    override fun onWiped(peer: SimPeer) =
                        throw UnsupportedOperationException("WIPE churn needs a venue scenario that re-joins Channels")
                })
            }
            configure(sim)
            sim.peers.forEach { it.engine.start() }

            var convergedAtMs: Long? = null
            while (sim.nowMs < durationMs) {
                sim.runFor(minOf(sampleIntervalMs, durationMs - sim.nowMs))
                if (convergedAtMs == null && plan.isConverged(sim)) convergedAtMs = sim.nowMs
                probes.forEach { it.onSample(sim, plan) }
            }
            probes.forEach { it.finish(sim, plan) }
            val counts = sim.peers.map { peer -> plan.subscribedRecordCount(sim, peer) }
            return MeshSimResult(
                seed = seed,
                peerCount = peerCount,
                virtualMs = sim.nowMs,
                wallMs = (System.nanoTime() - wallStart) / 1_000_000L,
                traceHash = sim.traceHash,
                eventCount = sim.eventCount,
                convergedAtMs = convergedAtMs,
                finalDigests = sim.peers.map { it.digestHex },
                subscribedRecordCounts = counts,
            )
        }
    }
}

internal data class MeshSimResult(
    val seed: Long,
    val peerCount: Int,
    val virtualMs: Long,
    val wallMs: Long,
    val traceHash: String,
    val eventCount: Long,
    /** First sample (virtual ms) at which every Peer held every published Record, or null if never. */
    val convergedAtMs: Long?,
    val finalDigests: List<String>,
    val subscribedRecordCounts: List<Int>,
)

/** What Peers do during a scenario. #68 adds venue workloads (match cadence, many Channels, late joiners). */
internal interface SimWorkload {
    fun install(sim: MeshSim): SimWorkloadPlan

    /**
     * Every Peer joins one Channel (key from the `workload` seed stream). The first [publishers] Peers each
     * publish [recordsPerPublisher] Records at seeded times within [publishWindowMs] of the start.
     */
    data class SharedChannel(
        val publishers: Int = 1,
        val recordsPerPublisher: Int = 1,
        val publishWindowMs: Long = 10_000L,
    ) : SimWorkload {
        override fun install(sim: MeshSim): SimWorkloadPlan {
            val random = sim.seeds.splittable(SimSeeds.WORKLOAD)
            val key = ByteArray(HawkNetProtocol.CHANNEL_KEY_BYTES).also { sim.seeds.javaRandom("${SimSeeds.WORKLOAD}/key").nextBytes(it) }
            val channelIdHex = sim.peers.map { peer -> sim.call(peer) { joinChannel(key, "Sim") }.channelIdHex }.first()
            val expectedUuids = ArrayList<String>()
            sim.peers.take(publishers).forEach { peer ->
                repeat(recordsPerPublisher) { n ->
                    val uuid = peer.engine.newRecordUuid()
                    expectedUuids.add(uuid)
                    sim.scheduleAt(random.nextLong(publishWindowMs), "publish ${peer.index}/$n") {
                        peer.launch {
                            publish(channelIdHex, RecordTypes.MATCH_REPORT, """{"peer":${peer.index},"n":$n}""", uuid = uuid)
                        }
                    }
                }
            }
            val expectedDigest = HawkNetProtocol.toHex(HawkNetProtocol.computeStateDigest(expectedUuids.sorted()))
            return object : SimWorkloadPlan {
                override fun isConverged(sim: MeshSim) = sim.peers.all { it.digestHex == expectedDigest }
                override fun subscribedRecordCount(sim: MeshSim, peer: SimPeer) =
                    sim.call(peer) { observeRecords(channelIdHex).first().size }
            }
        }
    }
}

internal interface SimWorkloadPlan {
    fun isConverged(sim: MeshSim): Boolean
    fun subscribedRecordCount(sim: MeshSim, peer: SimPeer): Int

    /** Virtual ms after which the workload stops changing the Mesh (its last publish). Convergence bounds start here. */
    val quietAfterMs: Long get() = 0L
}
