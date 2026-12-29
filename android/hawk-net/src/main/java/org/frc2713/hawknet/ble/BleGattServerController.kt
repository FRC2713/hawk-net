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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import org.frc2713.hawknet.engine.MeshConnection
import org.frc2713.hawknet.protocol.HawkNetProtocol
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bounded, thread-safe registry of active GATT server connections keyed by remote address.
 * Extracted as pure-JVM logic so connection cap and cleanup behavior can be unit tested directly.
 */
internal class ServerConnectionRegistry<T>(
    private val maxConnections: Int = DEFAULT_MAX_CONCURRENT_CONNECTIONS,
) {
    data class Acquisition<T>(val connection: T, val created: Boolean)

    init {
        require(maxConnections > 0) { "maxConnections must be > 0" }
    }

    private val lock = Any()
    private val connections = HashMap<String, T>()

    val size: Int
        get() = synchronized(lock) { connections.size }

    fun get(address: String): T? = synchronized(lock) { connections[address] }

    /**
     * Returns [Acquisition] or `null` if [address] is new and [maxConnections] is already reached.
     */
    fun getOrCreate(address: String, factory: () -> T): Acquisition<T>? = synchronized(lock) {
        val existing = connections[address]
        if (existing != null) return Acquisition(existing, created = false)
        if (connections.size >= maxConnections) return null
        val created = factory()
        connections[address] = created
        Acquisition(created, created = true)
    }

    fun remove(address: String): T? = synchronized(lock) { connections.remove(address) }

    fun removeIfSame(address: String, expected: T): Boolean = synchronized(lock) {
        if (connections[address] === expected) {
            connections.remove(address)
            true
        } else {
            false
        }
    }

    fun clearAndDrain(): List<T> = synchronized(lock) {
        val drained = connections.values.toList()
        connections.clear()
        drained
    }

    companion object {
        const val DEFAULT_MAX_CONCURRENT_CONNECTIONS = 6
    }
}

@SuppressLint("MissingPermission")
internal class BleGattServerController(
    private val context: Context,
    private val serviceUuid: UUID,
    private val log: (String) -> Unit,
) {
    private var gattServer: BluetoothGattServer? = null
    private var txChar: BluetoothGattCharacteristic? = null
    private var onIncomingConnection: ((MeshConnection) -> Unit)? = null

    private val connections = ServerConnectionRegistry<ServerMeshConnection>(MAX_CONCURRENT_CONNECTIONS)

    /** Latest 12-byte Beacon, served from the read-only `BEACON` characteristic. Empty until first advertised. */
    @Volatile
    private var beacon: ByteArray = ByteArray(0)

    fun updateBeacon(value: ByteArray) {
        beacon = value.copyOf()
    }

    /**
     * Pre-API-33 notifies go through the single shared [txChar]'s mutable `value`, so concurrent
     * notifies to different Peers must not interleave the set-value + notify pair.
     */
    private val legacyNotifyLock = Any()

    fun start(onIncomingConnection: (MeshConnection) -> Unit): Boolean {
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

        // Lets Peers that can't see our Scan Response (or GATT-only Peers probing each other) read our Beacon.
        val beaconChar = BluetoothGattCharacteristic(
            HawkNetProtocol.BEACON_CHAR_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_READ,
        )

        service.addCharacteristic(rx)
        service.addCharacteristic(tx)
        service.addCharacteristic(beaconChar)

        if (!server.addService(service)) {
            server.close()
            return false
        }

        this.onIncomingConnection = onIncomingConnection
        txChar = tx
        gattServer = server
        log("GATT server started")
        return true
    }

    fun stop() {
        val server = gattServer
        gattServer = null
        txChar = null
        onIncomingConnection = null
        connections.clearAndDrain().forEach { it.close() }
        server?.close()
    }

    private fun getOrCreateConnection(device: BluetoothDevice): ServerMeshConnection? {
        val entry = connections.getOrCreate(device.address) {
            ServerMeshConnection(device)
        }
        if (entry == null) {
            log("Server: connection cap ($MAX_CONCURRENT_CONNECTIONS) reached; rejecting ${device.address}")
            runCatching { gattServer?.cancelConnection(device) }
            return null
        }
        val (conn, created) = entry
        if (created) {
            onIncomingConnection?.invoke(conn)
        }
        return conn
    }

    private inner class ServerMeshConnection(
        private val device: BluetoothDevice,
    ) : MeshConnection {
        override val remoteAddress: String = device.address

        @Volatile
        override var mtu: Int = HawkNetProtocol.DEFAULT_MTU

        private val inbound = Channel<ByteArray>(INBOUND_FRAME_CAPACITY)
        override val incomingFrames: ReceiveChannel<ByteArray> = inbound

        private val sender = GattFrameSender("Server notify to ${device.address}")
        private val closed = AtomicBoolean(false)

        fun onFrameReceived(bytes: ByteArray) {
            val result = inbound.trySend(bytes)
            if (result.isFailure && !result.isClosed) {
                // A stalled consumer would otherwise buffer frames without limit; dropping a chunk would
                // silently corrupt reassembly, so fail the Sync Session instead.
                log("Server: inbound frame queue full for ${device.address}; closing connection")
                inbound.close()
            }
        }

        fun onNotificationSent(status: Int) = sender.onComplete(status)

        override suspend fun sendFrame(frame: ByteArray) {
            val server = gattServer ?: error("GATT server closed")
            val char = txChar ?: error("TX characteristic missing")
            sender.send {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    server.notifyCharacteristicChanged(device, char, false, frame) == BluetoothGatt.GATT_SUCCESS
                } else {
                    synchronized(legacyNotifyLock) {
                        @Suppress("DEPRECATION")
                        char.value = frame
                        @Suppress("DEPRECATION")
                        server.notifyCharacteristicChanged(device, char, false)
                    }
                }
            }
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            connections.removeIfSame(device.address, this)
            sender.cancel()
            inbound.close()
            runCatching { gattServer?.cancelConnection(device) }
        }
    }

    private val callback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                if (getOrCreateConnection(device) != null) {
                    log("Server: peer connected (${device.address})")
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                connections.remove(device.address)?.close()
                log("Server: peer disconnected (${device.address})")
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            val conn = getOrCreateConnection(device) ?: return
            conn.mtu = mtu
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

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic,
        ) {
            val server = gattServer ?: return
            if (characteristic.uuid != HawkNetProtocol.BEACON_CHAR_UUID) {
                server.sendResponse(device, requestId, BluetoothGatt.GATT_READ_NOT_PERMITTED, offset, null)
                return
            }
            val value = HawkNetProtocol.beaconReadResponse(beacon, offset)
            if (value == null) {
                server.sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null)
            } else {
                server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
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
            getOrCreateConnection(device)?.onFrameReceived(value)
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            connections.get(device.address)?.onNotificationSent(status)
        }
    }

    private companion object {
        /** Bounded per-connection inbound queue (~512 KB worst case at the max 512-byte ATT payload). */
        const val INBOUND_FRAME_CAPACITY = 1_024

        /** Concurrent GATT server peer cap to stay within Android's peripheral connection slot budget. */
        const val MAX_CONCURRENT_CONNECTIONS = ServerConnectionRegistry.DEFAULT_MAX_CONCURRENT_CONNECTIONS
    }
}
