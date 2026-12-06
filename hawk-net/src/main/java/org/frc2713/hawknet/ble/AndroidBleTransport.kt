package org.frc2713.hawknet.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.AdvertisingSet
import android.bluetooth.le.AdvertisingSetCallback
import android.bluetooth.le.AdvertisingSetParameters
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.ParcelUuid
import kotlinx.coroutines.delay
import org.frc2713.hawknet.HawkNetRadioMode
import org.frc2713.hawknet.engine.MeshConnection
import org.frc2713.hawknet.engine.MeshScanMode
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
    private val advStateLock = Any()

    private var callbacks: MeshTransportCallbacks? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var scanner: BluetoothLeScanner? = null

    private var isLegacyAdvertising = false
    private var isAdvertisingSetStarting = false
    private var useLegacyAdvertising = false
    private var currentAdvertisingSet: AdvertisingSet? = null
    private var startedSetRadioMode: HawkNetRadioMode? = null
    private var pendingParameterUpdate = false
    private var pendingScanResponseUpdate = false
    private var latestServiceData: ByteArray? = null

    @Volatile
    private var currentRadioMode: HawkNetRadioMode = HawkNetRadioMode.ACTIVE

    @Volatile
    private var currentScanMode: MeshScanMode = MeshScanMode.LOW_LATENCY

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
        val dataCopy = serviceData.copyOf()
        lastAdvertisedDigestPreview = HawkNetProtocol.decodeServiceData(dataCopy)?.digestHex?.take(8) ?: ""

        var legacyFallbackMode: HawkNetRadioMode? = null
        synchronized(advStateLock) {
            latestServiceData = dataCopy
            when {
                useLegacyAdvertising -> {
                    legacyFallbackMode = currentRadioMode
                }

                currentAdvertisingSet != null -> {
                    try {
                        currentAdvertisingSet?.setScanResponseData(buildScanResponseData(dataCopy))
                    } catch (e: Exception) {
                        callbacks?.onTransportLog("ScanResponse in-place update failed (${e.message}); falling back to legacy")
                        switchToLegacyLocked(adv)
                        legacyFallbackMode = currentRadioMode
                    }
                }

                isAdvertisingSetStarting -> {
                    pendingScanResponseUpdate = true
                }

                else -> {
                    val started = startModernAdvertisingSetLocked(adv, dataCopy, currentRadioMode)
                    if (!started) {
                        legacyFallbackMode = currentRadioMode
                    }
                }
            }
        }

        legacyFallbackMode?.let { mode ->
            startLegacyAdvertising(adv, dataCopy, mode)
        }
    }

    override fun updateRadioMode(radioMode: HawkNetRadioMode) {
        val adv = advertiser
        var legacyRestartData: ByteArray? = null

        synchronized(advStateLock) {
            if (currentRadioMode == radioMode) return
            currentRadioMode = radioMode
            if (adv == null) return
            val data = latestServiceData ?: return

            when {
                useLegacyAdvertising -> {
                    legacyRestartData = data
                }

                currentAdvertisingSet != null -> {
                    if (!pendingParameterUpdate) {
                        pendingParameterUpdate = true
                        try {
                            currentAdvertisingSet?.enableAdvertising(false, 0, 0)
                        } catch (e: Exception) {
                            callbacks?.onTransportLog("AdvertisingSet parameter update failed (${e.message}); falling back to legacy")
                            switchToLegacyLocked(adv)
                            legacyRestartData = data
                        }
                    }
                }

                isAdvertisingSetStarting -> {
                    pendingParameterUpdate = true
                }
            }
        }

        legacyRestartData?.let { data ->
            restartLegacyAdvertisingImmediate(adv!!, data, radioMode)
        }
    }

    override fun updateScanMode(scanMode: MeshScanMode) {
        if (currentScanMode == scanMode) return
        currentScanMode = scanMode
        if (isScanning) {
            stopScanning()
            startScanning()
            callbacks?.onTransportLog("Scan mode -> $scanMode")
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

    private fun startModernAdvertisingSetLocked(
        adv: BluetoothLeAdvertiser,
        serviceData: ByteArray,
        radioMode: HawkNetRadioMode,
    ): Boolean {
        return try {
            isAdvertisingSetStarting = true
            startedSetRadioMode = radioMode
            pendingParameterUpdate = false
            pendingScanResponseUpdate = false
            adv.startAdvertisingSet(
                buildAdvertisingSetParameters(radioMode),
                buildAdvertiseData(),
                buildScanResponseData(serviceData),
                null,
                null,
                advertisingSetCallback,
            )
            true
        } catch (e: Exception) {
            callbacks?.onTransportLog("startAdvertisingSet failed (${e.message}); falling back to legacy")
            switchToLegacyLocked(adv)
            false
        }
    }

    private fun switchToLegacyLocked(adv: BluetoothLeAdvertiser) {
        useLegacyAdvertising = true
        isAdvertisingSetStarting = false
        pendingParameterUpdate = false
        pendingScanResponseUpdate = false
        startedSetRadioMode = null
        if (currentAdvertisingSet != null) {
            try {
                adv.stopAdvertisingSet(advertisingSetCallback)
            } catch (_: Exception) {
            }
            currentAdvertisingSet = null
        }
    }

    private suspend fun startLegacyAdvertising(
        adv: BluetoothLeAdvertiser,
        serviceData: ByteArray,
        radioMode: HawkNetRadioMode,
    ) {
        if (isLegacyAdvertising) {
            stopLegacyAdvertising()
            delay(60L)
        }
        startLegacyAdvertisingNow(adv, serviceData, radioMode)
    }

    private fun restartLegacyAdvertisingImmediate(
        adv: BluetoothLeAdvertiser,
        serviceData: ByteArray,
        radioMode: HawkNetRadioMode,
    ) {
        if (isLegacyAdvertising) {
            stopLegacyAdvertising()
        }
        startLegacyAdvertisingNow(adv, serviceData, radioMode)
    }

    private fun startLegacyAdvertisingNow(
        adv: BluetoothLeAdvertiser,
        serviceData: ByteArray,
        radioMode: HawkNetRadioMode,
    ) {
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(legacyAdvertiseModeFor(radioMode))
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .build()

        try {
            adv.startAdvertising(settings, buildAdvertiseData(), buildScanResponseData(serviceData), advertiseCallback)
            isLegacyAdvertising = true
        } catch (e: Exception) {
            callbacks?.onTransportLog("Legacy advertising failed: ${e.message}")
        }
    }

    private fun stopAdvertising() {
        val adv = advertiser
        synchronized(advStateLock) {
            if (currentAdvertisingSet != null || isAdvertisingSetStarting) {
                try {
                    adv?.stopAdvertisingSet(advertisingSetCallback)
                } catch (_: Exception) {
                }
            }
            currentAdvertisingSet = null
            isAdvertisingSetStarting = false
            pendingParameterUpdate = false
            pendingScanResponseUpdate = false
            startedSetRadioMode = null
            useLegacyAdvertising = false
            latestServiceData = null
        }
        stopLegacyAdvertising()
    }

    private fun stopLegacyAdvertising() {
        if (!isLegacyAdvertising) return
        try {
            advertiser?.stopAdvertising(advertiseCallback)
        } catch (_: Exception) {
        }
        isLegacyAdvertising = false
    }

    private fun startScanning() {
        val sc = scanner ?: return
        if (isScanning) return

        val filter = ScanFilter.Builder()
            .setServiceUuid(serviceParcelUuid)
            .build()

        val settings = ScanSettings.Builder()
            .setScanMode(androidScanModeFor(currentScanMode))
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

    private fun buildAdvertiseData(): AdvertiseData = AdvertiseData.Builder()
        .setIncludeDeviceName(false)
        .addServiceUuid(serviceParcelUuid)
        .build()

    private fun buildScanResponseData(serviceData: ByteArray): AdvertiseData = AdvertiseData.Builder()
        .setIncludeDeviceName(false)
        .addServiceData(serviceParcelUuid, serviceData)
        .build()

    private fun buildAdvertisingSetParameters(radioMode: HawkNetRadioMode): AdvertisingSetParameters =
        AdvertisingSetParameters.Builder()
            .setLegacyMode(true)
            .setConnectable(true)
            .setScannable(true)
            .setInterval(advertisingSetIntervalFor(radioMode))
            .setTxPowerLevel(AdvertisingSetParameters.TX_POWER_HIGH)
            .build()

    private fun advertisingSetIntervalFor(radioMode: HawkNetRadioMode): Int = when (radioMode) {
        HawkNetRadioMode.ACTIVE -> AdvertisingSetParameters.INTERVAL_LOW
        HawkNetRadioMode.QUIET -> AdvertisingSetParameters.INTERVAL_MEDIUM
        HawkNetRadioMode.IDLE -> AdvertisingSetParameters.INTERVAL_HIGH
    }

    private fun legacyAdvertiseModeFor(radioMode: HawkNetRadioMode): Int = when (radioMode) {
        HawkNetRadioMode.ACTIVE -> AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY
        HawkNetRadioMode.QUIET -> AdvertiseSettings.ADVERTISE_MODE_BALANCED
        HawkNetRadioMode.IDLE -> AdvertiseSettings.ADVERTISE_MODE_LOW_POWER
    }

    private fun androidScanModeFor(scanMode: MeshScanMode): Int = when (scanMode) {
        MeshScanMode.LOW_LATENCY -> ScanSettings.SCAN_MODE_LOW_LATENCY
        MeshScanMode.BALANCED -> ScanSettings.SCAN_MODE_BALANCED
    }

    private val advertisingSetCallback = object : AdvertisingSetCallback() {
        override fun onAdvertisingSetStarted(
            advertisingSet: AdvertisingSet?,
            txPower: Int,
            status: Int,
        ) {
            var fallbackData: ByteArray? = null
            var fallbackMode: HawkNetRadioMode = currentRadioMode
            val adv = advertiser

            synchronized(advStateLock) {
                isAdvertisingSetStarting = false
                if (status != ADVERTISE_SUCCESS || advertisingSet == null) {
                    callbacks?.onTransportLog("AdvertisingSet start failed (status=$status); falling back to legacy")
                    if (adv != null) {
                        switchToLegacyLocked(adv)
                    } else {
                        useLegacyAdvertising = true
                    }
                    fallbackData = latestServiceData
                    fallbackMode = currentRadioMode
                } else {
                    currentAdvertisingSet = advertisingSet
                    callbacks?.onTransportLog("AdvertisingSet started (mode=$startedSetRadioMode, digest=$lastAdvertisedDigestPreview)")

                    if (pendingScanResponseUpdate) {
                        pendingScanResponseUpdate = false
                        latestServiceData?.let { data ->
                            runCatching { advertisingSet.setScanResponseData(buildScanResponseData(data)) }
                        }
                    }

                    if (pendingParameterUpdate || startedSetRadioMode != currentRadioMode) {
                        pendingParameterUpdate = true
                        runCatching { advertisingSet.enableAdvertising(false, 0, 0) }
                    }
                }
            }

            if (fallbackData != null && adv != null) {
                restartLegacyAdvertisingImmediate(adv, fallbackData!!, fallbackMode)
            }
        }

        override fun onAdvertisingSetStopped(advertisingSet: AdvertisingSet?) {
            synchronized(advStateLock) {
                if (currentAdvertisingSet === advertisingSet) {
                    currentAdvertisingSet = null
                    pendingParameterUpdate = false
                    pendingScanResponseUpdate = false
                }
            }
        }

        override fun onScanResponseDataSet(advertisingSet: AdvertisingSet?, status: Int) {
            if (status == ADVERTISE_SUCCESS) {
                callbacks?.onTransportLog("Advertising digest=$lastAdvertisedDigestPreview")
            } else {
                callbacks?.onTransportLog("ScanResponse update failed (status=$status)")
            }
        }

        override fun onAdvertisingEnabled(
            advertisingSet: AdvertisingSet?,
            enable: Boolean,
            status: Int,
        ) {
            val adv = advertiser
            var fallbackData: ByteArray? = null
            var fallbackMode: HawkNetRadioMode = currentRadioMode

            synchronized(advStateLock) {
                if (advertisingSet == null || currentAdvertisingSet !== advertisingSet) return
                if (!enable && pendingParameterUpdate) {
                    if (status == ADVERTISE_SUCCESS) {
                        val targetMode = currentRadioMode
                        startedSetRadioMode = targetMode
                        try {
                            advertisingSet.setAdvertisingParameters(buildAdvertisingSetParameters(targetMode))
                        } catch (e: Exception) {
                            callbacks?.onTransportLog("setAdvertisingParameters failed (${e.message}); falling back to legacy")
                            if (adv != null) switchToLegacyLocked(adv)
                            fallbackData = latestServiceData
                            fallbackMode = targetMode
                        }
                    } else {
                        callbacks?.onTransportLog("Disable advertising failed (status=$status); falling back to legacy")
                        if (adv != null) switchToLegacyLocked(adv)
                        fallbackData = latestServiceData
                        fallbackMode = currentRadioMode
                    }
                }
            }

            if (fallbackData != null && adv != null) {
                restartLegacyAdvertisingImmediate(adv, fallbackData!!, fallbackMode)
            }
        }

        override fun onAdvertisingParametersUpdated(
            advertisingSet: AdvertisingSet?,
            txPower: Int,
            status: Int,
        ) {
            val adv = advertiser
            var fallbackData: ByteArray? = null
            var fallbackMode: HawkNetRadioMode = currentRadioMode

            synchronized(advStateLock) {
                if (advertisingSet == null || currentAdvertisingSet !== advertisingSet) return
                if (status == ADVERTISE_SUCCESS) {
                    if (startedSetRadioMode != currentRadioMode) {
                        // Another radio mode transition happened mid-update; apply the latest mode now while disabled
                        val targetMode = currentRadioMode
                        startedSetRadioMode = targetMode
                        runCatching { advertisingSet.setAdvertisingParameters(buildAdvertisingSetParameters(targetMode)) }
                    } else {
                        pendingParameterUpdate = false
                        runCatching { advertisingSet.enableAdvertising(true, 0, 0) }
                        callbacks?.onTransportLog("Advertising interval updated (mode=$startedSetRadioMode)")
                    }
                } else {
                    callbacks?.onTransportLog("Advertising parameters update failed (status=$status); falling back to legacy")
                    if (adv != null) switchToLegacyLocked(adv)
                    fallbackData = latestServiceData
                    fallbackMode = currentRadioMode
                }
            }

            if (fallbackData != null && adv != null) {
                restartLegacyAdvertisingImmediate(adv, fallbackData!!, fallbackMode)
            }
        }
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            callbacks?.onTransportLog("Advertising digest=$lastAdvertisedDigestPreview (legacy, mode=$currentRadioMode)")
        }

        override fun onStartFailure(errorCode: Int) {
            isLegacyAdvertising = false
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
