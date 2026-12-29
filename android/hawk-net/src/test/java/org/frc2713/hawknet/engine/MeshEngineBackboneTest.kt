package org.frc2713.hawknet.engine

import org.frc2713.hawknet.incompressiblePad
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.frc2713.hawknet.HawkNetPowerMode
import org.frc2713.hawknet.HawkNetRelayRole
import org.frc2713.hawknet.RecordTypes
import org.frc2713.hawknet.RelayBufferConfig
import org.frc2713.hawknet.RelayWillingness
import org.frc2713.hawknet.protocol.HawkNetProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

class MeshEngineBackboneTest {

    @Test
    fun autoRelayRoleResolvesFromBatteryChargingPowerModeAndServiceState() {
        // Explicit overrides always win regardless of power state
        assertEquals(
            RelayWillingness.BACKBONE,
            RelayWillingnessResolver.resolve(
                role = HawkNetRelayRole.BACKBONE,
                powerMode = HawkNetPowerMode.BATTERY_SAVER,
                powerState = DevicePowerState(batteryPercent = 5, isCharging = false, isServiceRunning = false),
            ),
        )
        assertEquals(
            RelayWillingness.MINIMAL,
            RelayWillingnessResolver.resolve(
                role = HawkNetRelayRole.MINIMAL,
                powerMode = HawkNetPowerMode.LOW_LATENCY,
                powerState = DevicePowerState(batteryPercent = 100, isCharging = true, isServiceRunning = true),
            ),
        )
        assertEquals(
            RelayWillingness.NORMAL,
            RelayWillingnessResolver.resolve(
                role = HawkNetRelayRole.NORMAL,
                powerMode = HawkNetPowerMode.ADAPTIVE,
                powerState = DevicePowerState(batteryPercent = 100, isCharging = true),
            ),
        )
        assertEquals(
            RelayWillingness.PREFERRED,
            RelayWillingnessResolver.resolve(
                role = HawkNetRelayRole.PREFERRED,
                powerMode = HawkNetPowerMode.BATTERY_SAVER,
                powerState = DevicePowerState(batteryPercent = 10, isCharging = false),
            ),
        )

        // AUTO: BATTERY_SAVER power mode -> MINIMAL
        assertEquals(
            RelayWillingness.MINIMAL,
            RelayWillingnessResolver.resolve(
                role = HawkNetRelayRole.AUTO,
                powerMode = HawkNetPowerMode.BATTERY_SAVER,
                powerState = DevicePowerState(batteryPercent = 80, isCharging = false),
            ),
        )
        // AUTO: charging -> PREFERRED (even if battery < 20%)
        assertEquals(
            RelayWillingness.PREFERRED,
            RelayWillingnessResolver.resolve(
                role = HawkNetRelayRole.AUTO,
                powerMode = HawkNetPowerMode.ADAPTIVE,
                powerState = DevicePowerState(batteryPercent = 12, isCharging = true),
            ),
        )
        // AUTO: low battery (< 20%) when unplugged -> MINIMAL (even if HawkNetService running)
        assertEquals(
            RelayWillingness.MINIMAL,
            RelayWillingnessResolver.resolve(
                role = HawkNetRelayRole.AUTO,
                powerMode = HawkNetPowerMode.ADAPTIVE,
                powerState = DevicePowerState(batteryPercent = 19, isCharging = false, isServiceRunning = true),
            ),
        )
        // AUTO: 20% unplugged -> NORMAL
        assertEquals(
            RelayWillingness.NORMAL,
            RelayWillingnessResolver.resolve(
                role = HawkNetRelayRole.AUTO,
                powerMode = HawkNetPowerMode.ADAPTIVE,
                powerState = DevicePowerState(batteryPercent = 20, isCharging = false),
            ),
        )
        // AUTO: HawkNetService running with healthy battery -> PREFERRED
        assertEquals(
            RelayWillingness.PREFERRED,
            RelayWillingnessResolver.resolve(
                role = HawkNetRelayRole.AUTO,
                powerMode = HawkNetPowerMode.ADAPTIVE,
                powerState = DevicePowerState(batteryPercent = 75, isCharging = false, isServiceRunning = true),
            ),
        )
        // AUTO: unknown battery, unplugged, no service -> NORMAL
        assertEquals(
            RelayWillingness.NORMAL,
            RelayWillingnessResolver.resolve(
                role = HawkNetRelayRole.AUTO,
                powerMode = HawkNetPowerMode.ADAPTIVE,
                powerState = DevicePowerState(),
            ),
        )
    }

