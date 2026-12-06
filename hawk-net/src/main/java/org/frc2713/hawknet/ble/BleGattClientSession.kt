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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.frc2713.hawknet.data.RecordEntity
import org.frc2713.hawknet.protocol.FrameCodec
import org.frc2713.hawknet.protocol.FrameReassembler
import org.frc2713.hawknet.protocol.HawkNetMessage
import org.frc2713.hawknet.protocol.HawkNetProtocol
import org.frc2713.hawknet.protocol.RecordEnvelope
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

@SuppressLint("MissingPermission")
internal class BleGattClientSession(
    private val context: Context,
    private val scope: CoroutineScope,
    private val serviceUuid: UUID,
    private val device: BluetoothDevice,
    private val peerIdHex: String,
    private val getLocalUuids: suspend () -> List<String>,
    private val getRecordsByUuids: suspend (List<String>) -> List<RecordEntity>,
    private val onRecordReceived: suspend (RecordEnvelope) -> Boolean,
    private val log: (String) -> Unit,
) {
    private val connectedDeferred = CompletableDeferred<Boolean>()
    private val mtuDeferred = CompletableDeferred<Int>()
    private val servicesDeferred = CompletableDeferred<Boolean>()
    private val descriptorWriteDeferred = CompletableDeferred<Boolean>()
    private val remoteDoneDeferred = CompletableDeferred<Unit>()
    private val localDoneDeferred = CompletableDeferred<Unit>()

    private val writeMutex = Mutex()
    @Volatile
    private var writeWaiter: CompletableDeferred<Int>? = null

    private val reassembler = FrameReassembler()
    private val inboundChannel = Channel<HawkNetMessage>(Channel.UNLIMITED)
    private val transferCounter = AtomicInteger(1)

    @Volatile
    private var negotiatedMtu = HawkNetProtocol.DEFAULT_MTU

    @Volatile
    private var gatt: BluetoothGatt? = null

    @Volatile
    private var rxChar: BluetoothGattCharacteristic? = null

    private var recordsSent = 0
    private var recordsReceived = 0
    private var wireBytesSent = 0
    private var wireBytesReceived = 0

    suspend fun run(): Boolean {
        val tStart = System.currentTimeMillis()
        val inboundJob = scope.launch(Dispatchers.IO) {
            for (message in inboundChannel) {
                processIncomingMessage(message)
            }
        }
        return try {
            withTimeout(90_000L) {
                log("Client: connecting to $peerIdHex (${device.address})")
                val g = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
                    ?: return@withTimeout false
                gatt = g

                val connected = withTimeoutOrNull(4_000L) { connectedDeferred.await() } == true
                if (!connected) {
                    log("Client: connection failed to $peerIdHex")
                    return@withTimeout false
                }
                val tConnected = System.currentTimeMillis()
                g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)

                if (g.requestMtu(HawkNetProtocol.REQUESTED_MTU)) {
                    negotiatedMtu = withTimeoutOrNull(2_000L) { mtuDeferred.await() } ?: HawkNetProtocol.DEFAULT_MTU
                }
                log("Client: connected to $peerIdHex (MTU=$negotiatedMtu, connectMs=${tConnected - tStart})")

                if (!g.discoverServices() || !servicesDeferred.await()) {
                    log("Client: service discovery failed for $peerIdHex")
                    return@withTimeout false
                }

                val service = g.getService(serviceUuid)
                val rx = service?.getCharacteristic(HawkNetProtocol.RX_CHAR_UUID)
                val tx = service?.getCharacteristic(HawkNetProtocol.TX_CHAR_UUID)
                val cccd = tx?.getDescriptor(HawkNetProtocol.CCCD_UUID)
                if (rx == null || tx == null || cccd == null) {
                    log("Client: missing mesh characteristics on $peerIdHex")
                    return@withTimeout false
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
                if (!cccdStarted || !descriptorWriteDeferred.await()) {
                    log("Client: CCCD enable failed on $peerIdHex")
                    return@withTimeout false
                }

                val tReady = System.currentTimeMillis()
                val localUuids = getLocalUuids()
                log("Client: sending manifest (${localUuids.size} records) to $peerIdHex (setupMs=${tReady - tStart})")
                writeMessage(HawkNetMessage.Manifest(localUuids))

                remoteDoneDeferred.await()
                localDoneDeferred.await()
                val tEnd = System.currentTimeMillis()
                val xferMs = (tEnd - tReady).coerceAtLeast(1L)
                val totalWireBytes = wireBytesSent + wireBytesReceived
                val kbps = (totalWireBytes * 1000.0 / xferMs) / 1024.0
                log(
                    "BENCH_SYNC peer=$peerIdHex sent=$recordsSent recv=$recordsReceived " +
                        "setupMs=${tReady - tStart} xferMs=$xferMs totalMs=${tEnd - tStart} " +
                        "wireBytes=$totalWireBytes rateKBps=${"%.2f".format(kbps)}",
                )
                true
            }
        } catch (e: Exception) {
            log("Client: sync aborted with $peerIdHex (${e.message})")
            false
        } finally {
            inboundChannel.close()
            inboundJob.cancel()
            try {
                gatt?.disconnect()
                gatt?.close()
            } catch (_: Exception) {
            }
            gatt = null
        }
    }

    private suspend fun writeMessage(message: HawkNetMessage) {
        val g = gatt ?: error("GATT closed")
        val rx = rxChar ?: error("RX char missing")
        val frames = FrameCodec.encode(message, transferCounter.getAndIncrement(), negotiatedMtu)

        writeMutex.withLock {
            for (frame in frames) {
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
                wireBytesSent += frame.size
            }
        }
    }

    private fun handleIncomingFrame(bytes: ByteArray) {
        wireBytesReceived += bytes.size
        val message = try {
            reassembler.onFrame(bytes)
        } catch (e: Exception) {
            log("Client: bad frame from $peerIdHex: ${e.message}")
            null
        } ?: return
        inboundChannel.trySend(message)
    }

    private suspend fun processIncomingMessage(message: HawkNetMessage) {
        when (message) {
            is HawkNetMessage.Want -> {
                log("Client: $peerIdHex wants ${message.uuids.size} records")
                try {
                    if (message.uuids.isNotEmpty()) {
                        val records = getRecordsByUuids(message.uuids)
                        for (rec in records) {
                            val env = RecordEnvelope(
                                uuid = rec.uuid,
                                recordType = rec.recordType,
                                originPeerId = rec.originPeerId,
                                hopCount = rec.hopCount,
                                createdAtMs = rec.createdAtMs,
                                jsonPayload = rec.jsonPayload,
                            )
                            writeMessage(HawkNetMessage.Record(env))
                            recordsSent++
                        }
                    }
                    writeMessage(HawkNetMessage.SyncDone)
                    localDoneDeferred.complete(Unit)
                } catch (e: Exception) {
                    localDoneDeferred.completeExceptionally(e)
                }
            }

            is HawkNetMessage.Record -> {
                val inserted = onRecordReceived(message.envelope)
                if (inserted) {
                    recordsReceived++
                }
            }

            HawkNetMessage.SyncDone -> {
                remoteDoneDeferred.complete(Unit)
            }

            is HawkNetMessage.Manifest -> Unit
        }
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                connectedDeferred.complete(true)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                if (!connectedDeferred.isCompleted) connectedDeferred.complete(false)
                writeWaiter?.complete(status)
                if (!remoteDoneDeferred.isCompleted) remoteDoneDeferred.completeExceptionally(IllegalStateException("Disconnected"))
                if (!localDoneDeferred.isCompleted) localDoneDeferred.completeExceptionally(IllegalStateException("Disconnected"))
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
                handleIncomingFrame(value)
            }
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU && characteristic.uuid == HawkNetProtocol.TX_CHAR_UUID) {
                @Suppress("DEPRECATION")
                val value = characteristic.value ?: return
                handleIncomingFrame(value)
            }
        }
    }
}
