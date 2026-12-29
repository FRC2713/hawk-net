package org.frc2713.hawknet.engine

import org.frc2713.hawknet.incompressiblePad
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.frc2713.hawknet.RecordTypes
import org.frc2713.hawknet.protocol.HawkNetProtocol
import org.frc2713.hawknet.sim.MeshSim
import org.frc2713.hawknet.sim.SimTopology
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

class MeshEngineLinkQualityTest {

    @Test
    fun flakyHigherRssiPeerBacksOffExponentiallyWhileHealthyLowerRssiPeerSyncsImmediately() = runBlocking {
        val nowMs = AtomicLong(100_000L)
        val bus = SimulatedMeshBus()
        val idInit = PeerIdentity.fromHex("aabb0001")
        val (flakyHex, healthyHex) = findTargetPeerIds(idInit.peerIdHex, count = 2)
        val idFlaky = PeerIdentity.fromHex(flakyHex)
        val idHealthy = PeerIdentity.fromHex(healthyHex)

        val transportInit = bus.registerPeer(idInit.peerIdHex, address = "SIM:INIT")
        val transportFlaky = bus.registerPeer(idFlaky.peerIdHex, address = "SIM:FLAKY")
        val transportHealthy = bus.registerPeer(idHealthy.peerIdHex, address = "SIM:HEALTHY")

        bus.setLink(transportInit.address, transportFlaky.address, rssi = -65)
        bus.setLink(transportInit.address, transportHealthy.address, rssi = -78)
        bus.setLinkConnectFailure(transportInit.address, transportFlaky.address, fail = true)

        val config = schedulerTestConfig()
        val engineInit = MeshEngine(idInit, InMemoryMeshLocalStore(), transportInit, config = config, clock = nowMs::get)
        val engineFlaky = MeshEngine(idFlaky, InMemoryMeshLocalStore(), transportFlaky, config = config, clock = nowMs::get)
        val engineHealthy = MeshEngine(idHealthy, InMemoryMeshLocalStore(), transportHealthy, config = config, clock = nowMs::get)

        try {
            val chInit = engineInit.joinChannel("team-2713-backoff", name = "2713")
            val chFlaky = engineFlaky.joinChannel("team-2713-backoff", name = "2713")
            val chHealthy = engineHealthy.joinChannel("team-2713-backoff", name = "2713")

            chFlaky.publish(RecordTypes.MATCH_REPORT, """{"from":"flaky"}""", uuid = "11111111-0000-0000-0000-000000000001")
            chHealthy.publish(RecordTypes.MATCH_REPORT, """{"from":"healthy"}""", uuid = "22222222-0000-0000-0000-000000000002")

            engineFlaky.start()
            engineHealthy.start()
            awaitUntil {
                transportFlaky.lastAdvertisedServiceData != null &&
                    transportHealthy.lastAdvertisedServiceData != null
            }

            engineInit.start()

            // First attempt goes to stronger RSSI (-65 dBm) flaky peer and fails; immediately next tick syncs healthy (-78 dBm)
            awaitUntil {
                chInit.observeRecords().first().any { it.uuid == "22222222-0000-0000-0000-000000000002" }
            }
            assertEquals(idFlaky.peerIdHex, transportInit.initiatedPeerIds.first())
            assertEquals(1, transportInit.initiatedPeerIds.count { it == idFlaky.peerIdHex })

            // Failure 1 -> 4s backoff: must NOT retry at 3,999ms, MUST retry at 4,000ms
            nowMs.addAndGet(3_999L)
            delay(50L)
            assertEquals(1, transportInit.initiatedPeerIds.count { it == idFlaky.peerIdHex })
            nowMs.addAndGet(1L)
            awaitUntil { transportInit.initiatedPeerIds.count { it == idFlaky.peerIdHex } == 2 }

            // Failure 2 -> 8s backoff: must NOT retry at 7,999ms, MUST retry at 8,000ms
            nowMs.addAndGet(7_999L)
            delay(50L)
            assertEquals(2, transportInit.initiatedPeerIds.count { it == idFlaky.peerIdHex })
            nowMs.addAndGet(1L)
            awaitUntil { transportInit.initiatedPeerIds.count { it == idFlaky.peerIdHex } == 3 }

            // Failure 3 -> 16s backoff: must NOT retry at 15,999ms, MUST retry at 16,000ms
            nowMs.addAndGet(15_999L)
            delay(50L)
            assertEquals(3, transportInit.initiatedPeerIds.count { it == idFlaky.peerIdHex })
            nowMs.addAndGet(1L)
            awaitUntil { transportInit.initiatedPeerIds.count { it == idFlaky.peerIdHex } == 4 }

            // Failure 4 -> 30s cap: must NOT retry at 29,999ms, MUST retry at 30,000ms
            nowMs.addAndGet(29_999L)
            delay(50L)
            assertEquals(4, transportInit.initiatedPeerIds.count { it == idFlaky.peerIdHex })
            nowMs.addAndGet(1L)
            awaitUntil { transportInit.initiatedPeerIds.count { it == idFlaky.peerIdHex } == 5 }

            // Failure 5 -> remains capped at 30s (not 64s)
            nowMs.addAndGet(29_999L)
            delay(50L)
            assertEquals(5, transportInit.initiatedPeerIds.count { it == idFlaky.peerIdHex })
            nowMs.addAndGet(1L)
            awaitUntil { transportInit.initiatedPeerIds.count { it == idFlaky.peerIdHex } == 6 }
        } finally {
            engineInit.stop()
            engineFlaky.stop()
            engineHealthy.stop()
        }
    }