    @Test
    fun roleScaledRelayBufferDefaultsApplyUnlessExplicitlyOverridden() {
        val defaultCfg = RelayBufferConfig()

        val backbone = RelayBufferConfig.effectiveFor(defaultCfg, RelayWillingness.BACKBONE)
        assertEquals(16L * 1024L * 1024L, backbone.maxTotalBytes)
        assertEquals(1L * 1024L * 1024L, backbone.maxPerChannelBytes)
        assertEquals(RelayBufferConfig.DEFAULT_MAX_FOREIGN_PULL_PER_SESSION, backbone.maxForeignPullPerSession)

        val preferred = RelayBufferConfig.effectiveFor(defaultCfg, RelayWillingness.PREFERRED)
        assertEquals(defaultCfg, preferred)

        val normal = RelayBufferConfig.effectiveFor(defaultCfg, RelayWillingness.NORMAL)
        assertEquals(defaultCfg, normal)

        val minimal = RelayBufferConfig.effectiveFor(defaultCfg, RelayWillingness.MINIMAL)
        assertEquals(RelayBufferConfig.DEFAULT_MAX_TOTAL_BYTES, minimal.maxTotalBytes)
        assertEquals(RelayBufferConfig.DEFAULT_MAX_PER_CHANNEL_BYTES, minimal.maxPerChannelBytes)
        assertEquals(16, minimal.maxForeignPullPerSession)

        // Explicit user override is preserved verbatim
        val customCfg = RelayBufferConfig(
            maxTotalBytes = 2L * 1024L * 1024L,
            maxPerChannelBytes = 256L * 1024L,
            maxForeignPullPerSession = 32,
        )
        assertEquals(customCfg, RelayBufferConfig.effectiveFor(customCfg, RelayWillingness.BACKBONE))
        assertEquals(customCfg, RelayBufferConfig.effectiveFor(customCfg, RelayWillingness.MINIMAL))
    }

    @Test
    fun partialRelayBufferOverridePreservesRoleScalingForUnmodifiedFields() {
        val partialTtl = RelayBufferConfig(foreignTtlSec = 3_600)

        val backbone = RelayBufferConfig.effectiveFor(partialTtl, RelayWillingness.BACKBONE)
        assertEquals(3_600, backbone.foreignTtlSec)
        assertEquals(RelayBufferConfig.BACKBONE_MAX_TOTAL_BYTES, backbone.maxTotalBytes)
        assertEquals(RelayBufferConfig.BACKBONE_MAX_PER_CHANNEL_BYTES, backbone.maxPerChannelBytes)
        assertEquals(RelayBufferConfig.DEFAULT_MAX_FOREIGN_PULL_PER_SESSION, backbone.maxForeignPullPerSession)

        val minimal = RelayBufferConfig.effectiveFor(partialTtl, RelayWillingness.MINIMAL)
        assertEquals(3_600, minimal.foreignTtlSec)
        assertEquals(RelayBufferConfig.DEFAULT_MAX_TOTAL_BYTES, minimal.maxTotalBytes)
        assertEquals(RelayBufferConfig.DEFAULT_MAX_PER_CHANNEL_BYTES, minimal.maxPerChannelBytes)
        assertEquals(RelayBufferConfig.MINIMAL_MAX_FOREIGN_PULL_PER_SESSION, minimal.maxForeignPullPerSession)

        // Custom small maxTotalBytes with default maxPerChannelBytes clamps safely under BACKBONE
        val smallTotal = RelayBufferConfig(maxTotalBytes = 512L * 1024L)
        val backboneSmall = RelayBufferConfig.effectiveFor(smallTotal, RelayWillingness.BACKBONE)
        assertEquals(512L * 1024L, backboneSmall.maxTotalBytes)
        assertEquals(512L * 1024L, backboneSmall.maxPerChannelBytes)
    }

