package org.frc2713.hawknet.sim.fast

import org.frc2713.hawknet.RelayWillingness
import org.frc2713.hawknet.engine.DevicePowerState
import org.frc2713.hawknet.engine.LinkQualityCandidateScorer
import org.frc2713.hawknet.engine.MeshEngineConfig
import org.frc2713.hawknet.engine.RoutingOptions
import org.frc2713.hawknet.engine.PeerIdentity
import org.frc2713.hawknet.engine.SyncCandidateScorer
import org.frc2713.hawknet.protocol.HawkNetCrypto
import org.frc2713.hawknet.protocol.HawkNetProtocol
import org.frc2713.hawknet.sim.MeshSim
import org.frc2713.hawknet.sim.SimSeeds
import java.util.Random

/**
 * Watches Sync Sessions and Record movement as they happen, for live views (`simStudio`). Callbacks run on the
 * simulation thread in event order. They must not touch the simulation or draw from its random streams.
 */
internal interface FastSimObserver {
    fun onAdvertisement(receiver: Int, lost: Boolean) {}
    fun onSessionOpened(clientIndex: Int, serverIndex: Int) {}
    fun onSessionClosed(clientIndex: Int, serverIndex: Int, completed: Boolean) {}

    /** [record] is the copy [toIndex] now stores, so its hop count includes this hop. */
    fun onRecordStored(fromIndex: Int, toIndex: Int, record: FastStoredRecord) {}
    fun onRecordRemoved(peerIndex: Int, record: FastStoredRecord) {}
}

/**
 * High-speed, deterministic propagation simulator for HawkNet.
 *
 * Runs the real production propagation algorithms ([org.frc2713.hawknet.engine.PeerTracker],
 * [org.frc2713.hawknet.engine.EncounterTable], [org.frc2713.hawknet.engine.ManifestReconciler],
 * [org.frc2713.hawknet.engine.SyncCandidateScorer], [org.frc2713.hawknet.engine.TrickleController],
 * and exact Relay Buffer eviction) on a single-threaded discrete-event queue with zero encryption,
 * zero compression, zero wire framing, and zero coroutines.
 */
