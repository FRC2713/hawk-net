package org.frc2713.hawknet.sim

import kotlinx.coroutines.flow.first
import org.frc2713.hawknet.RelayBufferConfig
import org.frc2713.hawknet.engine.StoredEnvelope
import org.frc2713.hawknet.protocol.FrameReassembler
import org.frc2713.hawknet.protocol.HawkNetMessage
import org.frc2713.hawknet.protocol.HawkNetProtocol
import org.frc2713.hawknet.protocol.RecordEnvelope

/**
 * The reusable invariant checks. Attach to any scenario via [MeshSimScenario.probes] or a registered
 * scenario's [RunnableSimScenario.invariants]. [all] is the set every scenario should attach unless
 * it documents why not.
 */
internal object StandardInvariants {
    /**
     * One of each check, with [BoundedConvergence] measured from the end of [faults]. Faults that never
     * stop leave no quiet point to measure from, so [BoundedConvergence] is left out for them.
     */
    fun all(relayConfig: RelayBufferConfig = RelayBufferConfig(), faults: SimFaultSchedule = SimFaultSchedule.NONE): List<SimInvariant> =
        listOfNotNull(
            NoSubscribedEviction(),
            HopAndTtlLimits(relayConfig),
            faults.endMs?.let { BoundedConvergence(faultsEndMs = it) },
            NoReconnectLoop(),
            RecordIntegrity(),
        )

    fun all(faults: SimFaultSchedule): List<SimInvariant> = all(RelayBufferConfig(), faults)

    /**
     * Subscribed Records are never evicted. A subscribed (non-Relay-Buffer) row may only leave a store
     * when the app leaves or clears its Channel (`deleteByChannel`) or the store is wiped (`deleteAll`,
     * a churn fault). Anything else, for example a `deleteByKeys` from Relay Buffer eviction, fails.
     */
    class NoSubscribedEviction : SimInvariant("no-subscribed-eviction"), SimStoreListener {
        private var sim: MeshSim? = null

        override fun attach(sim: MeshSim) {
            this.sim = sim
        }

        override fun onRemoved(peerIndex: Int, envelope: StoredEnvelope, cause: SimRemovalCause) {
            if (envelope.isRelayBuffer) return
            if (cause == SimRemovalCause.CHANNEL_CLEARED || cause == SimRemovalCause.WIPED) return
            violate(
                sim?.nowMs ?: 0L,
                peerIndex,
                "subscribed Record ${envelope.uuid} in Channel ${envelope.channelIdHex} removed by $cause",
            )
        }
    }

    /**
     * No Envelope is relayed past its hop limit or TTL. Watches every Record on the wire:
     * - the hop count it is sent with must be below `min(Envelope maxHops, relayConfig.maxHops)`
     *   (a sender at the limit must not forward; the receiver's drop does not excuse the send), except
     *   between two members of the Record's Channel when the sender runs Member Sync (#79);
     * - a Peer that is not a member of the Record's Channel (so holds it in its Relay Buffer) must not
     *   send it once `now - createdAt >= min(ttlSec, foreignTtlSec)`. The `receivedAt` hold limit is
     *   not visible on the wire and is not checked here.
     */
    class HopAndTtlLimits(
        private val relayConfig: RelayBufferConfig = RelayBufferConfig(),
    ) : SimInvariant("hop-and-ttl-limits"), SimObserver {
        private lateinit var sim: MeshSim
        private val reassemblers = HashMap<Pair<Long, Int>, FrameReassembler>()

        override fun attach(sim: MeshSim) {
            this.sim = sim
            sim.addObserver(this)
        }

        override fun onEvent(event: SimEvent) {
            when (event) {
                is SimEvent.ConnectionClosed -> {
                    reassemblers.keys.removeAll { it.first == event.connectionId }
                }
                is SimEvent.FrameSent -> {
                    if (event.frameType != HawkNetProtocol.FRAME_RECORD) return
                    val reassembler = reassemblers.getOrPut(event.connectionId to event.from) {
                        FrameReassembler(allowAnchors = true, withTickets = sim.peers[event.from].config.routing.copyTickets)
                    }
                    val message = runCatching { reassembler.onFrame(event.frame) }.getOrNull() as? HawkNetMessage.Record ?: return
                    check(event.from, event.to, message.envelope)
                }
                else -> Unit
            }
        }

        private fun check(from: Int, to: Int, envelope: RecordEnvelope) {
            val sender = sim.peers[from]
            val isMember = isMember(from, envelope.channelIdHex)
            // Member Sync (#79): with the option on, subscriber-to-subscriber sends have no hop limit.
            val memberSync = sender.config.routing.memberSyncIgnoresHopLimit && isMember && isMember(to, envelope.channelIdHex)
            val limit = minOf(envelope.maxHops, sender.config.routing.applyTo(relayConfig).maxHops)
            if (!memberSync && envelope.hopCount >= limit) {
                violate(sim.nowMs, from, "sent Record ${envelope.uuid} to peer $to at hopCount ${envelope.hopCount} >= limit $limit")
            }
            if (isMember) return
            val ttlMs = minOf(envelope.ttlSec, relayConfig.foreignTtlSec).toLong() * 1_000L
            val ageMs = sim.epochNowMs - envelope.createdAtMs
            if (ageMs >= ttlMs) {
                violate(sim.nowMs, from, "relayed foreign Record ${envelope.uuid} to peer $to aged ${ageMs}ms >= TTL ${ttlMs}ms")
            }
        }

        private fun isMember(peer: Int, channelIdHex: String) =
            sim.peers[peer].engine.joinedChannels.value.any { it.channelIdHex == channelIdHex }
    }

