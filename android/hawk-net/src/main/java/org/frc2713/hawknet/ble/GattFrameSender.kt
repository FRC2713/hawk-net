package org.frc2713.hawknet.ble

import android.bluetooth.BluetoothGatt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Serializes GATT frame sends (client characteristic writes or server notifications) so only one is
 * outstanding at a time, and waits for the matching Android completion callback.
 *
 * Usage: call [send] with a lambda that starts the platform operation and returns whether it started; route
 * the completion callback (`onCharacteristicWrite` / `onNotificationSent` / disconnect) to [onComplete].
 */
internal class GattFrameSender(
    private val operation: String,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
) {
    private val mutex = Mutex()

    @Volatile
    private var waiter: CompletableDeferred<Int>? = null

    suspend fun send(start: () -> Boolean) {
        mutex.withLock {
            val pending = CompletableDeferred<Int>()
            waiter = pending
            if (!start()) {
                waiter = null
                error("$operation failed to start")
            }
            val status = withTimeoutOrNull(timeoutMs) { pending.await() }
                ?: run {
                    waiter = null
                    error("$operation timed out after $timeoutMs ms")
                }
            if (status != BluetoothGatt.GATT_SUCCESS) {
                error("$operation status=$status")
            }
        }
    }

    fun onComplete(status: Int) {
        waiter?.complete(status)
        waiter = null
    }

    fun cancel() {
        waiter?.cancel()
        waiter = null
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 5_000L
    }
}
