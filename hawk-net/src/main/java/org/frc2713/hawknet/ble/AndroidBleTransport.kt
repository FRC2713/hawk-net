package org.frc2713.hawknet.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.ParcelUuid
import kotlinx.coroutines.delay
import org.frc2713.hawknet.engine.MeshConnection
import org.frc2713.hawknet.engine.MeshTransport
import org.frc2713.hawknet.engine.MeshTransportCallbacks
import org.frc2713.hawknet.protocol.HawkNetProtocol
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

@SuppressLint("MissingPermission")
internal class AndroidBleTransport(
    private val context: Context,
    private val serviceUuid: UUID,
) : MeshTransport {
    private val serviceParcelUuid = ParcelUuid(serviceUuid)
    private val devicesByAddress = ConcurrentHashMap<String, BluetoothDevice>()

    private var callbacks: MeshTransportCallbacks? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var scanner: BluetoothLeScanner? = null
    private var isAdvertising = false
    private var isScanning = false
    @Volatile
    private var lastAdvertisedDigestPreview: String = ""

    private val serverController = BleGattServerController(
        context = context,
        serviceUuid = serviceUuid,
        log = { callbacks?.onTransportLog(it) },
    )

    override fun start(callbacks: MeshTransportCallbacks): Boolean {
        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = btManager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            callbacks.onTransportLog("Bluetooth is off or unavailable")
            return false
        }

        val adv = adapter.bluetoothLeAdvertiser
        val sc = adapter.bluetoothLeScanner
        if (adv == null || sc == null) {
            callbacks.onTransportLog("BLE advertiser or scanner unavailable on this device")
            return false
        }

        this.callbacks = callbacks
        advertiser = adv
        scanner = sc

        if (!serverController.start { conn -> callbacks.onIncomingConnection(conn) }) {
            callbacks.onTransportLog("Failed to start GATT server")
            this.callbacks = null
            return false
        }

        startScanning()
        return true
    }

    override fun stop() {
        stopScanning()
        stopAdvertising()
        serverController.stop()
        devicesByAddress.clear()
        callbacks = null
    }

    override suspend fun updateAdvertisement(serviceData: ByteArray) {
        val adv = advertiser ?: return
        if (isAdvertising) {
            stopAdvertising()
            delay(60L)
        }

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .build()

        val advData = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(serviceParcelUuid)
            .build()

        val scanResponse = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceData(serviceParcelUuid, serviceData)
            .build()

        lastAdvertisedDigestPreview = HawkNetProtocol.decodeServiceData(serviceData)?.digestHex?.take(8) ?: ""
        try {
            adv.startAdvertising(settings, advData, scanResponse, advertiseCallback)
            isAdvertising = true
        } catch (e: Exception) {
            callbacks?.onTransportLog("Advertising failed: ${e.message}")
        }
    }

    override suspend fun openSession(peerAddress: String, peerIdHex: String): MeshConnection? {
        val device = devicesByAddress[peerAddress] ?: return null
        val client = BleGattClientSession(
            context = context,
            serviceUuid = serviceUuid,
            device = device,
            peerIdHex = peerIdHex,
            log = { callbacks?.onTransportLog(it) },
        )
        return client.connect()
    }

    private fun stopAdvertising() {
        if (!isAdvertising) return
        try {
            advertiser?.stopAdvertising(advertiseCallback)
        } catch (_: Exception) {
        }
        isAdvertising = false
    }

    private fun startScanning() {
        val sc = scanner ?: return
        if (isScanning) return

        val filter = ScanFilter.Builder()
            .setServiceUuid(serviceParcelUuid)
            .build()

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        try {
            sc.startScan(listOf(filter), settings, scanCallback)
            isScanning = true
        } catch (e: Exception) {
            callbacks?.onTransportLog("Scan start failed: ${e.message}")
        }
    }

    private fun stopScanning() {
        if (!isScanning) return
        try {
            scanner?.stopScan(scanCallback)
        } catch (_: Exception) {
        }
        isScanning = false
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            callbacks?.onTransportLog("Advertising digest=$lastAdvertisedDigestPreview")
        }

        override fun onStartFailure(errorCode: Int) {
            isAdvertising = false
            callbacks?.onTransportLog("Advertise error code=$errorCode")
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val scanRecord = result.scanRecord ?: return
            val serviceData = scanRecord.getServiceData(serviceParcelUuid) ?: return
            val device = result.device ?: return
            devicesByAddress[device.address] = device
            callbacks?.onAdvertisementReceived(
                address = device.address,
                rssi = result.rssi,
                serviceData = serviceData,
            )
        }

        override fun onScanFailed(errorCode: Int) {
            isScanning = false
            callbacks?.onTransportLog("Scan failed code=$errorCode")
        }
    }
}