    @Test
    fun backoffResetsImmediatelyOnChangedRemoteDigestAndSuccessfulSync() = runBlocking {
        val nowMs = AtomicLong(200_000L)
        val bus = SimulatedMeshBus()
        val idInit = PeerIdentity.fromHex("aabb0002")
        val (flakyHex) = findTargetPeerIds(idInit.peerIdHex, count = 1)
        val idFlaky = PeerIdentity.fromHex(flakyHex)

        val transportInit = bus.registerPeer(idInit.peerIdHex, address = "SIM:INIT")
        val transportFlaky = bus.registerPeer(idFlaky.peerIdHex, address = "SIM:FLAKY")
        bus.setLink(transportInit.address, transportFlaky.address, rssi = -65)
        bus.setLinkConnectFailure(transportInit.address, transportFlaky.address, fail = true)

        val config = schedulerTestConfig()
        val engineInit = MeshEngine(idInit, InMemoryMeshLocalStore(), transportInit, config = config, clock = nowMs::get)
        val engineFlaky = MeshEngine(idFlaky, InMemoryMeshLocalStore(), transportFlaky, config = config, clock = nowMs::get)

        try {
            val chInit = engineInit.joinChannel("team-2713-recovery", name = "2713")
            val chFlaky = engineFlaky.joinChannel("team-2713-recovery", name = "2713")
            chFlaky.publish(RecordTypes.MATCH_REPORT, """{"seq":1}""", uuid = "11111111-1111-0000-0000-000000000001")

            engineFlaky.start()
            awaitUntil { transportFlaky.lastAdvertisedServiceData != null }
            engineInit.start()

            // Drive flaky peer to 3 consecutive failures (16s backoff)
            awaitUntil { transportInit.initiatedPeerIds.count { it == idFlaky.peerIdHex } == 1 }
            nowMs.addAndGet(4_000L)
            awaitUntil { transportInit.initiatedPeerIds.count { it == idFlaky.peerIdHex } == 2 }
            nowMs.addAndGet(8_000L)
            awaitUntil { transportInit.initiatedPeerIds.count { it == idFlaky.peerIdHex } == 3 }

            // Link is still failing, but flaky publishes a new record -> changed State Digest allows a rate-limited probe
            chFlaky.publish(RecordTypes.MATCH_REPORT, """{"seq":2}""", uuid = "22222222-1111-0000-0000-000000000002")
            awaitUntil { transportInit.initiatedPeerIds.count { it == idFlaky.peerIdHex } == 4 }

            // Security (#32): digest change does NOT reset consecutiveFailures to 0, so the 4th failure
            // keeps exponential backoff (30s cap) instead of resetting back to 4s.
            nowMs.addAndGet(29_999L)
            delay(50L)
            assertEquals(4, transportInit.initiatedPeerIds.count { it == idFlaky.peerIdHex })

            // Now clear link failure before the 30s retry -> 5th attempt succeeds and syncs both records,
            // which resets consecutiveFailures back to 0.
            bus.setLinkConnectFailure(transportInit.address, transportFlaky.address, fail = false)
            nowMs.addAndGet(1L)
            awaitUntil {
                chInit.observeRecords().first().size == 2 &&
                    transportInit.initiatedPeerIds.count { it == idFlaky.peerIdHex } == 5 &&
                    engineInit.peers.value.any { it.peerIdHex == idFlaky.peerIdHex && !it.isSyncing && it.isInSync }
            }

            // Fail again on a fresh record after recovery -> backoff must start back at 4s
            bus.setLinkConnectFailure(transportInit.address, transportFlaky.address, fail = true)
            chFlaky.publish(RecordTypes.MATCH_REPORT, """{"seq":3}""", uuid = "33333333-1111-0000-0000-000000000003")
            awaitUntil { transportInit.initiatedPeerIds.count { it == idFlaky.peerIdHex } == 6 }
            nowMs.addAndGet(3_999L)
            delay(50L)
            assertEquals(6, transportInit.initiatedPeerIds.count { it == idFlaky.peerIdHex })
            nowMs.addAndGet(1L)
            awaitUntil { transportInit.initiatedPeerIds.count { it == idFlaky.peerIdHex } == 7 }
        } finally {
            engineInit.stop()
            engineFlaky.stop()
        }
    }

