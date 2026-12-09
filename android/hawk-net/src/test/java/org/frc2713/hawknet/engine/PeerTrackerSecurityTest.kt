package org.frc2713.hawknet.engine

import org.frc2713.hawknet.RelayWillingness
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PeerTrackerSecurityTest {

    @Test
    fun peerTrackerBoundsPeerMapUnderRandomPeerIdFloodAndEvictsOldestNonSyncing() {
        val tracker = PeerTracker(localPeerIdHex = "00000001", maxPeers = 8)

        for (i in 1..8) {
            tracker.onAdvertisement(
                peerIdHex = "%08x".format(i + 10),
                address = "AA:BB:CC:DD:EE:%02X".format(i),
                rssi = -60,
                digestHex = "0000000000000001",
                willingness = RelayWillingness.NORMAL,
                localDigestHex = "ffffffffffffffff",
                nowMs = 1_000L + i * 100L,
            )
        }
        assertEquals(8, tracker.snapshot().size)

        // Mark oldest peer (11) as currently syncing; next flood entry must evict peer 12 instead
        val oldest = tracker["%08x".format(11)]!!
        oldest.isSyncing = true

        tracker.onAdvertisement(
            peerIdHex = "%08x".format(99),
            address = "AA:BB:CC:DD:EE:99",
            rssi = -55,
            digestHex = "0000000000000002",
            willingness = RelayWillingness.NORMAL,
            localDigestHex = "ffffffffffffffff",
            nowMs = 5_000L,
        )

        assertEquals(8, tracker.snapshot().size)
        assertNotNull("Syncing peer must not be evicted", tracker["%08x".format(11)])
        assertNull("Oldest non-syncing peer must be evicted", tracker["%08x".format(12)])
        assertNotNull("Newly discovered peer must be tracked", tracker["%08x".format(99)])
    }

    @Test
    fun digestFlipDoesNotResetConsecutiveFailuresAndRateLimitsCooldownResets() {
        val tracker = PeerTracker(
            localPeerIdHex = "00000001",
            digestResetCooldownMs = 10_000L,
        )
        val peerId = "000000aa"
        tracker.onAdvertisement(
            peerIdHex = peerId,
            address = "AA:00:00:00:00:01",
            rssi = -60,
            digestHex = "1111111111111111",
            willingness = RelayWillingness.NORMAL,
            localDigestHex = "0000000000000000",
            nowMs = 10_000L,
        )
        val peer = tracker[peerId]!!
        peer.linkHealth = peer.linkHealth.recordFailure().recordFailure().recordFailure()
        peer.lastSyncAttemptMs = 11_000L

        // First digest flip: allows one rate-limited cooldown reset, but does NOT reset consecutiveFailures
        val firstFlip = tracker.onAdvertisement(
            peerIdHex = peerId,
            address = "AA:00:00:00:00:01",
            rssi = -60,
            digestHex = "2222222222222222",
            willingness = RelayWillingness.NORMAL,
            localDigestHex = "0000000000000000",
            nowMs = 12_000L,
        )
        assertEquals(3, peer.linkHealth.consecutiveFailures)
        assertEquals(0L, peer.lastSyncAttemptMs)
        assertTrue(firstFlip.shouldWakeTrickle)

        // Rapid second flip within digestResetCooldownMs: must NOT reset lastSyncAttemptMs or wake Trickle
        peer.lastSyncAttemptMs = 12_500L
        val rapidFlip = tracker.onAdvertisement(
            peerIdHex = peerId,
            address = "AA:00:00:00:00:01",
            rssi = -60,
            digestHex = "3333333333333333",
            willingness = RelayWillingness.NORMAL,
            localDigestHex = "0000000000000000",
            nowMs = 15_000L,
        )
        assertEquals(3, peer.linkHealth.consecutiveFailures)
        assertEquals(12_500L, peer.lastSyncAttemptMs)
        assertFalse(rapidFlip.shouldWakeTrickle)
    }

    @Test
    fun advertisementDoesNotHijackAddressWhilePeerIsSyncing() {
        val tracker = PeerTracker(localPeerIdHex = "00000001")
        val peerId = "000000bb"
        tracker.onAdvertisement(
            peerIdHex = peerId,
            address = "REAL:ADDR",
            rssi = -60,
            digestHex = "1111111111111111",
            willingness = RelayWillingness.NORMAL,
            localDigestHex = "0000000000000000",
            nowMs = 1_000L,
        )
        val peer = tracker[peerId]!!
        peer.isSyncing = true

        tracker.onAdvertisement(
            peerIdHex = peerId,
            address = "SPOOF:ADDR",
            rssi = -40,
            digestHex = "1111111111111111",
            willingness = RelayWillingness.BACKBONE,
            localDigestHex = "0000000000000000",
            nowMs = 2_000L,
        )
        assertEquals("REAL:ADDR", peer.address)
    }
}