    @Test
    fun candidateScorerWeightsForeignRelayWillingnessAlongsideLinkQualityWhilePreservingSameChannelPriority() {
        val scorer = LinkQualityCandidateScorer()

        val minimal = SyncCandidate("00000001", rssi = -65, sharesSubscribedChannel = false, lastSyncAttemptMs = 0L, linkHealth = PeerLinkHealth(), relayWillingness = RelayWillingness.MINIMAL)
        val normal = SyncCandidate("00000002", rssi = -65, sharesSubscribedChannel = false, lastSyncAttemptMs = 0L, linkHealth = PeerLinkHealth(), relayWillingness = RelayWillingness.NORMAL)
        val preferred = SyncCandidate("00000003", rssi = -68, sharesSubscribedChannel = false, lastSyncAttemptMs = 0L, linkHealth = PeerLinkHealth(), relayWillingness = RelayWillingness.PREFERRED)
        val backbone = SyncCandidate("00000004", rssi = -72, sharesSubscribedChannel = false, lastSyncAttemptMs = 0L, linkHealth = PeerLinkHealth(), relayWillingness = RelayWillingness.BACKBONE)

        // Foreign ordering: BACKBONE > PREFERRED > NORMAL > MINIMAL
        assertEquals(backbone, scorer.selectBest(listOf(minimal, normal, preferred, backbone)))
        assertEquals(preferred, scorer.selectBest(listOf(minimal, normal, preferred)))
        assertEquals(normal, scorer.selectBest(listOf(minimal, normal)))

        // Healthy same-Channel NORMAL Peer still beats foreign BACKBONE Peer
        val sameChannel = SyncCandidate("00000005", rssi = -80, sharesSubscribedChannel = true, lastSyncAttemptMs = 0L, linkHealth = PeerLinkHealth(), relayWillingness = RelayWillingness.NORMAL)
        assertEquals(sameChannel, scorer.selectBest(listOf(backbone, sameChannel)))
    }

    @Test
    fun advertisesLocalRelayWillingnessAndUpdatesDynamicallyWhenPowerStateChanges() = runBlocking {
        val nowMs = AtomicLong(100_000L)
        val bus = SimulatedMeshBus()
        val idA = PeerIdentity.fromHex("aa000001")
        val idB = PeerIdentity.fromHex("aa000002")
        val transportA = bus.registerPeer(idA.peerIdHex, address = "SIM:A")
        val transportB = bus.registerPeer(idB.peerIdHex, address = "SIM:B")
        val powerProviderA = MutableDevicePowerStateProvider(DevicePowerState(batteryPercent = 80, isCharging = false))

        val engineA = MeshEngine(
            identity = idA,
            store = InMemoryMeshLocalStore(),
            transport = transportA,
            config = backboneTestConfig(relayRole = HawkNetRelayRole.AUTO),
            clock = nowMs::get,
            powerStateProvider = powerProviderA,
        )
        val engineB = MeshEngine(
            identity = idB,
            store = InMemoryMeshLocalStore(),
            transport = transportB,
            config = backboneTestConfig(relayRole = HawkNetRelayRole.BACKBONE),
            clock = nowMs::get,
        )

        try {
            engineA.start()
            engineB.start()

            awaitUntil {
                engineA.stats.value.localRelayWillingness == RelayWillingness.NORMAL &&
                    engineB.stats.value.localRelayWillingness == RelayWillingness.BACKBONE &&
                    engineB.peers.value.any { it.peerIdHex == idA.peerIdHex && it.relayWillingness == RelayWillingness.NORMAL } &&
                    engineA.peers.value.any { it.peerIdHex == idB.peerIdHex && it.relayWillingness == RelayWillingness.BACKBONE }
            }

            // Battery drops below 20% -> AUTO transitions to MINIMAL and re-advertises even with unchanged digest
            powerProviderA.update(DevicePowerState(batteryPercent = 15, isCharging = false))
            awaitUntil {
                engineA.stats.value.localRelayWillingness == RelayWillingness.MINIMAL &&
                    engineB.peers.value.any { it.peerIdHex == idA.peerIdHex && it.relayWillingness == RelayWillingness.MINIMAL }
            }
            val adMinimal = HawkNetProtocol.decodeServiceData(transportA.lastAdvertisedServiceData!!)!!
            assertEquals(RelayWillingness.MINIMAL, adMinimal.relayWillingness)

            // Plugged in -> AUTO transitions to PREFERRED and re-advertises
            powerProviderA.update(DevicePowerState(batteryPercent = 15, isCharging = true))
            awaitUntil {
                engineA.stats.value.localRelayWillingness == RelayWillingness.PREFERRED &&
                    engineB.peers.value.any { it.peerIdHex == idA.peerIdHex && it.relayWillingness == RelayWillingness.PREFERRED }
            }
            val adPreferred = HawkNetProtocol.decodeServiceData(transportA.lastAdvertisedServiceData!!)!!
            assertEquals(RelayWillingness.PREFERRED, adPreferred.relayWillingness)
        } finally {
            engineA.stop()
            engineB.stop()
        }
    }