    @Test
    fun healthySameChannelPeerIsPrioritizedOverCloserForeignPeer() = runBlocking {
        val nowMs = AtomicLong(300_000L)
        val bus = SimulatedMeshBus()
        val idInit = PeerIdentity.fromHex("aabb0003")
        val (sameChannelHex, foreignHex) = findTargetPeerIds(idInit.peerIdHex, count = 2)
        val idSame = PeerIdentity.fromHex(sameChannelHex)
        val idForeign = PeerIdentity.fromHex(foreignHex)

        val transportInit = bus.registerPeer(idInit.peerIdHex, address = "SIM:INIT")
        val transportSame = bus.registerPeer(idSame.peerIdHex, address = "SIM:SAME")
        val transportForeign = bus.registerPeer(idForeign.peerIdHex, address = "SIM:FOREIGN")

        // Foreign peer is closer (-55 dBm) than same-Channel peer (-65 dBm)
        bus.setLink(transportInit.address, transportForeign.address, rssi = -55)
        bus.setLink(transportInit.address, transportSame.address, rssi = -65)

        val config = schedulerTestConfig()
        val engineInit = MeshEngine(idInit, InMemoryMeshLocalStore(), transportInit, config = config, clock = nowMs::get)
        val engineSame = MeshEngine(idSame, InMemoryMeshLocalStore(), transportSame, config = config, clock = nowMs::get)
        val engineForeign = MeshEngine(idForeign, InMemoryMeshLocalStore(), transportForeign, config = config, clock = nowMs::get)

        try {
            val chInit = engineInit.joinChannel("team-2713-priority", name = "2713")
            val chSame = engineSame.joinChannel("team-2713-priority", name = "2713")
            val chForeign = engineForeign.joinChannel("team-9999-foreign", name = "9999")

            // Step 1: Initial sync so engineInit learns both Peers' subscribed Channels from Manifests
            chSame.publish(RecordTypes.HEARTBEAT, """{"init":"same"}""", uuid = "11111111-2222-0000-0000-000000000001")
            chForeign.publish(RecordTypes.HEARTBEAT, """{"init":"foreign"}""", uuid = "22222222-2222-0000-0000-000000000002")

            engineSame.start()
            engineForeign.start()
            engineInit.start()

            awaitUntil {
                engineInit.stats.value.nearbyPeersTotal == 2 &&
                    engineInit.stats.value.nearbySameChannelPeers == 1 &&
                    engineInit.observeRawEnvelopes().first().size == 2 &&
                    engineInit.peers.value.all { !it.isSyncing }
            }
            // Wait for digest debounce to settle on all peers
            awaitUntil {
                engineInit.peers.value.all { it.isInSync && !it.isSyncing }
            }

            // Step 2: Hold advertisements while both peers publish new records, then flush simultaneously
            val beforeCount = transportInit.initiatedPeerIds.size
            val settledDigest = engineInit.localDigestHex.value
            bus.holdAdvertisements()
            val sameNew = chSame.publish(
                RecordTypes.MATCH_REPORT,
                """{"from":"same-2"}""",
                uuid = "44444444-2222-0000-0000-000000000004",
            )
            awaitAdvertisedDigestChange(transportSame, settledDigest)
            val foreignNew = chForeign.publish(
                RecordTypes.MATCH_REPORT,
                """{"from":"foreign-2"}""",
                uuid = "33333333-2222-0000-0000-000000000003",
            )
            awaitUntil {
                val foreignAd = transportForeign.lastAdvertisedServiceData?.let { HawkNetProtocol.decodeServiceData(it)?.digestHex }
                val sameAd = transportSame.lastAdvertisedServiceData?.let { HawkNetProtocol.decodeServiceData(it)?.digestHex }
                foreignAd != null && foreignAd != settledDigest &&
                    sameAd != null && sameAd != settledDigest
            }
            bus.flushHeldAdvertisements()

            // Both new records must converge on engineInit
            awaitUntil {
                chInit.observeRecords().first().any { it.uuid == sameNew.uuid } &&
                    engineInit.observeRawEnvelopes().first().any { it.uuid == foreignNew.uuid }
            }

            val newSessions = transportInit.initiatedPeerIds.drop(beforeCount)
            assertTrue("Expected at least 2 new sync sessions, got $newSessions", newSessions.size >= 2)
            assertEquals(
                "Healthy same-Channel Peer (-65 dBm) must be synced ahead of closer foreign Peer (-55 dBm)",
                idSame.peerIdHex,
                newSessions.first(),
            )
            assertTrue("Foreign Peer must also sync on the next cycle", idForeign.peerIdHex in newSessions)
        } finally {
            engineInit.stop()
            engineSame.stop()
            engineForeign.stop()
        }
    }

