package org.frc2713.hawknet.engine

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.frc2713.hawknet.HawkNetPeer
import org.frc2713.hawknet.HawkNetRecord
import org.frc2713.hawknet.protocol.HawkNetProtocol
import org.frc2713.hawknet.protocol.RecordEnvelope
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal class MeshEngine(
    private val identity: PeerIdentity,
    private val store: MeshLocalStore,
    private val transport: MeshTransport,
    private val config: MeshEngineConfig = MeshEngineConfig(),
    private val clock: () -> Long = System::currentTimeMillis,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val onLog: (String) -> Unit = {},
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val advMutex = Mutex()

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
        var address: String,
        var rssi: Int,
        var digestHex: String,
        var lastSeenMs: Long,
        var lastSyncAttemptMs: Long = 0L,
        var isSyncing: Boolean = false,
    )

    private val trackedPeers = ConcurrentHashMap<String, TrackedPeer>()
    private var schedulerJob: Job? = null
    private var digestRefreshJob: Job? = null
    private var lastAdvertisedDigestHex: String? = null
    private var activeSyncPeerId: String? = null

    private val transportCallbacks = object : MeshTransportCallbacks {
        override fun onAdvertisementReceived(address: String, rssi: Int, serviceData: ByteArray) {
            handleAdvertisement(address, rssi, serviceData)
        }

        override fun onIncomingConnection(connection: MeshConnection) {
            scope.launch {
                MeshSyncSession.runServer(
                    connection = connection,
                    getLocalUuids = { store.getAllUuidsSorted() },
                    getRecordsByUuids = { store.getByUuids(it) },
                    onRecordReceived = { envelope -> handleReceivedRecord(envelope) },
                    log = { appendLog(it) },
                )
            }
        }

        override fun onTransportLog(message: String) = appendLog(message)
    }

    fun start() {
        if (_isRunning.value) return
        _isRunning.value = true
        if (!transport.start(transportCallbacks)) {
            _isRunning.value = false
            return
        }
        scope.launch {
            refreshDigestAndAdvertising()
            startScheduler()
        }
        appendLog("Mesh started (peerId=${identity.peerIdHex})")
    }

    fun stop() {
        if (!_isRunning.value) return
        _isRunning.value = false
        schedulerJob?.cancel()
        schedulerJob = null
        digestRefreshJob?.cancel()
        digestRefreshJob = null
        activeSyncPeerId = null
        lastAdvertisedDigestHex = null
        transport.stop()
        trackedPeers.clear()
        _peers.value = emptyList()
        appendLog("Mesh stopped")
    }

    suspend fun publish(
        recordType: String,
        jsonPayload: String,
        uuid: String = UUID.randomUUID().toString(),
    ): HawkNetRecord {
        require(recordType.isNotBlank() && recordType.length <= 64) {
            "recordType must be 1..64 non-blank characters"
        }
        require(jsonPayload.toByteArray(Charsets.UTF_8).size <= HawkNetProtocol.MAX_RECORD_JSON_BYTES) {
            "jsonPayload exceeds ${HawkNetProtocol.MAX_RECORD_JSON_BYTES} bytes"
        }
        val now = clock()
        val record = HawkNetRecord(
            uuid = uuid,
            recordType = recordType,
            jsonPayload = jsonPayload,
            originPeerId = identity.peerIdHex,
            hopCount = 0,
            createdAtMs = now,
            receivedAtMs = now,
        )
        store.insertIgnore(record)
        onLocalRecordsChanged()
        return record
    }

    fun observeRecords(): Flow<List<HawkNetRecord>> = store.observeAll()

    fun observeRecordsByType(recordType: String): Flow<List<HawkNetRecord>> = store.observeByType(recordType)

    suspend fun getLatestByType(recordType: String): HawkNetRecord? = store.getLatestByType(recordType)

    suspend fun clearLocalRecords() {
        store.deleteAll()
        onLocalRecordsChanged()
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
        val record = HawkNetRecord(
            uuid = envelope.uuid,
            recordType = envelope.recordType,
            jsonPayload = envelope.jsonPayload,
            originPeerId = envelope.originPeerId,
            hopCount = envelope.hopCount + 1,
            createdAtMs = envelope.createdAtMs,
            receivedAtMs = clock(),
        )
        val inserted = store.insertIgnore(record)
        if (inserted) {
            scheduleDigestRefresh()
        }
        return inserted
    }

    private fun scheduleDigestRefresh() {
        digestRefreshJob?.cancel()
        digestRefreshJob = scope.launch {
            delay(config.digestDebounceMs)
            refreshDigestAndAdvertising()
            publishPeerList()
        }
    }

    private suspend fun refreshDigestAndAdvertising() {
        advMutex.withLock {
            val uuids = store.getAllUuidsSorted()
            val digest = HawkNetProtocol.computeStateDigest(uuids)
            val hex = HawkNetProtocol.toHex(digest)
            _localDigestHex.value = hex

            if (_isRunning.value && lastAdvertisedDigestHex != hex) {
                val serviceData = HawkNetProtocol.encodeServiceData(identity.peerIdBytes, digest)
                transport.updateAdvertisement(serviceData)
                lastAdvertisedDigestHex = hex
            }
        }
    }

    private fun handleAdvertisement(address: String, rssi: Int, serviceData: ByteArray) {
        if (!_isRunning.value) return
        val (peerIdHex, digestHex) = HawkNetProtocol.decodeServiceData(serviceData) ?: return
        if (peerIdHex == identity.peerIdHex) return

        val now = clock()
        val existing = trackedPeers[peerIdHex]
        if (existing == null) {
            trackedPeers[peerIdHex] = TrackedPeer(
                peerIdHex = peerIdHex,
                address = address,
                rssi = rssi,
                digestHex = digestHex,
                lastSeenMs = now,
            )
            appendLog("Discovered peer $peerIdHex (digest=${digestHex.take(8)}, rssi=$rssi)")
            publishPeerList()
        } else {
            val digestChanged = existing.digestHex != digestHex
            existing.address = address
            existing.rssi = rssi
            existing.digestHex = digestHex
            existing.lastSeenMs = now
            if (digestChanged) {
                existing.lastSyncAttemptMs = 0L
                appendLog("Peer $peerIdHex digest -> ${digestHex.take(8)}")
            }
            publishPeerList()
        }
    }

    private fun startScheduler() {
        schedulerJob?.cancel()
        schedulerJob = scope.launch {
            while (isActive && _isRunning.value) {
                delay(config.schedulerIntervalMs)
                val now = clock()
                val staleCutoff = now - config.stalePeerTimeoutMs
                val removed = trackedPeers.entries.removeIf {
                    it.value.lastSeenMs < staleCutoff && !it.value.isSyncing
                }
                if (removed) publishPeerList()

                if (activeSyncPeerId != null) continue

                val localDigest = _localDigestHex.value
                val candidate = trackedPeers.values
                    .filter { peer ->
                        peer.digestHex != localDigest &&
                            HawkNetProtocol.shouldInitiate(identity.peerIdHex, peer.peerIdHex) &&
                            (now - peer.lastSyncAttemptMs) >= config.syncRetryCooldownMs
                    }
                    .sortedWith(compareByDescending<TrackedPeer> { it.rssi }.thenBy { it.lastSyncAttemptMs })
                    .firstOrNull()

                if (candidate != null) {
                    activeSyncPeerId = candidate.peerIdHex
                    candidate.isSyncing = true
                    candidate.lastSyncAttemptMs = now
                    publishPeerList()

                    try {
                        val connection = transport.openSession(candidate.address, candidate.peerIdHex)
                        if (connection != null) {
                            MeshSyncSession.runClient(
                                scope = scope,
                                connection = connection,
                                peerIdHex = candidate.peerIdHex,
                                getLocalUuids = { store.getAllUuidsSorted() },
                                getRecordsByUuids = { store.getByUuids(it) },
                                onRecordReceived = { env -> handleReceivedRecord(env) },
                                timeoutMs = config.sessionTimeoutMs,
                                clock = clock,
                                log = { appendLog(it) },
                            )
                        }
                    } finally {
                        candidate.isSyncing = false
                        candidate.lastSyncAttemptMs = clock()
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
                    address = p.address,
                    rssi = p.rssi,
                    digestHex = p.digestHex,
                    isInSync = p.digestHex == localDigest,
                    isSyncing = p.isSyncing,
                    weInitiate = HawkNetProtocol.shouldInitiate(identity.peerIdHex, p.peerIdHex),
                    lastSeenMs = p.lastSeenMs,
                )
            }
        _peers.value = list
    }

    private fun appendLog(message: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(clock()))
        val line = "[$ts] $message"
        onLog(line)
        val updated = (_logs.value + line).takeLast(120)
        _logs.value = updated
    }
}
