package org.frc2713.hawknet.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.frc2713.hawknet.protocol.ChannelManifest
import org.frc2713.hawknet.protocol.FrameCodec
import org.frc2713.hawknet.protocol.FrameReassembler
import org.frc2713.hawknet.protocol.HawkNetMessage
import org.frc2713.hawknet.protocol.RecordEnvelope
import java.util.concurrent.atomic.AtomicInteger

internal data class MeshSyncCallbacks(
    val getLocalManifestSnapshot: suspend () -> LocalManifestSnapshot,
    val computeWantedUuids: suspend (List<ChannelManifest>) -> List<String>,
    val getForwardableEnvelopes: suspend (List<String>, List<ChannelManifest>) -> List<StoredEnvelope>,
    val onRemoteManifest: suspend (List<ChannelManifest>) -> Unit = {},
    val onRecordSent: (StoredEnvelope) -> Unit = {},
    val onRecordReceived: suspend (RecordEnvelope) -> Boolean,
    val log: (String) -> Unit,
    val allowAnchors: Boolean = false,
    val compactManifest: Boolean = false,
    val compactWant: Boolean = false,
    val tickets: CopyTickets? = null,
    val gradients: Map<String, ChannelGradient> = emptyMap(),
    val focusSession: () -> FocusSession? = { null },
)

internal data class SyncSessionResult(
    val completed: Boolean,
    val recordsSent: Int = 0,
    val recordsReceived: Int = 0,
    val totalWireBytes: Int = 0,
    val transferDurationMs: Long = 0L,
) {
    val throughputKBps: Double?
        get() = if (completed && (recordsSent + recordsReceived) > 0 && totalWireBytes > 0) {
            val effectiveMs = transferDurationMs.coerceAtLeast(1L)
            (totalWireBytes * 1000.0 / effectiveMs) / 1024.0
        } else {
            null
        }
}

/**
 * One side of a Sync Session. Client (initiator) and server (responder) run the same 6-message state machine;
 * the only differences are who sends the first `MANIFEST` and how completion is detected, so both roles share
 * this handler to keep them from drifting apart.
 */