    @Test
    fun denseCliqueWithBackboneRoutesForeignTrafficThroughBackboneAndSuppressesNormalToNormalDuringGraceWindow() = runBlocking {
        val nowMs = AtomicLong(200_000L)
        val bus = SimulatedMeshBus()
        val idBackbone = PeerIdentity.fromHex("bb000001")
        val idN1 = PeerIdentity.fromHex("bb000002")
        val idN2 = PeerIdentity.fromHex("bb000003")
        val idN3 = PeerIdentity.fromHex("bb000004")

        val tBackbone = bus.registerPeer(idBackbone.peerIdHex, address = "SIM:BB")
        val tN1 = bus.registerPeer(idN1.peerIdHex, address = "SIM:N1")
        val tN2 = bus.registerPeer(idN2.peerIdHex, address = "SIM:N2")
        val tN3 = bus.registerPeer(idN3.peerIdHex, address = "SIM:N3")

        val engineBackbone = MeshEngine(
            identity = idBackbone,
            store = InMemoryMeshLocalStore(),
            transport = tBackbone,
            config = backboneTestConfig(relayRole = HawkNetRelayRole.BACKBONE).copy(syncRetryCooldownMs = 0L),
            clock = nowMs::get,
        )
        val engineN1 = MeshEngine(
            identity = idN1,
            store = InMemoryMeshLocalStore(),
            transport = tN1,
            config = backboneTestConfig(relayRole = HawkNetRelayRole.NORMAL).copy(syncRetryCooldownMs = 0L),
            clock = nowMs::get,
        )
        val engineN2 = MeshEngine(
            identity = idN2,
            store = InMemoryMeshLocalStore(),
            transport = tN2,
            config = backboneTestConfig(relayRole = HawkNetRelayRole.NORMAL).copy(syncRetryCooldownMs = 0L),
            clock = nowMs::get,
        )
        val engineN3 = MeshEngine(
            identity = idN3,
            store = InMemoryMeshLocalStore(),
            transport = tN3,
            config = backboneTestConfig(relayRole = HawkNetRelayRole.NORMAL).copy(syncRetryCooldownMs = 0L),
            clock = nowMs::get,
        )

        try {
            // Each Peer is on a separate foreign Channel
            val ch1 = engineN1.joinChannel("team-1001-passphrase", name = "1001")
            val ch2 = engineN2.joinChannel("team-1002-passphrase", name = "1002")
            val ch3 = engineN3.joinChannel("team-1003-passphrase", name = "1003")
            engineBackbone.joinChannel("team-2713-lead", name = "2713")

            val r1 = ch1.publish(RecordTypes.MATCH_REPORT, """{"team":1001}""", uuid = "10010000-0000-0000-0000-000000000001")
            val r2 = ch2.publish(RecordTypes.MATCH_REPORT, """{"team":1002}""", uuid = "10020000-0000-0000-0000-000000000002")
            val r3 = ch3.publish(RecordTypes.MATCH_REPORT, """{"team":1003}""", uuid = "10030000-0000-0000-0000-000000000003")

            // Start Backbone first so all NORMAL peers see BACKBONE immediately on startup
            engineBackbone.start()
            awaitUntil { tBackbone.lastAdvertisedServiceData != null }

            engineN1.start()
            engineN2.start()
            engineN3.start()

            // All 4 peers converge on all 3 foreign records through the Backbone within the 8s grace window
            val expectedUuids = setOf(r1.uuid, r2.uuid, r3.uuid)
            awaitUntil(timeoutMs = 5_000L) {
                engineBackbone.observeRawEnvelopes().first().map { it.uuid }.toSet().containsAll(expectedUuids) &&
                    engineN1.observeRawEnvelopes().first().map { it.uuid }.toSet().containsAll(expectedUuids) &&
                    engineN2.observeRawEnvelopes().first().map { it.uuid }.toSet().containsAll(expectedUuids) &&
                    engineN3.observeRawEnvelopes().first().map { it.uuid }.toSet().containsAll(expectedUuids)
            }

            // No NORMAL Peer should have initiated a redundant NORMAL <-> NORMAL foreign sync during the 8s window
            val normalPeerIds = setOf(idN1.peerIdHex, idN2.peerIdHex, idN3.peerIdHex)
            assertTrue(
                "N1 should not initiate to other NORMAL foreign peers while BACKBONE is healthy, got ${tN1.initiatedPeerIds}",
                tN1.initiatedPeerIds.none { it in normalPeerIds },
            )
            assertTrue(
                "N2 should not initiate to other NORMAL foreign peers while BACKBONE is healthy, got ${tN2.initiatedPeerIds}",
                tN2.initiatedPeerIds.none { it in normalPeerIds },
            )
            assertTrue(
                "N3 should not initiate to other NORMAL foreign peers while BACKBONE is healthy, got ${tN3.initiatedPeerIds}",
                tN3.initiatedPeerIds.none { it in normalPeerIds },
            )
        } finally {
            engineBackbone.stop()
            engineN1.stop()
            engineN2.stop()
            engineN3.stop()
        }
    }