    @Test
    fun backedOffSameChannelPeerDoesNotStallHealthyForeignPeer() = runBlocking {
        val nowMs = AtomicLong(400_000L)
        val bus = SimulatedMeshBus()
        val idInit = PeerIdentity.fromHex("aabb0004")
        val (sameChannelHex, foreignHex) = findTargetPeerIds(idInit.peerIdHex, count = 2)
        val idSame = PeerIdentity.fromHex(sameChannelHex)
        val idForeign = PeerIdentity.fromHex(foreignHex)

        val transportInit = bus.registerPeer(idInit.peerIdHex, address = "SIM:INIT")
        val transportSame = bus.registerPeer(idSame.peerIdHex, address = "SIM:SAME")
        val transportForeign = bus.registerPeer(idForeign.peerIdHex, address = "SIM:FOREIGN")

        bus.setLink(transportInit.address, transportSame.address, rssi = -60)
        bus.setLink(transportInit.address, transportForeign.address, rssi = -75)

        val config = schedulerTestConfig()
        val engineInit = MeshEngine(idInit, InMemoryMeshLocalStore(), transportInit, config = config, clock = nowMs::get)
        val engineSame = MeshEngine(idSame, InMemoryMeshLocalStore(), transportSame, config = config, clock = nowMs::get)
        val engineForeign = MeshEngine(idForeign, InMemoryMeshLocalStore(), transportForeign, config = config, clock = nowMs::get)

        try {
            engineInit.joinChannel("team-2713-fallback", name = "2713")
            val chSame = engineSame.joinChannel("team-2713-fallback", name = "2713")
            val chForeign = engineForeign.joinChannel("team-8888-foreign", name = "8888")

            chSame.publish(RecordTypes.HEARTBEAT, """{"init":"same"}""", uuid = "11111111-3333-0000-0000-000000000001")
            engineSame.start()
            engineForeign.start()
            engineInit.start()

            awaitUntil {
                engineInit.stats.value.nearbySameChannelPeers == 1 &&
                    engineInit.peers.value.all { it.isInSync && !it.isSyncing }
            }

            // Same-Channel Peer's link now fails while both peers publish new Records
            bus.setLinkConnectFailure(transportInit.address, transportSame.address, fail = true)
            val settledDigest = engineInit.localDigestHex.value
            val beforeCount = transportInit.initiatedPeerIds.size
            bus.holdAdvertisements()
            chSame.publish(RecordTypes.MATCH_REPORT, """{"from":"same-blocked"}""", uuid = "22222222-3333-0000-0000-000000000002")
            val foreignNew = chForeign.publish(
                RecordTypes.MATCH_REPORT,
                """{"from":"foreign-ok"}""",
                uuid = "33333333-3333-0000-0000-000000000003",
            )
            awaitUntil {
                val sameAd = transportSame.lastAdvertisedServiceData?.let { HawkNetProtocol.decodeServiceData(it)?.digestHex }
                val foreignAd = transportForeign.lastAdvertisedServiceData?.let { HawkNetProtocol.decodeServiceData(it)?.digestHex }
                sameAd != null && sameAd != settledDigest &&
                    foreignAd != null && foreignAd != settledDigest
            }
            bus.flushHeldAdvertisements()

            // Even without advancing the clock, foreign Peer syncs immediately once same-Channel Peer backs off
            awaitUntil {
                engineInit.observeRawEnvelopes().first().any { it.uuid == foreignNew.uuid }
            }
            val newSessions = transportInit.initiatedPeerIds.drop(beforeCount)
            assertEquals(listOf(idSame.peerIdHex, idForeign.peerIdHex), newSessions.take(2))
        } finally {
            engineInit.stop()
            engineSame.stop()
            engineForeign.stop()
        }
    }

