package org.frc2713.hawknet.engine

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.frc2713.hawknet.HawkNetPowerMode
import org.frc2713.hawknet.HawkNetRadioMode
import org.frc2713.hawknet.RecordTypes
import org.frc2713.hawknet.protocol.HawkNetProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

class MeshEngineTrickleTest {

    @Test
    fun adaptiveModeTransitionsActiveToQuietAt15sAndIdleAt60s() = runBlocking {
        val nowMs = AtomicLong(1_000_000L)
        val bus = SimulatedMeshBus()
        val id = PeerIdentity.fromHex("00000010")
        val transport = bus.registerPeer(id.peerIdHex, address = "SIM:10")
        val engine = MeshEngine(
            identity = id,
            store = InMemoryMeshLocalStore(),
            transport = transport,
            config = trickleTestConfig(powerMode = HawkNetPowerMode.ADAPTIVE),
            clock = nowMs::get,
        )

        try {
            engine.start()
            awaitUntil { transport.lastAdvertisedServiceData != null }

            // Starts in ACTIVE with LOW_LATENCY scanning
            assertEquals(HawkNetRadioMode.ACTIVE, engine.stats.value.radioMode)
            assertEquals(HawkNetRadioMode.ACTIVE, transport.currentRadioMode)
            assertEquals(MeshScanMode.LOW_LATENCY, transport.currentScanMode)

            // Still ACTIVE just before 15s (14_999ms)
            nowMs.addAndGet(14_999L)
            delay(60L)
            assertEquals(HawkNetRadioMode.ACTIVE, engine.stats.value.radioMode)
            assertEquals(MeshScanMode.LOW_LATENCY, transport.currentScanMode)

            // Transitions to QUIET at 15_000ms; scanning stays LOW_LATENCY
            nowMs.addAndGet(1L)
            awaitUntil { engine.stats.value.radioMode == HawkNetRadioMode.QUIET }
            assertEquals(HawkNetRadioMode.QUIET, transport.currentRadioMode)
            assertEquals(MeshScanMode.LOW_LATENCY, transport.currentScanMode)
            assertTrue(
                "Expected transition log to QUIET",
                engine.logs.value.any { it.contains("QUIET") },
            )

            // Still QUIET just before 60s (59_999ms total)
            nowMs.addAndGet(44_999L)
            delay(60L)
            assertEquals(HawkNetRadioMode.QUIET, engine.stats.value.radioMode)
            assertEquals(MeshScanMode.LOW_LATENCY, transport.currentScanMode)

            // Transitions to IDLE at 60_000ms; scanning drops to BALANCED
            nowMs.addAndGet(1L)
            awaitUntil {
                engine.stats.value.radioMode == HawkNetRadioMode.IDLE &&
                    transport.currentScanMode == MeshScanMode.BALANCED
            }
            assertEquals(HawkNetRadioMode.IDLE, transport.currentRadioMode)
            assertTrue(
                "Expected transition log to IDLE",
                engine.logs.value.any { it.contains("IDLE") },
            )
        } finally {
            engine.stop()
        }
    }

    @Test
    fun instantSnapBackToActiveOnLocalPublishChannelJoinAndChannelLeave() = runBlocking {
        val nowMs = AtomicLong(1_000_000L)
        val bus = SimulatedMeshBus()
        val id = PeerIdentity.fromHex("00000010")
        val transport = bus.registerPeer(id.peerIdHex, address = "SIM:10")
        val engine = MeshEngine(
            identity = id,
            store = InMemoryMeshLocalStore(),
            transport = transport,
            config = trickleTestConfig(powerMode = HawkNetPowerMode.ADAPTIVE),
            clock = nowMs::get,
        )

        try {
            val ch1 = engine.createChannel("Team 2713")
            engine.start()
            awaitUntil { transport.lastAdvertisedServiceData != null }

            // Advance to IDLE
            nowMs.addAndGet(65_000L)
            awaitUntil { engine.stats.value.radioMode == HawkNetRadioMode.IDLE }

            // 1. Local publish() immediately snaps back to ACTIVE
            ch1.publish(RecordTypes.MATCH_REPORT, """{"match":1}""")
            assertEquals(HawkNetRadioMode.ACTIVE, engine.stats.value.radioMode)
            assertEquals(HawkNetRadioMode.ACTIVE, transport.currentRadioMode)

            // Advance to IDLE again
            nowMs.addAndGet(65_000L)
            awaitUntil { engine.stats.value.radioMode == HawkNetRadioMode.IDLE }

            // 2. Channel join immediately snaps back to ACTIVE
            val ch2 = engine.joinChannel("alliance-channel", name = "Alliance")
            assertEquals(HawkNetRadioMode.ACTIVE, engine.stats.value.radioMode)
            assertEquals(HawkNetRadioMode.ACTIVE, transport.currentRadioMode)

            // Advance to IDLE again
            nowMs.addAndGet(65_000L)
            awaitUntil { engine.stats.value.radioMode == HawkNetRadioMode.IDLE }

            // 3. Channel leave immediately snaps back to ACTIVE
            ch2.leave()
            assertEquals(HawkNetRadioMode.ACTIVE, engine.stats.value.radioMode)
            assertEquals(HawkNetRadioMode.ACTIVE, transport.currentRadioMode)
        } finally {
            engine.stop()
        }
    }

