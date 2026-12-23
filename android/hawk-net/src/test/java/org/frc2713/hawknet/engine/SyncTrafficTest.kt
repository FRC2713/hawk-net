package org.frc2713.hawknet.engine

import org.frc2713.hawknet.RelayWillingness
import org.frc2713.hawknet.protocol.HawkNetProtocol
import org.junit.Assert.*
import org.junit.Test

class SyncTrafficTest {
    @Test
    fun relayBurstsAreBoundedButMemberSyncIsNeverDeferred() {
        val local = "00000001"
        val remote = (2..100).map { "%08x".format(it) }.first { HawkNetProtocol.shouldInitiate(local, it) }
        val tracker = PeerTracker(local)
        fun advertise(digest: String, now: Long) {
            tracker.onAdvertisement(remote, "addr", -60, digest, RelayWillingness.NORMAL, "ours", now)
        }
        fun eligible(now: Long) = tracker.syncCandidates(
            "ours", setOf("team"), RelayWillingness.NORMAL, MeshEngineConfig(routing = RoutingOptions(coalesceSync = true)), now,
        ).isNotEmpty()
        advertise("old", 1000)
        val peer = tracker[remote]!!
        assertTrue(eligible(1000))
        peer.lastCompletedMs = 1000
        tracker.onLocalRecordsReceived()
        tracker.onLocalDigestChanged("ours", 1500)
        advertise("new", 2000)
        assertFalse(eligible(30999))
        assertTrue(eligible(31000))
        peer.lastCompletedMs = 31000
        peer.remoteSubscribedChannelIds = setOf("team")
        assertTrue(eligible(31001))
    }
}
