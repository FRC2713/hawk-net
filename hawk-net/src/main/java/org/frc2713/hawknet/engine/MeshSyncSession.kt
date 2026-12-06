package org.frc2713.hawknet.engine

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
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
    val getLocalManifest: suspend () -> List<ChannelManifest>,
    val computeWantedUuids: suspend (List<ChannelManifest>) -> List<String>,
    val getForwardableEnvelopes: suspend (List<String>) -> List<StoredEnvelope>,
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

        suspend fun sendMessage(message: HawkNetMessage) {
            val frames = FrameCodec.encode(message, transferCounter.getAndIncrement(), connection.mtu)
            writeMutex.withLock {
                for (frame in frames) {
                    connection.sendFrame(frame)
                    wireBytesSent += frame.size
                }
            }
        }

        val inboundJob = scope.launch {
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
                                callbacks.onRemoteManifest(message.channels)
                                val wantFromRemote = callbacks.computeWantedUuids(message.channels)
                                callbacks.log(
                                    "Client: $peerIdHex manifest (${message.channels.size} channels) -> " +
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
                                    val envelopes = callbacks.getForwardableEnvelopes(message.uuids)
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

        return try {
            withTimeout(timeoutMs) {
                val tReady = clock()
                val localManifest = callbacks.getLocalManifest()
                val totalUuids = localManifest.sumOf { it.uuids.size }
                callbacks.log("Client: sending manifest (${localManifest.size} channels, $totalUuids records) to $peerIdHex")
                sendMessage(HawkNetMessage.Manifest(localManifest))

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
            inboundJob.cancel()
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
                        callbacks.onRemoteManifest(message.channels)
                        val localManifest = callbacks.getLocalManifest()
                        val wantFromRemote = callbacks.computeWantedUuids(message.channels)
                        callbacks.log(
                            "Server: manifest (${message.channels.size} remote channels, " +
                                "${localManifest.size} local channels) -> want ${wantFromRemote.size}",
                        )
                        sendMessage(HawkNetMessage.Manifest(localManifest))
                        sendMessage(HawkNetMessage.Want(wantFromRemote))
                    }

                    is HawkNetMessage.Want -> {
                        callbacks.log("Server: peer wants ${message.uuids.size} records (${connection.remoteAddress})")
                        if (message.uuids.isNotEmpty()) {
                            val envelopes = callbacks.getForwardableEnvelopes(message.uuids)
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
