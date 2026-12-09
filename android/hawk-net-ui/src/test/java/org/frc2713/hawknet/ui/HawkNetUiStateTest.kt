package org.frc2713.hawknet.ui

import org.frc2713.hawknet.HawkNetErrorReason
import org.frc2713.hawknet.HawkNetPeer
import org.frc2713.hawknet.HawkNetRadioMode
import org.frc2713.hawknet.HawkNetState
import org.frc2713.hawknet.HawkNetStats
import org.frc2713.hawknet.RelayWillingness
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HawkNetUiStateTest {

    private fun peer(
        peerIdHex: String = "01020304",
        isInSync: Boolean = false,
        isSyncing: Boolean = false,
    ) = HawkNetPeer(
        peerIdHex = peerIdHex,
        address = "00:11:22:33:44:55",
        rssi = -62,
        digestHex = "abcdef01234567",
        isInSync = isInSync,
        isSyncing = isSyncing,
        weInitiate = true,
        lastSeenMs = 1_000L,
    )

    @Test
    fun `derives STOPPED status when Mesh is not running`() {
        val state = HawkNetUiFormatter.deriveBadgeState(
            isRunning = false,
            stats = HawkNetStats(nearbyPeersTotal = 3, nearbySameChannelPeers = 2),
            peers = listOf(peer(isSyncing = true)),
        )

        assertEquals(HawkNetBadgeStatus.STOPPED, state.status)
        assertEquals("Mesh Off", state.label)
        assertFalse(state.isSyncing)
    }

    @Test
    fun `derives SCANNING status when running with zero nearby Peers`() {
        val state = HawkNetUiFormatter.deriveBadgeState(
            isRunning = true,
            stats = HawkNetStats(nearbyPeersTotal = 0, nearbySameChannelPeers = 0),
            peers = emptyList(),
        )

        assertEquals(HawkNetBadgeStatus.SCANNING, state.status)
        assertEquals("Scanning", state.label)
        assertEquals(0, state.peerCount)
        assertFalse(state.isSyncing)
    }

    @Test
    fun `derives ACTIVE status with singular and plural Peer labels`() {
        val onePeer = HawkNetUiFormatter.deriveBadgeState(
            isRunning = true,
            stats = HawkNetStats(nearbyPeersTotal = 1, nearbySameChannelPeers = 1),
            peers = listOf(peer(isInSync = true)),
        )
        assertEquals(HawkNetBadgeStatus.ACTIVE, onePeer.status)
        assertEquals("Mesh · 1 peer", onePeer.label)
        assertEquals(1, onePeer.sameChannelPeerCount)

        val threePeers = HawkNetUiFormatter.deriveBadgeState(
            isRunning = true,
            stats = HawkNetStats(nearbyPeersTotal = 3, nearbySameChannelPeers = 2),
            peers = listOf(peer(isInSync = true)),
        )
        assertEquals(HawkNetBadgeStatus.ACTIVE, threePeers.status)
        assertEquals("Mesh · 3 peers", threePeers.label)
        assertEquals(2, threePeers.sameChannelPeerCount)
    }

    @Test
    fun `derives SYNCING status when any Peer is actively syncing`() {
        val state = HawkNetUiFormatter.deriveBadgeState(
            isRunning = true,
            stats = HawkNetStats(nearbyPeersTotal = 2, nearbySameChannelPeers = 1),
            peers = listOf(peer(peerIdHex = "01020304", isSyncing = true)),
        )

        assertEquals(HawkNetBadgeStatus.SYNCING, state.status)
        assertEquals("Syncing · 2 peers", state.label)
        assertTrue(state.isSyncing)
    }

    @Test
    fun `formats byte counts and clamps Relay Buffer fraction`() {
        assertEquals("0 B", HawkNetUiFormatter.formatBytes(0L))
        assertEquals("512 B", HawkNetUiFormatter.formatBytes(512L))
        assertEquals("1.5 KB", HawkNetUiFormatter.formatBytes(1536L))
        assertEquals("2.0 MB", HawkNetUiFormatter.formatBytes(2L * 1024L * 1024L))

        assertEquals(0f, HawkNetUiFormatter.relayBufferFraction(0L, 4L * 1024L * 1024L), 0.0001f)
        assertEquals(0.5f, HawkNetUiFormatter.relayBufferFraction(2L * 1024L * 1024L, 4L * 1024L * 1024L), 0.0001f)
        assertEquals(1f, HawkNetUiFormatter.relayBufferFraction(8L * 1024L * 1024L, 4L * 1024L * 1024L), 0.0001f)
    }

    @Test
    fun `formats Peer sync status labels`() {
        assertEquals("Syncing", HawkNetUiFormatter.peerStatusLabel(peer(isSyncing = true, isInSync = false)))
        assertEquals("In Sync", HawkNetUiFormatter.peerStatusLabel(peer(isSyncing = false, isInSync = true)))
        assertEquals("Needs Sync", HawkNetUiFormatter.peerStatusLabel(peer(isSyncing = false, isInSync = false)))
    }

    @Test
    fun `formats HawkNetRadioMode labels and details for inspector`() {
        assertEquals("Active", HawkNetUiFormatter.radioModeLabel(HawkNetRadioMode.ACTIVE))
        assertEquals("Quiet", HawkNetUiFormatter.radioModeLabel(HawkNetRadioMode.QUIET))
        assertEquals("Idle", HawkNetUiFormatter.radioModeLabel(HawkNetRadioMode.IDLE))

        assertTrue(HawkNetUiFormatter.radioModeDetail(HawkNetRadioMode.ACTIVE).contains("100 ms"))
        assertTrue(HawkNetUiFormatter.radioModeDetail(HawkNetRadioMode.QUIET).contains("250 ms"))
        assertTrue(HawkNetUiFormatter.radioModeDetail(HawkNetRadioMode.IDLE).contains("1000 ms"))
    }

    @Test
    fun `formats RelayWillingness labels, details, and peer badges for inspector`() {
        assertEquals("Minimal", HawkNetUiFormatter.relayWillingnessLabel(RelayWillingness.MINIMAL))
        assertEquals("Normal", HawkNetUiFormatter.relayWillingnessLabel(RelayWillingness.NORMAL))
        assertEquals("Preferred", HawkNetUiFormatter.relayWillingnessLabel(RelayWillingness.PREFERRED))
        assertEquals("Backbone", HawkNetUiFormatter.relayWillingnessLabel(RelayWillingness.BACKBONE))

        assertTrue(HawkNetUiFormatter.relayWillingnessDetail(RelayWillingness.MINIMAL).isNotBlank())
        assertTrue(HawkNetUiFormatter.relayWillingnessDetail(RelayWillingness.NORMAL).isNotBlank())
        assertTrue(HawkNetUiFormatter.relayWillingnessDetail(RelayWillingness.PREFERRED).isNotBlank())
        assertTrue(HawkNetUiFormatter.relayWillingnessDetail(RelayWillingness.BACKBONE).contains("16 MB"))

        assertEquals("Backbone", HawkNetUiFormatter.relayWillingnessBadgeLabel(RelayWillingness.BACKBONE))
        assertEquals("Preferred", HawkNetUiFormatter.relayWillingnessBadgeLabel(RelayWillingness.PREFERRED))
        assertEquals("Minimal", HawkNetUiFormatter.relayWillingnessBadgeLabel(RelayWillingness.MINIMAL))
        assertNull(HawkNetUiFormatter.relayWillingnessBadgeLabel(RelayWillingness.NORMAL))

        assertEquals(RelayWillingnessBadge("Backbone", 0xFF6C5CE7), HawkNetUiFormatter.relayWillingnessBadge(RelayWillingness.BACKBONE))
        assertEquals(RelayWillingnessBadge("Preferred", 0xFF0984E3), HawkNetUiFormatter.relayWillingnessBadge(RelayWillingness.PREFERRED))
        assertEquals(RelayWillingnessBadge("Minimal", 0xFF636E72), HawkNetUiFormatter.relayWillingnessBadge(RelayWillingness.MINIMAL))
        assertNull(HawkNetUiFormatter.relayWillingnessBadge(RelayWillingness.NORMAL))
    }

    @Test
    fun `derives ERROR status with reason-specific labels when Mesh state is Error`() {
        val btOff = HawkNetUiFormatter.deriveBadgeState(
            isRunning = false,
            stats = HawkNetStats(),
            state = HawkNetState.Error(HawkNetErrorReason.BLUETOOTH_DISABLED, "Bluetooth is turned off"),
        )
        assertEquals(HawkNetBadgeStatus.ERROR, btOff.status)
        assertEquals("BT Off", btOff.label)
        assertFalse(btOff.isSyncing)

        val missingPerms = HawkNetUiFormatter.deriveBadgeState(
            isRunning = false,
            stats = HawkNetStats(),
            state = HawkNetState.Error(HawkNetErrorReason.MISSING_PERMISSIONS, "Missing permissions"),
        )
        assertEquals(HawkNetBadgeStatus.ERROR, missingPerms.status)
        assertEquals("Permissions", missingPerms.label)

        val unsupported = HawkNetUiFormatter.deriveBadgeState(
            isRunning = false,
            stats = HawkNetStats(),
            state = HawkNetState.Error(HawkNetErrorReason.BLE_UNSUPPORTED, "No BLE"),
        )
        assertEquals(HawkNetBadgeStatus.ERROR, unsupported.status)
        assertEquals("No BLE", unsupported.label)

        val gattFailed = HawkNetUiFormatter.deriveBadgeState(
            isRunning = false,
            stats = HawkNetStats(),
            state = HawkNetState.Error(HawkNetErrorReason.GATT_SERVER_FAILED, "GATT failed"),
        )
        assertEquals(HawkNetBadgeStatus.ERROR, gattFailed.status)
        assertEquals("BLE Error", gattFailed.label)

        val closed = HawkNetUiFormatter.deriveBadgeState(
            isRunning = false,
            stats = HawkNetStats(),
            state = HawkNetState.Error(HawkNetErrorReason.CLIENT_CLOSED, "Closed"),
        )
        assertEquals(HawkNetBadgeStatus.ERROR, closed.status)
        assertEquals("Mesh Closed", closed.label)
    }
}