    @Test
    fun instantSnapBackToActiveOnIncomingRecordAndMismatchedPeerWhileIgnoringInSyncPeer() = runBlocking {
        val nowMs = AtomicLong(1_000_000L)
        val bus = SimulatedMeshBus()
        val idA = PeerIdentity.fromHex("00000001")
        val idB = PeerIdentity.fromHex("00000002")
        val transportA = bus.registerPeer(idA.peerIdHex, address = "SIM:01")
        val transportB = bus.registerPeer(idB.peerIdHex, address = "SIM:02")

        val engineA = MeshEngine(
            identity = idA,
            store = InMemoryMeshLocalStore(),
            transport = transportA,
            config = trickleTestConfig(powerMode = HawkNetPowerMode.ADAPTIVE),
            clock = nowMs::get,
        )
        val engineB = MeshEngine(
            identity = idB,
            store = InMemoryMeshLocalStore(),
            transport = transportB,
            config = trickleTestConfig(powerMode = HawkNetPowerMode.ADAPTIVE),
            clock = nowMs::get,
        )

        try {
            val chA = engineA.joinChannel("snapback-shared", name = "2713")
            val chB = engineB.joinChannel("snapback-shared", name = "2713")
            engineA.start()
            engineB.start()
            awaitUntil {
                transportA.lastAdvertisedServiceData != null &&
                    transportB.lastAdvertisedServiceData != null
            }

            // Advance both to IDLE while converged (empty sets match)
            nowMs.addAndGet(65_000L)
            awaitUntil {
                engineA.stats.value.radioMode == HawkNetRadioMode.IDLE &&
                    engineB.stats.value.radioMode == HawkNetRadioMode.IDLE
            }

            // Re-delivering an in-sync advertisement from B must NOT wake A out of IDLE
            transportA.deliverAdvertisement(
                fromAddress = transportB.address,
                rssi = -55,
                serviceData = transportB.lastAdvertisedServiceData!!,
            )
            delay(50L)
            assertEquals(HawkNetRadioMode.IDLE, engineA.stats.value.radioMode)

            // Delivering a newly seen mismatched Peer advertisement immediately wakes A to ACTIVE
            val foreignPeerId = PeerIdentity.fromHex("00000099")
            val mismatchedDigest = HawkNetProtocol.computeStateDigest(listOf("99999999-9999-9999-9999-999999999999"))
            val mismatchedAd = HawkNetProtocol.encodeServiceData(foreignPeerId.peerIdBytes, mismatchedDigest)
            transportA.deliverAdvertisement(
                fromAddress = "SIM:99",
                rssi = -60,
                serviceData = mismatchedAd,
            )
            assertEquals(HawkNetRadioMode.ACTIVE, engineA.stats.value.radioMode)
            assertEquals(HawkNetRadioMode.ACTIVE, transportA.currentRadioMode)

            // Advance both back to IDLE
            nowMs.addAndGet(65_000L)
            awaitUntil {
                engineA.stats.value.radioMode == HawkNetRadioMode.IDLE &&
                    engineB.stats.value.radioMode == HawkNetRadioMode.IDLE
            }

            // Simulate A's periodic BLE beacon reaching B so B knows A is still nearby, then B publishes
            transportB.deliverAdvertisement(
                fromAddress = transportA.address,
                rssi = -55,
                serviceData = transportA.lastAdvertisedServiceData!!,
            )

            // B publishes a new Record -> B syncs to A -> A receives incoming Record and snaps to ACTIVE
            chB.publish(RecordTypes.MATCH_REPORT, """{"match":42}""")
            awaitUntil {
                engineA.stats.value.subscribedRecordCount == 1 &&
                    engineA.stats.value.radioMode == HawkNetRadioMode.ACTIVE
            }
            assertEquals(HawkNetRadioMode.ACTIVE, transportA.currentRadioMode)
        } finally {
            engineA.stop()
            engineB.stop()
        }
    }

