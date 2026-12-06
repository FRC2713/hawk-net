package org.frc2713.hawknet.engine

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.frc2713.hawknet.RelayBufferConfig

internal data class RelayBufferSnapshot(
    val recordCount: Int,
    val totalBytes: Long,
)

internal class RelayBufferManager(
    private val store: MeshLocalStore,
    private val configProvider: () -> RelayBufferConfig,
) {
    constructor(store: MeshLocalStore, config: RelayBufferConfig) : this(store, { config })

    private val mutex = Mutex()

    /**
     * Inserts a foreign Record into the bounded Relay Buffer, enforcing:
     * - TTL expiration (drops already-expired records and prunes expired buffer entries)
     * - Hop limit (drops foreign records that cannot be forwarded further: hopCount >= effectiveMaxHops)
     * - Per-foreign-channel byte cap (LRU eviction within the same foreign channel)
     * - Total Relay Buffer byte cap (LRU eviction across all foreign channels)
     *
     * Never touches or evicts Subscribed Channel Records (`isRelayBuffer == false`).
     */
    suspend fun storeForeignEnvelope(envelope: StoredEnvelope, nowMs: Long): Boolean = mutex.withLock {
        val config = configProvider()
        val effectiveMaxHops = minOf(envelope.maxHops, config.maxHops)
        if (envelope.hopCount >= effectiveMaxHops) {
            return false
        }
        if (ManifestReconciler.isForeignExpired(
                createdAtMs = envelope.createdAtMs,
                receivedAtMs = envelope.receivedAtMs,
                ttlSec = envelope.ttlSec,
                nowMs = nowMs,
                config = config,
            )
        ) {
            return false
        }

        val incomingBytes = envelope.wireSizeBytes().toLong()
        if (incomingBytes > config.maxPerChannelBytes || incomingBytes > config.maxTotalBytes) {
            return false
        }

        if (store.getByUuids(listOf(envelope.uuid)).isNotEmpty()) {
            return false
        }

        val existingRelay = store.getRelayBufferEnvelopes()
        val toDelete = ArrayList<String>()
        val live = ArrayList<StoredEnvelope>(existingRelay.size)

        for (item in existingRelay) {
            if (ManifestReconciler.isForeignExpired(
                    createdAtMs = item.createdAtMs,
                    receivedAtMs = item.receivedAtMs,
                    ttlSec = item.ttlSec,
                    nowMs = nowMs,
                    config = config,
                )
            ) {
                toDelete.add(item.uuid)
            } else {
                live.add(item)
            }
        }

        // Order oldest-first for LRU eviction (receivedAtMs ASC, createdAtMs ASC, uuid ASC)
        live.sortWith(
            compareBy<StoredEnvelope> { it.receivedAtMs }
                .thenBy { it.createdAtMs }
                .thenBy { it.uuid },
        )

        var totalBytes = live.sumOf { it.wireSizeBytes().toLong() }
        var channelBytes = live
            .filter { it.channelIdHex == envelope.channelIdHex }
            .sumOf { it.wireSizeBytes().toLong() }

        // 1. Enforce per-foreign-channel cap (evict oldest records from this channel only)
        if (channelBytes + incomingBytes > config.maxPerChannelBytes) {
            val iter = live.iterator()
            while (iter.hasNext() && channelBytes + incomingBytes > config.maxPerChannelBytes) {
                val victim = iter.next()
                if (victim.channelIdHex == envelope.channelIdHex) {
                    val sz = victim.wireSizeBytes().toLong()
                    toDelete.add(victim.uuid)
                    iter.remove()
                    channelBytes -= sz
                    totalBytes -= sz
                }
            }
        }

        // 2. Enforce total Relay Buffer cap (evict oldest records across all foreign channels)
        if (totalBytes + incomingBytes > config.maxTotalBytes) {
            val iter = live.iterator()
            while (iter.hasNext() && totalBytes + incomingBytes > config.maxTotalBytes) {
                val victim = iter.next()
                val sz = victim.wireSizeBytes().toLong()
                toDelete.add(victim.uuid)
                iter.remove()
                totalBytes -= sz
            }
        }

        if (toDelete.isNotEmpty()) {
            store.deleteByUuids(toDelete)
        }

        store.insertIgnore(envelope.copy(isRelayBuffer = true))
    }

    /**
     * Prunes all expired foreign Records from the Relay Buffer.
     * Subscribed Channel Records are never touched.
     */
    suspend fun pruneExpired(nowMs: Long): Int = mutex.withLock {
        val config = configProvider()
        val relayEnvelopes = store.getRelayBufferEnvelopes()
        val expiredUuids = relayEnvelopes
            .filter { env ->
                ManifestReconciler.isForeignExpired(
                    createdAtMs = env.createdAtMs,
                    receivedAtMs = env.receivedAtMs,
                    ttlSec = env.ttlSec,
                    nowMs = nowMs,
                    config = config,
                )
            }
            .map { it.uuid }
        if (expiredUuids.isNotEmpty()) {
            store.deleteByUuids(expiredUuids)
        }
        expiredUuids.size
    }

    suspend fun snapshot(): RelayBufferSnapshot {
        val relayEnvelopes = store.getRelayBufferEnvelopes()
        return RelayBufferSnapshot(
            recordCount = relayEnvelopes.size,
            totalBytes = relayEnvelopes.sumOf { it.wireSizeBytes().toLong() },
        )
    }
}
