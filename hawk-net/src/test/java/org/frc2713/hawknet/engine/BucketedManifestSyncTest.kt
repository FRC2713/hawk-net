package org.frc2713.hawknet.engine

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.frc2713.hawknet.RecordTypes
import org.frc2713.hawknet.RelayBufferConfig
import org.frc2713.hawknet.protocol.FrameCodec
import org.frc2713.hawknet.protocol.HawkNetMessage
import org.frc2713.hawknet.protocol.HawkNetProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

class BucketedManifestSyncTest {

    @Test
    fun smallChannelUsesInlineModeAndSkipsRound2Completely() = runBlocking {
        val nowMs = AtomicLong(1_000_000L)
        val bus = SimulatedMeshBus()

        val idA = PeerIdentity.fromHex("00000001")
        val idB = PeerIdentity.fromHex("00000002")
        val tA = bus.registerPeer(idA.peerIdHex, address = "SIM:A")
        val tB = bus.registerPeer(idB.peerIdHex, address = "SIM:B")

        val engineA = MeshEngine(idA, InMemoryMeshLocalStore(), tA, config = fastTestConfig(), clock = nowMs::get)
        val engineB = MeshEngine(idB, InMemoryMeshLocalStore(), tB, config = fastTestConfig(), clock = nowMs::get)

        try {
            val chA = engineA.joinChannel("team-2713-small", name = "2713")
            val chB = engineB.joinChannel("team-2713-small", name = "2713")

            // Exactly 32 records (the inline threshold) on Peer A
            repeat(HawkNetProtocol.MANIFEST_INLINE_THRESHOLD) { idx ->
                nowMs.addAndGet(10L)
                chA.publish(
                    RecordTypes.MATCH_REPORT,
                    """{"match":${idx + 1}}""",
                    uuid = "11111111-0000-0000-0000-${"%012d".format(idx + 1)}",
                )
            }

            engineA.start()
            engineB.start()

            awaitUntil { chB.observeRecords().first().size == HawkNetProtocol.MANIFEST_INLINE_THRESHOLD }
            awaitUntil { engineA.localDigestHex.value == engineB.localDigestHex.value }
            delay(50L)

            assertEquals(
                "Small channel (<= 32) must send zero FRAME_BUCKET_REQ frames",
                0,
                bus.frameCountsByType[HawkNetProtocol.FRAME_BUCKET_REQ] ?: 0,
            )
            assertEquals(
                "Small channel (<= 32) must send zero FRAME_BUCKET_UUIDS frames",
                0,
                bus.frameCountsByType[HawkNetProtocol.FRAME_BUCKET_UUIDS] ?: 0,
            )
            val manifests = bus.decodedMessages.filterIsInstance<HawkNetMessage.Manifest>()
            assertTrue("Expected Manifest messages to be exchanged", manifests.isNotEmpty())
            assertTrue(
                "All channels in small manifest must be inline",
                manifests.all { msg -> msg.channels.none { it.isBucketed } },
            )
        } finally {
            engineA.stop()
            engineB.stop()
        }
    }

