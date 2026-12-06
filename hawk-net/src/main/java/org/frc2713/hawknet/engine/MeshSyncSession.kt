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

internal object MeshSyncSession {
    suspend fun runClient(
        scope: CoroutineScope,
        connection: MeshConnection,
        peerIdHex: String,
        getLocalManifest: suspend () -> List<ChannelManifest>,
        computeWantedUuids: suspend (List<ChannelManifest>) -> List<String>,
        getForwardableEnvelopes: suspend (List<String>) -> List<StoredEnvelope>,
        onRemoteManifest: suspend (List<ChannelManifest>) -> Unit = {},
        onRecordSent: (StoredEnvelope) -> Unit = {},
        onRecordReceived: suspend (RecordEnvelope) -> Boolean,
        timeoutMs: Long,
        clock: () -> Long,
        log: (String) -> Unit,
    ): Boolean {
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
                        log("Client: bad frame from $peerIdHex: ${e.message}")
                        null
                    } ?: continue

                    when (message) {
                        is HawkNetMessage.Manifest -> {
                            try {
                                onRemoteManifest(message.channels)
                                val wantFromRemote = computeWantedUuids(message.channels)
                                log(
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
                            log("Client: $peerIdHex wants ${message.uuids.size} records")
                            try {
                                if (message.uuids.isNotEmpty()) {
                                    val envelopes = getForwardableEnvelopes(message.uuids)
                                    for (env in envelopes) {
                                        sendMessage(HawkNetMessage.Record(env.toRecordEnvelope()))
                                        onRecordSent(env)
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
                            if (onRecordReceived(message.envelope)) {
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
                val localManifest = getLocalManifest()
                val totalUuids = localManifest.sumOf { it.uuids.size }
                log("Client: sending manifest (${localManifest.size} channels, $totalUuids records) to $peerIdHex")
                sendMessage(HawkNetMessage.Manifest(localManifest))

                remoteDone.await()
                localDone.await()

                val tEnd = clock()
                val xferMs = (tEnd - tReady).coerceAtLeast(1L)
                val totalWireBytes = wireBytesSent + wireBytesReceived
                val kbps = (totalWireBytes * 1000.0 / xferMs) / 1024.0
                log(
                    "BENCH_SYNC peer=$peerIdHex sent=$recordsSent recv=$recordsReceived " +
                        "setupMs=${tReady - tStart} xferMs=$xferMs totalMs=${tEnd - tStart} " +
                        "wireBytes=$totalWireBytes rateKBps=${"%.2f".format(kbps)}",
                )
                true
            }
        } catch (e: Exception) {
            log("Client: sync aborted with $peerIdHex (${e.message})")
            false
        } finally {
            inboundJob.cancel()
            connection.close()
        }
    }

    suspend fun runServer(
        connection: MeshConnection,
        getLocalManifest: suspend () -> List<ChannelManifest>,
        computeWantedUuids: suspend (List<ChannelManifest>) -> List<String>,
        getForwardableEnvelopes: suspend (List<String>) -> List<StoredEnvelope>,
        onRemoteManifest: suspend (List<ChannelManifest>) -> Unit = {},
        onRecordSent: (StoredEnvelope) -> Unit = {},
        onRecordReceived: suspend (RecordEnvelope) -> Boolean,
        log: (String) -> Unit,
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
                    log("Server: bad frame from ${connection.remoteAddress}: ${e.message}")
                    null
                } ?: continue

                when (message) {
                    is HawkNetMessage.Manifest -> {
                        onRemoteManifest(message.channels)
                        val localManifest = getLocalManifest()
                        val wantFromRemote = computeWantedUuids(message.channels)
                        log(
                            "Server: manifest (${message.channels.size} remote channels, " +
                                "${localManifest.size} local channels) -> want ${wantFromRemote.size}",
                        )
                        sendMessage(HawkNetMessage.Manifest(localManifest))
                        sendMessage(HawkNetMessage.Want(wantFromRemote))
                    }

                    is HawkNetMessage.Want -> {
                        log("Server: peer wants ${message.uuids.size} records (${connection.remoteAddress})")
                        if (message.uuids.isNotEmpty()) {
                            val envelopes = getForwardableEnvelopes(message.uuids)
                            for (env in envelopes) {
                                sendMessage(HawkNetMessage.Record(env.toRecordEnvelope()))
                                onRecordSent(env)
                            }
                        }
                        sendMessage(HawkNetMessage.SyncDone)
                    }

                    is HawkNetMessage.Record -> {
                        val inserted = onRecordReceived(message.envelope)
                        if (inserted) {
                            log("Server: received record ${message.envelope.uuid.take(8)} (hop ${message.envelope.hopCount + 1})")
                        }
                    }

                    HawkNetMessage.SyncDone -> {
                        log("Server: peer finished pushing (${connection.remoteAddress})")
                    }
                }
            }
        } catch (e: Exception) {
            log("Server: session ended for ${connection.remoteAddress} (${e.message})")
        } finally {
            connection.close()
        }
    }
}
