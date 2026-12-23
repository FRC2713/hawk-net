package org.frc2713.hawknet.sim

import org.frc2713.hawknet.engine.RoutingOptions
import org.junit.Assert.*
import org.junit.Test

class CopyTicketColdStartTest {
    @Test
    fun relayCarriesColdPublishUntilSubscriberAppears() {
        for (tickets in listOf(false, true)) for (seed in 1L..20L) {
            val topology = SimTopology.Explicit()
            val tracer = SimPathTracer()
            val routing = RoutingOptions(copyTickets = tickets)
            SimVenue(seed, topology, probes = listOf(tracer), routing = routing).use { venue ->
                val (source, relay, destination) = venue.addPeers(3)
                val channel = venue.channel("cold")
                venue.join(source, channel)
                venue.join(destination, channel)
                topology.setLink(source, relay)
                val uuid = venue.publish(source, channel, atMs = 1L)
                tracer.attach(venue.sim)
                venue.startAll()
                venue.sim.runFor(30_000L)
                assertTrue(venue.recordUuids(destination, channel).isEmpty())
                topology.removeLink(source, relay)
                topology.setLink(relay, destination)
                venue.sim.runFor(60_000L)
                assertEquals("seed=$seed tickets=$tickets", setOf(uuid), venue.recordUuids(destination, channel))
                assertEquals(1, tracer.toMap()["blindRelayCopies"])
                if (tickets) assertEquals(listOf(SimHopKind.SPRAY, SimHopKind.FOCUS),
                    tracer.copies.single().hops.map { it.kind })
            }
        }
    }
}