    @Test
    fun scanModeCooldownPreventsRestartsFasterThan15sUnderRapidBursts() = runBlocking {
        val nowMs = AtomicLong(1_000_000L)
        val bus = SimulatedMeshBus()
        val id = PeerIdentity.fromHex("00000020")
        val transport = bus.registerPeer(id.peerIdHex, address = "SIM:20")
        val engine = MeshEngine(
            identity = id,
            store = InMemoryMeshLocalStore(),
            transport = transport,
            config = trickleTestConfig(powerMode = HawkNetPowerMode.ADAPTIVE),
            clock = nowMs::get,
        )

        try {
            val ch = engine.createChannel("Team 2713")
            engine.start()
            awaitUntil { transport.lastAdvertisedServiceData != null }

            assertEquals(listOf(MeshScanMode.LOW_LATENCY), transport.scanModeUpdates)

            // Transition to IDLE at t = 60s -> scan switches to BALANCED
            nowMs.addAndGet(60_000L)
            awaitUntil {
                engine.stats.value.radioMode == HawkNetRadioMode.IDLE &&
                    transport.currentScanMode == MeshScanMode.BALANCED
            }
            assertEquals(listOf(MeshScanMode.LOW_LATENCY, MeshScanMode.BALANCED), transport.scanModeUpdates)

            // Rapid publish bursts within the 15s cooldown window (at +2s, +5s, +8s, +11s, +14s)
            for (delta in listOf(2_000L, 3_000L, 3_000L, 3_000L, 3_000L)) {
                nowMs.addAndGet(delta)
                ch.publish(RecordTypes.MATCH_REPORT, """{"burst":$delta}""")
                delay(40L)
                // Advertising radio mode snaps immediately to ACTIVE
                assertEquals(HawkNetRadioMode.ACTIVE, engine.stats.value.radioMode)
                assertEquals(HawkNetRadioMode.ACTIVE, transport.currentRadioMode)
                // Scan mode restart MUST remain guarded during the 15s cooldown
                assertEquals(MeshScanMode.BALANCED, transport.currentScanMode)
                assertEquals(2, transport.scanModeUpdates.size)
            }

            // At +15s from the BALANCED switch (total +15_000ms), deferred LOW_LATENCY scan applies
            nowMs.addAndGet(1_000L)
            awaitUntil { transport.currentScanMode == MeshScanMode.LOW_LATENCY }
            assertEquals(
                listOf(MeshScanMode.LOW_LATENCY, MeshScanMode.BALANCED, MeshScanMode.LOW_LATENCY),
                transport.scanModeUpdates,
            )
        } finally {
            engine.stop()
        }
    }

    @Test
    fun lowLatencyModeNeverBacksOff() = runBlocking {
        val nowMs = AtomicLong(1_000_000L)
        val bus = SimulatedMeshBus()
        val id = PeerIdentity.fromHex("00000030")
        val transport = bus.registerPeer(id.peerIdHex, address = "SIM:30")
        val engine = MeshEngine(
            identity = id,
            store = InMemoryMeshLocalStore(),
            transport = transport,
            config = trickleTestConfig(powerMode = HawkNetPowerMode.LOW_LATENCY),
            clock = nowMs::get,
        )

        try {
            engine.start()
            awaitUntil { transport.lastAdvertisedServiceData != null }

            assertEquals(HawkNetRadioMode.ACTIVE, engine.stats.value.radioMode)
            assertEquals(MeshScanMode.LOW_LATENCY, transport.currentScanMode)

            // Even after 5 minutes idle, stays permanently ACTIVE + LOW_LATENCY
            nowMs.addAndGet(300_000L)
            delay(80L)
            assertEquals(HawkNetRadioMode.ACTIVE, engine.stats.value.radioMode)
            assertEquals(HawkNetRadioMode.ACTIVE, transport.currentRadioMode)
            assertEquals(MeshScanMode.LOW_LATENCY, transport.currentScanMode)
            assertEquals(listOf(HawkNetRadioMode.ACTIVE), transport.radioModeUpdates)
            assertEquals(listOf(MeshScanMode.LOW_LATENCY), transport.scanModeUpdates)
        } finally {
            engine.stop()
        }
    }