    @Test
    fun etxPenaltyRanksReliableLowerRssiPeerAheadOfFlakyHigherRssiPeer() = runBlocking {
        val nowMs = AtomicLong(500_000L)
        val bus = SimulatedMeshBus()
        val idInit = PeerIdentity.fromHex("aabb0005")
        val (flakyHex, reliableHex) = findTargetPeerIds(idInit.peerIdHex, count = 2)
        val idFlaky = PeerIdentity.fromHex(flakyHex)
        val idReliable = PeerIdentity.fromHex(reliableHex)

        val transportInit = bus.registerPeer(idInit.peerIdHex, address = "SIM:INIT")
        val transportFlaky = bus.registerPeer(idFlaky.peerIdHex, address = "SIM:FLAKY")
        val transportReliable = bus.registerPeer(idReliable.peerIdHex, address = "SIM:RELIABLE")

        // Flaky has stronger raw RSSI (-68 dBm) than reliable (-78 dBm)
        bus.setLink(transportInit.address, transportFlaky.address, rssi = -68)
        bus.setLink(transportInit.address, transportReliable.address, rssi = -78)
        bus.setLinkConnectFailure(transportInit.address, transportFlaky.address, fail = true)

        val config = schedulerTestConfig()
        val engineInit = MeshEngine(idInit, InMemoryMeshLocalStore(), transportInit, config = config, clock = nowMs::get)
        val engineFlaky = MeshEngine(idFlaky, InMemoryMeshLocalStore(), transportFlaky, config = config, clock = nowMs::get)
        val engineReliable = MeshEngine(idReliable, InMemoryMeshLocalStore(), transportReliable, config = config, clock = nowMs::get)

        try {
            val chInit = engineInit.joinChannel("team-2713-etx", name = "2713")
            val chFlaky = engineFlaky.joinChannel("team-2713-etx", name = "2713")
            val chReliable = engineReliable.joinChannel("team-2713-etx", name = "2713")

            chFlaky.publish(RecordTypes.HEARTBEAT, """{"init":"flaky"}""", uuid = "11111111-4444-0000-0000-000000000001")
            engineFlaky.start()
            engineReliable.start()
            engineInit.start()

            // Drive flaky peer to 2 consecutive failures -> successRateEwma drops to 0.49 (ETX penalty ~15.3 dB)
            awaitUntil { transportInit.initiatedPeerIds.count { it == idFlaky.peerIdHex } == 1 }
            nowMs.addAndGet(4_000L)
            awaitUntil { transportInit.initiatedPeerIds.count { it == idFlaky.peerIdHex } == 2 }
            awaitUntil { engineInit.peers.value.all { !it.isSyncing } }

            // Link recovers; both flaky and reliable advertise fresh digests simultaneously
            bus.setLinkConnectFailure(transportInit.address, transportFlaky.address, fail = false)
            val beforeCount = transportInit.initiatedPeerIds.size
            val prevFlakyDigest = transportFlaky.lastAdvertisedServiceData?.let { HawkNetProtocol.decodeServiceData(it)?.digestHex }
            val prevReliableDigest = transportReliable.lastAdvertisedServiceData?.let { HawkNetProtocol.decodeServiceData(it)?.digestHex }
            bus.holdAdvertisements()
            val reliableNew = chReliable.publish(RecordTypes.MATCH_REPORT, """{"from":"reliable-2"}""", uuid = "33333333-4444-0000-0000-000000000003")
            awaitAdvertisedDigestChange(transportReliable, prevReliableDigest)
            val flakyNew = chFlaky.publish(RecordTypes.MATCH_REPORT, """{"from":"flaky-2"}""", uuid = "22222222-4444-0000-0000-000000000002")
            awaitUntil {
                val fAd = transportFlaky.lastAdvertisedServiceData?.let { HawkNetProtocol.decodeServiceData(it)?.digestHex }
                val rAd = transportReliable.lastAdvertisedServiceData?.let { HawkNetProtocol.decodeServiceData(it)?.digestHex }
                fAd != null && fAd != prevFlakyDigest && rAd != null && rAd != prevReliableDigest
            }
            bus.flushHeldAdvertisements()

            awaitUntil {
                chInit.observeRecords().first().any { it.uuid == flakyNew.uuid } &&
                    chInit.observeRecords().first().any { it.uuid == reliableNew.uuid }
            }

            val newSessions = transportInit.initiatedPeerIds.drop(beforeCount)
            assertTrue("Expected at least 2 new sync sessions, got $newSessions", newSessions.size >= 2)
            assertEquals(
                "Reliable lower-RSSI Peer (-78 dBm) must outrank recently flaky higher-RSSI Peer (-68 dBm)",
                idReliable.peerIdHex,
                newSessions.first(),
            )
        } finally {
            engineInit.stop()
            engineFlaky.stop()
            engineReliable.stop()
        }
    }

