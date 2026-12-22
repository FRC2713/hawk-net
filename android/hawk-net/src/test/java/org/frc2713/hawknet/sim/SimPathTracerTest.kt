package org.frc2713.hawknet.sim

import org.frc2713.hawknet.protocol.HawkNetProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SimPathTracerTest {

    /**
     * A chain 0-1-2-3-4-5-6. Peer 0 publishes; 5 and 6 are the other members of its Channel; 1..4 are Relay Peers.
     * Hops sent at hop count 0..2 are Spray, later foreign hops need a gradient (Focus), and 5 -> 6 is Member Sync.
     * Peer 6 publishes first so 4 and 5 hold different Records, sync, and 4 learns its gradient towards 5.
     */
    private class Chain(val tracer: SimPathTracer, val uuid: String) {
        val copies get() = tracer.copies.filter { it.key.uuid == uuid }
    }

    private fun runChain(seed: Long = 1L, radio: SimRadioModel = IdealRadioModel(), payloadBytes: Int = 0): Chain {
        val tracer = SimPathTracer()
        val topology = SimTopology.Explicit()
        var uuid = ""
        SimVenue(seed, topology, radio, probes = listOf(tracer)).use { venue ->
            val peers = venue.addPeers(7)
            peers.zipWithNext().forEach { (a, b) -> topology.setLink(a, b) }
            val channel = venue.channel("team")
            listOf(0, 5, 6).forEach { venue.join(peers[it], channel) }
            venue.publish(peers[6], channel, atMs = 1_000L, payloadBytes = payloadBytes)
            uuid = venue.publish(peers[0], channel, atMs = 60_000L, payloadBytes = payloadBytes)
            tracer.attach(venue.sim)
            venue.startAll()
            venue.sim.runFor(180_000L)
        }
        return Chain(tracer, uuid)
    }

    @Test
    fun tracesEachDeliveredCopyHopByHopWithItsRoutingMode() {
        val copies = runChain().copies.associateBy { it.to }

        val far = copies.getValue(5)
        assertEquals(listOf(0, 1, 2, 3, 4), far.hops.map { it.from })
        assertEquals(
            listOf(SimHopKind.SPRAY, SimHopKind.SPRAY, SimHopKind.SPRAY, SimHopKind.FOCUS, SimHopKind.FOCUS),
            far.hops.map { it.kind },
        )
        assertEquals(5, far.hopDistance)
        assertEquals(0, far.stretch)
        assertTrue(far.complete)

        val member = copies.getValue(6)
        assertEquals(SimHopKind.MEMBER_SYNC, member.hops.last().kind)
        assertEquals(6, member.hops.size)
    }

    @Test
    fun recordsBothGradientsAtFocusHopsOnly() {
        val far = runChain().copies.single { it.to == 5 }

        far.hops.filter { it.kind == SimHopKind.SPRAY }.forEach {
            assertNull(it.senderGradient)
            assertNull(it.receiverGradient)
        }
        val last = far.hops.last()
        assertEquals(SimGradient(0, HawkNetProtocol.MAX_ENCOUNTER_SCORE), last.receiverGradient)
        assertEquals(1, requireNotNull(last.senderGradient).minHopsToSubscriber)
    }

    @Test
    fun recordsOneShortestPathPerPeerAtPublishTime() {
        val chain = runChain()

        @Suppress("UNCHECKED_CAST")
        val records = chain.tracer.toMap()["records"] as List<Map<String, Any?>>
        val record = records.single { it["uuid"] == chain.uuid }
        assertEquals(listOf(-1, 0, 1, 2, 3, 4, 5), (record["shortestParent"] as IntArray).toList())
        assertEquals(0, chain.tracer.toMap()["incompletePaths"])
    }

    @Test
    fun followsMultiChunkRecordsThatFinishArrivingAfterTheSessionCloses() {
        // 4 KB Records on the dense radio's 20 KB/s links are still in flight when the sender closes the session.
        val chain = runChain(radio = DenseRadioModel(DenseRadioParams(connectFailureProbability = 0.0)), payloadBytes = 4_096)

        assertTrue(chain.copies.isNotEmpty())
        assertEquals(0, chain.tracer.toMap()["incompletePaths"])
        assertTrue(chain.tracer.copies.flatMap { it.hops }.none { it.kind == SimHopKind.UNKNOWN })
    }

    @Test
    fun keepsManifestsUntilBothEndsCloseOrTheLinkIsSevered() {
        val tracer = SimPathTracer()
        val frame = byteArrayOf(1, HawkNetProtocol.FRAME_MANIFEST)
        tracer.onEvent(SimEvent.FrameSent(0, 1, 0, 1, frame))
        tracer.onEvent(SimEvent.FrameSent(0, 1, 1, 0, frame))
        tracer.onEvent(SimEvent.ConnectionClosed(1, 1, 0))
        assertEquals(1, tracer.retainedManifestLinks)
        tracer.onEvent(SimEvent.ConnectionClosed(2, 1, 1))
        assertEquals(0, tracer.retainedManifestLinks)
        tracer.onEvent(SimEvent.FrameSent(3, 2, 0, 1, frame))
        tracer.onEvent(SimEvent.ConnectionClosed(4, 2, -1))
        assertEquals(0, tracer.retainedManifestLinks)
    }

    @Test
    fun theSameSeedProducesIdenticalTraces() {
        assertEquals(SimJson.write(runChain(seed = 4L).tracer.toMap()), SimJson.write(runChain(seed = 4L).tracer.toMap()))
    }

    @Test
    fun summarisesPathStretchByHopDistance() {
        @Suppress("UNCHECKED_CAST")
        val byDistance = runChain().tracer.toMap()["stretchByHopDistance"] as Map<String, Map<String, Any?>>

        // Peer 6's Record reaches 5 at distance 1 and 0 at distance 6; peer 0's reaches 5 and 6 at distances 5 and 6.
        assertEquals(setOf("1", "5", "6"), byDistance.keys)
        assertEquals(2, byDistance.getValue("6")["copies"])
    }
}