    @Test
    fun batterySaverModeStaysInReducedDutyCyclesAndNeverEntersActive() = runBlocking {
        val nowMs = AtomicLong(1_000_000L)
        val bus = SimulatedMeshBus()
        val id = PeerIdentity.fromHex("00000040")
        val transport = bus.registerPeer(id.peerIdHex, address = "SIM:40")
        val engine = MeshEngine(
            identity = id,
            store = InMemoryMeshLocalStore(),
            transport = transport,
            config = trickleTestConfig(powerMode = HawkNetPowerMode.BATTERY_SAVER),
            clock = nowMs::get,
        )

        try {
            val ch = engine.createChannel("Pocket Relay")
            engine.start()
            awaitUntil { transport.lastAdvertisedServiceData != null }

            // Starts in IDLE with BALANCED scanning
            assertEquals(HawkNetRadioMode.IDLE, engine.stats.value.radioMode)
            assertEquals(HawkNetRadioMode.IDLE, transport.currentRadioMode)
            assertEquals(MeshScanMode.BALANCED, transport.currentScanMode)

            // Publishing elevates to QUIET (balanced adv), never ACTIVE
            nowMs.addAndGet(20_000L)
            ch.publish(RecordTypes.MATCH_REPORT, """{"match":7}""")
            assertEquals(HawkNetRadioMode.QUIET, engine.stats.value.radioMode)
            assertEquals(HawkNetRadioMode.QUIET, transport.currentRadioMode)

            // After 15s idle, drops back to IDLE
            nowMs.addAndGet(15_000L)
            awaitUntil { engine.stats.value.radioMode == HawkNetRadioMode.IDLE }
            assertEquals(HawkNetRadioMode.IDLE, transport.currentRadioMode)
            assertTrue(
                "BATTERY_SAVER must never enter ACTIVE",
                HawkNetRadioMode.ACTIVE !in transport.radioModeUpdates,
            )
        } finally {
            engine.stop()
        }
    }

    @Test
    fun batterySaverTransitionsToQuietDuringActiveOutgoingSyncAndReturnsToIdleAfter() = runBlocking {
        val nowMs = AtomicLong(1_000_000L)
        val bus = SimulatedMeshBus()
        val idA = PeerIdentity.fromHex("00000041")
        // Pick B so that A is always the Client initiating the outgoing Sync Session
        val idBHex = (0x42..0xff)
            .map { "%08x".format(it) }
            .first { HawkNetProtocol.shouldInitiate(idA.peerIdHex, it) }
        val idB = PeerIdentity.fromHex(idBHex)

        val transportA = bus.registerPeer(idA.peerIdHex, address = "SIM:41")
        val transportB = bus.registerPeer(idB.peerIdHex, address = "SIM:42")
        bus.setLink(transportA.address, transportB.address, rssi = -50)

        val engineA = MeshEngine(
            identity = idA,
            store = InMemoryMeshLocalStore(),
            transport = transportA,
            config = trickleTestConfig(powerMode = HawkNetPowerMode.BATTERY_SAVER).copy(
                syncRetryCooldownMs = 20_000L,
            ),
            clock = nowMs::get,
        )
        val engineB = MeshEngine(
            identity = idB,
            store = InMemoryMeshLocalStore(),
            transport = transportB,
            config = trickleTestConfig(powerMode = HawkNetPowerMode.ADAPTIVE),
            clock = nowMs::get,
        )

        try {
            val chA = engineA.joinChannel("battery-saver-sync", name = "2713")
            engineB.joinChannel("battery-saver-sync", name = "2713")

            // Seed A with a record so A pushes to B (A receives 0 records during sync)
            chA.publish(RecordTypes.MATCH_REPORT, """{"match":99}""")

            // Block initial connection so A fails once, then ages into IDLE while waiting on 20s retry cooldown
            bus.setLinkConnectFailure(transportA.address, transportB.address, fail = true)
            engineA.start()
            engineB.start()
            awaitUntil { transportA.initiatedSessions >= 1 }

            // Advance to +16s (past 15s trickleQuietAfterMs, before 20s retry cooldown) -> A enters IDLE
            nowMs.addAndGet(16_000L)
            transportA.deliverAdvertisement(transportB.address, -50, transportB.lastAdvertisedServiceData!!)
            awaitUntil { engineA.stats.value.radioMode == HawkNetRadioMode.IDLE }
            assertEquals(HawkNetRadioMode.IDLE, transportA.currentRadioMode)

            // Capture radioMode while A is actively running the outgoing Sync Session
            var observedRadioModeDuringSync: HawkNetRadioMode? = null
            bus.setLinkFrameHook(transportA.address, transportB.address) {
                if (observedRadioModeDuringSync == null) {
                    observedRadioModeDuringSync = engineA.stats.value.radioMode
                }
            }

            // Unblock link and advance past 20s cooldown so A initiates the Sync Session from IDLE
            bus.setLinkConnectFailure(transportA.address, transportB.address, fail = false)
            nowMs.addAndGet(5_000L)
            transportA.deliverAdvertisement(transportB.address, -50, transportB.lastAdvertisedServiceData!!)
            awaitUntil { engineB.stats.value.subscribedRecordCount == 1 }
            awaitUntil { engineA.peers.value.none { it.isSyncing } }

            assertEquals(
                "BATTERY_SAVER must transition to QUIET during an active outgoing Sync Session",
                HawkNetRadioMode.QUIET,
                observedRadioModeDuringSync,
            )
            assertEquals(
                "BATTERY_SAVER must return to IDLE after the outgoing Sync Session completes",
                HawkNetRadioMode.IDLE,
                engineA.stats.value.radioMode,
            )
            assertTrue(
                "BATTERY_SAVER must never enter ACTIVE",
                HawkNetRadioMode.ACTIVE !in transportA.radioModeUpdates,
            )
        } finally {
            engineA.stop()
            engineB.stop()
        }
    }

