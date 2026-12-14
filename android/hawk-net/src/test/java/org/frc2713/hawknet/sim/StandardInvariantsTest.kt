package org.frc2713.hawknet.sim

import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.frc2713.hawknet.engine.MeshLocalStore
import org.frc2713.hawknet.engine.StoredEnvelope
import org.frc2713.hawknet.engine.MeshEngineConfig
import org.frc2713.hawknet.engine.RoutingOptions
import org.frc2713.hawknet.protocol.FrameCodec
import org.frc2713.hawknet.protocol.HawkNetCrypto
import org.frc2713.hawknet.protocol.HawkNetMessage
import org.frc2713.hawknet.protocol.HawkNetProtocol
import org.frc2713.hawknet.protocol.RecordEnvelope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Each invariant check is shown to fire by violating it on purpose, and to stay quiet on a healthy run. */
class StandardInvariantsTest {

    private fun run(
        invariant: SimInvariant,
        peers: Int = 4,
        durationMs: Long = 90_000L,
        engineConfig: MeshEngineConfig = MeshEngineConfig(),
        extraProbes: List<SimProbe> = emptyList(),
        faults: SimFaultSchedule = SimFaultSchedule.NONE,
        configure: (MeshSim) -> Unit = {},
    ): SimInvariant {
        MeshSimScenario(
            seed = 7L,
            faults = faults,
            peerCount = peers,
            durationMs = durationMs,
            workload = SimWorkload.SharedChannel(publishers = 2, recordsPerPublisher = 2),
            engineConfig = engineConfig,
            configure = configure,
            probes = extraProbes + invariant,
        ).run()
        return invariant
    }

    private fun assertFired(invariant: SimInvariant) {
        assertTrue("${invariant.name} did not fire", invariant.violationCount > 0)
        assertTrue(invariant.violations.all { it.invariant == invariant.name })
    }

    private fun assertQuiet(invariant: SimInvariant) {
        assertEquals(invariant.violations.toString(), 0L, invariant.violationCount)
    }

    @Test
    fun noSubscribedEvictionFiresWhenASubscribedRecordIsDeletedByKey() {
        val invariant = run(StandardInvariants.NoSubscribedEviction()) { sim ->
            val victim = sim.peers[3]
            sim.scheduleAt(60_000L, "evict subscribed") {
                victim.scope.launch {
                    val key = victim.store.getAllRecordKeys().first { !it.isRelayBuffer }.key
                    victim.store.deleteByKeys(listOf(key))
                }
            }
        }
        assertFired(invariant)
        assertEquals(3, invariant.violations.single().peer)
    }

    @Test
    fun noSubscribedEvictionAllowsLeavingAChannel() {
        val invariant = run(StandardInvariants.NoSubscribedEviction()) { sim ->
            val leaver = sim.peers[3]
            sim.scheduleAt(60_000L, "leave") {
                leaver.launch { joinedChannels.value.forEach { leaveChannel(it.channelIdHex) } }
            }
        }
        assertQuiet(invariant)
    }

    /** Peer 0 opens its own GATT link to Peer 1 and sends [envelope] as a Record, bypassing its engine's checks. */
    private fun rogueSend(sim: MeshSim, atMs: Long, envelope: (MeshSim) -> RecordEnvelope) {
        val rogue = sim.peers[0]
        val target = sim.peers[1]
        sim.scheduleAt(atMs, "rogue record") {
            rogue.scope.launch {
                val connection = rogue.transport.openSession(target.transport.address, target.peerIdHex) ?: return@launch
                FrameCodec.encode(HawkNetMessage.Record(envelope(sim)), transferId = 4242, mtu = connection.mtu)
                    .forEach { connection.sendFrame(it) }
                connection.close()
            }
        }
    }

    private fun foreignEnvelope(createdAtMs: Long, hopCount: Int) = RecordEnvelope(
        channelId = ByteArray(HawkNetProtocol.CHANNEL_ID_BYTES) { 0x5A },
        uuid = "rogue-record",
        createdAtMs = createdAtMs,
        ttlSec = HawkNetProtocol.DEFAULT_TTL_SEC,
        maxHops = HawkNetProtocol.DEFAULT_MAX_HOPS,
        hopCount = hopCount,
        payloadBytes = ByteArray(HawkNetCrypto.MIN_SEALED_PAYLOAD_BYTES + 8),
    )