internal class FastPropagationSim(
    val seed: Long,
    val topology: FastTopology = FastTopology.FullMesh(),
    val radioModel: FastRadioModel = FastIdealRadio(),
    /** When set, replaces the routing options of every Peer's config (`-Prouting`, #76). */
    private val routing: RoutingOptions? = null,
    internal val observer: FastSimObserver? = null,
) {
    val seeds = SimSeeds(seed)
    val queue = FastEventQueue(seeds.splittable(SimSeeds.TIES))
    val radioRandom = seeds.splittable(SimSeeds.RADIO)
    val transportRandom = seeds.splittable(SimSeeds.TRANSPORT)
    val metrics = FastSimMetrics()

    private val _peers = ArrayList<FastPropagationNode>()
    val peers: List<FastPropagationNode> get() = _peers
    private val peersById = HashMap<String, FastPropagationNode>()
    private val peerRandoms = ArrayList<Random>()

    val nowMs: Long get() = queue.nowMs
    val epochNowMs: Long get() = MeshSim.EPOCH_MS + queue.nowMs

    init {
        radioModel.attach(this)
    }

    fun addPeer(
        config: MeshEngineConfig = MeshEngineConfig(),
        candidateScorer: SyncCandidateScorer = LinkQualityCandidateScorer(),
        powerState: DevicePowerState = DevicePowerState(),
        identity: PeerIdentity? = null,
    ): FastPropagationNode {
        val index = _peers.size
        val id = identity ?: seededIdentity(index)
        require(id.peerIdHex !in peersById) { "Duplicate Peer ID ${id.peerIdHex}" }
        val node = FastPropagationNode(
            sim = this,
            index = index,
            identity = id,
            config = routing?.let { config.copy(routing = it) } ?: config,
            candidateScorer = candidateScorer,
            initialPowerState = powerState,
        )
        _peers.add(node)
        peersById[id.peerIdHex] = node
        peerRandoms.add(seeds.javaRandom(SimSeeds.peerRandom(index)))
        return node
    }

    fun peerById(peerIdHex: String): FastPropagationNode? = peersById[peerIdHex]

    fun newRecordUuid(peerIndex: Int): String = HawkNetCrypto.generateRecordUuid(peerRandoms[peerIndex])

    fun scheduleAt(atMs: Long, action: () -> Unit) = queue.scheduleAt(atMs, action)

    fun runUntil(endMs: Long) = queue.runUntil(endMs)

    fun runFor(durationMs: Long) = queue.runUntil(nowMs + durationMs)

    fun allDigestsEqual(): Boolean {
        if (_peers.isEmpty()) return true
        val first = _peers[0].localDigestHex
        for (i in 1 until _peers.size) {
            if (_peers[i].localDigestHex != first) return false
        }
        return true
    }

    // ---- transport & sync session execution ----

    internal fun onPeerStarted(listener: FastPropagationNode) {
        val count = _peers.size
        topology.forEachNeighbor(listener.index, count) { otherIdx, rssi ->
            val other = _peers[otherIdx]
            if (other.isStarted) {
                deliverAdvertisement(other, listener, rssi, other.localDigestHex, other.localWillingness)
            }
        }
    }

    internal fun broadcastAdvertisement(sender: FastPropagationNode, digestHex: String, willingness: RelayWillingness) {
        val count = _peers.size
        topology.forEachNeighbor(sender.index, count) { toIdx, rssi ->
            val to = _peers[toIdx]
            if (to.isStarted) {
                deliverAdvertisement(sender, to, rssi, digestHex, willingness)
            }
        }
    }

    private fun deliverAdvertisement(
        from: FastPropagationNode,
        to: FastPropagationNode,
        rssi: Int,
        digestHex: String,
        willingness: RelayWillingness,
    ) {
        val delay = radioModel.advertisementDelayMs(from, to, rssi, radioRandom)
        if (delay == null) {
            observer?.onAdvertisement(to.index, lost = true)
            metrics.advertisementsLost++
            return
        }
        if (delay == 0L) {
            queue.schedule(0L) {
                if (to.isStarted) {
                    observer?.onAdvertisement(to.index, lost = false)
                    metrics.advertisementsDelivered++
                    to.onAdvertisementReceived(from, rssi, digestHex, willingness)
                }
            }
        } else {
            queue.schedule(delay) {
                if (to.isStarted) {
                    observer?.onAdvertisement(to.index, lost = false)
                    metrics.advertisementsDelivered++
                    to.onAdvertisementReceived(from, rssi, digestHex, willingness)
                }
            }
        }
    }

    internal fun openSyncSession(
        client: FastPropagationNode,
        server: FastPropagationNode,
        onFinished: (completed: Boolean, throughputKBps: Double?) -> Unit,
    ) {
        metrics.syncAttempts++
        val rssi = topology.rssi(client.index, server.index)
        if (rssi == null || !client.isStarted || !server.isStarted) {
            metrics.syncConnectFailures++
            queue.schedule(0L) { onFinished(false, null) }
            return
        }
        val outcome = radioModel.connect(client, server, rssi, radioRandom)
        queue.schedule(outcome.latencyMs) {
            when (outcome) {
                is FastConnectOutcome.Failed -> {
                    if (outcome.reason == FastDenseRadio.CAP_REASON) {
                        metrics.syncConnectCapDenials++
                    } else {
                        metrics.syncConnectFailures++
                    }
                    onFinished(false, null)
                }
                is FastConnectOutcome.Connected -> {
                    if (!client.isStarted || !server.isStarted || topology.rssi(client.index, server.index) == null) {
                        radioModel.onConnectPendingResolved(client.index, server.index, connected = false)
                        metrics.syncConnectFailures++
                        onFinished(false, null)
                        return@schedule
                    }
                    executeSyncSession(client, server, onFinished)
                }
            }
        }
    }

    /**
     * Executes the bidirectional 6-message Sync Session directly on [ManifestReconciler] without
     * GZIP/CRC32/MTU framing, while preserving exact pre-session gradient snapshots, modeled wire
     * byte sizes, transfer airtime, and mid-session disconnect probability.
     */
    private fun executeSyncSession(
        client: FastPropagationNode,
        server: FastPropagationNode,
        onFinished: (completed: Boolean, throughputKBps: Double?) -> Unit,
    ) {
        observer?.onSessionOpened(client.index, server.index)
        val clientPreGradients = client.snapshotPreSessionGradients()
        val serverPreGradients = server.snapshotPreSessionGradients()

        val clientManifestBuild = client.buildManifest()
        val serverManifestBuild = server.buildManifest()

        metrics.bucketedSyncChannels += (clientManifestBuild.bucketedChannelCount + serverManifestBuild.bucketedChannelCount)

        // Exchange manifests -> update encounter tables & remote subscriptions
        server.recordRemoteManifest(client.peerIdHex, client.address, clientManifestBuild.manifest)
        client.recordRemoteManifest(server.peerIdHex, server.address, serverManifestBuild.manifest)

        // Compute wanted UUIDs & forwardable records in both directions
        val clientFocus = client.focusSession(server.peerIdHex, clientManifestBuild, serverManifestBuild)
        val serverFocus = server.focusSession(client.peerIdHex, serverManifestBuild, clientManifestBuild)
        val clientWants = client.computeWantedUuids(serverManifestBuild.manifest, clientFocus)
        val serverWants = server.computeWantedUuids(clientManifestBuild.manifest, serverFocus)

        val serverToClient = server.getForwardableRecords(clientWants, clientManifestBuild.manifest, serverFocus, serverPreGradients)
        val clientToServer = client.getForwardableRecords(serverWants, serverManifestBuild.manifest, clientFocus, clientPreGradients)

        // Model total wire bytes (MANIFEST + optional BUCKET_REQ/UUIDS + WANT + RECORDs + SYNC_DONE)
        var wireBytes = (clientManifestBuild.modeledWireBytes + serverManifestBuild.modeledWireBytes).toLong()
        val wanted = clientWants.size + serverWants.size
        // Inline positions cost two bytes each. Approximate bucket replies with full packed IDs.
        fun wantBytes(count: Int, remote: FastManifestBuild): Long =
            if (count == 0 || remote.bucketedChannelCount == 0) 13L + count * 2L else 17L + count * 17L
        wireBytes += if (client.config.routing.compactWant) {
            wantBytes(clientWants.size, serverManifestBuild) + wantBytes(serverWants.size, clientManifestBuild) + 16L
        } else wanted * 22L + 32L
        val controlBytes = wireBytes
        if (client.config.routing.copyTickets) wireBytes += serverToClient.size + clientToServer.size
        for (rec in serverToClient) wireBytes += rec.wireSizeBytes + 12L
        for (rec in clientToServer) wireBytes += rec.wireSizeBytes + 12L

        val transferMs = radioModel.transferMs(wireBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        val disconnectAtMs = radioModel.midSessionDisconnectAtMs(transferMs, radioRandom)

        if (client.config.routing.copyTickets || server.config.routing.copyTickets) {
            // Model the two streams in wire accounting order. A partially sent Record spends its share.
            val attempted = if (disconnectAtMs == null) wireBytes else wireBytes * disconnectAtMs / transferMs
            val budget = attempted - controlBytes
            server.chargeAttempts(serverToClient, budget)
            client.chargeAttempts(clientToServer, budget - serverToClient.sumOf { it.wireSizeBytes + 13L })
        }

        if (disconnectAtMs != null) {
            // Link drops partway through the session
            queue.schedule(disconnectAtMs) {
                clientFocus?.finish(sent = false)
                serverFocus?.finish(sent = false)
                radioModel.onSessionClosed(client.index, server.index)
                metrics.syncIncomplete++
                observer?.onSessionClosed(client.index, server.index, completed = false)
                onFinished(false, null)
            }
            return
        }

        val deliverAndComplete = {
            radioModel.onSessionClosed(client.index, server.index)
            val completed = client.isStarted && server.isStarted
            clientFocus?.finish(completed)
            serverFocus?.finish(completed)
            observer?.onSessionClosed(client.index, server.index, completed)
            if (!completed) {
                metrics.syncIncomplete++
                onFinished(false, null)
            } else {
                var deliveredCount = 0
                for (rec in serverToClient) {
                    if (client.receiveRecord(rec, server.peerIdHex, clientPreGradients)) {
                        deliveredCount++
                        observer?.onRecordStored(server.index, client.index, client.storedRecord(rec.channelIdHex, rec.uuid)!!)
                    }
                }
                for (rec in clientToServer) {
                    if (server.receiveRecord(rec, client.peerIdHex, serverPreGradients)) {
                        deliveredCount++
                        observer?.onRecordStored(client.index, server.index, server.storedRecord(rec.channelIdHex, rec.uuid)!!)
                    }
                }
                metrics.onSessionCompleted(client.index, server.index, wireBytes, transferMs)
                val throughputKBps = if (deliveredCount > 0 && wireBytes > 0L) {
                    val effectiveMs = transferMs.coerceAtLeast(1L)
                    (wireBytes * 1000.0 / effectiveMs) / 1024.0
                } else {
                    null
                }
                onFinished(true, throughputKBps)
            }
        }

        if (transferMs == 0L) {
            deliverAndComplete()
        } else {
            queue.schedule(transferMs, deliverAndComplete)
        }
    }

    private fun seededIdentity(index: Int): PeerIdentity {
        var attempt = 0
        while (true) {
            val bytes = ByteArray(HawkNetProtocol.PEER_ID_BYTES)
            seeds.javaRandom(SimSeeds.peerIdentity(index, attempt++)).nextBytes(bytes)
            val id = PeerIdentity.fromBytes(bytes)
            if (id.peerIdHex !in peersById) return id
        }
    }
}