private class SyncSessionEndpoint(
    private val connection: MeshConnection,
    private val callbacks: MeshSyncCallbacks,
    private val role: String,
    private val peerLabel: String,
    /** Client: snapshot taken before its opening `MANIFEST`. Server: taken lazily when the remote `MANIFEST` arrives. */
    private var localSnapshot: LocalManifestSnapshot?,
    /** Server only: reply to the remote `MANIFEST` with our own before reconciling. */
    private val replyToManifest: Boolean,
) {
    private val transferCounter = AtomicInteger(1)
    private val writeMutex = Mutex()
    private val reassembler = FrameReassembler(
        allowAnchors = callbacks.allowAnchors,
        withTickets = callbacks.tickets != null,
        compactManifest = callbacks.compactManifest,
        compactWant = callbacks.compactWant,
        localManifest = { localSnapshot?.manifest },
    )
    private var remoteManifest: List<ChannelManifest>? = null
    private var manifestReceived = false
    private var bucketReqReceived = false
    private var wantReceived = false
    private var awaitingBucketUuids = false
    private var bucketUuidsReceived = false
    private var wantSent = false
    private var remoteDoneReceived = false
    private val pendingWantedKeys = HashSet<RecordKey>()

    var recordsSent = 0
        private set
    var recordsReceived = 0
        private set
    var wireBytesSent = 0
        private set
    var wireBytesReceived = 0
        private set

    /** Completes when this side has answered the remote `WANT` and sent `SYNC_DONE`. */
    val localDone = CompletableDeferred<Unit>()

    /** Completes when the remote side sends `SYNC_DONE`. */
    val remoteDone = CompletableDeferred<Unit>()

    fun log(message: String) = callbacks.log("$role: $message")

    suspend fun send(message: HawkNetMessage) {
        val frames = FrameCodec.encode(
            message, transferCounter.getAndIncrement(), connection.mtu,
            callbacks.compactManifest, callbacks.compactWant, remoteManifest,
        )
        writeMutex.withLock {
            for (frame in frames) {
                connection.sendFrame(frame)
                wireBytesSent += frame.size
            }
        }
    }

    /** Pumps inbound frames until the connection closes or an idle/session timeout fires. Exceptions end the Sync Session. */
    suspend fun receiveLoop(idleFrameTimeoutMs: Long? = null) {
        while (true) {
            val result = if (idleFrameTimeoutMs != null) {
                withTimeout(idleFrameTimeoutMs) { connection.incomingFrames.receiveCatching() }
            } else {
                connection.incomingFrames.receiveCatching()
            }
            if (result.isClosed) break
            val frame = result.getOrNull() ?: break
            wireBytesReceived += frame.size
            val message = try {
                reassembler.onFrame(frame)
            } catch (e: Exception) {
                log("bad frame from $peerLabel: ${e.message}")
                null
            } ?: continue
            handle(message)
        }
    }

    private suspend fun snapshot(): LocalManifestSnapshot =
        localSnapshot ?: callbacks.getLocalManifestSnapshot().also { localSnapshot = it }

    private suspend fun handle(message: HawkNetMessage) {
        when (message) {
            is HawkNetMessage.Manifest -> {
                if (manifestReceived) {
                    throw IllegalStateException("Duplicate MANIFEST from $peerLabel")
                }
                manifestReceived = true
                remoteManifest = message.channels
                val local = snapshot()
                callbacks.onRemoteManifest(message.channels)
                if (replyToManifest) send(HawkNetMessage.Manifest(local.manifest))
                val bucketReqs = ManifestReconciler.computeBucketRequests(
                    localSnapshot = local,
                    remoteManifest = message.channels,
                )
                val summary = "$peerLabel manifest (${message.channels.size} remote, ${local.manifest.size} local channels)"
                if (bucketReqs.isEmpty()) {
                    sendWant(message.channels, summary)
                } else {
                    awaitingBucketUuids = true
                    log("$summary -> bucketReq ${bucketReqs.size} channels")
                    send(HawkNetMessage.BucketReq(bucketReqs))
                }
            }

            is HawkNetMessage.BucketReq -> {
                if (!manifestReceived || bucketReqReceived || wantReceived) {
                    throw IllegalStateException("Unexpected BUCKET_REQ from $peerLabel")
                }
                bucketReqReceived = true
                val bucketUuids = snapshot().uuidsForBucketRequests(message.requests)
                log(
                    "$peerLabel bucketReq (${message.requests.size} channels) -> " +
                        "sending ${bucketUuids.sumOf { it.uuids.size }} UUIDs",
                )
                send(HawkNetMessage.BucketUuids(bucketUuids))
            }

            is HawkNetMessage.BucketUuids -> {
                if (!awaitingBucketUuids || bucketUuidsReceived) {
                    throw IllegalStateException("Unexpected BUCKET_UUIDS from $peerLabel")
                }
                awaitingBucketUuids = false
                bucketUuidsReceived = true
                val resolvedRemote = ManifestReconciler.resolveRemoteManifest(
                    remoteManifest = remoteManifest.orEmpty(),
                    bucketUuids = message.channels,
                )
                sendWant(resolvedRemote, "$peerLabel bucketUuids (${message.channels.size} channels)")
            }

            is HawkNetMessage.Want -> {
                if (!manifestReceived || wantReceived) {
                    throw IllegalStateException("Unexpected WANT from $peerLabel")
                }
                wantReceived = true
                val uniqueUuids = MeshSyncSession.normalizeWantedUuids(message.uuids)
                log("$peerLabel wants ${uniqueUuids.size} records (raw=${message.uuids.size})")
                if (uniqueUuids.isNotEmpty()) {
                    val envelopes = callbacks.getForwardableEnvelopes(uniqueUuids, remoteManifest.orEmpty())
                    val focus = callbacks.focusSession()
                    val ordered = if (focus == null) envelopes else envelopes.sortedBy { focus.priority(it.channelIdHex) }
                    try {
                        for (env in ordered) {
                            val key = RecordKey(env.channelIdHex, env.uuid)
                            val tickets = callbacks.tickets
                            val share = if (tickets == null) null else tickets.outgoing(
                                key, callbacks.gradients[key.channelIdHex],
                                remoteManifest?.firstOrNull { it.channelIdHex == key.channelIdHex },
                            ) ?: continue
                            if (focus != null && !focus.allow(key, env.hopCount, share, env.receivedAtMs)) continue
                            val record = env.toRecordEnvelope()
                            send(HawkNetMessage.Record(if (share == null) record else record.copy(copyTickets = share)))
                            focus?.sent(key)
                            callbacks.onRecordSent(env)
                            recordsSent++
                        }
                    } finally {
                        focus?.finish(sent = false)
                    }
                }
                send(HawkNetMessage.SyncDone)
                localDone.complete(Unit)
            }

            is HawkNetMessage.Record -> {
                if (!wantSent || remoteDoneReceived) {
                    throw IllegalStateException("Unexpected RECORD from $peerLabel")
                }
                val recordKey = RecordKey(message.envelope.channelIdHex, message.envelope.uuid)
                if (!pendingWantedKeys.remove(recordKey)) {
                    log("rejected unsolicited/duplicate record ${message.envelope.uuid.take(8)} from $peerLabel")
                    return
                }
                if (callbacks.onRecordReceived(message.envelope)) {
                    recordsReceived++
                }
            }

            HawkNetMessage.SyncDone -> {
                if (!wantSent || remoteDoneReceived) {
                    throw IllegalStateException("Unexpected SYNC_DONE from $peerLabel")
                }
                remoteDoneReceived = true
                log("$peerLabel finished pushing")
                remoteDone.complete(Unit)
            }
        }
    }

    private suspend fun sendWant(remote: List<ChannelManifest>, summary: String) {
        val want = callbacks.computeWantedUuids(remote)
        val wantSet = want.toHashSet()
        pendingWantedKeys.clear()
        for (ch in remote) {
            for (uuid in ch.uuids) {
                if (uuid in wantSet) {
                    pendingWantedKeys.add(RecordKey(ch.channelIdHex, uuid))
                }
            }
        }
        wantSent = true
        log("$summary -> want ${want.size}")
        send(HawkNetMessage.Want(want))
    }

    fun fail(cause: Throwable) {
        localDone.completeExceptionally(cause)
        remoteDone.completeExceptionally(cause)
    }
}