    @Test
    fun higherThroughputPeerOutranksSlowerPeerAtEqualRssi() = runBlocking {
        val nowMs = AtomicLong(600_000L)
        val bus = SimulatedMeshBus()
        val idInit = PeerIdentity.fromHex("aabb0006")
        val (slowHex, fastHex) = findTargetPeerIds(idInit.peerIdHex, count = 2)
        // slowHex < fastHex so without throughput bonus, slowHex wins tie-breakers
        val idSlow = PeerIdentity.fromHex(slowHex)
        val idFast = PeerIdentity.fromHex(fastHex)

        val transportInit = bus.registerPeer(idInit.peerIdHex, address = "SIM:INIT")
        val transportSlow = bus.registerPeer(idSlow.peerIdHex, address = "SIM:SLOW")
        val transportFast = bus.registerPeer(idFast.peerIdHex, address = "SIM:FAST")

        bus.setLink(transportInit.address, transportSlow.address, rssi = -65)
        bus.setLink(transportInit.address, transportFast.address, rssi = -65)
        bus.setLinkFrameHook(transportInit.address, transportSlow.address) { nowMs.addAndGet(250L) }
        bus.setLinkFrameHook(transportInit.address, transportFast.address) { nowMs.addAndGet(2L) }

        val config = schedulerTestConfig()
        val engineInit = MeshEngine(idInit, InMemoryMeshLocalStore(), transportInit, config = config, clock = nowMs::get)
        val engineSlow = MeshEngine(idSlow, InMemoryMeshLocalStore(), transportSlow, config = config, clock = nowMs::get)
        val engineFast = MeshEngine(idFast, InMemoryMeshLocalStore(), transportFast, config = config, clock = nowMs::get)

        try {
            val chInit = engineInit.joinChannel("team-2713-tput", name = "2713")
            val chSlow = engineSlow.joinChannel("team-2713-tput", name = "2713")
            val chFast = engineFast.joinChannel("team-2713-tput", name = "2713")

            // Step 1: Non-empty initial syncs so engineInit observes throughput on both links
            val pad = incompressiblePad(1024)
            chSlow.publish(RecordTypes.MATCH_REPORT, """{"from":"slow","pad":"$pad"}""", uuid = "11111111-5555-0000-0000-000000000001")
            chFast.publish(RecordTypes.MATCH_REPORT, """{"from":"fast","pad":"$pad"}""", uuid = "22222222-5555-0000-0000-000000000002")

            engineSlow.start()
            engineFast.start()
            engineInit.start()

            awaitUntil {
                chInit.observeRecords().first().size == 2 &&
                    engineInit.peers.value.all { it.isInSync && !it.isSyncing }
            }

            // Step 2: Both peers publish new records simultaneously
            val beforeCount = transportInit.initiatedPeerIds.size
            val settledDigest = engineInit.localDigestHex.value
            bus.holdAdvertisements()
            val fastNew = chFast.publish(RecordTypes.MATCH_REPORT, """{"from":"fast-2"}""", uuid = "44444444-5555-0000-0000-000000000004")
            awaitAdvertisedDigestChange(transportFast, settledDigest)
            val slowNew = chSlow.publish(RecordTypes.MATCH_REPORT, """{"from":"slow-2"}""", uuid = "33333333-5555-0000-0000-000000000003")
            awaitUntil {
                val sAd = transportSlow.lastAdvertisedServiceData?.let { HawkNetProtocol.decodeServiceData(it)?.digestHex }
                val fAd = transportFast.lastAdvertisedServiceData?.let { HawkNetProtocol.decodeServiceData(it)?.digestHex }
                sAd != null && sAd != settledDigest && fAd != null && fAd != settledDigest
            }
            bus.flushHeldAdvertisements()

            awaitUntil {
                chInit.observeRecords().first().any { it.uuid == slowNew.uuid } &&
                    chInit.observeRecords().first().any { it.uuid == fastNew.uuid }
            }

            val newSessions = transportInit.initiatedPeerIds.drop(beforeCount)
            assertTrue("Expected at least 2 new sync sessions, got $newSessions", newSessions.size >= 2)
            assertEquals(
                "Higher-throughput Peer must outrank slower Peer at equal RSSI and reliability",
                idFast.peerIdHex,
                newSessions.first(),
            )
        } finally {
            engineInit.stop()
            engineSlow.stop()
            engineFast.stop()
        }
    }