    @Test
    fun stalePeerTimeoutWidensTo25sDefaultAnd30sDuringIdle() = runBlocking {
        val nowMs = AtomicLong(1_000_000L)
        val bus = SimulatedMeshBus()
        val idA = PeerIdentity.fromHex("00000050")
        val idB = PeerIdentity.fromHex("00000051")
        val transportA = bus.registerPeer(idA.peerIdHex, address = "SIM:50")

        val engineA = MeshEngine(
            identity = idA,
            store = InMemoryMeshLocalStore(),
            transport = transportA,
            config = trickleTestConfig(powerMode = HawkNetPowerMode.ADAPTIVE),
            clock = nowMs::get,
        )

        try {
            engineA.start()
            awaitUntil { transportA.lastAdvertisedServiceData != null }

            val emptyDigest = HawkNetProtocol.computeStateDigest(emptyList())
            val adB = HawkNetProtocol.encodeServiceData(idB.peerIdBytes, emptyDigest)

            // Discover in-sync peer B at t = 0
            transportA.deliverAdvertisement("SIM:51", -60, adB)
            awaitUntil { engineA.peers.value.any { it.peerIdHex == idB.peerIdHex } }

            // At t = 20s (in QUIET): must NOT be pruned (default cutoff widened from 15s to 25s)
            nowMs.addAndGet(20_000L)
            awaitUntil { engineA.stats.value.radioMode == HawkNetRadioMode.QUIET }
            delay(50L)
            assertTrue("Peer must stay non-stale at 20s", engineA.peers.value.any { it.peerIdHex == idB.peerIdHex })

            // At t = 26s (in QUIET): pruned past 25s
            nowMs.addAndGet(6_000L)
            awaitUntil { engineA.peers.value.isEmpty() }

            // Advance to IDLE at t = 65s
            nowMs.addAndGet(39_000L)
            awaitUntil { engineA.stats.value.radioMode == HawkNetRadioMode.IDLE }

            // Discover in-sync peer B while in IDLE
            transportA.deliverAdvertisement("SIM:51", -60, adB)
            awaitUntil { engineA.peers.value.any { it.peerIdHex == idB.peerIdHex } }

            // At +28s in IDLE: must STILL be retained (widened to 30s in IDLE)
            nowMs.addAndGet(28_000L)
            delay(60L)
            assertEquals(HawkNetRadioMode.IDLE, engineA.stats.value.radioMode)
            assertTrue("Idle peer must stay non-stale at 28s", engineA.peers.value.any { it.peerIdHex == idB.peerIdHex })

            // At +31s in IDLE: pruned past 30s
            nowMs.addAndGet(3_000L)
            awaitUntil { engineA.peers.value.isEmpty() }
        } finally {
            engineA.stop()
        }
    }

    private fun trickleTestConfig(
        powerMode: HawkNetPowerMode = HawkNetPowerMode.ADAPTIVE,
        stalePeerTimeoutMs: Long = MeshEngineConfig().stalePeerTimeoutMs,
        idleStalePeerTimeoutMs: Long = MeshEngineConfig().idleStalePeerTimeoutMs,
    ) = MeshEngineConfig(
        schedulerIntervalMs = 15L,
        stalePeerTimeoutMs = stalePeerTimeoutMs,
        idleStalePeerTimeoutMs = idleStalePeerTimeoutMs,
        syncRetryCooldownMs = 40L,
        digestDebounceMs = 10L,
        sessionTimeoutMs = 5_000L,
        powerMode = powerMode,
    )
}