    @Test
    fun whenBackboneDisappearsNormalPeersFallBackAfterEightSecondsAndConverge() = runBlocking {
        val nowMs = AtomicLong(300_000L)
        val bus = SimulatedMeshBus()

        // Pick IDs so: N1 initiates to N2, and BACKBONE initiates to N1 (so N1 does not detect Backbone's death via connect failure)
        val idN1 = PeerIdentity.fromHex("cc000001")
        val idN2 = PeerIdentity.fromHex(findPeerIdWhere(initiator = idN1.peerIdHex, shouldInitiate = true))
        val idBackbone = PeerIdentity.fromHex(
            findPeerIdWhere(initiator = idN1.peerIdHex, shouldInitiate = false, exclude = setOf(idN2.peerIdHex)),
        )

        val tBackbone = bus.registerPeer(idBackbone.peerIdHex, address = "SIM:BB")
        val tN1 = bus.registerPeer(idN1.peerIdHex, address = "SIM:N1")
        val tN2 = bus.registerPeer(idN2.peerIdHex, address = "SIM:N2")

        val engineBackbone = MeshEngine(
            identity = idBackbone,
            store = InMemoryMeshLocalStore(),
            transport = tBackbone,
            config = backboneTestConfig(relayRole = HawkNetRelayRole.BACKBONE),
            clock = nowMs::get,
        )
        val engineN1 = MeshEngine(
            identity = idN1,
            store = InMemoryMeshLocalStore(),
            transport = tN1,
            config = backboneTestConfig(relayRole = HawkNetRelayRole.NORMAL),
            clock = nowMs::get,
        )
        val engineN2 = MeshEngine(
            identity = idN2,
            store = InMemoryMeshLocalStore(),
            transport = tN2,
            config = backboneTestConfig(relayRole = HawkNetRelayRole.NORMAL),
            clock = nowMs::get,
        )

        try {
            engineN1.joinChannel("team-2001-passphrase", name = "2001")
            val chN2 = engineN2.joinChannel("team-2002-passphrase", name = "2002")

            engineBackbone.start()
            engineN1.start()
            engineN2.start()

            // Wait until N1 sees both BACKBONE and N2 in sync (all empty)
            awaitUntil {
                engineN1.peers.value.any { it.peerIdHex == idBackbone.peerIdHex && it.relayWillingness == RelayWillingness.BACKBONE } &&
                    engineN1.peers.value.any { it.peerIdHex == idN2.peerIdHex && it.isInSync }
            }

            // Backbone powers off / walks away (still in N1's trackedPeers until 120s stale timeout)
            engineBackbone.stop()

            // N2 publishes a foreign Record at t = 300_000
            val beforeSessions = tN1.initiatedPeerIds.size
            val record = chN2.publish(
                RecordTypes.MATCH_REPORT,
                """{"fallback":true}""",
                uuid = "20020000-0000-0000-0000-000000000001",
            )
            awaitUntil {
                engineN1.peers.value.any { it.peerIdHex == idN2.peerIdHex && !it.isInSync }
            }

            // At 7,999ms: still within 8s grace window -> N1 must NOT have initiated to N2 yet
            nowMs.addAndGet(7_999L)
            delay(80L)
            assertEquals(
                "N1 should defer direct NORMAL->NORMAL foreign sync during 8s grace window",
                beforeSessions,
                tN1.initiatedPeerIds.size,
            )

            // At 8,000ms: grace window expires -> N1 falls back directly to N2 and converges 100%
            nowMs.addAndGet(1L)
            awaitUntil {
                engineN1.observeRawEnvelopes().first().any { it.uuid == record.uuid }
            }
            assertTrue(idN2.peerIdHex in tN1.initiatedPeerIds.drop(beforeSessions))
        } finally {
            engineBackbone.stop()
            engineN1.stop()
            engineN2.stop()
        }
    }

