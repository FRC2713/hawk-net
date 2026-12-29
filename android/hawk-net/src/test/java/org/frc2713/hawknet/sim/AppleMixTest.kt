package org.frc2713.hawknet.sim

import org.frc2713.hawknet.engine.MeshEngineConfig
import org.junit.Assert.assertTrue
import org.junit.Test

class AppleMixTest {
    @Test
    fun denseRoom() {
        for (apple in listOf(0, 2, 5, 10, 15, 20)) {
            MeshSim(seed = 2713L, radioModel = DenseRadioModel()).use { sim ->
                val peers = List(20) { sim.addPeer(MeshEngineConfig(gattOnly = it < apple)) }
                val first = sim.call(peers.first()) { createChannel("2713") }
                val channels = listOf(first) + peers.drop(1).map { p ->
                    sim.call(p) { joinFromUri(first.toInviteUri()) }
                }
                for (i in listOf(0, 19)) {
                    sim.call(peers[i]) { channels[i].publish("match_report", """{"scout":$i}""") }
                }
                peers.forEach { it.engine.start() }
                val done = sim.runUntil(300_000L) {
                    peers.all { it.digestHex.isNotEmpty() && it.digestHex == peers.first().digestHex }
                }
                println("Apple=$apple/20 converged=$done ms=${sim.nowMs} probes=${sim.beaconReads} attempts=${peers.sumOf { it.transport.initiatedSessions }}")
                assertTrue("Apple=$apple", done)
                val appleIds = peers.take(apple).map { it.peerIdHex }.toSet()
                assertTrue(peers.drop(apple).none { p -> p.transport.initiatedPeerIds.any { it in appleIds } })
            }
        }
    }
}