    @Test
    fun largeMatchingChannelSkipsRound2ViaChannelDigest() = runBlocking {
        val nowMs = AtomicLong(2_000_000L)
        val bus = SimulatedMeshBus()

        val idA = PeerIdentity.fromHex("00000001")
        val idB = PeerIdentity.fromHex("00000002")
        val tA = bus.registerPeer(idA.peerIdHex, address = "SIM:A")
        val tB = bus.registerPeer(idB.peerIdHex, address = "SIM:B")

        val engineA = MeshEngine(idA, InMemoryMeshLocalStore(), tA, config = fastTestConfig(), clock = nowMs::get)
        val engineB = MeshEngine(idB, InMemoryMeshLocalStore(), tB, config = fastTestConfig(), clock = nowMs::get)

        try {
            val largeA = engineA.joinChannel("team-2713-large-match", name = "2713 Large")
            val largeB = engineB.joinChannel("team-2713-large-match", name = "2713 Large")
            val smallA = engineA.joinChannel("team-2713-small-delta", name = "2713 Small")
            val smallB = engineB.joinChannel("team-2713-small-delta", name = "2713 Small")

            // Populate 200 records on largeA and sync them to largeB first
            repeat(200) { idx ->
                nowMs.addAndGet(10L)
                largeA.publish(
                    RecordTypes.MATCH_REPORT,
                    """{"m":${idx + 1}}""",
                    uuid = "22222222-0000-0000-0000-${"%012d".format(idx + 1)}",
                )
            }

            engineA.start()
            engineB.start()
            awaitUntil(timeoutMs = 10_000L) {
                largeB.observeRecords().first().size == 200 &&
                    engineA.localDigestHex.value == engineB.localDigestHex.value
            }

            // Reset telemetry and add 1 record to the SMALL channel only so a Sync Session runs
            // while the 200-record large channel already matches on channelDigest.
            bus.resetTelemetry()
            nowMs.addAndGet(10L)
            val deltaRec = smallA.publish(
                RecordTypes.MATCH_REPORT,
                """{"delta":true}""",
                uuid = "33333333-0000-0000-0000-000000000001",
            )

            awaitUntil { smallB.observeRecords().first().any { it.uuid == deltaRec.uuid } }
            awaitUntil { engineA.localDigestHex.value == engineB.localDigestHex.value }
            delay(50L)

            assertEquals(
                "Matching 200-record channel must skip Round 2 (zero FRAME_BUCKET_REQ)",
                0,
                bus.frameCountsByType[HawkNetProtocol.FRAME_BUCKET_REQ] ?: 0,
            )
            assertEquals(
                "Matching 200-record channel must skip Round 2 (zero FRAME_BUCKET_UUIDS)",
                0,
                bus.frameCountsByType[HawkNetProtocol.FRAME_BUCKET_UUIDS] ?: 0,
            )
            val manifests = bus.decodedMessages.filterIsInstance<HawkNetMessage.Manifest>()
            assertTrue(
                "Large channel must be sent in bucketed mode",
                manifests.any { msg ->
                    msg.channels.any { it.channelIdHex == largeA.channelIdHex && it.isBucketed }
                },
            )
        } finally {
            engineA.stop()
            engineB.stop()
        }
    }

    @Test
    fun largeChannelSingleNewRecordExchangesOnlyOneBucketWithMajorWireByteSavings() = runBlocking {
        val nowMs = AtomicLong(3_000_000L)
        val bus = SimulatedMeshBus()

        val idA = PeerIdentity.fromHex("00000001")
        val idB = PeerIdentity.fromHex("00000002")
        val tA = bus.registerPeer(idA.peerIdHex, address = "SIM:A")
        val tB = bus.registerPeer(idB.peerIdHex, address = "SIM:B")

        val engineA = MeshEngine(idA, InMemoryMeshLocalStore(), tA, config = fastTestConfig(), clock = nowMs::get)
        val engineB = MeshEngine(idB, InMemoryMeshLocalStore(), tB, config = fastTestConfig(), clock = nowMs::get)

        try {
            val chA = engineA.joinChannel("team-2713-day3", name = "2713 Day 3")
            val chB = engineB.joinChannel("team-2713-day3", name = "2713 Day 3")

            val initialCount = 240
            val allUuids = ArrayList<String>(initialCount + 1)
            repeat(initialCount) { idx ->
                nowMs.addAndGet(10L)
                val uuid = "44444444-0000-0000-0000-${"%012d".format(idx + 1)}"
                allUuids.add(uuid)
                chA.publish(RecordTypes.MATCH_REPORT, """{"m":${idx + 1}}""", uuid = uuid)
            }

            engineA.start()
            engineB.start()
            awaitUntil(timeoutMs = 10_000L) {
                chB.observeRecords().first().size == initialCount &&
                    engineA.localDigestHex.value == engineB.localDigestHex.value
            }

            // Reset telemetry, then publish a single new match report on Peer A
            bus.resetTelemetry()
            nowMs.addAndGet(10L)
            val newUuid = "44444444-0000-0000-0000-000000000241"
            allUuids.add(newUuid)
            chA.publish(RecordTypes.MATCH_REPORT, """{"m":241}""", uuid = newUuid)

            awaitUntil(timeoutMs = 5_000L) {
                chB.observeRecords().first().size == initialCount + 1 &&
                    engineA.localDigestHex.value == engineB.localDigestHex.value
            }
            delay(50L)

            val bucketReqs = bus.decodedMessages.filterIsInstance<HawkNetMessage.BucketReq>()
            val bucketUuids = bus.decodedMessages.filterIsInstance<HawkNetMessage.BucketUuids>()
            assertTrue("Expected Round 2 BucketReq for single-record delta", bucketReqs.isNotEmpty())
            assertTrue("Expected Round 2 BucketUuids for single-record delta", bucketUuids.isNotEmpty())

            val expectedBucketBit = 1 shl HawkNetProtocol.bucketForUuid(newUuid)
            for (req in bucketReqs) {
                val entry = req.requests.single { it.channelIdHex == chA.channelIdHex }
                assertEquals(
                    "Only the single differing bucket must be requested",
                    expectedBucketBit,
                    entry.bucketBitmask,
                )
            }

            val maxReturnedUuids = bucketUuids.maxOf { msg -> msg.channels.sumOf { it.uuids.size } }
            assertTrue(
                "Single bucket should carry ~1/16th of 241 UUIDs, got $maxReturnedUuids",
                maxReturnedUuids in 1..40,
            )

            // Compare actual reconciliation wire bytes (MANIFEST + BUCKET_REQ + BUCKET_UUIDS)
            // against what two flat 241-UUID manifests would have cost on the wire.
            val bucketedReconBytes =
                (bus.wireBytesByFrameType[HawkNetProtocol.FRAME_MANIFEST] ?: 0L) +
                    (bus.wireBytesByFrameType[HawkNetProtocol.FRAME_BUCKET_REQ] ?: 0L) +
                    (bus.wireBytesByFrameType[HawkNetProtocol.FRAME_BUCKET_UUIDS] ?: 0L)
            val simulatedFlatManifest = org.frc2713.hawknet.protocol.ChannelManifest.fromUuids(
                channelIdHex = chA.channelIdHex,
                isSubscribed = true,
                uuids = allUuids,
                inlineThreshold = Int.MAX_VALUE,
            )
            val twoFlatManifestBytes = 2L * FrameCodec.encode(
                HawkNetMessage.Manifest(listOf(simulatedFlatManifest)),
                transferId = 1,
                mtu = HawkNetProtocol.REQUESTED_MTU,
            ).sumOf { it.size.toLong() }

            assertTrue(
                "Bucketed reconciliation ($bucketedReconBytes B) must be much smaller than flat manifests ($twoFlatManifestBytes B)",
                bucketedReconBytes < twoFlatManifestBytes / 2,
            )
        } finally {
            engineA.stop()
            engineB.stop()
        }
    }

