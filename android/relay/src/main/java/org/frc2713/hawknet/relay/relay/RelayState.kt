package org.frc2713.hawknet.relay.relay

import org.frc2713.hawknet.HawkNetPeer
import org.frc2713.hawknet.RelayWillingness
import org.frc2713.hawknet.relay.data.RelayPreferences

data class RelayUiState(
    val runStatus: RelayRunStatus = RelayRunStatus.STOPPED,
    val userWantsRelay: Boolean = false,
    val peerIdHex: String = "",
    val nearbyPeers: List<HawkNetPeer> = emptyList(),
    val sessionRecordsRelayed: Long = 0L,
    val relayBufferRecordCount: Int = 0,
    val relayBufferBytes: Long = 0L,
    val localRelayWillingness: RelayWillingness = RelayWillingness.PREFERRED,
    val batteryPercent: Int? = null,
    val isCharging: Boolean = false,
    val isBluetoothEnabled: Boolean = true,
    val hasBluetoothPermissions: Boolean = false,
    val preferences: RelayPreferences = RelayPreferences(),
) {
    val isActivelyRelaying: Boolean
        get() = runStatus == RelayRunStatus.ACTIVE

    val isSyncingAnyPeer: Boolean
        get() = nearbyPeers.any { it.isSyncing }
}
