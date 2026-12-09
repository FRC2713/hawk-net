package org.frc2713.hawknet.ui

import org.frc2713.hawknet.HawkNetErrorReason
import org.frc2713.hawknet.HawkNetPeer
import org.frc2713.hawknet.HawkNetRadioMode
import org.frc2713.hawknet.HawkNetState
import org.frc2713.hawknet.HawkNetStats
import org.frc2713.hawknet.RelayBufferConfig
import org.frc2713.hawknet.RelayWillingness
import java.util.Locale

/**
 * High-level Mesh status displayed by [HawkNetStatusBadge].
 */
enum class HawkNetBadgeStatus {
    STOPPED,
    ERROR,
    SCANNING,
    ACTIVE,
    SYNCING,
}

/**
 * Pure presentation state derived from [HawkNetClient] flows for [HawkNetStatusBadge].
 */
data class HawkNetStatusUiState(
    val status: HawkNetBadgeStatus,
    val label: String,
    val peerCount: Int,
    val sameChannelPeerCount: Int,
    val isSyncing: Boolean,
)

/**
 * Presentation metadata for displaying a non-default [RelayWillingness] pill badge on a Peer row.
 */
data class RelayWillingnessBadge(
    val label: String,
    val colorArgb: Long,
)

/**
 * Pure-JVM presentation formatters for HawkNet UI components.
 */
object HawkNetUiFormatter {

    fun deriveBadgeState(
        isRunning: Boolean,
        stats: HawkNetStats,
        peers: List<HawkNetPeer> = emptyList(),
        state: HawkNetState? = null,
    ): HawkNetStatusUiState {
        if (state is HawkNetState.Error) {
            return HawkNetStatusUiState(
                status = HawkNetBadgeStatus.ERROR,
                label = errorReasonLabel(state.reason),
                peerCount = 0,
                sameChannelPeerCount = 0,
                isSyncing = false,
            )
        }
        if (!isRunning) {
            return HawkNetStatusUiState(
                status = HawkNetBadgeStatus.STOPPED,
                label = "Mesh Off",
                peerCount = 0,
                sameChannelPeerCount = 0,
                isSyncing = false,
            )
        }

        val peerCount = maxOf(stats.nearbyPeersTotal, peers.size)
        val sameChannelCount = stats.nearbySameChannelPeers
        val isSyncing = peers.any { it.isSyncing }

        return when {
            isSyncing -> HawkNetStatusUiState(
                status = HawkNetBadgeStatus.SYNCING,
                label = if (peerCount > 0) "Syncing · ${formatPeerCount(peerCount)}" else "Syncing",
                peerCount = peerCount,
                sameChannelPeerCount = sameChannelCount,
                isSyncing = true,
            )

            peerCount > 0 -> HawkNetStatusUiState(
                status = HawkNetBadgeStatus.ACTIVE,
                label = "Mesh · ${formatPeerCount(peerCount)}",
                peerCount = peerCount,
                sameChannelPeerCount = sameChannelCount,
                isSyncing = false,
            )

            else -> HawkNetStatusUiState(
                status = HawkNetBadgeStatus.SCANNING,
                label = "Scanning",
                peerCount = 0,
                sameChannelPeerCount = 0,
                isSyncing = false,
            )
        }
    }

    fun errorReasonLabel(reason: HawkNetErrorReason): String = when (reason) {
        HawkNetErrorReason.MISSING_PERMISSIONS -> "Permissions"
        HawkNetErrorReason.BLUETOOTH_DISABLED -> "BT Off"
        HawkNetErrorReason.BLE_UNSUPPORTED -> "No BLE"
        HawkNetErrorReason.GATT_SERVER_FAILED -> "BLE Error"
        HawkNetErrorReason.CLIENT_CLOSED -> "Mesh Closed"
    }

    fun formatPeerCount(count: Int): String = if (count == 1) "1 peer" else "$count peers"

    fun formatBytes(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", safe / (1024.0 * 1024.0))
            safe >= 1024L -> String.format(Locale.US, "%.1f KB", safe / 1024.0)
            else -> "$safe B"
        }
    }

    fun relayBufferFraction(
        relayBufferBytes: Long,
        maxBytes: Long = RelayBufferConfig.DEFAULT_MAX_TOTAL_BYTES,
    ): Float {
        if (maxBytes <= 0L) return 0f
        return (relayBufferBytes.toFloat() / maxBytes.toFloat()).coerceIn(0f, 1f)
    }

    fun peerStatusLabel(peer: HawkNetPeer): String = when {
        peer.isSyncing -> "Syncing"
        peer.isInSync -> "In Sync"
        else -> "Needs Sync"
    }

    fun radioModeLabel(mode: HawkNetRadioMode): String = when (mode) {
        HawkNetRadioMode.ACTIVE -> "Active"
        HawkNetRadioMode.QUIET -> "Quiet"
        HawkNetRadioMode.IDLE -> "Idle"
    }

    fun radioModeDetail(mode: HawkNetRadioMode): String = when (mode) {
        HawkNetRadioMode.ACTIVE -> "100 ms adv · Low-latency scan"
        HawkNetRadioMode.QUIET -> "250 ms adv · Low-latency scan"
        HawkNetRadioMode.IDLE -> "1000 ms adv · Balanced scan"
    }

    fun relayWillingnessLabel(willingness: RelayWillingness): String = when (willingness) {
        RelayWillingness.MINIMAL -> "Minimal"
        RelayWillingness.NORMAL -> "Normal"
        RelayWillingness.PREFERRED -> "Preferred"
        RelayWillingness.BACKBONE -> "Backbone"
    }

    fun relayWillingnessDetail(willingness: RelayWillingness): String = when (willingness) {
        RelayWillingness.MINIMAL -> "Low battery · 16 foreign/sync"
        RelayWillingness.NORMAL -> "Standard battery relay"
        RelayWillingness.PREFERRED -> "Charging / service · Preferred"
        RelayWillingness.BACKBONE -> "Dedicated Backbone · 16 MB buffer"
    }

    fun relayWillingnessBadge(willingness: RelayWillingness): RelayWillingnessBadge? = when (willingness) {
        RelayWillingness.BACKBONE -> RelayWillingnessBadge(label = "Backbone", colorArgb = 0xFF6C5CE7)
        RelayWillingness.PREFERRED -> RelayWillingnessBadge(label = "Preferred", colorArgb = 0xFF0984E3)
        RelayWillingness.MINIMAL -> RelayWillingnessBadge(label = "Minimal", colorArgb = 0xFF636E72)
        RelayWillingness.NORMAL -> null
    }

    fun relayWillingnessBadgeLabel(willingness: RelayWillingness): String? =
        relayWillingnessBadge(willingness)?.label
}