    @Test
    fun brandNewPeerSyncingLargeChannelRequestsAllBucketsForSubscribedAndCapsForeignRelayBuffer() = runBlocking {
        val nowMs = AtomicLong(4_000_000L)
        val bus = SimulatedMeshBus()

        val idSource = PeerIdentity.fromHex("00000001")
        val idSub = PeerIdentity.fromHex("00000002")
        val idRelay = PeerIdentity.fromHex("000000ff")

        val tSource = bus.registerPeer(idSource.peerIdHex, address = "SIM:SRC")
        val tSub = bus.registerPeer(idSub.peerIdHex, address = "SIM:SUB")
        val tRelay = bus.registerPeer(idRelay.peerIdHex, address = "SIM:REL")

        // Isolate Source <-> Sub first, then Source <-> Relay
        bus.setLink(tSource.address, tSub.address, rssi = -50)

        val storeRelay = InMemoryMeshLocalStore()
        val engineSource = MeshEngine(idSource, InMemoryMeshLocalStore(), tSource, config = fastTestConfig(), clock = nowMs::get)
        val engineSub = MeshEngine(idSub, InMemoryMeshLocalStore(), tSub, config = fastTestConfig(), clock = nowMs::get)
        val engineRelay = MeshEngine(idRelay, storeRelay, tRelay, config = fastTestConfig(), clock = nowMs::get)

        try {
            val chSource = engineSource.joinChannel("team-2713-fresh", name = "2713 Fresh")
            val chSub = engineSub.joinChannel("team-2713-fresh", name = "2713 Fresh")

            val publishedUuids = (1..200).map { idx ->
                nowMs.addAndGet(10L)
                chSource.publish(
                    RecordTypes.MATCH_REPORT,
                    """{"seq":$idx}""",
                    uuid = "55555555-0000-0000-0000-${"%012d".format(idx)}",
                ).uuid
            }

            engineSource.start()
            engineSub.start()

            // 1. Brand-new Subscribed Peer (0 local vs 200 remote) requests 0xFFFF and gets all 200
            awaitUntil(timeoutMs = 10_000L) { chSub.observeRecords().first().size == 200 }
            val subBucketReqs = bus.decodedMessages.filterIsInstance<HawkNetMessage.BucketReq>()
            assertTrue(
                "Brand-new subscribed Peer must request 0xFFFF for remote bucketed channel",
                subBucketReqs.any { msg ->
                    msg.requests.any {
                        it.channelIdHex == chSource.channelIdHex &&
                            it.bucketBitmask == HawkNetProtocol.ALL_BUCKETS_MASK
                    }
                },
            )
            assertEquals(publishedUuids.toSet(), chSub.observeRecords().first().map { it.uuid }.toSet())

            // 2. Brand-new foreign Relay Buffer Peer (0 local vs 200 remote) requests 0xFFFF and pulls 64 newest
            bus.resetTelemetry()
            bus.setLink(tSource.address, tRelay.address, rssi = -50)
            engineRelay.start()

            awaitUntil(timeoutMs = 10_000L) {
                storeRelay.getRelayBufferEnvelopes().size == RelayBufferConfig.DEFAULT_MAX_FOREIGN_PULL_PER_SESSION
            }
            val relayBucketReqs = bus.decodedMessages.filterIsInstance<HawkNetMessage.BucketReq>()
            assertTrue(
                "Brand-new foreign Relay Peer must request 0xFFFF for remote bucketed channel",
                relayBucketReqs.any { msg ->
                    msg.requests.any {
                        it.channelIdHex == chSource.channelIdHex &&
                            it.bucketBitmask == HawkNetProtocol.ALL_BUCKETS_MASK
                    }
                },
            )
            assertEquals(
                "Foreign Relay Buffer must pull the 64 newest records",
                publishedUuids.takeLast(RelayBufferConfig.DEFAULT_MAX_FOREIGN_PULL_PER_SESSION).toSet(),
                storeRelay.getRelayBufferEnvelopes().map { it.uuid }.toSet(),
            )
        } finally {
            engineSource.stop()
            engineSub.stop()
            engineRelay.stop()
        }
    }

