package org.frc2713.hawknet.relay.relay

import org.frc2713.hawknet.HawkNetRelayRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RelayPolicyTest {

    @Test
    fun stoppedWhenUserDoesNotWantRelay() {
        val decision = RelayPolicy.evaluate(baseInput(userWantsRelay = false))
        assertFalse(decision.shouldRunMesh)
        assertEquals(RelayRunStatus.STOPPED, decision.status)
    }

    @Test
    fun needsPermissionsWhenBluetoothPermissionsMissing() {
        val decision = RelayPolicy.evaluate(baseInput(hasBluetoothPermissions = false))
        assertFalse(decision.shouldRunMesh)
        assertEquals(RelayRunStatus.NEEDS_PERMISSIONS, decision.status)
    }

    @Test
    fun pausesWhenBluetoothIsDisabledAndResumesWhenEnabled() {
        val paused = RelayPolicy.evaluate(baseInput(isBluetoothEnabled = false))
        assertFalse(paused.shouldRunMesh)
        assertEquals(RelayRunStatus.PAUSED_BLUETOOTH_OFF, paused.status)

        val resumed = RelayPolicy.evaluate(baseInput(isBluetoothEnabled = true))
        assertTrue(resumed.shouldRunMesh)
        assertEquals(RelayRunStatus.ACTIVE, resumed.status)
    }

    @Test
    fun pausesBelowBatteryThresholdWhenUnpluggedButRunsWhenCharging() {
        val paused = RelayPolicy.evaluate(
            baseInput(batteryPercent = 19, isCharging = false, batteryThresholdPercent = 20),
        )
        assertFalse(paused.shouldRunMesh)
        assertEquals(RelayRunStatus.PAUSED_LOW_BATTERY, paused.status)

        val charging = RelayPolicy.evaluate(
            baseInput(batteryPercent = 12, isCharging = true, batteryThresholdPercent = 20),
        )
        assertTrue(charging.shouldRunMesh)
        assertEquals(RelayRunStatus.ACTIVE, charging.status)
        assertEquals(HawkNetRelayRole.BACKBONE, charging.targetRole)
    }

    @Test
    fun pocketBatteryUsesPreferredAndChargingOrStationModeUsesBackbone() {
        val pocket = RelayPolicy.evaluate(
            baseInput(batteryPercent = 80, isCharging = false, stationModeEnabled = false),
        )
        assertTrue(pocket.shouldRunMesh)
        assertEquals(HawkNetRelayRole.PREFERRED, pocket.targetRole)

        val charging = RelayPolicy.evaluate(
            baseInput(batteryPercent = 80, isCharging = true, stationModeEnabled = false),
        )
        assertEquals(HawkNetRelayRole.BACKBONE, charging.targetRole)

        val stationUnplugged = RelayPolicy.evaluate(
            baseInput(batteryPercent = 80, isCharging = false, stationModeEnabled = true),
        )
        assertTrue(stationUnplugged.shouldRunMesh)
        assertEquals(HawkNetRelayRole.BACKBONE, stationUnplugged.targetRole)
    }

    @Test
    fun stationModeStillRespectsLowBatterySafetyFloorWhenUnplugged() {
        val decision = RelayPolicy.evaluate(
            baseInput(batteryPercent = 10, isCharging = false, batteryThresholdPercent = 20, stationModeEnabled = true),
        )
        assertFalse(decision.shouldRunMesh)
        assertEquals(RelayRunStatus.PAUSED_LOW_BATTERY, decision.status)
    }

    @Test
    fun formattersAndDeltaComputation() {
        assertEquals("0 B", RelayFormatters.formatBytes(0))
        assertEquals("512 B", RelayFormatters.formatBytes(512))
        assertEquals("1.5 KB", RelayFormatters.formatBytes(1536))
        assertEquals("2.50 MB", RelayFormatters.formatBytes(2L * 1024 * 1024 + 512 * 1024))

        assertEquals("45s", RelayFormatters.formatDuration(45))
        assertEquals("12m", RelayFormatters.formatDuration(720))
        assertEquals("2h 15m", RelayFormatters.formatDuration(2 * 3600 + 15 * 60))

        assertEquals(4, RelayFormatters.rssiSignalBars(-55))
        assertEquals(3, RelayFormatters.rssiSignalBars(-68))
        assertEquals(2, RelayFormatters.rssiSignalBars(-80))
        assertEquals(1, RelayFormatters.rssiSignalBars(-92))
        assertEquals(0, RelayFormatters.rssiSignalBars(-102))

        assertEquals(5L, RelayFormatters.computeRelayedDelta(10L, 15L))
        assertEquals(0L, RelayFormatters.computeRelayedDelta(15L, 15L))
        assertEquals(0L, RelayFormatters.computeRelayedDelta(15L, 2L))

        assertEquals(
            "Relaying · 1 Peer nearby · 1 Record passed",
            RelayFormatters.buildNotificationText(1, 1),
        )
        assertEquals(
            "Relaying · 4 Peers nearby · 38 Records passed",
            RelayFormatters.buildNotificationText(4, 38),
        )
    }

    private fun baseInput(
        userWantsRelay: Boolean = true,
        hasBluetoothPermissions: Boolean = true,
        isBluetoothEnabled: Boolean = true,
        batteryPercent: Int? = 85,
        isCharging: Boolean = false,
        batteryThresholdPercent: Int = 20,
        stationModeEnabled: Boolean = false,
    ) = RelayPolicyInput(
        userWantsRelay = userWantsRelay,
        hasBluetoothPermissions = hasBluetoothPermissions,
        isBluetoothEnabled = isBluetoothEnabled,
        batteryPercent = batteryPercent,
        isCharging = isCharging,
        batteryThresholdPercent = batteryThresholdPercent,
        stationModeEnabled = stationModeEnabled,
    )
}
