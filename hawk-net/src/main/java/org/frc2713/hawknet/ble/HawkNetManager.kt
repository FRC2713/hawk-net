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
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.frc2713.hawknet.HawkNetPeer
import org.frc2713.hawknet.data.PeerIdentityStore
import org.frc2713.hawknet.data.RecordDao
import org.frc2713.hawknet.data.RecordEntity
import org.frc2713.hawknet.protocol.HawkNetProtocol
import org.frc2713.hawknet.protocol.RecordEnvelope
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

@SuppressLint("MissingPermission")
internal class HawkNetManager(
    private val context: Context,
    private val recordDao: RecordDao,
    private val identityStore: PeerIdentityStore,
    private val serviceUuid: UUID,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _localDigestHex = MutableStateFlow("")
    val localDigestHex: StateFlow<String> = _localDigestHex.asStateFlow()

    private val _peers = MutableStateFlow<List<HawkNetPeer>>(emptyList())
    val peers: StateFlow<List<HawkNetPeer>> = _peers.asStateFlow()

    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs.asStateFlow()

    private data class TrackedPeer(
        val peerIdHex: String,
        var device: BluetoothDevice,
        var rssi: Int,
        var digestHex: String,
        var lastSeenMs: Long,
        var lastSyncAttemptMs: Long = 0L,
        var isSyncing: Boolean = false,
    )

    private val trackedPeers = ConcurrentHashMap<String, TrackedPeer>()
    private val serviceParcelUuid = ParcelUuid(serviceUuid)

    private var advertiser: BluetoothLeAdvertiser? = null
    private var scanner: BluetoothLeScanner? = null
    private var schedulerJob: Job? = null
    private var digestRefreshJob: Job? = null
    private var isAdvertising = false
    private var isScanning = false
    private var activeSyncPeerId: String? = null
    private var lastAdvertisedDigestHex: String? = null
    private val advMutex = Mutex()

    @Volatile
    private var currentDigestBytes: ByteArray = HawkNetProtocol.computeStateDigest(emptyList())

    private val serverController = BleGattServerController(
        context = context,
        scope = scope,
        serviceUuid = serviceUuid,
        getLocalUuids = { recordDao.getAllUuidsSorted() },
        getRecordsByUuids = { recordDao.getByUuids(it) },
        onRecordReceived = { envelope -> handleReceivedRecord(envelope) },
        log = { appendLog(it) },
    )

    fun start() {
        if (_isRunning.value) return
        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = btManager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            appendLog("Bluetooth is off or unavailable")
            return
        }

        advertiser = adapter.bluetoothLeAdvertiser
        scanner = adapter.bluetoothLeScanner
        if (advertiser == null || scanner == null) {
            appendLog("BLE advertiser or scanner unavailable on this device")
            return
        }

        if (!serverController.start()) {
            appendLog("Failed to start GATT server")
            return
        }

        _isRunning.value = true
        scope.launch {
            refreshDigestAndAdvertising()
            startScanning()
            startScheduler()
        }
        appendLog("Mesh started (peerId=${identityStore.peerIdHex})")
    }

    fun stop() {
        if (!_isRunning.value) return
        _isRunning.value = false
        schedulerJob?.cancel()
        schedulerJob = null
        stopScanning()
        stopAdvertising()
        serverController.stop()
        trackedPeers.clear()
        _peers.value = emptyList()
        appendLog("Mesh stopped")
    }

    fun onLocalRecordsChanged() {
        scope.launch {
            refreshDigestAndAdvertising()
            val localDigest = _localDigestHex.value
            trackedPeers.values.forEach { peer ->
                if (peer.digestHex != localDigest && !peer.isSyncing) {
                    peer.lastSyncAttemptMs = 0L
                }
            }
            publishPeerList()
        }
    }

    private suspend fun handleReceivedRecord(envelope: RecordEnvelope): Boolean {
        val entity = RecordEntity(
            uuid = envelope.uuid,
            recordType = envelope.recordType,
            jsonPayload = envelope.jsonPayload,
            originPeerId = envelope.originPeerId,
            hopCount = envelope.hopCount + 1,
            createdAtMs = envelope.createdAtMs,
            receivedAtMs = System.currentTimeMillis(),
        )
        val rowId = recordDao.insertIgnore(entity)
        if (rowId != -1L) {
            scheduleDigestRefresh()
            return true
        }
        return false
    }

    private fun scheduleDigestRefresh() {
        digestRefreshJob?.cancel()
        digestRefreshJob = scope.launch {
            delay(150L)
            refreshDigestAndAdvertising()
            publishPeerList()
        }
    }

    private suspend fun refreshDigestAndAdvertising() {
        advMutex.withLock {
            val uuids = recordDao.getAllUuidsSorted()
            val digest = HawkNetProtocol.computeStateDigest(uuids)
            val hex = HawkNetProtocol.toHex(digest)
            currentDigestBytes = digest
            _localDigestHex.value = hex

            if (_isRunning.value && (!isAdvertising || lastAdvertisedDigestHex != hex)) {
                restartAdvertising(digest, hex)
            }
        }
    }

    private suspend fun restartAdvertising(digestBytes: ByteArray, digestHex: String) {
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

        val serviceData = HawkNetProtocol.encodeServiceData(identityStore.peerIdBytes, digestBytes)
        val scanResponse = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceData(serviceParcelUuid, serviceData)
            .build()

        try {
            adv.startAdvertising(settings, advData, scanResponse, advertiseCallback)
            isAdvertising = true
            lastAdvertisedDigestHex = digestHex
        } catch (e: Exception) {
            appendLog("Advertising failed: ${e.message}")
        }
    }

    private fun stopAdvertising() {
        if (!isAdvertising) return
        try {
            advertiser?.stopAdvertising(advertiseCallback)
        } catch (_: Exception) {
        }
        isAdvertising = false
        lastAdvertisedDigestHex = null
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
            appendLog("Scan start failed: ${e.message}")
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

    private fun startScheduler() {
        schedulerJob?.cancel()
        schedulerJob = scope.launch {
            while (isActive && _isRunning.value) {
                delay(500L)
                val now = System.currentTimeMillis()
                val staleCutoff = now - 15_000L
                val removed = trackedPeers.entries.removeIf { it.value.lastSeenMs < staleCutoff && !it.value.isSyncing }
                if (removed) publishPeerList()

                if (activeSyncPeerId != null) continue

                val localDigest = _localDigestHex.value
                val candidate = trackedPeers.values
                    .filter { peer ->
                        peer.digestHex != localDigest &&
                            HawkNetProtocol.shouldInitiate(identityStore.peerIdHex, peer.peerIdHex) &&
                            (now - peer.lastSyncAttemptMs) >= 4_000L
                    }
                    .sortedWith(compareByDescending<TrackedPeer> { it.rssi }.thenBy { it.lastSyncAttemptMs })
                    .firstOrNull()

                if (candidate != null) {
                    activeSyncPeerId = candidate.peerIdHex
                    candidate.isSyncing = true
                    candidate.lastSyncAttemptMs = now
                    publishPeerList()

                    val session = BleGattClientSession(
                        context = context,
                        scope = scope,
                        serviceUuid = serviceUuid,
                        device = candidate.device,
                        peerIdHex = candidate.peerIdHex,
                        getLocalUuids = { recordDao.getAllUuidsSorted() },
                        getRecordsByUuids = { recordDao.getByUuids(it) },
                        onRecordReceived = { env -> handleReceivedRecord(env) },
                        log = { appendLog(it) },
                    )
                    try {
                        session.run()
                    } finally {
                        candidate.isSyncing = false
                        candidate.lastSyncAttemptMs = System.currentTimeMillis()
                        activeSyncPeerId = null
                        publishPeerList()
                    }
                }
            }
        }
    }

    private fun publishPeerList() {
        val localDigest = _localDigestHex.value
        val list = trackedPeers.values
            .sortedBy { it.peerIdHex }
            .map { p ->
                HawkNetPeer(
                    peerIdHex = p.peerIdHex,
                    address = p.device.address,
                    rssi = p.rssi,
                    digestHex = p.digestHex,
                    isInSync = p.digestHex == localDigest,
                    isSyncing = p.isSyncing,
                    weInitiate = HawkNetProtocol.shouldInitiate(identityStore.peerIdHex, p.peerIdHex),
                    lastSeenMs = p.lastSeenMs,
                )
            }
        _peers.value = list
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            appendLog("Advertising digest=${_localDigestHex.value.take(8)}")
        }

        override fun onStartFailure(errorCode: Int) {
            isAdvertising = false
            appendLog("Advertise error code=$errorCode")
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val scanRecord = result.scanRecord ?: return
            val serviceData = scanRecord.getServiceData(serviceParcelUuid) ?: return
            val (peerIdHex, digestHex) = HawkNetProtocol.decodeServiceData(serviceData) ?: return
            if (peerIdHex == identityStore.peerIdHex) return

            val now = System.currentTimeMillis()
            val existing = trackedPeers[peerIdHex]
            if (existing == null) {
                trackedPeers[peerIdHex] = TrackedPeer(
                    peerIdHex = peerIdHex,
                    device = result.device,
                    rssi = result.rssi,
                    digestHex = digestHex,
                    lastSeenMs = now,
                )
                appendLog("Discovered peer $peerIdHex (digest=${digestHex.take(8)}, rssi=${result.rssi})")
                publishPeerList()
            } else {
                val digestChanged = existing.digestHex != digestHex
                existing.device = result.device
                existing.rssi = result.rssi
                existing.digestHex = digestHex
                existing.lastSeenMs = now
                if (digestChanged) {
                    existing.lastSyncAttemptMs = 0L
                    appendLog("Peer $peerIdHex digest -> ${digestHex.take(8)}")
                }
                publishPeerList()
            }
        }

        override fun onScanFailed(errorCode: Int) {
            isScanning = false
            appendLog("Scan failed code=$errorCode")
        }
    }

    private fun appendLog(message: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val line = "[$ts] $message"
        Log.i(TAG, line)
        val updated = (_logs.value + line).takeLast(120)
        _logs.value = updated
    }

    companion object {
        private const val TAG = "HawkNet"
    }
}
