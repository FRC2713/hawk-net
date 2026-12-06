package org.frc2713.hawknet.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.frc2713.hawknet.engine.MeshConnection
import org.frc2713.hawknet.protocol.HawkNetProtocol
import java.util.UUID

@SuppressLint("MissingPermission")
internal class BleGattClientSession(
    private val context: Context,
    private val serviceUuid: UUID,
    private val device: BluetoothDevice,
    private val peerIdHex: String,
    private val log: (String) -> Unit,
) {
    private val connectedDeferred = CompletableDeferred<Boolean>()
    private val mtuDeferred = CompletableDeferred<Int>()
    private val servicesDeferred = CompletableDeferred<Boolean>()
    private val descriptorWriteDeferred = CompletableDeferred<Boolean>()

    private val writeMutex = Mutex()
    @Volatile
    private var writeWaiter: CompletableDeferred<Int>? = null

    private val inbound = Channel<ByteArray>(INBOUND_FRAME_CAPACITY)

    @Volatile
    private var negotiatedMtu = HawkNetProtocol.DEFAULT_MTU

    @Volatile
    private var gatt: BluetoothGatt? = null

    @Volatile
    private var rxChar: BluetoothGattCharacteristic? = null

    suspend fun connect(): MeshConnection? {
        val tStart = System.currentTimeMillis()
        try {
            log("Client: connecting to $peerIdHex (${device.address})")
            val g = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
                ?: return null
            gatt = g

            val connected = withTimeoutOrNull(4_000L) { connectedDeferred.await() } == true
            if (!connected) {
                log("Client: connection failed to $peerIdHex")
                closeGatt()
                return null
            }
            val tConnected = System.currentTimeMillis()
            g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)

            if (g.requestMtu(HawkNetProtocol.REQUESTED_MTU)) {
                negotiatedMtu = withTimeoutOrNull(2_000L) { mtuDeferred.await() } ?: HawkNetProtocol.DEFAULT_MTU
            }
            log("Client: connected to $peerIdHex (MTU=$negotiatedMtu, connectMs=${tConnected - tStart})")

            if (!g.discoverServices() || withTimeoutOrNull(5_000L) { servicesDeferred.await() } != true) {
                log("Client: service discovery failed for $peerIdHex")
                closeGatt()
                return null
            }

            val service = g.getService(serviceUuid)
            val rx = service?.getCharacteristic(HawkNetProtocol.RX_CHAR_UUID)
            val tx = service?.getCharacteristic(HawkNetProtocol.TX_CHAR_UUID)
            val cccd = tx?.getDescriptor(HawkNetProtocol.CCCD_UUID)
            if (rx == null || tx == null || cccd == null) {
                log("Client: missing mesh characteristics on $peerIdHex")
                closeGatt()
                return null
            }
            rxChar = rx

            g.setCharacteristicNotification(tx, true)
            val cccdStarted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothGatt.GATT_SUCCESS
            } else {
                @Suppress("DEPRECATION")
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                g.writeDescriptor(cccd)
            }
            if (!cccdStarted || withTimeoutOrNull(5_000L) { descriptorWriteDeferred.await() } != true) {
                log("Client: CCCD enable failed on $peerIdHex")
                closeGatt()
                return null
            }

            return ClientMeshConnection()
        } catch (e: Exception) {
            log("Client: connect aborted for $peerIdHex (${e.message})")
            closeGatt()
            return null
        }
    }

    private inner class ClientMeshConnection : MeshConnection {
        override val remoteAddress: String = device.address
        override val mtu: Int
            get() = negotiatedMtu
        override val incomingFrames: ReceiveChannel<ByteArray> = inbound

        override suspend fun sendFrame(frame: ByteArray) {
            val g = gatt ?: error("GATT closed")
            val rx = rxChar ?: error("RX char missing")
            writeMutex.withLock {
                val waiter = CompletableDeferred<Int>()
                writeWaiter = waiter
                val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    g.writeCharacteristic(rx, frame, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) == BluetoothGatt.GATT_SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    rx.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                    @Suppress("DEPRECATION")
                    rx.value = frame
                    @Suppress("DEPRECATION")
                    g.writeCharacteristic(rx)
                }
                if (!started) {
                    writeWaiter = null
                    error("writeCharacteristic failed to start")
                }
                val status = withTimeout(5_000L) { waiter.await() }
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    error("writeCharacteristic status=$status")
                }
            }
        }

        override fun close() {
            closeGatt()
        }
    }

    private fun closeGatt() {
        inbound.close()
        writeWaiter?.cancel()
        writeWaiter = null
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (_: Exception) {
        }
        gatt = null
    }

    private fun enqueueInbound(value: ByteArray) {
        val result = inbound.trySend(value)
        if (result.isFailure && !result.isClosed) {
            // Dropping a chunk would silently corrupt reassembly; fail the Sync Session instead.
            log("Client: inbound frame queue full for $peerIdHex; closing connection")
            inbound.close()
        }
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                connectedDeferred.complete(true)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                if (!connectedDeferred.isCompleted) connectedDeferred.complete(false)
                writeWaiter?.complete(status)
                inbound.close()
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                mtuDeferred.complete(mtu)
            } else {
                mtuDeferred.complete(HawkNetProtocol.DEFAULT_MTU)
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            servicesDeferred.complete(status == BluetoothGatt.GATT_SUCCESS)
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            descriptorWriteDeferred.complete(status == BluetoothGatt.GATT_SUCCESS)
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            writeWaiter?.complete(status)
            writeWaiter = null
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            if (characteristic.uuid == HawkNetProtocol.TX_CHAR_UUID) {
                enqueueInbound(value)
            }
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU && characteristic.uuid == HawkNetProtocol.TX_CHAR_UUID) {
                @Suppress("DEPRECATION")
                val value = characteristic.value ?: return
                enqueueInbound(value)
            }
        }
    }

    private companion object {
        /** Bounded inbound queue (~512 KB worst case at the max 512-byte ATT payload). */
        const val INBOUND_FRAME_CAPACITY = 1_024
    }
}
