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
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.frc2713.hawknet.HawkNetChannel
import org.frc2713.hawknet.HawkNetEnvelope
import org.frc2713.hawknet.HawkNetPeer
import org.frc2713.hawknet.HawkNetPowerMode
import org.frc2713.hawknet.HawkNetRadioMode
import org.frc2713.hawknet.HawkNetRecord
import org.frc2713.hawknet.HawkNetStats
import org.frc2713.hawknet.RelayBufferConfig
import org.frc2713.hawknet.RelayWillingness
import org.frc2713.hawknet.protocol.ChannelInvite
import org.frc2713.hawknet.protocol.ChannelManifest
import org.frc2713.hawknet.protocol.HawkNetCrypto
import org.frc2713.hawknet.protocol.HawkNetProtocol
import org.frc2713.hawknet.protocol.RecordEnvelope
import org.frc2713.hawknet.protocol.RecordPlaintext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal class MeshEngine(
    private val identity: PeerIdentity,
    private val store: MeshLocalStore,
    private val transport: MeshTransport,
    private val config: MeshEngineConfig = MeshEngineConfig(),
    private val clock: () -> Long = System::currentTimeMillis,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val onLog: (String) -> Unit = {},
    private val candidateScorer: SyncCandidateScorer = LinkQualityCandidateScorer(),
    private val powerStateProvider: DevicePowerStateProvider = StaticDevicePowerStateProvider(),
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val advMutex = Mutex()
    private val channelMutex = Mutex()
    private val statsMutex = Mutex()
    @Volatile
    private var currentLocalWillingness: RelayWillingness = resolveLocalWillingness(powerStateProvider.currentState())
    private val encounterTable = EncounterTable()
    private val relayBuffer = RelayBufferManager(
        store = store,
        configProvider = ::effectiveRelayBufferConfig,
        encounterScoreProvider = encounterTable::scoreFor,
    )

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _localDigestHex = MutableStateFlow("")
    val localDigestHex: StateFlow<String> = _localDigestHex.asStateFlow()

    private val _peers = MutableStateFlow<List<HawkNetPeer>>(emptyList())
    val peers: StateFlow<List<HawkNetPeer>> = _peers.asStateFlow()

    private val _stats = MutableStateFlow(
        HawkNetStats(
            radioMode = initialRadioMode(config.powerMode),
            localRelayWillingness = currentLocalWillingness,
        ),
    )
    val stats: StateFlow<HawkNetStats> = _stats.asStateFlow()

    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs.asStateFlow()

    private val _joinedChannels = MutableStateFlow<List<HawkNetChannel>>(emptyList())
    val joinedChannels: StateFlow<List<HawkNetChannel>> = _joinedChannels.asStateFlow()

    private data class ChannelEntry(
        val stored: StoredChannel,
        val handle: HawkNetChannel,
    )

    private val channelsById = ConcurrentHashMap<String, ChannelEntry>()

    /**
     * Mutable per-Peer state shared between the BLE scan callback thread, sync callbacks and the
     * scheduler coroutine. Every field is volatile for visibility; compound read-modify-write
     * updates synchronize on the instance.
     */
    private class TrackedPeer(
        val peerIdHex: String,
        @Volatile var address: String,
        @Volatile var rssi: Int,
        @Volatile var digestHex: String,
        @Volatile var lastSeenMs: Long,
        @Volatile var lastSyncAttemptMs: Long = 0L,
        @Volatile var lastSyncedRemoteDigestHex: String? = null,
        @Volatile var isSyncing: Boolean = false,
        @Volatile var remoteSubscribedChannelIds: Set<String> = emptySet(),
        @Volatile var linkHealth: PeerLinkHealth = PeerLinkHealth(),
        @Volatile var relayWillingness: RelayWillingness = RelayWillingness.NORMAL,
        @Volatile var mismatchSinceMs: Long? = null,
    )

    private val trackedPeers = ConcurrentHashMap<String, TrackedPeer>()
    private val peerListPublishPending = AtomicBoolean(false)

    /**
     * Decrypted Record plaintext cache. Stored Envelopes are immutable, so a plaintext is reusable as long as
     * the cached entry's IV (random per seal) and payload length still match the stored ciphertext.
     */
    private class CachedPlaintext(val iv: ByteArray, val payloadSize: Int, val plaintext: RecordPlaintext)

    private val plaintextCache = object : LinkedHashMap<String, CachedPlaintext>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedPlaintext>?): Boolean =
            size > PLAINTEXT_CACHE_MAX_ENTRIES
    }
    private val remoteSubscribedByAddress = ConcurrentHashMap<String, Set<String>>()
    @Volatile
    private var cachedSubscribedRecordCount: Int = 0
    @Volatile
    private var cachedRelayBufferRecordCount: Int = 0
    @Volatile
    private var cachedRelayBufferBytes: Long = 0L
    private val recordsRelayedForOthers = AtomicLong(0L)
    private val trickleLock = Any()
    private var lastActivityMs: Long = clock()
    private var lastScanStartMs: Long = clock()
    @Volatile
    private var currentRadioMode: HawkNetRadioMode = initialRadioMode(config.powerMode)
    private var appliedScanMode: MeshScanMode = desiredScanModeFor(currentRadioMode)
    private var schedulerJob: Job? = null
    private var digestRefreshJob: Job? = null
    private var lastAdvertisedDigestHex: String? = null
    private var lastAdvertisedFlags: Int? = null
    @Volatile
    private var activeSyncPeerId: String? = null
    @Volatile
    private var activeSessionDirtiedByOtherSource: Boolean = false

    private val loadChannelsJob: Job = scope.launch {
        channelMutex.withLock {
            val persisted = store.getAllChannels()
            for (ch in persisted) {
                if (!channelsById.containsKey(ch.channelIdHex)) {
                    channelsById[ch.channelIdHex] = ChannelEntry(
                        stored = ch,
                        handle = buildHandle(ch),
                    )
                }
            }
            publishJoinedChannels()
        }
        refreshStorageStats()
    }

    private suspend fun ensureChannelsLoaded() {
        loadChannelsJob.join()
    }

    private val transportCallbacks = object : MeshTransportCallbacks {
        override fun onAdvertisementReceived(address: String, rssi: Int, serviceData: ByteArray) {
            handleAdvertisement(address, rssi, serviceData)
        }

        override fun onIncomingConnection(connection: MeshConnection) {
            scope.launch {
                MeshSyncSession.runServer(
                    connection = connection,
                    callbacks = buildSyncCallbacks(
                        peerIdHex = null,
                        remoteAddress = connection.remoteAddress,
                    ),
                )
            }
        }

        override fun onTransportLog(message: String) = appendLog(message)
    }

    fun start() {
        if (_isRunning.value) return
        _isRunning.value = true
        currentLocalWillingness = resolveLocalWillingness(powerStateProvider.currentState())
        powerStateProvider.startObserving { state -> handlePowerStateChanged(state) }
        synchronized(trickleLock) {
            val now = clock()
            lastActivityMs = if (config.powerMode == HawkNetPowerMode.BATTERY_SAVER) Long.MIN_VALUE else now
            lastScanStartMs = now
            currentRadioMode = initialRadioMode(config.powerMode)
            appliedScanMode = desiredScanModeFor(currentRadioMode)
            transport.updateRadioMode(currentRadioMode)
            transport.updateScanMode(appliedScanMode)
        }
        if (!transport.start(transportCallbacks)) {
            powerStateProvider.stopObserving()
            _isRunning.value = false
            return
        }
        publishStats()
        scope.launch {
            ensureChannelsLoaded()
            refreshDigestAndAdvertising()
            startScheduler()
        }
        appendLog("Mesh started (peerId=${identity.peerIdHex}, willingness=$currentLocalWillingness)")
    }

    fun stop() {
        if (!_isRunning.value) return
        _isRunning.value = false
        powerStateProvider.stopObserving()
        schedulerJob?.cancel()
        schedulerJob = null
        digestRefreshJob?.cancel()
        digestRefreshJob = null
        activeSyncPeerId = null
        lastAdvertisedDigestHex = null
        lastAdvertisedFlags = null
        transport.stop()
        trackedPeers.clear()
        remoteSubscribedByAddress.clear()
        _peers.value = emptyList()
        publishStats()
        appendLog("Mesh stopped")
    }

    suspend fun createChannel(name: String? = null): HawkNetChannel {
        val keyBytes = HawkNetCrypto.generateChannelKey()
        return joinChannel(keyBytes, name)
    }

    suspend fun joinChannel(passphrase: String, name: String? = null): HawkNetChannel {
        val keyBytes = HawkNetCrypto.deriveKeyFromPassphrase(passphrase)
        return joinChannel(keyBytes, name)
    }

    suspend fun joinFromUri(uri: String): HawkNetChannel {
        val parsed = ChannelInvite.parseUri(uri)
        return joinChannel(parsed.keyBytes, parsed.name)
    }

    suspend fun joinChannel(keyBytes: ByteArray, name: String? = null): HawkNetChannel {
        require(keyBytes.size == HawkNetProtocol.CHANNEL_KEY_BYTES) {
            "Channel key must be ${HawkNetProtocol.CHANNEL_KEY_BYTES} bytes"
        }
        ensureChannelsLoaded()
        val keyCopy = keyBytes.copyOf()
        val channelIdHex = HawkNetCrypto.deriveChannelIdHex(keyCopy)
        val cleanName = name?.trim()?.takeIf { it.isNotEmpty() }

        val handle = channelMutex.withLock {
            val existing = channelsById[channelIdHex]
            val effectiveName = cleanName ?: existing?.stored?.name
            val stored = StoredChannel(
                channelIdHex = channelIdHex,
                keyBytes = keyCopy,
                name = effectiveName,
                joinedAtMs = existing?.stored?.joinedAtMs ?: clock(),
            )
            store.upsertChannel(stored)
            encounterTable.removeChannel(channelIdHex)
            promoteBufferedEnvelopesForChannel(channelIdHex, keyCopy)
            val created = buildHandle(stored)
            channelsById[channelIdHex] = ChannelEntry(stored, created)
            publishJoinedChannels()
            appendLog("Joined channel ${channelIdHex.take(8)}${effectiveName?.let { " ($it)" } ?: ""}")
            created
        }
        refreshStorageStats()
        if (_isRunning.value) {
            recordTrickleActivity("channel join")
            onLocalRecordsChanged()
        }
        return handle
    }

    private suspend fun promoteBufferedEnvelopesForChannel(channelIdHex: String, keyBytes: ByteArray) {
        val buffered = store.getEnvelopesByChannel(channelIdHex).filter { it.isRelayBuffer }
        if (buffered.isEmpty()) return
        val invalidUuids = buffered
            .filter { env ->
                runCatching { HawkNetCrypto.openEnvelope(keyBytes, env.toRecordEnvelope()) }.isFailure
            }
            .map { it.uuid }
        if (invalidUuids.isNotEmpty()) {
            store.deleteByUuids(invalidUuids)
        }
        store.markChannelSubscribed(channelIdHex)
    }

    fun getChannel(channelIdHex: String): HawkNetChannel? = channelsById[channelIdHex]?.handle

    suspend fun leaveChannel(channelIdHex: String) {
        ensureChannelsLoaded()
        channelMutex.withLock {
            val removed = channelsById.remove(channelIdHex)
            evictCachedPlaintexts(channelIdHex)
            store.deleteChannel(channelIdHex)
            store.deleteByChannel(channelIdHex)
            if (removed != null) {
                publishJoinedChannels()
                appendLog("Left channel ${channelIdHex.take(8)}")
            }
        }
        if (_isRunning.value) {
            recordTrickleActivity("channel leave")
        }
        refreshDigestAndAdvertising()
        resetStalePeerSyncState()
    }

    suspend fun publish(
        channelIdHex: String,
        recordType: String,
        jsonPayload: String,
        uuid: String = UUID.randomUUID().toString(),
    ): HawkNetRecord {
        ensureChannelsLoaded()
        val entry = channelsById[channelIdHex]
            ?: throw IllegalStateException("Channel $channelIdHex is not joined")

        val now = clock()
        val plaintext = RecordPlaintext(
            recordType = recordType,
            originPeerId = identity.peerIdHex,
            jsonPayload = jsonPayload,
        )
        val envelope = HawkNetCrypto.sealEnvelope(
            keyBytes = entry.stored.keyBytes,
            uuid = uuid,
            channelId = HawkNetProtocol.fromHex(channelIdHex),
            createdAtMs = now,
            plaintext = plaintext,
        )
        val inserted = store.insertIgnore(envelope.toStored(receivedAtMs = now))
        if (inserted) {
            cachePlaintext(channelIdHex, uuid, envelope.payloadBytes, plaintext)
        }
        refreshStorageStats()
        if (_isRunning.value) {
            recordTrickleActivity("publish")
        }
        activeSessionDirtiedByOtherSource = true
        onLocalRecordsChanged()

        return HawkNetRecord(
            uuid = uuid,
            channelIdHex = channelIdHex,
            recordType = recordType,
            jsonPayload = jsonPayload,
            originPeerId = identity.peerIdHex,
            hopCount = 0,
            createdAtMs = now,
            receivedAtMs = now,
        )
    }

    fun observeRecords(channelIdHex: String): Flow<List<HawkNetRecord>> {
        return store.observeEnvelopesByChannel(channelIdHex).map { envelopes ->
            val keyBytes = channelsById[channelIdHex]?.stored?.keyBytes ?: return@map emptyList()
            envelopes.mapNotNull { env -> decryptStoredEnvelope(keyBytes, env) }
        }
    }

    fun observeRecordsByType(channelIdHex: String, recordType: String): Flow<List<HawkNetRecord>> {
        return observeRecords(channelIdHex).map { records ->
            records.filter { it.recordType == recordType }
        }
    }

    fun observeRawEnvelopes(): Flow<List<HawkNetEnvelope>> {
        return store.observeAllEnvelopes().map { envelopes ->
            envelopes.map { it.toHawkNetEnvelope() }
        }
    }

    fun observeRawEnvelopes(channelIdHex: String): Flow<List<HawkNetEnvelope>> {
        return store.observeEnvelopesByChannel(channelIdHex).map { envelopes ->
            envelopes.map { it.toHawkNetEnvelope() }
        }
    }

    suspend fun getLatestByType(channelIdHex: String, recordType: String): HawkNetRecord? {
        ensureChannelsLoaded()
        val keyBytes = channelsById[channelIdHex]?.stored?.keyBytes ?: return null
        // Newest first (stable sort keeps store order for ties), decrypting only until the first match.
        return store.getEnvelopesByChannel(channelIdHex)
            .sortedByDescending { it.createdAtMs }
            .firstNotNullOfOrNull { env ->
                decryptStoredEnvelope(keyBytes, env)?.takeIf { it.recordType == recordType }
            }
    }

    suspend fun clearLocalRecords(channelIdHex: String) {
        evictCachedPlaintexts(channelIdHex)
        store.deleteByChannel(channelIdHex)
        refreshStorageStats()
        onLocalRecordsChanged()
    }

    fun onLocalRecordsChanged() {
        scope.launch {
            refreshDigestAndAdvertising()
            resetStalePeerSyncState()
        }
    }

    private fun resetStalePeerSyncState() {
        val localDigest = _localDigestHex.value
        val now = clock()
        trackedPeers.values.forEach { peer ->
            synchronized(peer) {
                if (peer.digestHex != localDigest) {
                    if (peer.mismatchSinceMs == null) {
                        peer.mismatchSinceMs = now
                    }
                    if (!peer.isSyncing) {
                        val updatedHealth = peer.linkHealth.halveBackoff()
                        peer.linkHealth = updatedHealth
                        if (updatedHealth.consecutiveFailures == 0) {
                            peer.lastSyncAttemptMs = 0L
                        }
                        peer.lastSyncedRemoteDigestHex = null
                    }
                } else {
                    peer.mismatchSinceMs = null
                }
            }
        }
        publishPeerList()
    }

    private fun buildSyncCallbacks(peerIdHex: String?, remoteAddress: String): MeshSyncCallbacks {
        val preSessionGradients = encounterTable.gradientsSnapshot(clock())
        return MeshSyncCallbacks(
            getLocalManifestSnapshot = { buildLocalManifestSnapshot() },
            computeWantedUuids = { remote -> computeWantedUuids(remote) },
            getForwardableEnvelopes = { uuids, remote -> getForwardableEnvelopesInOrder(uuids, remote) },
            onRemoteManifest = { remote ->
                recordRemoteManifest(
                    peerIdHex = peerIdHex,
                    remoteAddress = remoteAddress,
                    remoteManifest = remote,
                )
            },
            onRecordSent = { env -> handleRecordSent(env) },
            onRecordReceived = { env ->
                handleReceivedRecord(
                    envelope = env,
                    sourcePeerIdHex = peerIdHex,
                    preSessionGradients = preSessionGradients,
                )
            },
            log = { appendLog(it) },
        )
    }

    private fun resolveLocalWillingness(powerState: DevicePowerState): RelayWillingness =
        RelayWillingnessResolver.resolve(
            role = config.relayRole,
            powerMode = config.powerMode,
            powerState = powerState,
        )

    private fun effectiveRelayBufferConfig(): RelayBufferConfig =
        RelayBufferConfig.effectiveFor(config.relayBuffer, currentLocalWillingness)

    private fun handlePowerStateChanged(powerState: DevicePowerState) {
        val next = resolveLocalWillingness(powerState)
        if (next == currentLocalWillingness) return
        val previous = currentLocalWillingness
        currentLocalWillingness = next
        appendLog("Relay willingness $previous -> $next")
        publishStats()
        if (_isRunning.value) {
            scope.launch {
                refreshDigestAndAdvertising()
            }
        }
    }

    private suspend fun buildLocalManifestSnapshot(): LocalManifestSnapshot {
        ensureChannelsLoaded()
        val now = clock()
        return ManifestReconciler.buildLocalManifestSnapshot(
            subscribedChannelIds = channelsById.keys.toSet(),
            envelopes = store.getAllEnvelopes(),
            nowMs = now,
            config = effectiveRelayBufferConfig(),
            foreignGradients = encounterTable.gradientsSnapshot(now),
        )
    }

    private suspend fun computeWantedUuids(remoteManifest: List<ChannelManifest>): List<String> {
        ensureChannelsLoaded()
        return ManifestReconciler.computeWantedUuids(
            localSubscribedChannelIds = channelsById.keys.toSet(),
            localKnownUuids = store.getAllUuidsSorted().toSet(),
            remoteManifest = remoteManifest,
            maxForeignPullPerSession = effectiveRelayBufferConfig().maxForeignPullPerSession,
            foreignEncounterScores = encounterTable.scoresSnapshot(clock()),
        )
    }

    private suspend fun getForwardableEnvelopesInOrder(
        uuids: List<String>,
        remoteManifest: List<ChannelManifest>,
    ): List<StoredEnvelope> {
        if (uuids.isEmpty()) return emptyList()
        val now = clock()
        val effectiveConfig = effectiveRelayBufferConfig()
        val byUuid = store.getByUuids(uuids).associateBy { it.uuid }
        return uuids.mapNotNull { uuid ->
            val env = byUuid[uuid] ?: return@mapNotNull null
            if (ManifestReconciler.isForwardableToRemote(env, remoteManifest, now, effectiveConfig)) {
                env
            } else {
                null
            }
        }
    }

    private suspend fun handleReceivedRecord(
        envelope: RecordEnvelope,
        sourcePeerIdHex: String? = null,
        preSessionGradients: Map<String, ChannelGradient>? = null,
    ): Boolean {
        ensureChannelsLoaded()
        if (envelope.protocolVersion != HawkNetProtocol.PROTOCOL_VERSION) {
            appendLog("Dropped envelope ${envelope.uuid.take(8)}: unsupported version ${envelope.protocolVersion}")
            return false
        }
        if (envelope.payloadBytes.size < HawkNetCrypto.MIN_SEALED_PAYLOAD_BYTES) {
            appendLog("Dropped envelope ${envelope.uuid.take(8)}: truncated payload")
            return false
        }
        val effectiveMaxHops = minOf(envelope.maxHops, effectiveRelayBufferConfig().maxHops)
        if (envelope.hopCount >= effectiveMaxHops) {
            appendLog("Dropped envelope ${envelope.uuid.take(8)}: hopCount=${envelope.hopCount} >= maxHops=$effectiveMaxHops")
            return false
        }

        val now = clock()
        val nextHopCount = (envelope.hopCount + 1).coerceAtMost(255)
        val memberEntry = channelsById[envelope.channelIdHex]
        val inserted = if (memberEntry != null) {
            val opened = runCatching {
                HawkNetCrypto.openEnvelope(memberEntry.stored.keyBytes, envelope)
            }.getOrNull()
            if (opened == null) {
                appendLog("Rejected tampered/transplanted envelope ${envelope.uuid.take(8)} for channel ${envelope.channelIdHex.take(8)}")
                return false
            }
            val stored = envelope.toStored(
                receivedAtMs = now,
                hopCountOverride = nextHopCount,
                isRelayBuffer = false,
            )
            store.insertIgnore(stored).also { inserted ->
                if (inserted) cachePlaintext(stored.channelIdHex, stored.uuid, stored.payloadBytes, opened)
            }
        } else {
            val hasPositiveGradient = if (preSessionGradients != null) {
                val g = preSessionGradients[envelope.channelIdHex]
                g != null && g.encounterScore > 0 && g.minHopsToSubscriber < HawkNetProtocol.UNKNOWN_HOPS
            } else {
                encounterTable.hasPositiveGradient(envelope.channelIdHex, now)
            }
            if (envelope.hopCount > HawkNetProtocol.SPRAY_MAX_HOPS && !hasPositiveGradient) {
                appendLog("Dropped hop-${envelope.hopCount} foreign envelope ${envelope.uuid.take(8)}: zero gradient")
                return false
            }
            val stored = envelope.toStored(
                receivedAtMs = now,
                hopCountOverride = nextHopCount,
                isRelayBuffer = true,
            )
            relayBuffer.storeForeignEnvelope(stored, now)
        }

        if (inserted) {
            if (_isRunning.value) {
                recordTrickleActivity("incoming record")
            }
            val currentActivePeer = activeSyncPeerId
            if (currentActivePeer != null && sourcePeerIdHex != currentActivePeer) {
                activeSessionDirtiedByOtherSource = true
            }
            trackedPeers.values.forEach { peer ->
                synchronized(peer) {
                    if (!peer.isSyncing) {
                        if (peer.linkHealth.consecutiveFailures == 0) {
                            peer.lastSyncAttemptMs = 0L
                        }
                        peer.lastSyncedRemoteDigestHex = null
                    }
                }
            }
            refreshStorageStats()
            scheduleDigestRefresh()
        } else if (memberEntry == null) {
            // Foreign store attempts can prune expired Relay Buffer entries even if the incoming envelope was rejected.
            refreshStorageStats()
        }
        return inserted
    }

    private fun StoredEnvelope.toHawkNetEnvelope(): HawkNetEnvelope = HawkNetEnvelope(
        uuid = uuid,
        channelIdHex = channelIdHex,
        protocolVersion = protocolVersion,
        flags = flags,
        createdAtMs = createdAtMs,
        ttlSec = ttlSec,
        hopCount = hopCount,
        maxHops = maxHops,
        payloadBytes = payloadBytes.copyOf(),
        receivedAtMs = receivedAtMs,
        isRelayBuffer = isRelayBuffer,
    )

    private fun cacheKey(channelIdHex: String, uuid: String): String = "$channelIdHex/$uuid"

    private fun cachePlaintext(channelIdHex: String, uuid: String, payload: ByteArray, plaintext: RecordPlaintext) {
        if (payload.size < HawkNetCrypto.GCM_IV_BYTES) return
        val entry = CachedPlaintext(payload.copyOf(HawkNetCrypto.GCM_IV_BYTES), payload.size, plaintext)
        synchronized(plaintextCache) { plaintextCache[cacheKey(channelIdHex, uuid)] = entry }
    }

    private fun cachedPlaintextFor(stored: StoredEnvelope): RecordPlaintext? {
        val entry = synchronized(plaintextCache) { plaintextCache[cacheKey(stored.channelIdHex, stored.uuid)] }
            ?: return null
        val payload = stored.payloadBytes
        if (entry.payloadSize != payload.size) return null
        for (i in 0 until HawkNetCrypto.GCM_IV_BYTES) {
            if (entry.iv[i] != payload[i]) return null
        }
        return entry.plaintext
    }

    private fun evictCachedPlaintexts(channelIdHex: String) {
        val prefix = "$channelIdHex/"
        synchronized(plaintextCache) { plaintextCache.keys.removeIf { it.startsWith(prefix) } }
    }

    private fun decryptStoredEnvelope(keyBytes: ByteArray, stored: StoredEnvelope): HawkNetRecord? {
        val plaintext = cachedPlaintextFor(stored) ?: try {
            HawkNetCrypto.openEnvelope(keyBytes, stored.toRecordEnvelope()).also {
                cachePlaintext(stored.channelIdHex, stored.uuid, stored.payloadBytes, it)
            }
        } catch (_: Exception) {
            return null
        }
        return HawkNetRecord(
            uuid = stored.uuid,
            channelIdHex = stored.channelIdHex,
            recordType = plaintext.recordType,
            jsonPayload = plaintext.jsonPayload,
            originPeerId = plaintext.originPeerId,
            hopCount = stored.hopCount,
            createdAtMs = stored.createdAtMs,
            receivedAtMs = stored.receivedAtMs,
        )
    }

    private fun buildHandle(stored: StoredChannel): HawkNetChannel = HawkNetChannel(
        channelIdHex = stored.channelIdHex,
        name = stored.name,
        keyBytes = stored.keyBytes.copyOf(),
        engine = this,
    )

    private fun publishJoinedChannels() {
        _joinedChannels.value = channelsById.values
            .sortedBy { it.stored.joinedAtMs }
            .map { it.handle }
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
            relayBuffer.pruneExpired(clock())
            val uuids = store.getAllUuidsSorted()
            val digest = HawkNetProtocol.computeStateDigest(uuids)
            val hex = HawkNetProtocol.toHex(digest)
            val flags = HawkNetProtocol.encodeScanFlags(currentLocalWillingness)
            _localDigestHex.value = hex

            if (_isRunning.value && (lastAdvertisedDigestHex != hex || lastAdvertisedFlags != flags)) {
                val serviceData = HawkNetProtocol.encodeServiceData(identity.peerIdBytes, digest, flags = flags)
                transport.updateAdvertisement(serviceData)
                lastAdvertisedDigestHex = hex
                lastAdvertisedFlags = flags
            }
        }
        refreshStorageStats()
    }

    private fun handleAdvertisement(address: String, rssi: Int, serviceData: ByteArray) {
        if (!_isRunning.value) return
        val decoded = HawkNetProtocol.decodeServiceData(serviceData) ?: return
        val peerIdHex = decoded.peerIdHex
        val digestHex = decoded.digestHex
        val willingness = decoded.relayWillingness
        if (peerIdHex == identity.peerIdHex) return

        val now = clock()
        val localDigest = _localDigestHex.value
        val existing = trackedPeers[peerIdHex] ?: run {
            val isMismatched = localDigest.isNotEmpty() && digestHex != localDigest
            val created = TrackedPeer(
                peerIdHex = peerIdHex,
                address = address,
                rssi = rssi,
                digestHex = digestHex,
                lastSeenMs = now,
                remoteSubscribedChannelIds = remoteSubscribedByAddress[address].orEmpty(),
                relayWillingness = willingness,
                mismatchSinceMs = if (isMismatched) now else null,
            )
            val raced = trackedPeers.putIfAbsent(peerIdHex, created)
            if (raced == null) {
                appendLog("Discovered peer $peerIdHex (digest=${digestHex.take(8)}, rssi=$rssi, willingness=$willingness)")
                if (isMismatched) {
                    recordTrickleActivity("mismatched peer $peerIdHex")
                }
                publishPeerList()
                return
            }
            raced
        }

        val digestChanged: Boolean
        val structuralChange: Boolean
        synchronized(existing) {
            digestChanged = existing.digestHex != digestHex
            structuralChange = digestChanged ||
                existing.address != address ||
                existing.relayWillingness != willingness
            existing.address = address
            existing.rssi = rssi
            existing.digestHex = digestHex
            existing.lastSeenMs = now
            existing.relayWillingness = willingness
            if (localDigest.isNotEmpty() && digestHex == localDigest) {
                existing.mismatchSinceMs = null
            } else if (digestChanged) {
                if (existing.mismatchSinceMs == null) {
                    existing.mismatchSinceMs = now
                }
            }
            if (digestChanged) {
                existing.lastSyncAttemptMs = 0L
                existing.linkHealth = existing.linkHealth.resetBackoff()
            }
        }
        if (digestChanged) {
            appendLog("Peer $peerIdHex digest -> ${digestHex.take(8)}")
            if (localDigest.isNotEmpty() && digestHex != localDigest) {
                recordTrickleActivity("peer $peerIdHex digest mismatch")
            }
        }
        if (structuralChange) {
            publishPeerList()
        } else {
            // RSSI / lastSeen-only refresh: coalesce scan bursts (100+ Hz in dense venues) into one UI emission.
            schedulePeerListPublish()
        }
    }

    private fun schedulePeerListPublish() {
        if (!peerListPublishPending.compareAndSet(false, true)) return
        scope.launch {
            delay(config.peerListPublishIntervalMs)
            if (peerListPublishPending.get()) {
                publishPeerList()
            }
        }
    }

    private fun startScheduler() {
        schedulerJob?.cancel()
        schedulerJob = scope.launch {
            while (isActive && _isRunning.value) {
                delay(config.schedulerIntervalMs)
                val now = clock()
                evaluateTrickle(now)
                val pruned = relayBuffer.pruneExpired(now)
                if (pruned > 0) {
                    refreshDigestAndAdvertising()
                    publishPeerList()
                }
                val effectiveStaleTimeoutMs = if (currentRadioMode == HawkNetRadioMode.IDLE) {
                    maxOf(config.stalePeerTimeoutMs, config.idleStalePeerTimeoutMs)
                } else {
                    config.stalePeerTimeoutMs
                }
                val staleCutoff = now - effectiveStaleTimeoutMs
                val removed = trackedPeers.entries.removeIf {
                    it.value.lastSeenMs < staleCutoff && !it.value.isSyncing
                }
                if (removed) {
                    val activeAddresses = trackedPeers.values.map { it.address }.toSet()
                    remoteSubscribedByAddress.keys.removeIf { it !in activeAddresses }
                    publishPeerList()
                }

                if (activeSyncPeerId != null) continue

                val localDigest = _localDigestHex.value
                val localSubscribedIds = channelsById.keys.toSet()
                val localWillingness = currentLocalWillingness
                val localIsNonBackbone = localWillingness == RelayWillingness.MINIMAL ||
                    localWillingness == RelayWillingness.NORMAL
                val allPeers = trackedPeers.values.toList()
                val hasHealthyBackboneOrPreferredNearby = allPeers.any { peer ->
                    (peer.relayWillingness == RelayWillingness.BACKBONE ||
                        peer.relayWillingness == RelayWillingness.PREFERRED) &&
                        peer.linkHealth.consecutiveFailures == 0
                }
                allPeers.forEach { peer ->
                    if (peer.digestHex == localDigest) {
                        peer.mismatchSinceMs = null
                    } else if (peer.digestHex != peer.lastSyncedRemoteDigestHex && peer.mismatchSinceMs == null) {
                        peer.mismatchSinceMs = now
                    }
                }
                val eligibleCandidates = allPeers
                    .filter { peer ->
                        val cooldownMs = LinkQualityCandidateScorer.retryCooldownMs(
                            consecutiveFailures = peer.linkHealth.consecutiveFailures,
                            baseCooldownMs = config.syncRetryCooldownMs,
                            maxBackoffMs = config.maxSyncRetryBackoffMs,
                        )
                        val pastCooldown = peer.lastSyncAttemptMs == 0L || (now - peer.lastSyncAttemptMs) >= cooldownMs
                        val sharesSubscribed = peer.remoteSubscribedChannelIds.any { it in localSubscribedIds }
                        val targetIsLowWillingness = peer.relayWillingness == RelayWillingness.MINIMAL ||
                            peer.relayWillingness == RelayWillingness.NORMAL
                        val mismatchElapsedMs = (now - (peer.mismatchSinceMs ?: now)).coerceAtLeast(0L)
                        val deferredByBackbone = localIsNonBackbone &&
                            hasHealthyBackboneOrPreferredNearby &&
                            !sharesSubscribed &&
                            targetIsLowWillingness &&
                            mismatchElapsedMs < config.backboneDeferralWindowMs
                        peer.digestHex != localDigest &&
                            peer.digestHex != peer.lastSyncedRemoteDigestHex &&
                            HawkNetProtocol.shouldInitiate(identity.peerIdHex, peer.peerIdHex) &&
                            pastCooldown &&
                            !deferredByBackbone
                    }
                    .map { peer ->
                        SyncCandidate(
                            peerIdHex = peer.peerIdHex,
                            rssi = peer.rssi,
                            sharesSubscribedChannel = peer.remoteSubscribedChannelIds.any { it in localSubscribedIds },
                            lastSyncAttemptMs = peer.lastSyncAttemptMs,
                            linkHealth = peer.linkHealth,
                            relayWillingness = peer.relayWillingness,
                        )
                    }
                val selected = candidateScorer.selectBest(eligibleCandidates)
                val candidate = selected?.let { trackedPeers[it.peerIdHex] }

                if (candidate != null) {
                    val targetDigestAtStart = candidate.digestHex
                    activeSessionDirtiedByOtherSource = false
                    activeSyncPeerId = candidate.peerIdHex
                    evaluateTrickle(now)
                    synchronized(candidate) {
                        candidate.isSyncing = true
                        candidate.lastSyncAttemptMs = now
                    }
                    publishPeerList()

                    var sessionResult = SyncSessionResult(completed = false)
                    try {
                        val connection = transport.openSession(candidate.address, candidate.peerIdHex)
                        if (connection != null) {
                            sessionResult = MeshSyncSession.runClient(
                                scope = scope,
                                connection = connection,
                                peerIdHex = candidate.peerIdHex,
                                callbacks = buildSyncCallbacks(
                                    peerIdHex = candidate.peerIdHex,
                                    remoteAddress = candidate.address,
                                ),
                                timeoutMs = config.sessionTimeoutMs,
                                clock = clock,
                            )
                            if (sessionResult.completed && !activeSessionDirtiedByOtherSource) {
                                candidate.lastSyncedRemoteDigestHex = targetDigestAtStart
                                candidate.mismatchSinceMs = null
                            }
                        }
                    } finally {
                        synchronized(candidate) {
                            candidate.linkHealth = if (sessionResult.completed) {
                                candidate.linkHealth.recordSuccess(observedThroughputKBps = sessionResult.throughputKBps)
                            } else {
                                candidate.linkHealth.recordFailure()
                            }
                            candidate.isSyncing = false
                            candidate.lastSyncAttemptMs = clock()
                        }
                        activeSyncPeerId = null
                        evaluateTrickle(clock())
                        publishPeerList()
                    }
                }
            }
        }
    }

    private fun publishPeerList() {
        peerListPublishPending.set(false)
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
                    relayWillingness = p.relayWillingness,
                )
            }
        _peers.value = list
        publishStats()
    }

    private fun handleRecordSent(envelope: StoredEnvelope) {
        if (envelope.isRelayBuffer || !channelsById.containsKey(envelope.channelIdHex)) {
            recordsRelayedForOthers.incrementAndGet()
            publishStats()
        }
    }

    private fun recordRemoteManifest(
        peerIdHex: String?,
        remoteAddress: String,
        remoteManifest: List<ChannelManifest>,
    ) {
        encounterTable.recordRemoteManifest(
            remoteManifest = remoteManifest,
            localSubscribedChannelIds = channelsById.keys.toSet(),
            nowMs = clock(),
        )
        val remoteSubs = remoteManifest
            .asSequence()
            .filter { it.isSubscribed }
            .map { it.channelIdHex }
            .toSet()
        remoteSubscribedByAddress[remoteAddress] = remoteSubs
        val peer = if (peerIdHex != null) {
            trackedPeers[peerIdHex]
        } else {
            trackedPeers.values.firstOrNull { it.address == remoteAddress }
        }
        if (peer != null) {
            peer.remoteSubscribedChannelIds = remoteSubs
        }
        publishStats()
    }

    private suspend fun refreshStorageStats() {
        statsMutex.withLock {
            val subscribedIds = channelsById.keys.toSet()
            val subscribedCount = store.countSubscribedRecords(subscribedIds)
            val relaySnapshot = relayBuffer.snapshot()
            cachedSubscribedRecordCount = subscribedCount
            cachedRelayBufferRecordCount = relaySnapshot.recordCount
            cachedRelayBufferBytes = relaySnapshot.totalBytes
            publishStats()
        }
    }

    private fun publishStats() {
        val localSubscribedIds = channelsById.keys.toSet()
        val tracked = trackedPeers.values.toList()
        val sameChannelPeers = tracked.count { peer ->
            peer.remoteSubscribedChannelIds.any { it in localSubscribedIds }
        }
        _stats.value = HawkNetStats(
            nearbyPeersTotal = tracked.size,
            nearbySameChannelPeers = sameChannelPeers,
            subscribedRecordCount = cachedSubscribedRecordCount,
            relayBufferRecordCount = cachedRelayBufferRecordCount,
            relayBufferBytes = cachedRelayBufferBytes,
            recordsRelayedForOthers = recordsRelayedForOthers.get(),
            radioMode = currentRadioMode,
            localRelayWillingness = currentLocalWillingness,
        )
    }

    private fun initialRadioMode(powerMode: HawkNetPowerMode): HawkNetRadioMode = when (powerMode) {
        HawkNetPowerMode.ADAPTIVE -> HawkNetRadioMode.ACTIVE
        HawkNetPowerMode.LOW_LATENCY -> HawkNetRadioMode.ACTIVE
        HawkNetPowerMode.BATTERY_SAVER -> HawkNetRadioMode.IDLE
    }

    private fun desiredScanModeFor(radioMode: HawkNetRadioMode): MeshScanMode = when (radioMode) {
        HawkNetRadioMode.ACTIVE, HawkNetRadioMode.QUIET -> MeshScanMode.LOW_LATENCY
        HawkNetRadioMode.IDLE -> MeshScanMode.BALANCED
    }

    private fun desiredRadioModeLocked(nowMs: Long): HawkNetRadioMode = when (config.powerMode) {
        HawkNetPowerMode.LOW_LATENCY -> HawkNetRadioMode.ACTIVE
        HawkNetPowerMode.ADAPTIVE -> {
            val elapsed = (nowMs - lastActivityMs).coerceAtLeast(0L)
            when {
                elapsed >= config.trickleIdleAfterMs -> HawkNetRadioMode.IDLE
                elapsed >= config.trickleQuietAfterMs -> HawkNetRadioMode.QUIET
                else -> HawkNetRadioMode.ACTIVE
            }
        }
        HawkNetPowerMode.BATTERY_SAVER -> {
            if (activeSyncPeerId != null) {
                HawkNetRadioMode.QUIET
            } else if (lastActivityMs != Long.MIN_VALUE && (nowMs - lastActivityMs).coerceAtLeast(0L) < config.trickleQuietAfterMs) {
                HawkNetRadioMode.QUIET
            } else {
                HawkNetRadioMode.IDLE
            }
        }
    }

    private fun applyTrickleLocked(nowMs: Long, reason: String?): Pair<String?, Boolean> {
        var transitionLog: String? = null
        var statsChanged = false
        val targetRadioMode = desiredRadioModeLocked(nowMs)
        if (targetRadioMode != currentRadioMode) {
            val previous = currentRadioMode
            currentRadioMode = targetRadioMode
            transport.updateRadioMode(targetRadioMode)
            val suffix = reason?.let { " ($it)" } ?: ""
            transitionLog = "Radio mode $previous -> $targetRadioMode$suffix"
            statsChanged = true
        }
        val targetScanMode = desiredScanModeFor(currentRadioMode)
        if (targetScanMode != appliedScanMode && (nowMs - lastScanStartMs) >= config.scanModeCooldownMs) {
            appliedScanMode = targetScanMode
            lastScanStartMs = nowMs
            transport.updateScanMode(targetScanMode)
        }
        return transitionLog to statsChanged
    }

    private fun recordTrickleActivity(reason: String) {
        val now = clock()
        val (transitionLog, statsChanged) = synchronized(trickleLock) {
            lastActivityMs = now
            applyTrickleLocked(now, reason)
        }
        transitionLog?.let { appendLog(it) }
        if (statsChanged) {
            publishStats()
        }
    }

    private fun evaluateTrickle(nowMs: Long) {
        if (!_isRunning.value) return
        val (transitionLog, statsChanged) = synchronized(trickleLock) {
            applyTrickleLocked(nowMs, reason = null)
        }
        transitionLog?.let { appendLog(it) }
        if (statsChanged) {
            publishStats()
        }
    }

    private fun appendLog(message: String) {
        val ts = LOG_TIME_FORMAT.format(Instant.ofEpochMilli(clock()))
        val line = "[$ts] $message"
        onLog(line)
        _logs.update { current ->
            if (current.size < MAX_LOG_LINES) {
                current + line
            } else {
                ArrayList<String>(MAX_LOG_LINES).apply {
                    addAll(current.subList(current.size - MAX_LOG_LINES + 1, current.size))
                    add(line)
                }
            }
        }
    }

    private companion object {
        const val MAX_LOG_LINES = 120
        const val PLAINTEXT_CACHE_MAX_ENTRIES = 4_096
        val LOG_TIME_FORMAT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US).withZone(ZoneId.systemDefault())
    }
}
