package org.frc2713.hawknet.engine

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import org.frc2713.hawknet.RelayBufferConfig
import org.frc2713.hawknet.protocol.ChannelManifest

// Roughly 512 KiB at maximum Record size. Bound by composite keys even when UUIDs collide.
internal const val TRANSFER_BATCH_SIZE = 16

/** The session supplies normalized WANT UUIDs. A slow send suspends emit before the next database read. */
internal fun MeshLocalStore.forwardableEnvelopes(
    uuids: List<String>,
    remote: List<ChannelManifest>,
    focus: FocusSession?,
    routing: RoutingOptions,
    config: RelayBufferConfig,
    clock: () -> Long,
): Flow<StoredEnvelope> = flow {
    val positions = uuids.withIndex().associate { it.value to it.index }
    val ordered = getWantedKeys(uuids).sortedWith(
        compareBy<StoredRecordKey> { focus?.priority(it.channelIdHex) }
            .thenBy { positions.getValue(it.uuid) }
            .thenBy { it.isRelayBuffer },
    )
    for (offset in ordered.indices step TRANSFER_BATCH_SIZE) {
        val keys = ordered.subList(offset, minOf(offset + TRANSFER_BATCH_SIZE, ordered.size)).map { it.key }
        val batch = getByKeys(keys).associateBy { RecordKey(it.channelIdHex, it.uuid) }
        for (key in keys) {
            val stored = batch[key] ?: continue // Cleared or evicted while the previous batch was in flight.
            if (ManifestReconciler.isForwardableToRemote(stored, remote, clock(), config, routing)) {
                emit(ManifestReconciler.forSending(stored, routing))
            }
        }
    }
}