    @Test
    fun hopAndTtlLimitsFireOnARecordRelayedAtTheHopLimit() {
        val invariant = run(StandardInvariants.HopAndTtlLimits()) { sim ->
            rogueSend(sim, 60_000L) { foreignEnvelope(createdAtMs = it.epochNowMs, hopCount = HawkNetProtocol.DEFAULT_MAX_HOPS) }
        }
        assertFired(invariant)
        assertEquals(0, invariant.violations.single().peer)
    }

    @Test
    fun hopAndTtlLimitsFireOnAnExpiredForeignRecordRelayed() {
        val invariant = run(StandardInvariants.HopAndTtlLimits()) { sim ->
            rogueSend(sim, 60_000L) {
                foreignEnvelope(createdAtMs = it.epochNowMs - (HawkNetProtocol.DEFAULT_TTL_SEC + 1) * 1_000L, hopCount = 1)
            }
        }
        assertFired(invariant)
    }

    @Test
    fun hopAndTtlLimitsAllowARecordBelowTheHopLimit() {
        val invariant = run(StandardInvariants.HopAndTtlLimits()) { sim ->
            rogueSend(sim, 60_000L) { foreignEnvelope(createdAtMs = it.epochNowMs, hopCount = HawkNetProtocol.DEFAULT_MAX_HOPS - 1) }
        }
        assertQuiet(invariant)
    }

    @Test
    fun hopAndTtlLimitsAllowMemberSyncSendsAtTheHopLimit() {
        val memberSync = MeshEngineConfig(routing = RoutingOptions(memberSyncIgnoresHopLimit = true))
        val invariant = run(StandardInvariants.HopAndTtlLimits(), engineConfig = memberSync) { sim ->
            rogueSend(sim, 60_000L) {
                val sharedChannelId = sim.peers[0].engine.joinedChannels.value.first().channelIdHex
                foreignEnvelope(createdAtMs = it.epochNowMs, hopCount = HawkNetProtocol.DEFAULT_MAX_HOPS)
                    .copy(channelId = HawkNetProtocol.fromHex(sharedChannelId))
            }
        }
        assertQuiet(invariant)
    }

    @Test
    fun hopAndTtlLimitsStillFireOnForeignRecordsUnderMemberSync() {
        val memberSync = MeshEngineConfig(routing = RoutingOptions(memberSyncIgnoresHopLimit = true))
        val invariant = run(StandardInvariants.HopAndTtlLimits(), engineConfig = memberSync) { sim ->
            rogueSend(sim, 60_000L) { foreignEnvelope(createdAtMs = it.epochNowMs, hopCount = HawkNetProtocol.DEFAULT_MAX_HOPS) }
        }
        assertFired(invariant)
    }

    private fun dropRecordFrames(sim: MeshSim, between: Set<Int>? = null) {
        sim.frameInterceptor = SimFrameInterceptor { _, from, to, frame ->
            val onPair = between == null || (from.index in between && to.index in between)
            if (onPair && frame[1] == HawkNetProtocol.FRAME_RECORD) SimFrameFate.Drop else SimFrameFate.Deliver
        }
    }

    @Test
    fun boundedConvergenceFiresWhenRecordsNeverArrive() {
        val invariant = run(StandardInvariants.BoundedConvergence(boundMs = 30_000L)) { sim -> dropRecordFrames(sim) }
        assertFired(invariant)
    }

    @Test
    fun boundedConvergenceMeasuresFromWhenFaultsStop() {
        // Every connection fails until 40 s; the Mesh must converge within 30 s after that.
        val invariant = run(StandardInvariants.BoundedConvergence(faultsEndMs = 40_000L, boundMs = 30_000L)) { sim ->
            setAllConnectFailures(sim, fail = true)
            sim.scheduleAt(40_000L, "heal") { setAllConnectFailures(sim, fail = false) }
        }
        assertQuiet(invariant)
    }

    /** Peer 0 (a publisher) is cut off from the rest from the start until 180 s. */
    private val longPartition = SimFaultSchedule(SimFault.Partition(SimTargets.Peers(0), SimWhen.At(0L), healAfterMs = 180_000L))

    @Test
    fun boundedConvergenceForAFaultScheduleMeasuresFromItsLastFault() {
        val fromSchedule = StandardInvariants.all(longPartition).filterIsInstance<StandardInvariants.BoundedConvergence>().single()
        assertQuiet(run(fromSchedule, durationMs = 330_000L, faults = longPartition))

        // Measured from the last publish instead, the same run misses the 120 s bound.
        assertFired(run(StandardInvariants.BoundedConvergence(), durationMs = 330_000L, faults = longPartition))
    }