    @Test
    fun subscribedSameChannelPeersSyncImmediatelyEvenWhenBackboneIsPresent() = runBlocking {
        val nowMs = AtomicLong(400_000L)
        val bus = SimulatedMeshBus()

        val idN1 = PeerIdentity.fromHex("dd000001")
        val idN2 = PeerIdentity.fromHex(findPeerIdWhere(initiator = idN1.peerIdHex, shouldInitiate = true))
        val idBackbone = PeerIdentity.fromHex(
            findPeerIdWhere(initiator = idN1.peerIdHex, shouldInitiate = false, exclude = setOf(idN2.peerIdHex)),
        )

        val tBackbone = bus.registerPeer(idBackbone.peerIdHex, address = "SIM:BB")
        val tN1 = bus.registerPeer(idN1.peerIdHex, address = "SIM:N1")
        val tN2 = bus.registerPeer(idN2.peerIdHex, address = "SIM:N2")

        // Only link N1 <-> N2 and N1 <-> Backbone (Backbone cannot reach N2 directly, proving N1 synced directly with N2)
        bus.setLink(tN1.address, tN2.address, rssi = -65)
        bus.setLink(tN1.address, tBackbone.address, rssi = -55)

        val engineBackbone = MeshEngine(
            identity = idBackbone,
            store = InMemoryMeshLocalStore(),
            transport = tBackbone,
            config = backboneTestConfig(relayRole = HawkNetRelayRole.BACKBONE),
            clock = nowMs::get,
        )
        val engineN1 = MeshEngine(
            identity = idN1,
            store = InMemoryMeshLocalStore(),
            transport = tN1,
            config = backboneTestConfig(relayRole = HawkNetRelayRole.NORMAL),
            clock = nowMs::get,
        )
        val engineN2 = MeshEngine(
            identity = idN2,
            store = InMemoryMeshLocalStore(),
            transport = tN2,
            config = backboneTestConfig(relayRole = HawkNetRelayRole.NORMAL),
            clock = nowMs::get,
        )

        try {
            val chN1 = engineN1.joinChannel("team-2713-direct", name = "2713")
            val chN2 = engineN2.joinChannel("team-2713-direct", name = "2713")

            // Step 1: Initial sync between N1 and N2 before Backbone appears so N1 knows N2 is same-Channel
            chN2.publish(RecordTypes.HEARTBEAT, """{"seq":1}""", uuid = "27130000-0000-0000-0000-000000000001")
            engineN1.start()
            engineN2.start()
            awaitUntil {
                engineN1.stats.value.nearbySameChannelPeers == 1 &&
                    engineN1.peers.value.all { it.isInSync && !it.isSyncing }
            }

            // Step 2: Healthy BACKBONE appears nearby
            engineBackbone.start()
            awaitUntil {
                engineN1.peers.value.any { it.peerIdHex == idBackbone.peerIdHex && it.relayWillingness == RelayWillingness.BACKBONE }
            }

            // Step 1 used N2's digest reset, which is limited to one per 10 s, so let that window pass on the frozen clock.
            nowMs.addAndGet(PeerTracker.DEFAULT_DIGEST_RESET_COOLDOWN_MS)

            // Step 3: N2 publishes a new Subscribed Channel record -> N1 must sync IMMEDIATELY (0ms elapsed, zero 8s deferral)
            val beforeSessions = tN1.initiatedPeerIds.size
            val newRec = chN2.publish(RecordTypes.MATCH_REPORT, """{"seq":2}""", uuid = "27130000-0000-0000-0000-000000000002")
            awaitUntil {
                chN1.observeRecords().first().any { it.uuid == newRec.uuid }
            }
            assertTrue(
                "Subscribed same-Channel Peer must sync directly without Backbone deferral",
                idN2.peerIdHex in tN1.initiatedPeerIds.drop(beforeSessions),
            )
        } finally {
            engineBackbone.stop()
            engineN1.stop()
            engineN2.stop()
        }
    }

