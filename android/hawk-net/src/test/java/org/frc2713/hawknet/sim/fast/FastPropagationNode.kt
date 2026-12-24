package org.frc2713.hawknet.sim.fast

import org.frc2713.hawknet.HawkNetRadioMode
import org.frc2713.hawknet.HawkNetRelayRole
import org.frc2713.hawknet.RelayBufferConfig
import org.frc2713.hawknet.RelayWillingness
import org.frc2713.hawknet.engine.ChannelGradient
import org.frc2713.hawknet.engine.CopyTickets
import org.frc2713.hawknet.engine.DevicePowerState
import org.frc2713.hawknet.engine.EncounterTable
import org.frc2713.hawknet.engine.FocusHistory
import org.frc2713.hawknet.engine.FocusMode
import org.frc2713.hawknet.engine.FocusSession
import org.frc2713.hawknet.engine.LinkQualityCandidateScorer
import org.frc2713.hawknet.engine.ManifestReconciler
import org.frc2713.hawknet.engine.MeshConnection
import org.frc2713.hawknet.engine.MeshEngineConfig
import org.frc2713.hawknet.engine.MeshScanMode
import org.frc2713.hawknet.engine.MeshSyncSession
import org.frc2713.hawknet.engine.MeshTransport
import org.frc2713.hawknet.engine.MeshTransportCallbacks
import org.frc2713.hawknet.engine.MeshTransportStartResult
import org.frc2713.hawknet.engine.PeerIdentity
import org.frc2713.hawknet.engine.PeerTracker
import org.frc2713.hawknet.engine.RecordKey
import org.frc2713.hawknet.engine.RelayBufferManager
import org.frc2713.hawknet.engine.RelayWillingnessResolver
import org.frc2713.hawknet.engine.StoredEnvelope
import org.frc2713.hawknet.engine.SyncCandidateScorer
import org.frc2713.hawknet.engine.TrickleController
import org.frc2713.hawknet.engine.withAnchors
import org.frc2713.hawknet.protocol.ChannelManifest
import org.frc2713.hawknet.protocol.HawkNetCrypto
import org.frc2713.hawknet.protocol.HawkNetProtocol
import org.frc2713.hawknet.protocol.packedUuid

/**
 * Lightweight, payload-free Record stored by [FastPropagationNode].
 * Carries all metadata needed by HawkNet's propagation, TTL, hop-limit, and Relay Buffer byte-cap
 * algorithms without allocating or encrypting payload byte arrays.
 */
internal data class FastStoredRecord(
    val uuid: String,
    val channelIdHex: String,
    val createdAtMs: Long,
    val ttlSec: Int,
    val hopCount: Int,
    val maxHops: Int,
    /** Modeled Envelope wire size in bytes (header + UUID + sealed payload), used for Relay Buffer caps & airtime. */
    val wireSizeBytes: Int,
    val receivedAtMs: Long,
    val isRelayBuffer: Boolean,
    val copyTickets: Int? = null,
)

internal data class FastManifestBuild(
    val manifest: List<ChannelManifest>,
    val bucketedChannelCount: Int,
    val modeledWireBytes: Int,
)

/**
 * One Peer in [FastPropagationSim].
 *
 * Separation of concerns: directly runs the real production propagation classes ([PeerTracker],
 * [EncounterTable], [ManifestReconciler], [SyncCandidateScorer], [TrickleController],
 * [RelayWillingnessResolver]) while omitting AES-GCM encryption, DEFLATE/GZIP compression,
 * wire framing/MTU chunking, coroutines, Room/StateFlows, and formatted UI logs.
 */