    @Test
    fun stalePrunedPeerStartsFreshWithCleanLinkHealthOnRediscovery() {
        // Runs on the deterministic virtual-time simulator: no wall-clock waits, so no flakiness under load.
        val idInit = PeerIdentity.fromHex("aabb0007")
        val (flakyHex, otherHex) = findTargetPeerIds(idInit.peerIdHex, count = 2)
        val config = schedulerTestConfig().copy(stalePeerTimeoutMs = 10_000L, idleStalePeerTimeoutMs = 10_000L)
        val topology = SimTopology.Explicit()
        MeshSim(seed = 477L, topology = topology).use { sim ->
            val init = sim.addPeer(config = config, identity = idInit)
            val flaky = sim.addPeer(config = config, identity = PeerIdentity.fromHex(flakyHex))
            val other = sim.addPeer(config = config, identity = PeerIdentity.fromHex(otherHex))

            topology.setLink(init, flaky, rssi = -65)
            topology.setLink(init, other, rssi = -75)
            sim.setLinkConnectFailure(init, flaky, fail = true)

            val chInit = sim.call(init) { joinChannel("team-2713-stale", name = "2713") }
            val chFlaky = sim.call(flaky) { joinChannel("team-2713-stale", name = "2713") }
            val chOther = sim.call(other) { joinChannel("team-2713-stale", name = "2713") }

            val recFlaky = sim.call(flaky) {
                chFlaky.publish(RecordTypes.MATCH_REPORT, """{"from":"flaky"}""", uuid = "11111111-6666-0000-0000-000000000001")
            }
            flaky.engine.start()
            assertTrue(sim.runUntil(5_000L) { flaky.transport.lastAdvertisedServiceData != null })
            init.engine.start()

            // Drive flaky peer to 2 failures (8s backoff, degraded ETX)
            assertTrue(sim.runUntil(5_000L) { init.transport.initiatedPeerIds.count { it == flakyHex } == 1 })
            assertTrue(sim.runUntil(10_000L) { init.transport.initiatedPeerIds.count { it == flakyHex } == 2 })
            assertTrue(sim.runUntil(5_000L) { init.engine.peers.value.all { !it.isSyncing } })

            // Flaky disappears and is pruned as stale
            flaky.engine.stop()
            assertTrue(sim.runUntil(30_000L) { init.engine.peers.value.none { it.peerIdHex == flakyHex } })

            // Link recovers; both flaky (-65 dBm, now fresh) and other (-75 dBm) are discovered simultaneously
            sim.setLinkConnectFailure(init, flaky, fail = false)
            val recOther = sim.call(other) {
                chOther.publish(RecordTypes.MATCH_REPORT, """{"from":"other"}""", uuid = "22222222-6666-0000-0000-000000000002")
            }
            val beforeCount = init.transport.initiatedPeerIds.size
            sim.holdAdvertisements()
            other.engine.start()
            flaky.engine.start()
            assertTrue(
                sim.runUntil(5_000L, stepMs = 1L) {
                    other.transport.lastAdvertisedServiceData != null &&
                        flaky.transport.lastAdvertisedServiceData != null
                },
            )
            sim.flushHeldAdvertisements()

            assertTrue(
                sim.runUntil(30_000L) {
                    sim.call(init) {
                        val uuids = chInit.observeRecords().first().map { it.uuid }
                        recFlaky.uuid in uuids && recOther.uuid in uuids
                    }
                },
            )

            // Rediscovered flaky peer started fresh (no ETX penalty or backoff), so its stronger -65 dBm wins again
            val newSessions = init.transport.initiatedPeerIds.drop(beforeCount)
            assertEquals(flakyHex, newSessions.first())
        }
    }