internal object MeshSyncSession {
    /** Hard cap on unique UUIDs serviced from a single remote `WANT` to prevent BLE amplification. */
    const val MAX_WANT_UUIDS = 4_096
    const val DEFAULT_SERVER_SESSION_TIMEOUT_MS = 90_000L
    const val DEFAULT_IDLE_FRAME_TIMEOUT_MS = 20_000L

    fun normalizeWantedUuids(uuids: List<String>): List<String> =
        uuids.asSequence().distinct().take(MAX_WANT_UUIDS).toList()

    suspend fun runClient(
        scope: CoroutineScope,
        connection: MeshConnection,
        peerIdHex: String,
        callbacks: MeshSyncCallbacks,
        timeoutMs: Long,
        clock: () -> Long,
    ): SyncSessionResult {
        val tStart = clock()
        var inboundJob: Job? = null

        return try {
            withTimeout(timeoutMs) {
                val tReady = clock()
                val localSnapshot = callbacks.getLocalManifestSnapshot()
                val session = SyncSessionEndpoint(
                    connection = connection,
                    callbacks = callbacks,
                    role = "Client",
                    peerLabel = peerIdHex,
                    localSnapshot = localSnapshot,
                    replyToManifest = false,
                )

                inboundJob = scope.launch {
                    try {
                        session.receiveLoop()
                        session.fail(IllegalStateException("Disconnected"))
                    } catch (e: Exception) {
                        session.fail(e)
                    }
                }

                val totalUuids = localSnapshot.uuidsByChannel.values.sumOf { it.size }
                session.log(
                    "sending manifest (${localSnapshot.manifest.size} channels, $totalUuids records) to $peerIdHex",
                )
                session.send(HawkNetMessage.Manifest(localSnapshot.manifest))

                session.remoteDone.await()
                session.localDone.await()

                val tEnd = clock()
                val xferMs = (tEnd - tReady).coerceAtLeast(1L)
                val totalWireBytes = session.wireBytesSent + session.wireBytesReceived
                val kbps = (totalWireBytes * 1000.0 / xferMs) / 1024.0
                callbacks.log(
                    "BENCH_SYNC peer=$peerIdHex sent=${session.recordsSent} recv=${session.recordsReceived} " +
                        "setupMs=${tReady - tStart} xferMs=$xferMs totalMs=${tEnd - tStart} " +
                        "wireBytes=$totalWireBytes rateKBps=${"%.2f".format(kbps)}",
                )
                SyncSessionResult(
                    completed = true,
                    recordsSent = session.recordsSent,
                    recordsReceived = session.recordsReceived,
                    totalWireBytes = totalWireBytes,
                    transferDurationMs = xferMs,
                )
            }
        } catch (e: Exception) {
            callbacks.log("Client: sync aborted with $peerIdHex (${e.message})")
            SyncSessionResult(completed = false)
        } finally {
            inboundJob?.cancel()
            connection.close()
        }
    }

    suspend fun runServer(
        connection: MeshConnection,
        callbacks: MeshSyncCallbacks,
        timeoutMs: Long = DEFAULT_SERVER_SESSION_TIMEOUT_MS,
        idleFrameTimeoutMs: Long = DEFAULT_IDLE_FRAME_TIMEOUT_MS,
    ) {
        val session = SyncSessionEndpoint(
            connection = connection,
            callbacks = callbacks,
            role = "Server",
            peerLabel = connection.remoteAddress,
            localSnapshot = null,
            replyToManifest = true,
        )
        try {
            withTimeout(timeoutMs) {
                session.receiveLoop(idleFrameTimeoutMs = idleFrameTimeoutMs)
            }
        } catch (e: TimeoutCancellationException) {
            session.log("session timed out for ${connection.remoteAddress} (${e.message})")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            session.log("session ended for ${connection.remoteAddress} (${e.message})")
        } finally {
            connection.close()
        }
    }
}
