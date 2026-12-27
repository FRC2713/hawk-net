package org.frc2713.hawknet.ble

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.frc2713.hawknet.HawkNetBattery
import org.frc2713.hawknet.engine.DevicePowerState
import org.frc2713.hawknet.engine.DevicePowerStateProvider

/** Android [DevicePowerStateProvider]: combines [HawkNetBattery] with [HawkNetService] state. */
internal class AndroidDevicePowerMonitor(
    private val context: Context,
    private val isServiceRunning: StateFlow<Boolean>,
) : DevicePowerStateProvider {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null

    override fun currentState(): DevicePowerState =
        powerState(HawkNetBattery.read(context), isServiceRunning.value)

    @Synchronized
    override fun startObserving(onStateChanged: (DevicePowerState) -> Unit) {
        job?.cancel()
        job = scope.launch {
            combine(HawkNetBattery.observe(context), isServiceRunning, ::powerState).collect { onStateChanged(it) }
        }
    }

    @Synchronized
    override fun stopObserving() {
        job?.cancel()
        job = null
    }

    override fun close() = scope.cancel()

    private fun powerState(battery: HawkNetBattery, serviceRunning: Boolean) =
        DevicePowerState(battery.percent, battery.isCharging, serviceRunning)
}
