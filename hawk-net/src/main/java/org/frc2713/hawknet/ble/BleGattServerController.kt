package org.frc2713.hawknet.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.frc2713.hawknet.data.RecordEntity
import org.frc2713.hawknet.protocol.FrameCodec
import org.frc2713.hawknet.protocol.FrameReassembler
import org.frc2713.hawknet.protocol.HawkNetMessage
import org.frc2713.hawknet.protocol.HawkNetProtocol
import org.frc2713.hawknet.protocol.RecordEnvelope
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

@SuppressLint("MissingPermission")
internal class BleGattServerController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val serviceUuid: UUID,
    private val getLocalUuids: suspend () -> List<String>,
    private val getRecordsByUuids: suspend (List<String>) -> List<RecordEntity>,
    private val onRecordReceived: suspend (RecordEnvelope) -> Boolean,
    private val log: (String) -> Unit,
) {
    private var gattServer: BluetoothGattServer? = null
    private var txChar: BluetoothGattCharacteristic? = null

    private val mtuByAddress = ConcurrentHashMap<String, Int>()
    private val reassemblerByAddress = ConcurrentHashMap<String, FrameReassembler>()
    private val notifyMutexByAddress = ConcurrentHashMap<String, Mutex>()
    private val notifyWaiterByAddress = ConcurrentHashMap<String, CompletableDeferred<Int>>()
    private val inboundChannelByAddress = ConcurrentHashMap<String, Channel<Pair<BluetoothDevice, HawkNetMessage>>>()
    private val transferCounter = AtomicInteger(1)

    fun start(): Boolean {
        if (gattServer != null) return true
        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            ?: return false

        val server = btManager.openGattServer(context, callback) ?: return false
        val service = BluetoothGattService(
            serviceUuid,
            BluetoothGattService.SERVICE_TYPE_PRIMARY,
        )

        val rx = BluetoothGattCharacteristic(
            HawkNetProtocol.RX_CHAR_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE,
        )

        val tx = BluetoothGattCharacteristic(
            HawkNetProtocol.TX_CHAR_UUID,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ,
        )
        val cccd = BluetoothGattDescriptor(
            HawkNetProtocol.CCCD_UUID,
            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
        )
        tx.addDescriptor(cccd)

        service.addCharacteristic(rx)
        service.addCharacteristic(tx)

        if (!server.addService(service)) {
            server.close()
            return false
        }

        txChar = tx
        gattServer = server
        log("GATT server started")
        return true
    }

    fun stop() {
        gattServer?.close()
        gattServer = null
        txChar = null
        mtuByAddress.clear()
        reassemblerByAddress.clear()
        notifyMutexByAddress.clear()
        notifyWaiterByAddress.values.forEach { it.cancel() }
        notifyWaiterByAddress.clear()
        inboundChannelByAddress.values.forEach { it.close() }
        inboundChannelByAddress.clear()
    }

    private fun getOrCreateInboundChannel(address: String): Channel<Pair<BluetoothDevice, HawkNetMessage>> {
        return inboundChannelByAddress.computeIfAbsent(address) {
            val ch = Channel<Pair<BluetoothDevice, HawkNetMessage>>(Channel.UNLIMITED)
            scope.launch(Dispatchers.IO) {
                for ((dev, msg) in ch) {
                    handleIncomingMessage(dev, msg)
                }
            }
            ch
        }
    }

    private suspend fun sendMessage(device: BluetoothDevice, message: HawkNetMessage) {
        val server = gattServer ?: return
        val char = txChar ?: return
        val mtu = mtuByAddress[device.address] ?: HawkNetProtocol.DEFAULT_MTU
        val frames = FrameCodec.encode(message, transferCounter.getAndIncrement(), mtu)
        val mutex = notifyMutexByAddress.computeIfAbsent(device.address) { Mutex() }

        mutex.withLock {
            for (frame in frames) {
                val waiter = CompletableDeferred<Int>()
                notifyWaiterByAddress[device.address] = waiter
                val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    server.notifyCharacteristicChanged(device, char, false, frame) == BluetoothGatt.GATT_SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    char.value = frame
                    @Suppress("DEPRECATION")
                    server.notifyCharacteristicChanged(device, char, false)
                }
                if (!started) {
                    notifyWaiterByAddress.remove(device.address)
                    log("Server notify failed to start for ${device.address}")
                    return
                }
                val status = withTimeoutOrNull(5_000L) { waiter.await() }
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    log("Server notify status=$status for ${device.address}")
                    return
                }
            }
        }
    }

    private val callback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                mtuByAddress[device.address] = HawkNetProtocol.DEFAULT_MTU
                reassemblerByAddress[device.address] = FrameReassembler()
                log("Server: peer connected (${device.address})")
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                mtuByAddress.remove(device.address)
                reassemblerByAddress.remove(device.address)
                notifyWaiterByAddress.remove(device.address)?.cancel()
                inboundChannelByAddress.remove(device.address)?.close()
                log("Server: peer disconnected (${device.address})")
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            mtuByAddress[device.address] = mtu
            log("Server: MTU=$mtu for ${device.address}")
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray,
        ) {
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray,
        ) {
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null)
            }
            if (characteristic.uuid != HawkNetProtocol.RX_CHAR_UUID) return

            val reassembler = reassemblerByAddress.computeIfAbsent(device.address) { FrameReassembler() }
            val message = try {
                reassembler.onFrame(value)
            } catch (e: Exception) {
                log("Server: bad frame from ${device.address}: ${e.message}")
                null
            } ?: return

            getOrCreateInboundChannel(device.address).trySend(device to message)
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            notifyWaiterByAddress.remove(device.address)?.complete(status)
        }
    }

    private suspend fun handleIncomingMessage(device: BluetoothDevice, message: HawkNetMessage) {
        when (message) {
            is HawkNetMessage.Manifest -> {
                val remoteSet = message.uuids.toSet()
                val localUuids = getLocalUuids()
                val localSet = localUuids.toSet()

                val wantFromRemote = message.uuids.filter { it !in localSet }
                val toSendToRemote = localUuids.filter { it !in remoteSet }
                log("Server: manifest (${remoteSet.size} remote, ${localSet.size} local) -> want ${wantFromRemote.size}, push ${toSendToRemote.size}")

                sendMessage(device, HawkNetMessage.Want(wantFromRemote))

                if (toSendToRemote.isNotEmpty()) {
                    val records = getRecordsByUuids(toSendToRemote)
                    for (rec in records) {
                        val env = RecordEnvelope(
                            uuid = rec.uuid,
                            recordType = rec.recordType,
                            originPeerId = rec.originPeerId,
                            hopCount = rec.hopCount,
                            createdAtMs = rec.createdAtMs,
                            jsonPayload = rec.jsonPayload,
                        )
                        sendMessage(device, HawkNetMessage.Record(env))
                    }
                }
                sendMessage(device, HawkNetMessage.SyncDone)
            }

            is HawkNetMessage.Record -> {
                val inserted = onRecordReceived(message.envelope)
                if (inserted) {
                    log("Server: received record ${message.envelope.uuid.take(8)} (hop ${message.envelope.hopCount + 1})")
                }
            }

            HawkNetMessage.SyncDone -> {
                log("Server: peer finished pushing (${device.address})")
            }

            is HawkNetMessage.Want -> Unit
        }
    }
}
