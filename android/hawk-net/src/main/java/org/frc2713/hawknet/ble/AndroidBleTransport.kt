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
import org.frc2713.hawknet.HawkNetClient
import org.frc2713.hawknet.HawkNetErrorReason
import org.frc2713.hawknet.HawkNetRadioMode
import org.frc2713.hawknet.engine.MeshConnection
import org.frc2713.hawknet.engine.MeshScanMode
import org.frc2713.hawknet.engine.MeshTransport
import org.frc2713.hawknet.engine.MeshTransportCallbacks
import org.frc2713.hawknet.engine.MeshTransportStartResult
import org.frc2713.hawknet.protocol.HawkNetProtocol
import java.util.UUID

@SuppressLint("MissingPermission")
internal class AndroidBleTransport(
    private val context: Context,
    private val serviceUuid: UUID,
) : MeshTransport {
    private val serviceParcelUuid = ParcelUuid(serviceUuid)
    private val devicesLock = Any()
    private val devicesByAddress = object : LinkedHashMap<String, BluetoothDevice>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, BluetoothDevice>?): Boolean =
            size > MAX_CACHED_DEVICES
    }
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

    override fun start(callbacks: MeshTransportCallbacks): MeshTransportStartResult {
        fun fail(
            reason: HawkNetErrorReason,
            message: String,
            reset: Boolean = false,
            stopServer: Boolean = false,
        ): MeshTransportStartResult.Failed {
            callbacks.onTransportLog(message)
            if (stopServer) {
                runCatching { serverController.stop() }
            }
            if (reset) {
                this.callbacks = null
                advertiser = null
                scanner = null
            }
            return MeshTransportStartResult.Failed(reason, message)
        }

        if (!HawkNetClient.hasRequiredPermissions(context)) {
            return fail(HawkNetErrorReason.MISSING_PERMISSIONS, "Missing required Bluetooth runtime permissions")
        }

        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = btManager?.adapter
            ?: return fail(HawkNetErrorReason.BLE_UNSUPPORTED, "Bluetooth hardware unavailable on this device")
        if (!adapter.isEnabled) {
            return fail(HawkNetErrorReason.BLUETOOTH_DISABLED, "Bluetooth is turned off")
        }

        val adv = adapter.bluetoothLeAdvertiser
        val sc = adapter.bluetoothLeScanner
        if (adv == null || sc == null) {
            return fail(HawkNetErrorReason.BLE_UNSUPPORTED, "BLE advertiser or scanner unavailable on this device")
        }

        this.callbacks = callbacks
        advertiser = adv
        scanner = sc

        val serverStarted = try {
            serverController.start { conn -> callbacks.onIncomingConnection(conn) }
        } catch (e: SecurityException) {
            return fail(
                HawkNetErrorReason.MISSING_PERMISSIONS,
                "Bluetooth permission denied starting GATT server: ${e.message}",
                reset = true,
            )
        }

        if (!serverStarted) {
            return fail(HawkNetErrorReason.GATT_SERVER_FAILED, "Failed to start GATT server", reset = true)
        }

        try {
            startScanning()
        } catch (e: SecurityException) {
            return fail(
                HawkNetErrorReason.MISSING_PERMISSIONS,
                "Bluetooth permission denied starting BLE scan: ${e.message}",
                reset = true,
                stopServer = true,
            )
        }
        return MeshTransportStartResult.Started
    }

    override fun stop() {
        stopScanning()
        stopAdvertising()
        try {
            serverController.stop()
        } catch (_: SecurityException) {
        }
        synchronized(devicesLock) {
            devicesByAddress.clear()
        }
        callbacks = null
    }

    override suspend fun updateAdvertisement(serviceData: ByteArray) {
        serverController.updateBeacon(serviceData)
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
            if (!HawkNetClient.hasRequiredPermissions(context)) {
                callbacks?.onTransportLog("Scan mode update skipped: missing Bluetooth permissions")
                return
            }
            stopScanning()
            try {
                startScanning()
                callbacks?.onTransportLog("Scan mode -> $scanMode")
            } catch (e: SecurityException) {
                callbacks?.onTransportLog("Scan mode update denied: ${e.message}")
            }
        }
    }

    override fun pruneDevices(activeAddresses: Set<String>) {
        synchronized(devicesLock) {
            devicesByAddress.keys.removeIf { it !in activeAddresses }
        }
    }

    override suspend fun openSession(peerAddress: String, peerIdHex: String): MeshConnection? {
        if (!HawkNetClient.hasRequiredPermissions(context)) {
            callbacks?.onTransportLog("Cannot open Sync Session: missing Bluetooth permissions")
            return null
        }
        val device = synchronized(devicesLock) { devicesByAddress[peerAddress] } ?: return null
        val client = BleGattClientSession(
            context = context,
            serviceUuid = serviceUuid,
            device = device,
            peerIdHex = peerIdHex,
            log = { callbacks?.onTransportLog(it) },
        )
        return try {
            client.connect()
        } catch (e: SecurityException) {
            callbacks?.onTransportLog("Bluetooth permission denied connecting to $peerIdHex: ${e.message}")
            null
        }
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
        stopLegacyAdvertising()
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
        } catch (e: SecurityException) {
            throw e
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
        private fun fallbackToLegacyAdvertising(
            adv: BluetoothLeAdvertiser?,
            reason: String,
            mode: HawkNetRadioMode? = null,
        ) {
            val fallback = synchronized(advStateLock) {
                callbacks?.onTransportLog("$reason; falling back to legacy")
                if (adv != null) {
                    switchToLegacyLocked(adv)
                } else {
                    useLegacyAdvertising = true
                }
                latestServiceData?.let { it to (mode ?: currentRadioMode) }
            }
            if (fallback != null && adv != null) {
                restartLegacyAdvertisingImmediate(adv, fallback.first, fallback.second)
            }
        }

        override fun onAdvertisingSetStarted(
            advertisingSet: AdvertisingSet?,
            txPower: Int,
            status: Int,
        ) {
            val adv = advertiser
            var fallbackReason: String? = null

            synchronized(advStateLock) {
                isAdvertisingSetStarting = false
                if (status != ADVERTISE_SUCCESS || advertisingSet == null) {
                    fallbackReason = "AdvertisingSet start failed (status=$status)"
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

            fallbackReason?.let { fallbackToLegacyAdvertising(adv, it) }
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
            var fallbackReason: String? = null
            var fallbackMode: HawkNetRadioMode? = null

            synchronized(advStateLock) {
                if (advertisingSet == null || currentAdvertisingSet !== advertisingSet) return
                if (!enable && pendingParameterUpdate) {
                    if (status == ADVERTISE_SUCCESS) {
                        val targetMode = currentRadioMode
                        startedSetRadioMode = targetMode
                        try {
                            advertisingSet.setAdvertisingParameters(buildAdvertisingSetParameters(targetMode))
                        } catch (e: Exception) {
                            fallbackReason = "setAdvertisingParameters failed (${e.message})"
                            fallbackMode = targetMode
                        }
                    } else {
                        fallbackReason = "Disable advertising failed (status=$status)"
                    }
                }
            }

            fallbackReason?.let { fallbackToLegacyAdvertising(adv, it, fallbackMode) }
        }

        override fun onAdvertisingParametersUpdated(
            advertisingSet: AdvertisingSet?,
            txPower: Int,
            status: Int,
        ) {
            val adv = advertiser
            var fallbackReason: String? = null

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
                    fallbackReason = "Advertising parameters update failed (status=$status)"
                }
            }

            fallbackReason?.let { fallbackToLegacyAdvertising(adv, it) }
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
            synchronized(devicesLock) {
                devicesByAddress[device.address] = device
            }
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

    private companion object {
        const val MAX_CACHED_DEVICES = 512
    }
}
