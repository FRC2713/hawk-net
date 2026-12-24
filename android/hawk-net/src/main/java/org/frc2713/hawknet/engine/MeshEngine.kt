package org.frc2713.hawknet.engine

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.frc2713.hawknet.DuplicateRecordException
import org.frc2713.hawknet.HawkNetChannel
import org.frc2713.hawknet.HawkNetEnvelope
import org.frc2713.hawknet.HawkNetErrorReason
import org.frc2713.hawknet.HawkNetPeer
import org.frc2713.hawknet.HawkNetRadioMode
import org.frc2713.hawknet.HawkNetRecord
import org.frc2713.hawknet.HawkNetRelayRole
import org.frc2713.hawknet.HawkNetStartResult
import org.frc2713.hawknet.HawkNetState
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
import java.security.SecureRandom
import java.util.Locale
import java.util.Random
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
    /**
     * Source for Record UUIDs, Channel keys and AES-GCM IVs. Production always uses [SecureRandom]; only the
     * deterministic simulator passes a seeded source. [MeshEngine] is internal, so no public API reaches this.
     */
    private val random: Random = SecureRandom(),
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val closed = AtomicBoolean(false)
    private val advMutex = Mutex()
    private val channelMutex = Mutex()
    private val statsMutex = Mutex()
    @Volatile
    private var currentRelayRole: HawkNetRelayRole = config.relayRole
    @Volatile
    private var currentLocalWillingness: RelayWillingness = resolveLocalWillingness(powerStateProvider.currentState())
    private val encounterTable = EncounterTable(config.routing.anchors)
    internal fun anchorCount(): Int = encounterTable.anchorCount()
    private val tickets = if (config.routing.copyTickets) CopyTickets() else null
    private val focusHistory = FocusHistory()
    private val peerTracker = PeerTracker(
        localPeerIdHex = identity.peerIdHex,
        digestResetCooldownMs = config.digestResetCooldownMs,
    )
    private val trickle = TrickleController(
        config = config,
        transport = transport,
        clock = clock,
        isSyncActive = { activeSyncPeerId != null },
    )
    private val relayBuffer = RelayBufferManager(
        store = store,
        configProvider = ::effectiveRelayBufferConfig,
        encounterScoreProvider = encounterTable::scoreFor,
    )

    private val _state = MutableStateFlow<HawkNetState>(HawkNetState.Stopped)
    val state: StateFlow<HawkNetState> = _state.asStateFlow()

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _localDigestHex = MutableStateFlow("")
    val localDigestHex: StateFlow<String> = _localDigestHex.asStateFlow()

    private val _peers = MutableStateFlow<List<HawkNetPeer>>(emptyList())
    val peers: StateFlow<List<HawkNetPeer>> = _peers.asStateFlow()

    private val _stats = MutableStateFlow(
        HawkNetStats(
            radioMode = trickle.radioMode,
            localRelayWillingness = currentLocalWillingness,
            relayBufferMaxBytes = effectiveRelayBufferConfig().maxTotalBytes,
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

    private val peerListPublishPending = AtomicBoolean(false)
    private val lastPeerListPublishMs = AtomicLong(0L)

    /**
     * Decrypted Record plaintext cache. Stored Envelopes are immutable, so a plaintext is reusable as long as
     * the cached entry's IV (random per seal) and payload length still match the stored ciphertext.
     */
    private class CachedPlaintext(val iv: ByteArray, val payloadSize: Int, val plaintext: RecordPlaintext)

    private val plaintextCache = object : LinkedHashMap<String, CachedPlaintext>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedPlaintext>?): Boolean =
            size > PLAINTEXT_CACHE_MAX_ENTRIES
    }
    @Volatile
    private var cachedSubscribedRecordCount: Int = 0
    @Volatile
    private var cachedRelayBufferRecordCount: Int = 0
    @Volatile
    private var cachedRelayBufferBytes: Long = 0L
    private val recordsRelayedForOthers = AtomicLong(0L)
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

    suspend fun awaitReady() {
        ensureChannelsLoaded()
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
                    timeoutMs = config.sessionTimeoutMs,
                    idleFrameTimeoutMs = config.sessionIdleFrameTimeoutMs,
                )
            }
        }

        override fun onTransportLog(message: String) = appendLog(message)
    }

    fun start(): HawkNetStartResult {
        if (closed.get()) {
            val message = "HawkNetClient has been closed"
            _state.value = HawkNetState.Error(HawkNetErrorReason.CLIENT_CLOSED, message)
            return HawkNetStartResult.Failure(HawkNetErrorReason.CLIENT_CLOSED, message)
        }
        if (_isRunning.value) return HawkNetStartResult.AlreadyRunning
        _isRunning.value = true
        currentLocalWillingness = resolveLocalWillingness(powerStateProvider.currentState())
        powerStateProvider.startObserving { state -> handlePowerStateChanged(state) }
        trickle.reset(clock())
        when (val transportResult = transport.start(transportCallbacks)) {
            MeshTransportStartResult.Started -> {
                _state.value = HawkNetState.Running
            }
            is MeshTransportStartResult.Failed -> {
                powerStateProvider.stopObserving()
                _isRunning.value = false
                _state.value = HawkNetState.Error(transportResult.reason, transportResult.message)
                return HawkNetStartResult.Failure(transportResult.reason, transportResult.message)
            }
        }
        publishStats()
        scope.launch {
            ensureChannelsLoaded()
            refreshDigestAndAdvertising()
            startScheduler()
        }
        appendLog("Mesh started (peerId=${identity.peerIdHex}, willingness=$currentLocalWillingness)")
        return HawkNetStartResult.Started
    }

    fun stop() {
        if (!_isRunning.value) {
            if (_state.value is HawkNetState.Error) {
                _state.value = HawkNetState.Stopped
            }
            return
        }
        _isRunning.value = false
        _state.value = HawkNetState.Stopped
        powerStateProvider.stopObserving()
        schedulerJob?.cancel()
        schedulerJob = null
        digestRefreshJob?.cancel()
        digestRefreshJob = null
        activeSyncPeerId = null
        lastAdvertisedDigestHex = null
        lastAdvertisedFlags = null
        transport.stop()
        peerTracker.clear()
        _peers.value = emptyList()
        publishStats()
        appendLog("Mesh stopped")
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        stop()
        powerStateProvider.close()
        scope.cancel()
    }

    internal fun isScopeActiveForTest(): Boolean = scope.isActive

    internal fun randomSourceForTest(): Random = random

    /** Generates a new random Record UUID from this engine's randomness source. */
    fun newRecordUuid(): String = HawkNetCrypto.generateRecordUuid(random)

    suspend fun createChannel(name: String? = null): HawkNetChannel {
        val keyBytes = HawkNetCrypto.generateChannelKey(random)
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
        val invalidKeys = buffered
            .filter { env ->
                runCatching { HawkNetCrypto.openEnvelope(keyBytes, env.toRecordEnvelope()) }.isFailure
            }
            .map { RecordKey(channelIdHex, it.uuid) }
        if (invalidKeys.isNotEmpty()) {
            store.deleteByKeys(invalidKeys)
        }
        store.markChannelSubscribed(channelIdHex)
    }

    fun getChannel(channelIdHex: String): HawkNetChannel? = channelsById[channelIdHex]?.handle

    suspend fun leaveChannel(channelIdHex: String) {
        ensureChannelsLoaded()
        channelMutex.withLock {
            val removed = channelsById.remove(channelIdHex)
            if (removed != null) {
                removed.stored.keyBytes.fill(0)
                removed.handle.revoke()
            }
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
        uuid: String = newRecordUuid(),
        ttlSec: Int = HawkNetProtocol.DEFAULT_TTL_SEC,
    ): HawkNetRecord {
        require(ttlSec >= 0) { "ttlSec must be non-negative" }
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
            ttlSec = ttlSec,
            maxHops = config.routing.hopLimit ?: HawkNetProtocol.DEFAULT_MAX_HOPS,
            plaintext = plaintext,
            random = random,
        )
        val inserted = store.insertIgnore(envelope.toStored(receivedAtMs = now))
        if (!inserted) {
            throw DuplicateRecordException(channelIdHex = channelIdHex, uuid = uuid)
        }
        tickets?.publish(RecordKey(channelIdHex, uuid))
        cachePlaintext(channelIdHex, uuid, envelope.payloadBytes, plaintext)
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
        return combine(
            store.observeEnvelopesByChannel(channelIdHex).onStart { ensureChannelsLoaded() },
            _joinedChannels,
        ) { envelopes, _ ->
            val keyBytes = channelsById[channelIdHex]?.stored?.keyBytes ?: return@combine emptyList()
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

    fun setRelayRole(role: HawkNetRelayRole) {
        if (currentRelayRole == role) return
        currentRelayRole = role
        handlePowerStateChanged(powerStateProvider.currentState())
    }

    suspend fun clearRelayBuffer() {
        val cleared = relayBuffer.clear()
        if (cleared == 0) return
        refreshStorageStats()
        onLocalRecordsChanged()
        appendLog("Cleared Relay Buffer ($cleared Records)")
    }

    fun onLocalRecordsChanged() {
        scope.launch {
            refreshDigestAndAdvertising()
            resetStalePeerSyncState()
        }
    }

    private fun resetStalePeerSyncState() {
        peerTracker.onLocalDigestChanged(_localDigestHex.value, clock())
        publishPeerList()
    }

    private fun buildSyncCallbacks(peerIdHex: String?, remoteAddress: String): MeshSyncCallbacks {
        val preSessionGradients = encounterTable.gradientsSnapshot(clock())
        var local = emptyList<ChannelManifest>()
        var focus: FocusSession? = null
        fun remotePeer() = peerIdHex ?: peerTracker.snapshot().firstOrNull { it.address == remoteAddress }?.peerIdHex
        fun firstSeenMs() = remotePeer()?.let { peerTracker[it]?.firstSeenMs }
        return MeshSyncCallbacks(
            getLocalManifestSnapshot = { buildLocalManifestSnapshot().also { local = it.manifest } },
            computeWantedUuids = { remote -> computeWantedUuids(remote, focus) },
            allowAnchors = config.routing.anchors,
            compactManifest = config.routing.compactManifest,
            compactWant = config.routing.compactWant,
            tickets = tickets,
            gradients = preSessionGradients,
            focusSession = { focus },
            getForwardableEnvelopes = { uuids, remote -> getForwardableEnvelopesInOrder(uuids, remote, firstSeenMs()) },
            onRemoteManifest = { remote ->
                if (config.routing.focus != FocusMode.OFF) {
                    val mode = peerTracker.focusMode(config.routing.focus, clock())
                    focus = FocusSession(
                        mode, focusHistory, remotePeer() ?: remoteAddress, local, remote, firstSeenMs(),
                    )
                }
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
            role = currentRelayRole,
            powerMode = config.powerMode,
            powerState = powerState,
        )

    private fun effectiveRelayBufferConfig(): RelayBufferConfig =
        config.routing.applyTo(RelayBufferConfig.effectiveFor(config.relayBuffer, currentLocalWillingness))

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
            anchorOwner = peerTracker.anchorResolver(config.routing),
        )
    }

    private suspend fun computeWantedUuids(remoteManifest: List<ChannelManifest>, focus: FocusSession?): List<String> {
        ensureChannelsLoaded()
        val allRecordKeys = store.getAllRecordKeys()
        val localKnownAllKeys = HashSet<RecordKey>(allRecordKeys.size)
        val localKnownSubscribedKeys = HashSet<RecordKey>(allRecordKeys.size)
        for (entry in allRecordKeys) {
            val key = entry.key
            localKnownAllKeys.add(key)
            if (!entry.isRelayBuffer) {
                localKnownSubscribedKeys.add(key)
            }
        }
        tickets?.retain(localKnownAllKeys)
        if (focus != null) focusHistory.retain(localKnownAllKeys)
        return ManifestReconciler.computeWantedUuids(
            focus = focus,
            localSubscribedChannelIds = channelsById.keys.toSet(),
            localKnownSubscribedKeys = localKnownSubscribedKeys,
            localKnownAllKeys = localKnownAllKeys,
            remoteManifest = remoteManifest,
            maxForeignPullPerSession = effectiveRelayBufferConfig().maxForeignPullPerSession,
            foreignEncounterScores = encounterTable.scoresSnapshot(clock()),
        )
    }

    private suspend fun getForwardableEnvelopesInOrder(
        uuids: List<String>,
        remoteManifest: List<ChannelManifest>,
        firstSeenMs: Long?,
    ): List<StoredEnvelope> {
        if (uuids.isEmpty()) return emptyList()
        val uniqueUuids = MeshSyncSession.normalizeWantedUuids(uuids)
        val now = clock()
        val effectiveConfig = effectiveRelayBufferConfig()
        val byUuid = store.getByUuids(uniqueUuids).groupBy { it.uuid }
        val result = ArrayList<StoredEnvelope>(uniqueUuids.size)
        for (uuid in uniqueUuids) {
            val matches = byUuid[uuid] ?: continue
            val forwardable = matches.filter { env ->
                ManifestReconciler.isForwardableToRemote(env, remoteManifest, now, effectiveConfig, config.routing, firstSeenMs)
            }
            val outgoing = forwardable.map { ManifestReconciler.forSending(it, config.routing, firstSeenMs) }
            if (outgoing.size <= 1) {
                result.addAll(outgoing)
            } else {
                // Deliver subscribed/verified envelopes before relay-buffer entries when UUIDs collide across channels.
                result.addAll(outgoing.sortedBy { it.isRelayBuffer })
            }
        }
        return result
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
        val relayConfig = effectiveRelayBufferConfig()
        val memberEntry = channelsById[envelope.channelIdHex]
        if (ManifestReconciler.checksHopLimitOnReceipt(memberEntry != null, config.routing) &&
            ManifestReconciler.isHopLimitReached(envelope.hopCount, envelope.maxHops, relayConfig)
        ) {
            val effectiveMaxHops = minOf(envelope.maxHops, relayConfig.maxHops)
            appendLog("Dropped envelope ${envelope.uuid.take(8)}: hopCount=${envelope.hopCount} >= maxHops=$effectiveMaxHops")
            return false
        }

        val now = clock()
        val nextHopCount = (envelope.hopCount + 1).coerceAtMost(255)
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
            store.deleteRelayEntry(RecordKey(stored.channelIdHex, stored.uuid))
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
            val spray = envelope.copyTickets?.let { it > 0 } ?: (envelope.hopCount <= HawkNetProtocol.SPRAY_MAX_HOPS)
            if (!spray && !hasPositiveGradient) {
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
            tickets?.received(RecordKey(envelope.channelIdHex, envelope.uuid), envelope.copyTickets ?: 0)
            if (_isRunning.value) {
                recordTrickleActivity("incoming record")
            }
            val currentActivePeer = activeSyncPeerId
            if (currentActivePeer != null && sourcePeerIdHex != currentActivePeer) {
                activeSessionDirtiedByOtherSource = true
            }
            peerTracker.onLocalRecordsReceived()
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

        val update = peerTracker.onAdvertisement(
            peerIdHex = peerIdHex,
            address = address,
            rssi = rssi,
            digestHex = digestHex,
            willingness = willingness,
            localDigestHex = _localDigestHex.value,
            nowMs = clock(),
        )
        if (update.isNew) {
            appendLog("Discovered peer $peerIdHex (digest=${digestHex.take(8)}, rssi=$rssi, willingness=$willingness)")
            if (update.shouldWakeTrickle) recordTrickleActivity("mismatched peer $peerIdHex")
        } else if (update.digestChanged) {
            appendLog("Peer $peerIdHex digest -> ${digestHex.take(8)}")
            if (update.shouldWakeTrickle) recordTrickleActivity("peer $peerIdHex digest mismatch")
        }
        if (update.structuralChange) {
            val nowMs = clock()
            val lastMs = lastPeerListPublishMs.get()
            if (lastMs == 0L || (nowMs - lastMs) >= config.structuralPeerListPublishIntervalMs) {
                publishPeerList()
            } else {
                schedulePeerListPublish(config.structuralPeerListPublishIntervalMs)
            }
        } else {
            // RSSI / lastSeen-only refresh: coalesce scan bursts (100+ Hz in dense venues) into one UI emission.
            schedulePeerListPublish(config.peerListPublishIntervalMs)
        }
    }

    private fun schedulePeerListPublish(delayMs: Long = config.peerListPublishIntervalMs) {
        if (!peerListPublishPending.compareAndSet(false, true)) return
        scope.launch {
            delay(delayMs)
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
                val effectiveStaleTimeoutMs = if (trickle.radioMode == HawkNetRadioMode.IDLE) {
                    maxOf(config.stalePeerTimeoutMs, config.idleStalePeerTimeoutMs)
                } else {
                    config.stalePeerTimeoutMs
                }
                val staleCutoff = now - effectiveStaleTimeoutMs
                if (peerTracker.pruneStale(staleCutoff)) {
                    transport.pruneDevices(peerTracker.activeAddresses())
                    publishPeerList()
                }

                if (activeSyncPeerId != null) continue

                val eligibleCandidates = peerTracker.syncCandidates(
                    localDigestHex = _localDigestHex.value,
                    localSubscribedChannelIds = channelsById.keys.toSet(),
                    localWillingness = currentLocalWillingness,
                    config = config,
                    nowMs = now,
                )
                val selected = candidateScorer.selectBest(eligibleCandidates)
                val candidate = selected?.let { peerTracker[it.peerIdHex] }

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
                            if (sessionResult.completed) candidate.lastCompletedMs = candidate.lastSyncAttemptMs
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
        lastPeerListPublishMs.set(clock())
        val list = peerTracker.toPeerList(_localDigestHex.value)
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
        peerTracker.recordRemoteSubscriptions(peerIdHex, remoteAddress, remoteSubs)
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
        val tracked = peerTracker.snapshot()
        val localSubscribedIds = channelsById.keys.toSet()
        _stats.value = HawkNetStats(
            nearbyPeersTotal = tracked.size,
            nearbySameChannelPeers = tracked.count { peer ->
                peer.remoteSubscribedChannelIds.any { it in localSubscribedIds }
            },
            subscribedRecordCount = cachedSubscribedRecordCount,
            relayBufferRecordCount = cachedRelayBufferRecordCount,
            relayBufferBytes = cachedRelayBufferBytes,
            recordsRelayedForOthers = recordsRelayedForOthers.get(),
            radioMode = trickle.radioMode,
            localRelayWillingness = currentLocalWillingness,
            relayBufferMaxBytes = effectiveRelayBufferConfig().maxTotalBytes,
        )
    }

    private fun recordTrickleActivity(reason: String) {
        trickle.recordActivity(clock(), reason)?.let { transition ->
            appendLog(transition)
            publishStats()
        }
    }

    private fun evaluateTrickle(nowMs: Long) {
        if (!_isRunning.value) return
        trickle.evaluate(nowMs)?.let { transition ->
            appendLog(transition)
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