    @Test
    fun asymmetricInlinePeerAndBucketedPeerConvergeBidirectionally() = runBlocking {
        val nowMs = AtomicLong(5_000_000L)
        val bus = SimulatedMeshBus()

        val idLarge = PeerIdentity.fromHex("00000001")
        val idSmall = PeerIdentity.fromHex("00000002")
        val tLarge = bus.registerPeer(idLarge.peerIdHex, address = "SIM:LRG")
        val tSmall = bus.registerPeer(idSmall.peerIdHex, address = "SIM:SML")

        val engineLarge = MeshEngine(idLarge, InMemoryMeshLocalStore(), tLarge, config = fastTestConfig(), clock = nowMs::get)
        val engineSmall = MeshEngine(idSmall, InMemoryMeshLocalStore(), tSmall, config = fastTestConfig(), clock = nowMs::get)

        try {
            val chLarge = engineLarge.joinChannel("team-2713-asym", name = "2713 Asym")
            val chSmall = engineSmall.joinChannel("team-2713-asym", name = "2713 Asym")

            // Large Peer has 80 records (bucketed), Small Peer has 5 unique records (inline)
            repeat(80) { idx ->
                nowMs.addAndGet(10L)
                chLarge.publish(
                    RecordTypes.MATCH_REPORT,
                    """{"from":"large","seq":${idx + 1}}""",
                    uuid = "66666666-0000-0000-0000-${"%012d".format(idx + 1)}",
                )
            }
            repeat(5) { idx ->
                nowMs.addAndGet(10L)
                chSmall.publish(
                    RecordTypes.MATCH_REPORT,
                    """{"from":"small","seq":${idx + 1}}""",
                    uuid = "77777777-0000-0000-0000-${"%012d".format(idx + 1)}",
                )
            }

            engineLarge.start()
            engineSmall.start()

            awaitUntil(timeoutMs = 10_000L) {
                chLarge.observeRecords().first().size == 85 &&
                    chSmall.observeRecords().first().size == 85 &&
                    engineLarge.localDigestHex.value == engineSmall.localDigestHex.value
            }
        } finally {
            engineLarge.stop()
            engineSmall.stop()
        }
    }

    private fun fastTestConfig(relayBuffer: RelayBufferConfig = RelayBufferConfig()) = MeshEngineConfig(
        schedulerIntervalMs = 15L,
        stalePeerTimeoutMs = 5_000L,
        syncRetryCooldownMs = 40L,
        digestDebounceMs = 10L,
        sessionTimeoutMs = 10_000L,
        relayBuffer = relayBuffer,
    )
}
