package org.frc2713.hawknet

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged

/** Battery level (`null` when unknown) and charging state of this device. Reading it needs no permission. */
data class HawkNetBattery(
    val percent: Int? = null,
    val isCharging: Boolean = false,
) {
    companion object {
        fun read(context: Context): HawkNetBattery =
            parse(runCatching { context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }.getOrNull())

        /** Emits the current battery state, then every change to it. */
        fun observe(context: Context): Flow<HawkNetBattery> = callbackFlow {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    trySend(parse(intent))
                }
            }
            // The battery broadcast is sticky, so registering also returns the current state.
            val current = runCatching {
                context.registerReceiver(receiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            }
            trySend(parse(current.getOrNull()))
            awaitClose { runCatching { context.unregisterReceiver(receiver) } }
        }.distinctUntilChanged()

        private fun parse(intent: Intent?): HawkNetBattery {
            if (intent == null) return HawkNetBattery()
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            return HawkNetBattery(
                percent = if (level >= 0 && scale > 0) (level * 100 / scale).coerceIn(0, 100) else null,
                isCharging = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0 ||
                    status == BatteryManager.BATTERY_STATUS_CHARGING ||
                    status == BatteryManager.BATTERY_STATUS_FULL,
            )
        }
    }
}