internal class FastPropagationNode(
    val sim: FastPropagationSim,
    val index: Int,
    val identity: PeerIdentity,
    val config: MeshEngineConfig = MeshEngineConfig(),
    private val candidateScorer: SyncCandidateScorer = LinkQualityCandidateScorer(),
    initialPowerState: DevicePowerState = DevicePowerState(),
) {
    val address: String = "FAST:${identity.peerIdHex}"
    val peerIdHex: String get() = identity.peerIdHex

    private var powerState: DevicePowerState = initialPowerState
    private var relayRole: HawkNetRelayRole = config.relayRole
    var localWillingness: RelayWillingness = RelayWillingnessResolver.resolve(relayRole, config.powerMode, powerState)
        private set

    var isStarted: Boolean = false
        private set
    var radioMode: HawkNetRadioMode = HawkNetRadioMode.ACTIVE
        private set
    var scanMode: MeshScanMode = MeshScanMode.LOW_LATENCY
        private set

    internal val peerTracker = PeerTracker(
        localPeerIdHex = identity.peerIdHex,
        digestResetCooldownMs = config.digestResetCooldownMs,
    )
    internal val encounterTable = EncounterTable(config.routing.anchors)
    private val tickets = if (config.routing.copyTickets) CopyTickets() else null
    private val focusHistory = FocusHistory()

    internal fun focusSession(peer: String, local: FastManifestBuild, remote: FastManifestBuild): FocusSession? {
        if (config.routing.focus == FocusMode.OFF) return null
        focusHistory.retain(recordsByKey.keys)
        val mode = peerTracker.focusMode(config.routing.focus, sim.epochNowMs)
        return FocusSession(mode, focusHistory, peer, local.manifest, remote.manifest, peerTracker[peer]?.firstSeenMs)
    }

    private val transportAdapter = object : MeshTransport {
        override fun start(callbacks: MeshTransportCallbacks) = MeshTransportStartResult.Started
        override fun stop() {}
        override suspend fun updateAdvertisement(serviceData: ByteArray) {}
        override fun updateRadioMode(radioMode: HawkNetRadioMode) {
            this@FastPropagationNode.radioMode = radioMode
        }
        override fun updateScanMode(scanMode: MeshScanMode) {
            if (sim.radioModel.allowScanModeChange(index, sim.nowMs)) {
                this@FastPropagationNode.scanMode = scanMode
            }
        }
        override suspend fun openSession(peerAddress: String, peerIdHex: String): MeshConnection? = null
    }

    internal val trickle = TrickleController(
        config = config,
        transport = transportAdapter,
        clock = { sim.epochNowMs },
        isSyncActive = { activeSyncPeerId != null },
    )

    // Subscribed Channel IDs
    private val subscribedChannels = LinkedHashSet<String>()

    // Stored records keyed by (channelIdHex, uuid) and secondary indexes for O(1) lookups
    private val recordsByKey = HashMap<RecordKey, FastStoredRecord>()
    private val recordsByChannel = HashMap<String, HashMap<String, FastStoredRecord>>()
    private val recordsByUuid = HashMap<String, ArrayList<FastStoredRecord>>()
    private var relayBufferBytes: Long = 0L

    // O(1) incremental 128-bit State Digest over distinct stored UUIDs
    private val uuidRefCounts = HashMap<String, Int>()
    private var digestXor: Long = 0L
    private var digestSum: Long = 0L
    private var digestDirty: Boolean = true
    var localDigestHex: String = EMPTY_DIGEST_HEX
        private set

    // Scheduling & active session state
    private var runGeneration: Int = 0
    private var digestRefreshPending: Boolean = false
    private var lastAdvertisedDigestHex: String? = null
    private var lastAdvertisedWillingness: RelayWillingness? = null
    internal var activeSyncPeerId: String? = null
    internal var activeSessionDirtiedByOtherSource: Boolean = false

    fun effectiveRelayBufferConfig(): RelayBufferConfig =
        config.routing.applyTo(RelayBufferConfig.effectiveFor(config.relayBuffer, localWillingness))

    fun start() {
        if (isStarted) return
        isStarted = true
        val gen = ++runGeneration
        localWillingness = RelayWillingnessResolver.resolve(relayRole, config.powerMode, powerState)
        trickle.reset(sim.epochNowMs)
        sim.radioModel.onPeerStarted(index, sim.nowMs)
        refreshDigestAndAdvertise(forceBroadcast = true)
        sim.onPeerStarted(this)
        scheduleNextTick(gen)
        scheduleReadvertise(gen, first = true)
    }

    fun stop() {
        if (!isStarted) return
        isStarted = false
        runGeneration++
        activeSyncPeerId = null
        digestRefreshPending = false
        lastAdvertisedDigestHex = null
        lastAdvertisedWillingness = null
        peerTracker.clear()
    }

    fun joinChannel(channelIdHex: String) {
        if (!subscribedChannels.add(channelIdHex)) return
        encounterTable.removeChannel(channelIdHex)
        // Promote any buffered foreign envelopes for this channel to subscribed storage
        val channelMap = recordsByChannel[channelIdHex]
        if (channelMap != null) {
            val now = sim.epochNowMs
            val promoted = ArrayList<FastStoredRecord>()
            for (rec in channelMap.values) {
                if (rec.isRelayBuffer) {
                    val sub = rec.copy(isRelayBuffer = false)
                    promoted.add(sub)
                }
            }
            for (sub in promoted) {
                relayBufferBytes -= sub.wireSizeBytes.toLong()
                replaceRecord(sub)
                sim.metrics.onSubscribedDelivery(now - sub.createdAtMs, sub.hopCount)
            }
        }
        if (isStarted) {
            trickle.recordActivity(sim.epochNowMs, "channel join")
            onLocalRecordsChanged()
        }
    }

    fun publish(
        channelIdHex: String,
        uuid: String,
        payloadBytes: Int = DEFAULT_MODEL_PAYLOAD_BYTES,
        ttlSec: Int = HawkNetProtocol.DEFAULT_TTL_SEC,
    ): FastStoredRecord {
        check(channelIdHex in subscribedChannels) { "Peer $index is not subscribed to channel $channelIdHex" }
        val now = sim.epochNowMs
        val wireSize = modeledEnvelopeWireSize(uuid, payloadBytes)
        val record = FastStoredRecord(
            uuid = uuid,
            channelIdHex = channelIdHex,
            createdAtMs = now,
            ttlSec = ttlSec,
            hopCount = 0,
            maxHops = config.routing.hopLimit ?: HawkNetProtocol.DEFAULT_MAX_HOPS,
            wireSizeBytes = wireSize,
            receivedAtMs = now,
            isRelayBuffer = false,
        )
        val key = RecordKey(channelIdHex, uuid)
        check(!recordsByKey.containsKey(key)) { "Duplicate record $uuid in channel $channelIdHex" }
        insertRecord(record)
        tickets?.publish(key)
        sim.metrics.onPublish()
        if (isStarted) {
            trickle.recordActivity(now, "publish")
        }
        activeSessionDirtiedByOtherSource = true
        onLocalRecordsChanged()
        return record
    }

    fun hasRecord(channelIdHex: String, uuid: String): Boolean =
        recordsByKey.containsKey(RecordKey(channelIdHex, uuid))

    fun subscribedLatencies(channelIdHex: String): List<Double> =
        recordsByChannel[channelIdHex]?.values.orEmpty().filterNot { it.isRelayBuffer }
            .map { (it.receivedAtMs - it.createdAtMs).toDouble() }

    fun subscribedRecordUuids(channelIdHex: String): Set<String> {
        val map = recordsByChannel[channelIdHex] ?: return emptySet()
        val result = HashSet<String>(map.size)
        for (rec in map.values) {
            if (!rec.isRelayBuffer) result.add(rec.uuid)
        }
        return result
    }

    fun subscribedRecordCount(channelIdHex: String): Int {
        val map = recordsByChannel[channelIdHex] ?: return 0
        var count = 0
        for (rec in map.values) {
            if (!rec.isRelayBuffer) count++
        }
        return count
    }

    fun maxStoredHopCount(): Int {
        var maxHop = 0
        for (rec in recordsByKey.values) {
            if (rec.hopCount > maxHop) maxHop = rec.hopCount
        }
        return maxHop
    }

    fun maxHopCountForChannel(channelIdHex: String): Int {
        val map = recordsByChannel[channelIdHex] ?: return 0
        var maxHop = 0
        for (rec in map.values) {
            if (!rec.isRelayBuffer && rec.hopCount > maxHop) maxHop = rec.hopCount
        }
        return maxHop
    }

    fun currentRelayBufferBytes(): Long = relayBufferBytes

    internal fun onAdvertisementReceived(from: FastPropagationNode, rssi: Int, digestHex: String, willingness: RelayWillingness) {
        if (!isStarted || from.index == index) return
        val update = peerTracker.onAdvertisement(
            peerIdHex = from.peerIdHex,
            address = from.address,
            rssi = rssi,
            digestHex = digestHex,
            willingness = willingness,
            localDigestHex = localDigestHex,
            nowMs = sim.epochNowMs,
        )
        if ((update.isNew || update.digestChanged) && update.shouldWakeTrickle) {
            trickle.recordActivity(sim.epochNowMs, "ad mismatch")
        }
    }

    // ---- scheduler & advertising ----

    private fun scheduleNextTick(gen: Int) {
        sim.queue.schedule(config.schedulerIntervalMs) {
            if (!isStarted || gen != runGeneration) return@schedule
            onSchedulerTick(gen)
            scheduleNextTick(gen)
        }
    }

    private fun scheduleReadvertise(gen: Int, first: Boolean) {
        val interval = sim.radioModel.readvertiseIntervalMs(this)
        val delay = if (first) 1L + sim.transportRandom.nextLong(interval) else interval
        sim.queue.schedule(delay) {
            if (!isStarted || gen != runGeneration) return@schedule
            sim.broadcastAdvertisement(this, localDigestHex, localWillingness)
            scheduleReadvertise(gen, first = false)
        }
    }

    private fun onSchedulerTick(gen: Int) {
        val now = sim.epochNowMs
        trickle.evaluate(now)
        val pruned = pruneExpiredRelayRecords(now)
        if (pruned > 0) {
            refreshDigestAndAdvertise()
        }
        val effectiveStaleTimeoutMs = if (trickle.radioMode == HawkNetRadioMode.IDLE) {
            maxOf(config.stalePeerTimeoutMs, config.idleStalePeerTimeoutMs)
        } else {
            config.stalePeerTimeoutMs
        }
        peerTracker.pruneStale(now - effectiveStaleTimeoutMs)

        if (activeSyncPeerId != null) return

        val eligibleCandidates = peerTracker.syncCandidates(
            localDigestHex = localDigestHex,
            localSubscribedChannelIds = subscribedChannels,
            localWillingness = localWillingness,
            config = config,
            nowMs = now,
        )
        val selected = candidateScorer.selectBest(eligibleCandidates) ?: return
        val tracked = peerTracker[selected.peerIdHex] ?: return
        val targetPeer = sim.peerById(tracked.peerIdHex) ?: return

        val targetDigestAtStart = tracked.digestHex
        activeSessionDirtiedByOtherSource = false
        activeSyncPeerId = tracked.peerIdHex
        trickle.evaluate(now)
        tracked.isSyncing = true
        tracked.lastSyncAttemptMs = now

        sim.openSyncSession(
            client = this,
            server = targetPeer,
            onFinished = { completed, throughputKBps ->
                if (gen != runGeneration) return@openSyncSession
                if (completed && !activeSessionDirtiedByOtherSource) {
                    tracked.lastSyncedRemoteDigestHex = targetDigestAtStart
                    tracked.mismatchSinceMs = null
                }
                tracked.linkHealth = if (completed) {
                    tracked.linkHealth.recordSuccess(observedThroughputKBps = throughputKBps)
                } else {
                    tracked.linkHealth.recordFailure()
                }
                tracked.isSyncing = false
                tracked.lastSyncAttemptMs = sim.epochNowMs
                if (completed) tracked.lastCompletedMs = tracked.lastSyncAttemptMs
                activeSyncPeerId = null
                trickle.evaluate(sim.epochNowMs)
            },
        )
    }

    private fun onLocalRecordsChanged() {
        refreshDigestAndAdvertise()
        peerTracker.onLocalDigestChanged(localDigestHex, sim.epochNowMs)
    }

    private fun scheduleDigestRefresh() {
        if (digestRefreshPending) return
        digestRefreshPending = true
        val gen = runGeneration
        sim.queue.schedule(config.digestDebounceMs) {
            if (!isStarted || gen != runGeneration) return@schedule
            digestRefreshPending = false
            refreshDigestAndAdvertise()
        }
    }

    private fun refreshDigestAndAdvertise(forceBroadcast: Boolean = false) {
        pruneExpiredRelayRecords(sim.epochNowMs)
        val hex = computeLocalDigestHex()
        localDigestHex = hex
        if (isStarted && (forceBroadcast || lastAdvertisedDigestHex != hex || lastAdvertisedWillingness != localWillingness)) {
            lastAdvertisedDigestHex = hex
            lastAdvertisedWillingness = localWillingness
            sim.broadcastAdvertisement(this, hex, localWillingness)
        }
    }

    // ---- sync session helpers (matching MeshEngine + ManifestReconciler) ----

    internal fun snapshotPreSessionGradients(): Map<String, ChannelGradient> =
        encounterTable.gradientsSnapshot(sim.epochNowMs)

    internal fun buildManifest(): FastManifestBuild {
        val now = sim.epochNowMs
        val relayCfg = effectiveRelayBufferConfig()
        val foreignGradients = encounterTable.gradientsSnapshot(now)
        val maxForeignCreatedAtMs = now + RelayBufferManager.MAX_FUTURE_CLOCK_SKEW_MS

        val manifest = ArrayList<ChannelManifest>(subscribedChannels.size + foreignGradients.size)
        var bucketedChannels = 0
        var modeledBytes = 16 // frame + manifest header

        val sortedSubs = subscribedChannels.sorted()
        for (channelId in sortedSubs) {
            val map = recordsByChannel[channelId]
            val uuids = if (map == null || map.isEmpty()) {
                emptyList()
            } else {
                map.values.sortedWith(SUBSCRIBED_NEWEST_FIRST).map { it.uuid }
            }
            if (uuids.size > HawkNetProtocol.MANIFEST_INLINE_THRESHOLD) {
                bucketedChannels++
                modeledBytes += 8 + 1 + 8 + 64 // channelId + flags + digest + 16 bucket hashes
            } else {
                modeledBytes += 8 + 1 + 8 + uuids.size * 22 // compressed UUID estimate
            }
            manifest.add(
                ChannelManifest(
                    channelIdHex = channelId,
                    isSubscribed = true,
                    channelDigestHex = fastChannelDigestHex(uuids),
                    uuids = uuids,
                    minHopsToSubscriber = 0,
                    encounterScore = HawkNetProtocol.MAX_ENCOUNTER_SCORE,
                ),
            )
        }

        val foreignIds = HashSet<String>()
        for (channelId in recordsByChannel.keys) {
            if (channelId !in subscribedChannels) foreignIds.add(channelId)
        }
        for ((channelId, g) in foreignGradients) {
            if (channelId !in subscribedChannels && g.encounterScore >= EncounterTable.MANIFEST_INCLUSION_THRESHOLD) {
                foreignIds.add(channelId)
            }
        }

        for (channelId in foreignIds.sorted()) {
            val map = recordsByChannel[channelId]
            val forwardable = if (map == null || map.isEmpty()) {
                emptyList()
            } else {
                map.values.filter { isForwardableFast(it, now, relayCfg) }
            }
            val gradient = foreignGradients[channelId]
            val hasEncounter = gradient != null && gradient.encounterScore >= EncounterTable.MANIFEST_INCLUSION_THRESHOLD
            if (forwardable.isEmpty() && !hasEncounter) continue

            val uuids = if (forwardable.isEmpty()) {
                emptyList()
            } else {
                forwardable.sortedWith(
                    compareByDescending<FastStoredRecord> { minOf(it.createdAtMs, maxForeignCreatedAtMs) }
                        .thenByDescending { it.receivedAtMs }
                        .thenBy { it.uuid },
                ).map { it.uuid }
            }
            if (uuids.size > HawkNetProtocol.MANIFEST_INLINE_THRESHOLD) {
                bucketedChannels++
                modeledBytes += 8 + 1 + 8 + 64
            } else {
                modeledBytes += 8 + 1 + 8 + uuids.size * 22
            }
            manifest.add(
                ChannelManifest(
                    channelIdHex = channelId,
                    isSubscribed = false,
                    channelDigestHex = fastChannelDigestHex(uuids),
                    uuids = uuids,
                    minHopsToSubscriber = gradient?.minHopsToSubscriber ?: HawkNetProtocol.UNKNOWN_HOPS,
                    encounterScore = gradient?.encounterScore ?: 0,
                ),
            )
        }

        peerTracker.anchorResolver(config.routing)?.let { owner ->
            for (i in manifest.indices) {
                val channel = manifest[i]
                val extended = channel.withAnchors(owner, foreignGradients[channel.channelIdHex])
                manifest[i] = extended
                modeledBytes += 1 + 4 * extended.anchors.orEmpty().size
            }
        }
        if (config.routing.compactManifest) {
            // Raw compact upper estimate: header, encoding marker, CRC, channel count.
            modeledBytes = 15
            for (ch in manifest) {
                modeledBytes += 19 + (ch.anchors?.let { 1 + 4 * it.size } ?: 0)
                modeledBytes += if (ch.uuids.size > HawkNetProtocol.MANIFEST_INLINE_THRESHOLD) 64 else {
                    4 + ch.uuids.sumOf { if (packedUuid(it) == null) 1 + it.toByteArray().size else 17 }
                }
            }
        }
        return FastManifestBuild(manifest, bucketedChannels, modeledBytes)
    }

    internal fun recordRemoteManifest(remotePeerIdHex: String, remoteAddress: String, remoteManifest: List<ChannelManifest>) {
        encounterTable.recordRemoteManifest(
            remoteManifest = remoteManifest,
            localSubscribedChannelIds = subscribedChannels,
            nowMs = sim.epochNowMs,
        )
        val remoteSubs = HashSet<String>()
        for (ch in remoteManifest) {
            if (ch.isSubscribed) remoteSubs.add(ch.channelIdHex)
        }
        peerTracker.recordRemoteSubscriptions(remotePeerIdHex, remoteAddress, remoteSubs)
    }

    internal fun computeWantedUuids(remoteManifest: List<ChannelManifest>, focus: FocusSession?): List<String> {
        val localKnownAll = HashSet<RecordKey>(recordsByKey.size)
        val localKnownSubscribed = HashSet<RecordKey>(recordsByKey.size)
        for ((key, rec) in recordsByKey) {
            localKnownAll.add(key)
            if (!rec.isRelayBuffer) localKnownSubscribed.add(key)
        }
        return ManifestReconciler.computeWantedUuids(
            focus = focus,
            localSubscribedChannelIds = subscribedChannels,
            localKnownSubscribedKeys = localKnownSubscribed,
            localKnownAllKeys = localKnownAll,
            remoteManifest = remoteManifest,
            maxForeignPullPerSession = effectiveRelayBufferConfig().maxForeignPullPerSession,
            foreignEncounterScores = encounterTable.scoresSnapshot(sim.epochNowMs),
        )
    }

    internal fun getForwardableRecords(
        uuids: List<String>,
        remoteManifest: List<ChannelManifest>,
        focus: FocusSession?,
        gradients: Map<String, ChannelGradient>,
        remotePeerIdHex: String,
    ): List<FastStoredRecord> {
        val firstSeenMs = peerTracker[remotePeerIdHex]?.firstSeenMs
        if (uuids.isEmpty()) return emptyList()
        val uniqueUuids = MeshSyncSession.normalizeWantedUuids(uuids)
        val now = sim.epochNowMs
        val relayCfg = effectiveRelayBufferConfig()
        val result = ArrayList<FastStoredRecord>(uniqueUuids.size)
        for (uuid in uniqueUuids) {
            val matches = recordsByUuid[uuid] ?: continue
            var added = 0
            var subscribedFirst: FastStoredRecord? = null
            var extras: ArrayList<FastStoredRecord>? = null
            for (stored in matches) {
                if (!isForwardableToRemoteFast(stored, remoteManifest, now, relayCfg, firstSeenMs)) continue
                val rec = forSending(stored, firstSeenMs)
                if (added == 0) {
                    subscribedFirst = rec
                    added = 1
                } else {
                    if (extras == null) {
                        extras = ArrayList(2)
                        extras.add(subscribedFirst!!)
                    }
                    extras.add(rec)
                    added++
                }
            }
            if (extras != null) {
                extras.sortBy { it.isRelayBuffer }
                result.addAll(extras)
            } else if (subscribedFirst != null) {
                result.add(subscribedFirst)
            }
        }
        if (tickets != null) {
            if (focus != null) result.sortBy { focus.priority(it.channelIdHex) }
            return result.mapNotNull { rec ->
                val key = RecordKey(rec.channelIdHex, rec.uuid)
                val share = tickets.outgoing(key, gradients[key.channelIdHex],
                    remoteManifest.firstOrNull { it.channelIdHex == key.channelIdHex }) ?: return@mapNotNull null
                if (focus != null && !focus.allow(key, rec.hopCount, share, rec.receivedAtMs)) return@mapNotNull null
                rec.copy(copyTickets = share)
            }
        }
        if (focus != null) {
            result.sortBy { focus.priority(it.channelIdHex) }
            result.removeAll {
                !focus.allow(RecordKey(it.channelIdHex, it.uuid), it.hopCount, receivedAtMs = it.receivedAtMs)
            }
        }
        return result
    }

    internal fun receiveRecord(
        incoming: FastStoredRecord,
        sourcePeerIdHex: String,
        preSessionGradients: Map<String, ChannelGradient>,
    ): Boolean {
        val relayCfg = effectiveRelayBufferConfig()
        val isSubscribed = incoming.channelIdHex in subscribedChannels
        if (ManifestReconciler.checksHopLimitOnReceipt(isSubscribed, config.routing) &&
            ManifestReconciler.isHopLimitReached(incoming.hopCount, incoming.maxHops, relayCfg)
        ) {
            return false
        }
        val now = sim.epochNowMs
        val nextHopCount = (incoming.hopCount + 1).coerceAtMost(255)
        val inserted = if (isSubscribed) {
            val key = RecordKey(incoming.channelIdHex, incoming.uuid)
            val existing = recordsByKey[key]
            if (existing != null && !existing.isRelayBuffer) {
                false
            } else {
                if (existing != null && existing.isRelayBuffer) {
                    removeRecord(key)
                }
                val stored = incoming.copy(
                    hopCount = nextHopCount,
                    receivedAtMs = now,
                    isRelayBuffer = false,
                )
                insertRecord(stored)
                sim.metrics.onSubscribedDelivery(now - stored.createdAtMs, stored.hopCount)
                true
            }
        } else {
            val g = preSessionGradients[incoming.channelIdHex]
            val hasPositiveGradient = g != null && g.encounterScore > 0 && g.minHopsToSubscriber < HawkNetProtocol.UNKNOWN_HOPS
            val spray = incoming.copyTickets?.let { it > 0 } ?: (incoming.hopCount <= HawkNetProtocol.SPRAY_MAX_HOPS)
            if (!spray && !hasPositiveGradient) {
                return false
            }
            val candidate = incoming.copy(
                hopCount = nextHopCount,
                receivedAtMs = now,
                isRelayBuffer = true,
            )
            storeForeignRecord(candidate, now, relayCfg)
        }

        if (inserted) {
            tickets?.received(RecordKey(incoming.channelIdHex, incoming.uuid), incoming.copyTickets ?: 0)
            if (isStarted) {
                trickle.recordActivity(now, "incoming record")
            }
            val activePeer = activeSyncPeerId
            if (activePeer != null && sourcePeerIdHex != activePeer) {
                activeSessionDirtiedByOtherSource = true
            }
            peerTracker.onLocalRecordsReceived()
            scheduleDigestRefresh()
        }
        return inserted
    }

    // ---- exact RelayBufferManager eviction logic ----

    private fun storeForeignRecord(
        candidate: FastStoredRecord,
        nowMs: Long,
        relayCfg: RelayBufferConfig,
    ): Boolean {
        if (ManifestReconciler.isHopLimitReached(candidate.hopCount, candidate.maxHops, relayCfg)) return false
        if (candidate.createdAtMs > nowMs + RelayBufferManager.MAX_FUTURE_CLOCK_SKEW_MS) return false
        if (ManifestReconciler.isForeignExpired(candidate.createdAtMs, candidate.receivedAtMs, candidate.ttlSec, nowMs, relayCfg)) {
            return false
        }
        val incomingBytes = candidate.wireSizeBytes.toLong()
        if (incomingBytes > relayCfg.maxPerChannelBytes || incomingBytes > relayCfg.maxTotalBytes) return false

        val key = RecordKey(candidate.channelIdHex, candidate.uuid)
        if (recordsByKey.containsKey(key)) return false

        // Collect live relay records & prune expired
        val expiredKeys = ArrayList<RecordKey>()
        val live = ArrayList<FastStoredRecord>()
        for (rec in recordsByKey.values) {
            if (!rec.isRelayBuffer) continue
            if (ManifestReconciler.isForeignExpired(rec.createdAtMs, rec.receivedAtMs, rec.ttlSec, nowMs, relayCfg)) {
                expiredKeys.add(RecordKey(rec.channelIdHex, rec.uuid))
            } else {
                live.add(rec)
            }
        }

        // Oldest first for per-channel LRU
        live.sortWith(RELAY_LRU_ORDER)

        val evictionDeletes = ArrayList<RecordKey>()
        var totalBytes = 0L
        var channelBytes = 0L
        for (item in live) {
            val sz = item.wireSizeBytes.toLong()
            totalBytes += sz
            if (item.channelIdHex == candidate.channelIdHex) channelBytes += sz
        }

        // 1. Per-channel byte cap
        if (channelBytes + incomingBytes > relayCfg.maxPerChannelBytes) {
            val iter = live.iterator()
            while (iter.hasNext() && channelBytes + incomingBytes > relayCfg.maxPerChannelBytes) {
                val victim = iter.next()
                if (victim.channelIdHex == candidate.channelIdHex) {
                    val sz = victim.wireSizeBytes.toLong()
                    evictionDeletes.add(RecordKey(victim.channelIdHex, victim.uuid))
                    iter.remove()
                    channelBytes -= sz
                    totalBytes -= sz
                }
            }
        }

        // 2. Total Relay Buffer byte cap (lowest encounterScore first, LRU within tier)
        if (totalBytes + incomingBytes > relayCfg.maxTotalBytes) {
            val incomingScore = encounterTable.scoreFor(candidate.channelIdHex, nowMs)
            val scoreCache = HashMap<String, Int>()
            fun scoreOf(chId: String): Int = scoreCache.getOrPut(chId) { encounterTable.scoreFor(chId, nowMs) }

            live.sortWith(
                compareBy<FastStoredRecord> { scoreOf(it.channelIdHex) }
                    .thenBy { it.receivedAtMs }
                    .thenBy { it.createdAtMs }
                    .thenBy { it.uuid },
            )

            val iter = live.iterator()
            while (iter.hasNext() && totalBytes + incomingBytes > relayCfg.maxTotalBytes) {
                val victim = iter.next()
                if (scoreOf(victim.channelIdHex) > incomingScore) break
                val sz = victim.wireSizeBytes.toLong()
                evictionDeletes.add(RecordKey(victim.channelIdHex, victim.uuid))
                iter.remove()
                totalBytes -= sz
            }
        }

        if (expiredKeys.isNotEmpty()) {
            for (k in expiredKeys) removeRecord(k)
            sim.metrics.onRelayExpired(expiredKeys.size)
        }

        if (totalBytes + incomingBytes > relayCfg.maxTotalBytes) {
            return false
        }

        if (evictionDeletes.isNotEmpty()) {
            for (k in evictionDeletes) removeRecord(k)
            sim.metrics.onRelayEvicted(evictionDeletes.size)
        }

        insertRecord(candidate)
        sim.metrics.onRelayStored(relayBufferBytes)
        return true
    }

    private fun pruneExpiredRelayRecords(nowMs: Long): Int {
        if (relayBufferBytes == 0L) return 0
        val relayCfg = effectiveRelayBufferConfig()
        var expired: ArrayList<RecordKey>? = null
        for (rec in recordsByKey.values) {
            if (!rec.isRelayBuffer) continue
            if (ManifestReconciler.isForeignExpired(rec.createdAtMs, rec.receivedAtMs, rec.ttlSec, nowMs, relayCfg)) {
                if (expired == null) expired = ArrayList()
                expired.add(RecordKey(rec.channelIdHex, rec.uuid))
            }
        }
        if (expired == null) return 0
        for (k in expired) removeRecord(k)
        sim.metrics.onRelayExpired(expired.size)
        return expired.size
    }

    // ---- low-level store & O(1) incremental digest ----

    private fun insertRecord(record: FastStoredRecord) {
        val key = RecordKey(record.channelIdHex, record.uuid)
        recordsByKey[key] = record
        recordsByChannel.getOrPut(record.channelIdHex) { HashMap() }[record.uuid] = record
        recordsByUuid.getOrPut(record.uuid) { ArrayList(1) }.add(record)
        if (record.isRelayBuffer) relayBufferBytes += record.wireSizeBytes.toLong()

        val prev = uuidRefCounts[record.uuid] ?: 0
        uuidRefCounts[record.uuid] = prev + 1
        if (prev == 0) {
            val h = mixUuidHash(record.uuid)
            digestXor = digestXor xor h
            digestSum += h
            digestDirty = true
        }
    }

    private fun replaceRecord(record: FastStoredRecord) {
        val key = RecordKey(record.channelIdHex, record.uuid)
        recordsByKey[key] = record
        recordsByChannel.getOrPut(record.channelIdHex) { HashMap() }[record.uuid] = record
        val list = recordsByUuid[record.uuid]
        if (list != null) {
            for (i in list.indices) {
                if (list[i].channelIdHex == record.channelIdHex) {
                    list[i] = record
                    break
                }
            }
        }
    }

    private fun removeRecord(key: RecordKey) {
        tickets?.received(key, 0)
        val removed = recordsByKey.remove(key) ?: return
        if (!removed.isRelayBuffer) sim.metrics.subscribedRemovals++
        else relayBufferBytes -= removed.wireSizeBytes.toLong()

        val chMap = recordsByChannel[key.channelIdHex]
        if (chMap != null) {
            chMap.remove(key.uuid)
            if (chMap.isEmpty()) recordsByChannel.remove(key.channelIdHex)
        }
        val list = recordsByUuid[key.uuid]
        if (list != null) {
            list.removeAll { it.channelIdHex == key.channelIdHex }
            if (list.isEmpty()) recordsByUuid.remove(key.uuid)
        }
        val prev = uuidRefCounts[key.uuid] ?: 0
        if (prev <= 1) {
            uuidRefCounts.remove(key.uuid)
            val h = mixUuidHash(key.uuid)
            digestXor = digestXor xor h
            digestSum -= h
            digestDirty = true
        } else {
            uuidRefCounts[key.uuid] = prev - 1
        }
    }

    private fun computeLocalDigestHex(): String {
        if (!digestDirty) return localDigestHex
        digestDirty = false
        val combined = mix64(digestXor xor mix64(digestSum))
        return toHex14(combined)
    }

    private fun isForwardableFast(rec: FastStoredRecord, nowMs: Long, relayCfg: RelayBufferConfig): Boolean {
        if (ManifestReconciler.isHopLimitReached(rec.hopCount, rec.maxHops, relayCfg)) return false
        if (rec.isRelayBuffer && ManifestReconciler.isForeignExpired(rec.createdAtMs, rec.receivedAtMs, rec.ttlSec, nowMs, relayCfg)) {
            return false
        }
        return true
    }

    /** [stored] with the hop count it goes out with ([ManifestReconciler.contactHopCount]). */
    private fun forSending(stored: FastStoredRecord, firstSeenMs: Long?): FastStoredRecord {
        val hops = ManifestReconciler.contactHopCount(
            stored.hopCount, !stored.isRelayBuffer, stored.receivedAtMs, firstSeenMs, config.routing,
        )
        return if (hops == stored.hopCount) stored else stored.copy(hopCount = hops)
    }

    private fun isForwardableToRemoteFast(
        stored: FastStoredRecord,
        remoteManifest: List<ChannelManifest>,
        nowMs: Long,
        relayCfg: RelayBufferConfig,
        firstSeenMs: Long?,
    ): Boolean {
        val remoteChannel = remoteManifest.firstOrNull { it.channelIdHex == stored.channelIdHex }
        if (ManifestReconciler.isMemberSyncServe(!stored.isRelayBuffer, remoteChannel, config.routing)) return true
        val rec = forSending(stored, firstSeenMs)
        if (!isForwardableFast(rec, nowMs, relayCfg)) return false
        if (ManifestReconciler.isWastedLastHop(rec.hopCount, rec.maxHops, remoteChannel, config.routing)) return false
        if (config.routing.copyTickets || rec.hopCount <= HawkNetProtocol.SPRAY_MAX_HOPS) return true
        if (remoteChannel == null) return false
        return remoteChannel.isSubscribed ||
            remoteChannel.encounterScore > 0 ||
            remoteChannel.minHopsToSubscriber < HawkNetProtocol.UNKNOWN_HOPS
    }

    companion object {
        private val HEX_CHARS = "0123456789abcdef".toCharArray()
        private val EMPTY_DIGEST_HEX = "00000000000000"
        const val DEFAULT_MODEL_PAYLOAD_BYTES = 128

        private val SUBSCRIBED_NEWEST_FIRST = compareByDescending<FastStoredRecord> { it.createdAtMs }
            .thenByDescending { it.receivedAtMs }
            .thenBy { it.uuid }

        private val RELAY_LRU_ORDER = compareBy<FastStoredRecord> { it.receivedAtMs }
            .thenBy { it.createdAtMs }
            .thenBy { it.uuid }

        /** Matches [StoredEnvelope.wireSizeBytes] including AES-GCM IV + tag overhead. */
        fun modeledEnvelopeWireSize(uuid: String, plaintextPayloadBytes: Int): Int {
            val sealedPayloadBytes = HawkNetCrypto.GCM_IV_BYTES + plaintextPayloadBytes + HawkNetCrypto.GCM_TAG_BYTES
            return 1 + 1 + HawkNetProtocol.CHANNEL_ID_BYTES + 1 + uuid.length + 8 + 4 + 1 + 1 + 4 + sealedPayloadBytes
        }

        private fun mix64(zIn: Long): Long {
            var z = zIn + -0x61c8864680b583ebL
            z = (z xor (z ushr 30)) * -0x40a7b892e31b1a47L
            z = (z xor (z ushr 27)) * -0x6b2fb644ecceee15L
            return z xor (z ushr 31)
        }

        private fun mixUuidHash(uuid: String): Long {
            var h1 = -0x340d631b7bdddcdbL
            for (i in 0 until uuid.length) {
                h1 = (h1 xor uuid[i].code.toLong()) * 0x100000001b3L
            }
            return mix64(h1)
        }

        private fun fastChannelDigestHex(uuids: List<String>): String {
            var xor = 0L
            var sum = 0L
            for (i in uuids.indices) {
                val h = mixUuidHash(uuids[i])
                xor = xor xor h
                sum += h
            }
            return toHex16(mix64(xor xor mix64(sum)))
        }

        private fun toHex14(value: Long): String {
            val out = CharArray(14)
            var v = value
            for (i in 13 downTo 0) {
                out[i] = HEX_CHARS[(v and 0xF).toInt()]
                v = v ushr 4
            }
            return String(out)
        }

        private fun toHex16(value: Long): String {
            val out = CharArray(16)
            var v = value
            for (i in 15 downTo 0) {
                out[i] = HEX_CHARS[(v and 0xF).toInt()]
                v = v ushr 4
            }
            return String(out)
        }
    }
}
