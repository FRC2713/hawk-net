package org.frc2713.hawknet.relay.relay

import org.frc2713.hawknet.HawkNetRelayRole
import java.util.Locale

enum class RelayRunStatus {
    STOPPED,
    ACTIVE,
    PAUSED_LOW_BATTERY,
    PAUSED_BLUETOOTH_OFF,
    NEEDS_PERMISSIONS,
}

data class RelayPolicyInput(
    val userWantsRelay: Boolean,
    val hasBluetoothPermissions: Boolean,
    val isBluetoothEnabled: Boolean,
    val batteryPercent: Int?,
    val isCharging: Boolean,
    val batteryThresholdPercent: Int,
    val stationModeEnabled: Boolean,
)

data class RelayDecision(
    val shouldRunMesh: Boolean,
    val status: RelayRunStatus,
    val targetRole: HawkNetRelayRole,
)

object RelayPolicy {
    fun evaluate(input: RelayPolicyInput): RelayDecision {
        val targetRole = if (input.isCharging || input.stationModeEnabled) {
            HawkNetRelayRole.BACKBONE
        } else {
            HawkNetRelayRole.PREFERRED
        }

        if (!input.userWantsRelay) {
            return RelayDecision(
                shouldRunMesh = false,
                status = RelayRunStatus.STOPPED,
                targetRole = targetRole,
            )
        }

        if (!input.hasBluetoothPermissions) {
            return RelayDecision(
                shouldRunMesh = false,
                status = RelayRunStatus.NEEDS_PERMISSIONS,
                targetRole = targetRole,
            )
        }

        if (!input.isBluetoothEnabled) {
            return RelayDecision(
                shouldRunMesh = false,
                status = RelayRunStatus.PAUSED_BLUETOOTH_OFF,
                targetRole = targetRole,
            )
        }

        val belowBatteryThreshold = !input.isCharging &&
            input.batteryPercent != null &&
            input.batteryPercent < input.batteryThresholdPercent
        if (belowBatteryThreshold) {
            return RelayDecision(
                shouldRunMesh = false,
                status = RelayRunStatus.PAUSED_LOW_BATTERY,
                targetRole = targetRole,
            )
        }

        return RelayDecision(
            shouldRunMesh = true,
            status = RelayRunStatus.ACTIVE,
            targetRole = targetRole,
        )
    }
}

object RelayFormatters {
    fun formatBytes(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe < 1024L -> "$safe B"
            safe < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", safe / 1024.0)
            else -> String.format(Locale.US, "%.2f MB", safe / (1024.0 * 1024.0))
        }
    }

    fun formatDuration(totalSeconds: Long): String {
        val safe = totalSeconds.coerceAtLeast(0L)
        val hours = safe / 3600L
        val minutes = (safe % 3600L) / 60L
        val seconds = safe % 60L
        return when {
            hours > 0L -> "${hours}h ${minutes}m"
            minutes > 0L -> "${minutes}m"
            else -> "${seconds}s"
        }
    }

    fun rssiSignalBars(rssi: Int): Int = when {
        rssi >= -60 -> 4
        rssi >= -72 -> 3
        rssi >= -84 -> 2
        rssi >= -95 -> 1
        else -> 0
    }

    fun computeRelayedDelta(previousTotal: Long, currentTotal: Long): Long {
        if (currentTotal <= previousTotal) return 0L
        return currentTotal - previousTotal
    }

    fun buildNotificationText(nearbyPeers: Int, recordsRelayed: Long): String {
        val peerWord = if (nearbyPeers == 1) "Peer" else "Peers"
        val recordWord = if (recordsRelayed == 1L) "Record" else "Records"
        return "Relaying · $nearbyPeers $peerWord nearby · $recordsRelayed $recordWord passed"
    }
}