    @Test
    fun minimalPeerCapsForeignPullsAt16AndBackboneAcceptsUpToLarger1MBPerChannelCap() = runBlocking {
        val nowMs = AtomicLong(500_000L)

        // Part A: MINIMAL Peer caps foreign pulls at 16 per Sync Session
        run {
            val bus = SimulatedMeshBus()
            val idMin = PeerIdentity.fromHex("ee000001")
            val idForeign = PeerIdentity.fromHex(findPeerIdWhere(initiator = idMin.peerIdHex, shouldInitiate = true))
            val tMin = bus.registerPeer(idMin.peerIdHex, address = "SIM:MIN")
            val tForeign = bus.registerPeer(idForeign.peerIdHex, address = "SIM:FOREIGN")

            val engineMin = MeshEngine(
                identity = idMin,
                store = InMemoryMeshLocalStore(),
                transport = tMin,
                config = backboneTestConfig(relayRole = HawkNetRelayRole.MINIMAL),
                clock = nowMs::get,
            )
            val engineForeign = MeshEngine(
                identity = idForeign,
                store = InMemoryMeshLocalStore(),
                transport = tForeign,
                config = backboneTestConfig(relayRole = HawkNetRelayRole.NORMAL),
                clock = nowMs::get,
            )

            try {
                val chForeign = engineForeign.joinChannel("team-7777-minimal", name = "7777")
                for (i in 1..25) {
                    chForeign.publish(
                        RecordTypes.MATCH_REPORT,
                        """{"i":$i}""",
                        uuid = "77770000-0000-0000-0000-${"%012d".format(i)}",
                    )
                }

                engineForeign.start()
                awaitUntil { tForeign.lastAdvertisedServiceData != null }
                engineMin.start()

                awaitUntil {
                    engineMin.stats.value.relayBufferRecordCount == 16 &&
                        engineMin.peers.value.all { !it.isSyncing }
                }
                delay(60L)
                assertEquals(
                    "MINIMAL Peer must cap foreign pulls at 16 records per Sync Session",
                    16,
                    engineMin.stats.value.relayBufferRecordCount,
                )
            } finally {
                engineMin.stop()
                engineForeign.stop()
            }
        }

        // Part B: BACKBONE Peer accepts > 512 KB (up to 1 MB per foreign Channel) with default RelayBufferConfig
        run {
            val bus = SimulatedMeshBus()
            val idBackbone = PeerIdentity.fromHex("ff000001")
            val idForeign = PeerIdentity.fromHex(findPeerIdWhere(initiator = idBackbone.peerIdHex, shouldInitiate = true))
            val tBackbone = bus.registerPeer(idBackbone.peerIdHex, address = "SIM:BB")
            val tForeign = bus.registerPeer(idForeign.peerIdHex, address = "SIM:FOREIGN")

            val engineBackbone = MeshEngine(
                identity = idBackbone,
                store = InMemoryMeshLocalStore(),
                transport = tBackbone,
                config = backboneTestConfig(relayRole = HawkNetRelayRole.BACKBONE),
                clock = nowMs::get,
            )
            val engineForeign = MeshEngine(
                identity = idForeign,
                store = InMemoryMeshLocalStore(),
                transport = tForeign,
                config = backboneTestConfig(relayRole = HawkNetRelayRole.NORMAL),
                clock = nowMs::get,
            )

            try {
                val chForeign = engineForeign.joinChannel("team-8888-backbone", name = "8888")
                // 30 records x ~22 KB = ~660 KB (> 512 KB NORMAL cap, < 1 MB BACKBONE cap)
                val pad = incompressiblePad(22_000)
                for (i in 1..30) {
                    chForeign.publish(
                        RecordTypes.MATCH_REPORT,
                        """{"i":$i,"pad":"$pad"}""",
                        uuid = "88880000-0000-0000-0000-${"%012d".format(i)}",
                    )
                }

                engineForeign.start()
                awaitUntil { tForeign.lastAdvertisedServiceData != null }
                engineBackbone.start()

                awaitUntil(timeoutMs = 10_000L) {
                    engineBackbone.stats.value.relayBufferRecordCount == 30
                }
                assertTrue(
                    "BACKBONE Relay Buffer (${engineBackbone.stats.value.relayBufferBytes} B) must exceed NORMAL 512 KB per-channel cap",
                    engineBackbone.stats.value.relayBufferBytes > RelayBufferConfig.DEFAULT_MAX_PER_CHANNEL_BYTES,
                )
                assertFalse(engineBackbone.stats.value.relayBufferBytes > RelayBufferConfig.BACKBONE_MAX_PER_CHANNEL_BYTES)
            } finally {
                engineBackbone.stop()
                engineForeign.stop()
            }
        }
    }