    /**
     * Held advertisements are delivered in the order they were sent, and the scheduler can tick between two of them.
     * Waiting for the preferred Peer's advertisement first means that tick cannot see only the other Peer.
     */
    private suspend fun awaitAdvertisedDigestChange(transport: SimulatedMeshTransport, previousDigestHex: String?) = awaitUntil {
        val digest = transport.lastAdvertisedServiceData?.let { HawkNetProtocol.decodeServiceData(it)?.digestHex }
        digest != null && digest != previousDigestHex
    }

    private fun schedulerTestConfig() = MeshEngineConfig(
        schedulerIntervalMs = 15L,
        stalePeerTimeoutMs = 120_000L,
        idleStalePeerTimeoutMs = 120_000L,
        syncRetryCooldownMs = 4_000L,
        digestDebounceMs = 10L,
        sessionTimeoutMs = 5_000L,
    )

    private fun findTargetPeerIds(initiatorHex: String, count: Int): List<String> {
        val targets = mutableListOf<String>()
        var n = 1
        while (targets.size < count) {
            val candidate = "%08x".format(n++)
            if (candidate != initiatorHex && HawkNetProtocol.shouldInitiate(initiatorHex, candidate)) {
                assertTrue(HawkNetProtocol.shouldInitiate(initiatorHex, candidate))
                targets.add(candidate)
            }
        }
        return targets
    }
}