    @Test
    fun faultsThatNeverStopLeaveBoundedConvergenceOutExplicitly() {
        val endless = SimFaultSchedule(SimFault.FrameLoss(dropProbability = 0.01))

        assertTrue(StandardInvariants.all(endless).none { it is StandardInvariants.BoundedConvergence })
        assertEquals(5, StandardInvariants.all().size)
        val error = runCatching { StandardInvariants.BoundedConvergence.after(endless) }.exceptionOrNull()
        assertTrue(error.toString(), error is IllegalArgumentException)
    }

    private fun setAllConnectFailures(sim: MeshSim, fail: Boolean) {
        for (a in sim.peers) for (b in sim.peers) if (a.index < b.index) sim.setLinkConnectFailure(a, b, fail)
    }

    private fun severLinksOnFirstFrame(sim: MeshSim) {
        sim.frameInterceptor = SimFrameInterceptor { link, _, _, _ ->
            link.sever()
            SimFrameFate.Drop
        }
    }

    @Test
    fun noReconnectLoopFiresWhenAPairKeepsReconnectingWithoutProgress() {
        // Every link drops on its first frame, and the engine is mis-tuned with no retry backoff, so
        // Peers 0 and 1 reconnect every scheduler tick while their State Digests never change.
        val noBackoff = MeshEngineConfig(syncRetryCooldownMs = 100L, maxSyncRetryBackoffMs = 100L)
        val invariant = run(StandardInvariants.NoReconnectLoop(), peers = 2, engineConfig = noBackoff) { sim ->
            severLinksOnFirstFrame(sim)
        }
        assertFired(invariant)
    }

    @Test
    fun noReconnectLoopAllowsRetryBackoffOnAPersistentlyFailingLink() {
        // Same dropped links with the production backoff (4 s doubling to 30 s): retries, not a loop.
        val invariant = run(StandardInvariants.NoReconnectLoop(), peers = 2, durationMs = 300_000L) { sim ->
            severLinksOnFirstFrame(sim)
        }
        assertQuiet(invariant)
    }

    @Test
    fun noReconnectLoopStaysQuietOnAHealthyRun() {
        assertQuiet(run(StandardInvariants.NoReconnectLoop(), peers = 8, durationMs = 300_000L))
    }

    @Test
    fun recordIntegrityFiresOnAnEnvelopeAChannelMemberCannotDecrypt() {
        val invariant = run(StandardInvariants.RecordIntegrity()) { sim ->
            val member = sim.peers[2]
            sim.scheduleAt(60_000L, "corrupt store") {
                member.scope.launch {
                    val channel = member.engine.joinedChannels.value.first().channelIdHex
                    member.store.insertIgnore(
                        StoredEnvelope(
                            uuid = "garbage-record",
                            channelIdHex = channel,
                            protocolVersion = HawkNetProtocol.PROTOCOL_VERSION,
                            flags = HawkNetProtocol.DEFAULT_ENVELOPE_FLAGS,
                            createdAtMs = sim.epochNowMs,
                            ttlSec = HawkNetProtocol.DEFAULT_TTL_SEC,
                            hopCount = 1,
                            maxHops = HawkNetProtocol.DEFAULT_MAX_HOPS,
                            payloadBytes = ByteArray(HawkNetCrypto.MIN_SEALED_PAYLOAD_BYTES + 8),
                            receivedAtMs = sim.epochNowMs,
                        ),
                    )
                }
            }
        }
        assertFired(invariant)
        assertEquals(2, invariant.violations.single().peer)
    }

    @Test
    fun recordIntegrityFiresOnADuplicateRecord() {
        // A faulty store on Peer 1 that returns its newest Record twice.
        val duplicatingStore = object : SimProbe {
            override fun wrapStore(peerIndex: Int, store: MeshLocalStore): MeshLocalStore {
                if (peerIndex != 1) return store
                return object : MeshLocalStore by store {
                    override fun observeEnvelopesByChannel(channelIdHex: String) =
                        store.observeEnvelopesByChannel(channelIdHex).map { it + it.take(1) }
                }
            }
        }
        val invariant = run(StandardInvariants.RecordIntegrity(), extraProbes = listOf(duplicatingStore))
        assertFired(invariant)
        assertTrue(invariant.violations.all { it.peer == 1 })
    }

    @Test
    fun recordIntegrityStaysQuietOnAHealthyRun() {
        assertQuiet(run(StandardInvariants.RecordIntegrity()))
    }
}
