package org.frc2713.hawknet.engine

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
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

internal object MeshSyncSession {
    suspend fun runClient(
        scope: CoroutineScope,
        connection: MeshConnection,
        peerIdHex: String,
        callbacks: MeshSyncCallbacks,
        timeoutMs: Long,
        clock: () -> Long,
    ): SyncSessionResult {
        val tStart = clock()
        val transferCounter = AtomicInteger(1)
        val writeMutex = Mutex()
        val reassembler = FrameReassembler()
        val remoteDone = CompletableDeferred<Unit>()
        val localDone = CompletableDeferred<Unit>()

        var recordsSent = 0
        var recordsReceived = 0
        var wireBytesSent = 0
        var wireBytesReceived = 0
        var inboundJob: Job? = null

        suspend fun sendMessage(message: HawkNetMessage) {
            val frames = FrameCodec.encode(message, transferCounter.getAndIncrement(), connection.mtu)
            writeMutex.withLock {
                for (frame in frames) {
                    connection.sendFrame(frame)
                    wireBytesSent += frame.size
                }
            }
        }

        return try {
            withTimeout(timeoutMs) {
                val tReady = clock()
                val localSnapshot = callbacks.getLocalManifestSnapshot()
                var remoteManifest: List<ChannelManifest>? = null

                inboundJob = scope.launch {
                    try {
                        for (frame in connection.incomingFrames) {
                            wireBytesReceived += frame.size
                            val message = try {
                                reassembler.onFrame(frame)
                            } catch (e: Exception) {
                                callbacks.log("Client: bad frame from $peerIdHex: ${e.message}")
                                null
                            } ?: continue

                            when (message) {
                                is HawkNetMessage.Manifest -> {
                                    try {
                                        remoteManifest = message.channels
                                        callbacks.onRemoteManifest(message.channels)
                                        val bucketReqs = ManifestReconciler.computeBucketRequests(
                                            localSnapshot = localSnapshot,
                                            remoteManifest = message.channels,
                                        )
                                        if (bucketReqs.isEmpty()) {
                                            val wantFromRemote = callbacks.computeWantedUuids(message.channels)
                                            callbacks.log(
                                                "Client: $peerIdHex manifest (${message.channels.size} channels) -> " +
                                                    "want ${wantFromRemote.size}",
                                            )
                                            sendMessage(HawkNetMessage.Want(wantFromRemote))
                                        } else {
                                            callbacks.log(
                                                "Client: $peerIdHex manifest (${message.channels.size} channels) -> " +
                                                    "bucketReq ${bucketReqs.size} channels",
                                            )
                                            sendMessage(HawkNetMessage.BucketReq(bucketReqs))
                                        }
                                    } catch (e: Exception) {
                                        if (!remoteDone.isCompleted) remoteDone.completeExceptionally(e)
                                        if (!localDone.isCompleted) localDone.completeExceptionally(e)
                                    }
                                }

                                is HawkNetMessage.BucketReq -> {
                                    try {
                                        val bucketUuids = localSnapshot.uuidsForBucketRequests(message.requests)
                                        callbacks.log(
                                            "Client: $peerIdHex bucketReq (${message.requests.size} channels) -> " +
                                                "sending ${bucketUuids.sumOf { it.uuids.size }} UUIDs",
                                        )
                                        sendMessage(HawkNetMessage.BucketUuids(bucketUuids))
                                    } catch (e: Exception) {
                                        if (!localDone.isCompleted) localDone.completeExceptionally(e)
                                    }
                                }

                                is HawkNetMessage.BucketUuids -> {
                                    try {
                                        val resolvedRemote = ManifestReconciler.resolveRemoteManifest(
                                            remoteManifest = remoteManifest.orEmpty(),
                                            bucketUuids = message.channels,
                                        )
                                        val wantFromRemote = callbacks.computeWantedUuids(resolvedRemote)
                                        callbacks.log(
                                            "Client: $peerIdHex bucketUuids (${message.channels.size} channels) -> " +
                                                "want ${wantFromRemote.size}",
                                        )
                                        sendMessage(HawkNetMessage.Want(wantFromRemote))
                                    } catch (e: Exception) {
                                        if (!remoteDone.isCompleted) remoteDone.completeExceptionally(e)
                                        if (!localDone.isCompleted) localDone.completeExceptionally(e)
                                    }
                                }

                                is HawkNetMessage.Want -> {
                                    callbacks.log("Client: $peerIdHex wants ${message.uuids.size} records")
                                    try {
                                        if (message.uuids.isNotEmpty()) {
                                            val envelopes = callbacks.getForwardableEnvelopes(
                                                message.uuids,
                                                remoteManifest.orEmpty(),
                                            )
                                            for (env in envelopes) {
                                                sendMessage(HawkNetMessage.Record(env.toRecordEnvelope()))
                                                callbacks.onRecordSent(env)
                                                recordsSent++
                                            }
                                        }
                                        sendMessage(HawkNetMessage.SyncDone)
                                        localDone.complete(Unit)
                                    } catch (e: Exception) {
                                        localDone.completeExceptionally(e)
                                    }
                                }

                                is HawkNetMessage.Record -> {
                                    if (callbacks.onRecordReceived(message.envelope)) {
                                        recordsReceived++
                                    }
                                }

                                HawkNetMessage.SyncDone -> {
                                    remoteDone.complete(Unit)
                                }
                            }
                        }
                        if (!remoteDone.isCompleted) {
                            remoteDone.completeExceptionally(IllegalStateException("Disconnected"))
                        }
                        if (!localDone.isCompleted) {
                            localDone.completeExceptionally(IllegalStateException("Disconnected"))
                        }
                    } catch (e: Exception) {
                        if (!remoteDone.isCompleted) remoteDone.completeExceptionally(e)
                        if (!localDone.isCompleted) localDone.completeExceptionally(e)
                    }
                }

                val totalUuids = localSnapshot.uuidsByChannel.values.sumOf { it.size }
                callbacks.log(
                    "Client: sending manifest (${localSnapshot.manifest.size} channels, $totalUuids records) to $peerIdHex",
                )
                sendMessage(HawkNetMessage.Manifest(localSnapshot.manifest))

                remoteDone.await()
                localDone.await()

                val tEnd = clock()
                val xferMs = (tEnd - tReady).coerceAtLeast(1L)
                val totalWireBytes = wireBytesSent + wireBytesReceived
                val kbps = (totalWireBytes * 1000.0 / xferMs) / 1024.0
                callbacks.log(
                    "BENCH_SYNC peer=$peerIdHex sent=$recordsSent recv=$recordsReceived " +
                        "setupMs=${tReady - tStart} xferMs=$xferMs totalMs=${tEnd - tStart} " +
                        "wireBytes=$totalWireBytes rateKBps=${"%.2f".format(kbps)}",
                )
                SyncSessionResult(
                    completed = true,
                    recordsSent = recordsSent,
                    recordsReceived = recordsReceived,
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
    ) {
        val transferCounter = AtomicInteger(1)
        val writeMutex = Mutex()
        val reassembler = FrameReassembler()
        var localSnapshot: LocalManifestSnapshot? = null
        var remoteManifest: List<ChannelManifest>? = null

        suspend fun sendMessage(message: HawkNetMessage) {
            val frames = FrameCodec.encode(message, transferCounter.getAndIncrement(), connection.mtu)
            writeMutex.withLock {
                for (frame in frames) {
                    connection.sendFrame(frame)
                }
            }
        }

        try {
            for (frame in connection.incomingFrames) {
                val message = try {
                    reassembler.onFrame(frame)
                } catch (e: Exception) {
                    callbacks.log("Server: bad frame from ${connection.remoteAddress}: ${e.message}")
                    null
                } ?: continue

                when (message) {
                    is HawkNetMessage.Manifest -> {
                        remoteManifest = message.channels
                        callbacks.onRemoteManifest(message.channels)
                        val snapshot = callbacks.getLocalManifestSnapshot()
                        localSnapshot = snapshot
                        sendMessage(HawkNetMessage.Manifest(snapshot.manifest))
                        val bucketReqs = ManifestReconciler.computeBucketRequests(
                            localSnapshot = snapshot,
                            remoteManifest = message.channels,
                        )
                        if (bucketReqs.isEmpty()) {
                            val wantFromRemote = callbacks.computeWantedUuids(message.channels)
                            callbacks.log(
                                "Server: manifest (${message.channels.size} remote channels, " +
                                    "${snapshot.manifest.size} local channels) -> want ${wantFromRemote.size}",
                            )
                            sendMessage(HawkNetMessage.Want(wantFromRemote))
                        } else {
                            callbacks.log(
                                "Server: manifest (${message.channels.size} remote channels, " +
                                    "${snapshot.manifest.size} local channels) -> bucketReq ${bucketReqs.size} channels",
                            )
                            sendMessage(HawkNetMessage.BucketReq(bucketReqs))
                        }
                    }

                    is HawkNetMessage.BucketReq -> {
                        val snapshot = localSnapshot ?: callbacks.getLocalManifestSnapshot().also { localSnapshot = it }
                        val bucketUuids = snapshot.uuidsForBucketRequests(message.requests)
                        callbacks.log(
                            "Server: bucketReq (${message.requests.size} channels) -> " +
                                "sending ${bucketUuids.sumOf { it.uuids.size }} UUIDs",
                        )
                        sendMessage(HawkNetMessage.BucketUuids(bucketUuids))
                    }

                    is HawkNetMessage.BucketUuids -> {
                        val resolvedRemote = ManifestReconciler.resolveRemoteManifest(
                            remoteManifest = remoteManifest.orEmpty(),
                            bucketUuids = message.channels,
                        )
                        val wantFromRemote = callbacks.computeWantedUuids(resolvedRemote)
                        callbacks.log(
                            "Server: bucketUuids (${message.channels.size} channels) -> want ${wantFromRemote.size}",
                        )
                        sendMessage(HawkNetMessage.Want(wantFromRemote))
                    }

                    is HawkNetMessage.Want -> {
                        callbacks.log("Server: peer wants ${message.uuids.size} records (${connection.remoteAddress})")
                        if (message.uuids.isNotEmpty()) {
                            val envelopes = callbacks.getForwardableEnvelopes(
                                message.uuids,
                                remoteManifest.orEmpty(),
                            )
                            for (env in envelopes) {
                                sendMessage(HawkNetMessage.Record(env.toRecordEnvelope()))
                                callbacks.onRecordSent(env)
                            }
                        }
                        sendMessage(HawkNetMessage.SyncDone)
                    }

                    is HawkNetMessage.Record -> {
                        val inserted = callbacks.onRecordReceived(message.envelope)
                        if (inserted) {
                            callbacks.log("Server: received record ${message.envelope.uuid.take(8)} (hop ${message.envelope.hopCount + 1})")
                        }
                    }

                    HawkNetMessage.SyncDone -> {
                        callbacks.log("Server: peer finished pushing (${connection.remoteAddress})")
                    }
                }
            }
        } catch (e: Exception) {
            callbacks.log("Server: session ended for ${connection.remoteAddress} (${e.message})")
        } finally {
            connection.close()
        }
    }
}
