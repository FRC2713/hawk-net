package org.frc2713.hawknet.engine

import org.frc2713.hawknet.HawkNetPowerMode
import org.frc2713.hawknet.HawkNetRelayRole
import org.frc2713.hawknet.RelayWillingness

internal data class DevicePowerState(
    val batteryPercent: Int? = null,
    val isCharging: Boolean = false,
    val isServiceRunning: Boolean = false,
)

internal interface DevicePowerStateProvider {
    fun currentState(): DevicePowerState
    fun startObserving(onStateChanged: (DevicePowerState) -> Unit) {}
    fun stopObserving() {}
    fun close() {}
}

internal class StaticDevicePowerStateProvider(
    private val state: DevicePowerState = DevicePowerState(),
) : DevicePowerStateProvider {
    override fun currentState(): DevicePowerState = state
}

internal object RelayWillingnessResolver {
    const val LOW_BATTERY_THRESHOLD_PERCENT: Int = 20

    fun resolve(
        role: HawkNetRelayRole,
        powerMode: HawkNetPowerMode,
        powerState: DevicePowerState,
    ): RelayWillingness = when (role) {
        HawkNetRelayRole.MINIMAL -> RelayWillingness.MINIMAL
        HawkNetRelayRole.NORMAL -> RelayWillingness.NORMAL
        HawkNetRelayRole.PREFERRED -> RelayWillingness.PREFERRED
        HawkNetRelayRole.BACKBONE -> RelayWillingness.BACKBONE
        HawkNetRelayRole.AUTO -> when {
            powerMode == HawkNetPowerMode.BATTERY_SAVER -> RelayWillingness.MINIMAL
            powerState.isCharging -> RelayWillingness.PREFERRED
            powerState.batteryPercent != null && powerState.batteryPercent < LOW_BATTERY_THRESHOLD_PERCENT ->
                RelayWillingness.MINIMAL
            powerState.isServiceRunning -> RelayWillingness.PREFERRED
            else -> RelayWillingness.NORMAL
        }
    }
}