    /**
     * The Mesh converges (the workload's [SimWorkloadPlan.isConverged], sampled every sample interval)
     * within [boundMs] of virtual time after things go quiet: the later of [faultsEndMs] and the
     * workload's [SimWorkloadPlan.quietAfterMs] (its last publish). A run that ends before converging
     * fails too, so scenarios must run at least that long plus [boundMs].
     */
    class BoundedConvergence(
        private val faultsEndMs: Long = 0L,
        private val boundMs: Long = 120_000L,
    ) : SimInvariant("bounded-convergence") {
        private var convergedAtMs: Long? = null

        private fun quietAt(plan: SimWorkloadPlan) = maxOf(faultsEndMs, plan.quietAfterMs)

        override fun onSample(sim: MeshSim, plan: SimWorkloadPlan) {
            if (convergedAtMs == null && sim.nowMs >= quietAt(plan) && plan.isConverged(sim)) convergedAtMs = sim.nowMs
        }

        companion object {
            /** Measured from the end of [faults]; rejects faults that never stop. */
            fun after(faults: SimFaultSchedule, boundMs: Long = 120_000L): BoundedConvergence {
                val end = requireNotNull(faults.endMs) { "Fault schedule never stops, so there is no point to measure convergence from" }
                return BoundedConvergence(faultsEndMs = end, boundMs = boundMs)
            }
        }

        override fun finish(sim: MeshSim, plan: SimWorkloadPlan) {
            val quiet = quietAt(plan)
            val deadline = quiet + boundMs
            val at = convergedAtMs
            when {
                at == null -> violate(
                    sim.nowMs,
                    null,
                    "not converged by end of run at ${sim.nowMs}ms (quiet from ${quiet}ms, bound ${boundMs}ms)",
                )
                at > deadline -> violate(at, null, "converged at ${at}ms, after the ${deadline}ms deadline (quiet from ${quiet}ms)")
            }
        }
    }

    /**
     * No reconnect loops: the same pair of Peers must not open [maxSessions] Sync Sessions within
     * [windowMs] while neither Peer's State Digest changes between those sessions. Digests are read
     * from `MeshEngine.localDigestHex` when each connection opens. One violation per loop streak.
     *
     * The default (8 in 60 s) sits above what the production retry backoff allows on a link that keeps
     * failing (4 s doubling to 30 s: at most 5 attempts in 60 s), so it flags sessions that bypass the
     * backoff or the "already synced this digest" latch, not ordinary retries.
     */
    class NoReconnectLoop(
        private val maxSessions: Int = 8,
        private val windowMs: Long = 60_000L,
    ) : SimInvariant("no-reconnect-loop"), SimObserver {
        private class Streak(val digests: Pair<String, String>) {
            val times = ArrayDeque<Long>()
        }

        private lateinit var sim: MeshSim
        private val streaks = HashMap<Pair<Int, Int>, Streak>()

        override fun attach(sim: MeshSim) {
            this.sim = sim
            sim.addObserver(this)
        }

        override fun onEvent(event: SimEvent) {
            if (event !is SimEvent.Connected) return
            val a = minOf(event.client, event.server)
            val b = maxOf(event.client, event.server)
            val digests = sim.peers[a].digestHex to sim.peers[b].digestHex
            val key = a to b
            var streak = streaks[key]
            if (streak == null || streak.digests != digests) {
                streak = Streak(digests)
                streaks[key] = streak
            }
            while (streak.times.isNotEmpty() && event.atMs - streak.times.first() > windowMs) streak.times.removeFirst()
            streak.times.addLast(event.atMs)
            if (streak.times.size >= maxSessions) {
                violate(
                    event.atMs,
                    event.client,
                    "peers $a and $b opened ${streak.times.size} Sync Sessions in ${event.atMs - streak.times.first()}ms " +
                        "with unchanged State Digests ${digests.first}/${digests.second}",
                )
                streak.times.clear()
            }
        }
    }

    /**
     * No duplicate Records and no Envelope a Channel member cannot decrypt. At the end of the run, for
     * every Peer and every Channel it has joined, compares `observeRawEnvelopes(channel)` with the
     * decrypted `observeRecords(channel)`: UUIDs must be unique in both, and every stored Envelope must
     * decrypt (the engine silently skips ones that do not).
     */
    class RecordIntegrity : SimInvariant("record-integrity") {
        override fun finish(sim: MeshSim, plan: SimWorkloadPlan) {
            for (peer in sim.peers) {
                for (channel in peer.engine.joinedChannels.value.map { it.channelIdHex }) {
                    val raw = sim.call(peer) { observeRawEnvelopes(channel).first() }.map { it.uuid }
                    val records = sim.call(peer) { observeRecords(channel).first() }.map { it.uuid }
                    duplicates(raw).forEach { violate(sim.nowMs, peer.index, "Envelope $it stored more than once in Channel $channel") }
                    duplicates(records).forEach { violate(sim.nowMs, peer.index, "Record $it observed more than once in Channel $channel") }
                    (raw.toSet() - records.toSet()).sorted().forEach {
                        violate(sim.nowMs, peer.index, "member cannot decrypt Envelope $it in Channel $channel")
                    }
                }
            }
        }

        private fun duplicates(uuids: List<String>): List<String> =
            uuids.groupingBy { it }.eachCount().filterValues { it > 1 }.keys.sorted()
    }
}