    private fun backboneTestConfig(
        relayRole: HawkNetRelayRole,
        relayBuffer: RelayBufferConfig = RelayBufferConfig(),
    ) = MeshEngineConfig(
        schedulerIntervalMs = 15L,
        stalePeerTimeoutMs = 120_000L,
        idleStalePeerTimeoutMs = 120_000L,
        syncRetryCooldownMs = 4_000L,
        digestDebounceMs = 10L,
        sessionTimeoutMs = 5_000L,
        relayBuffer = relayBuffer,
        relayRole = relayRole,
    )

    private fun findPeerIdWhere(
        initiator: String,
        shouldInitiate: Boolean,
        exclude: Set<String> = emptySet(),
    ): String {
        var n = 1
        while (true) {
            val candidate = "%08x".format(n++)
            if (candidate != initiator && candidate !in exclude &&
                HawkNetProtocol.shouldInitiate(initiator, candidate) == shouldInitiate
            ) {
                return candidate
            }
        }
    }

    private class MutableDevicePowerStateProvider(
        initial: DevicePowerState,
    ) : DevicePowerStateProvider {
        @Volatile
        private var state: DevicePowerState = initial
        @Volatile
        private var listener: ((DevicePowerState) -> Unit)? = null

        override fun currentState(): DevicePowerState = state

        override fun startObserving(onStateChanged: (DevicePowerState) -> Unit) {
            listener = onStateChanged
        }

        override fun stopObserving() {
            listener = null
        }

        fun update(next: DevicePowerState) {
            state = next
            listener?.invoke(next)
        }
    }
}
