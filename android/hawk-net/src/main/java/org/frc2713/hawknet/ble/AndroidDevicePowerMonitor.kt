package org.frc2713.hawknet.ble

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.frc2713.hawknet.engine.DevicePowerState
import org.frc2713.hawknet.engine.DevicePowerStateProvider

/**
 * Android implementation of [DevicePowerStateProvider] that reads battery/charging status via
 * `ACTION_BATTERY_CHANGED` (requiring zero Android permissions) and tracks [HawkNetService] state.
 */
internal class AndroidDevicePowerMonitor(
    private val context: Context,
    private val isServiceRunning: StateFlow<Boolean>,
) : DevicePowerStateProvider {
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var receiver: BroadcastReceiver? = null
    private var serviceJob: Job? = null
    private var lastReported: DevicePowerState? = null
    private var listener: ((DevicePowerState) -> Unit)? = null

    override fun currentState(): DevicePowerState {
        val batteryIntent = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        return parsePowerState(batteryIntent, isServiceRunning.value)
    }

    override fun startObserving(onStateChanged: (DevicePowerState) -> Unit) {
        synchronized(lock) {
            stopObservingLocked()
            listener = onStateChanged
            lastReported = currentState()

            val br = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    val state = if (intent?.action == Intent.ACTION_BATTERY_CHANGED) {
                        parsePowerState(intent, isServiceRunning.value)
                    } else {
                        currentState()
                    }
                    emitIfChanged(state)
                }
            }
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_BATTERY_CHANGED)
                addAction(Intent.ACTION_POWER_CONNECTED)
                addAction(Intent.ACTION_POWER_DISCONNECTED)
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    context.registerReceiver(br, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    @Suppress("UnspecifiedRegisterReceiverFlag")
                    context.registerReceiver(br, filter)
                }
                receiver = br
            }

            serviceJob = scope.launch {
                isServiceRunning.collect {
                    emitIfChanged(currentState())
                }
            }
        }
    }

    override fun stopObserving() {
        synchronized(lock) {
            stopObservingLocked()
        }
    }

    override fun close() {
        synchronized(lock) {
            stopObservingLocked()
            scope.cancel()
        }
    }

    private fun stopObservingLocked() {
        listener = null
        lastReported = null
        serviceJob?.cancel()
        serviceJob = null
        receiver?.let { br ->
            runCatching { context.unregisterReceiver(br) }
        }
        receiver = null
    }

    private fun emitIfChanged(state: DevicePowerState) {
        val callback = synchronized(lock) {
            if (state == lastReported) return
            lastReported = state
            listener
        }
        callback?.invoke(state)
    }

    companion object {
        internal fun parsePowerState(intent: Intent?, isServiceRunning: Boolean): DevicePowerState {
            if (intent == null) {
                return DevicePowerState(isServiceRunning = isServiceRunning)
            }
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            val batteryPercent = if (level >= 0 && scale > 0) {
                ((level * 100) / scale).coerceIn(0, 100)
            } else {
                null
            }
            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
            val isCharging = plugged != 0 ||
                status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            return DevicePowerState(
                batteryPercent = batteryPercent,
                isCharging = isCharging,
                isServiceRunning = isServiceRunning,
            )
        }
    }
}
