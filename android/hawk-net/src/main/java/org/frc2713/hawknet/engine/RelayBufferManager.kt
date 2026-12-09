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
    private val encounterScoreProvider: (channelIdHex: String, nowMs: Long) -> Int = { _, _ -> 0 },
) {
    constructor(
        store: MeshLocalStore,
        config: RelayBufferConfig,
        encounterScoreProvider: (channelIdHex: String, nowMs: Long) -> Int = { _, _ -> 0 },
    ) : this(store, { config }, encounterScoreProvider)

    private val mutex = Mutex()

    /**
     * Inserts a foreign Record into the bounded Relay Buffer, enforcing:
     * - TTL expiration (drops already-expired records and prunes expired buffer entries)
     * - Hop limit (drops foreign records that cannot be forwarded further: hopCount >= effectiveMaxHops)
     * - Per-foreign-channel byte cap (LRU eviction within the same foreign channel)
     * - Total Relay Buffer byte cap (gradient-aware eviction: lowest `encounterScore` first,
     *   LRU within the same score tier; never evicts higher-score records for a lower-score arrival)
     *
     * Never touches or evicts Subscribed Channel Records (`isRelayBuffer == false`).
     */
    suspend fun storeForeignEnvelope(envelope: StoredEnvelope, nowMs: Long): Boolean = mutex.withLock {
        val config = configProvider()
        if (ManifestReconciler.isHopLimitReached(envelope.hopCount, envelope.maxHops, config)) {
            return false
        }
        if (envelope.createdAtMs > nowMs + MAX_FUTURE_CLOCK_SKEW_MS) {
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

        if (store.containsRecord(RecordKey(envelope.channelIdHex, envelope.uuid))) {
            return false
        }

        val existingRelay = store.getRelayBufferEntries()
        val expiredToDelete = ArrayList<RecordKey>()
        val live = ArrayList<RelayBufferEntry>(existingRelay.size)

        for (item in existingRelay) {
            if (ManifestReconciler.isForeignExpired(
                    createdAtMs = item.createdAtMs,
                    receivedAtMs = item.receivedAtMs,
                    ttlSec = item.ttlSec,
                    nowMs = nowMs,
                    config = config,
                )
            ) {
                expiredToDelete.add(item.key)
            } else {
                live.add(item)
            }
        }

        // Order oldest-first for per-channel LRU eviction (receivedAtMs ASC, createdAtMs ASC, uuid ASC)
        live.sortWith(
            compareBy<RelayBufferEntry> { it.receivedAtMs }
                .thenBy { it.createdAtMs }
                .thenBy { it.uuid },
        )

        val evictionDeletes = ArrayList<RecordKey>()
        var totalBytes = live.sumOf { it.wireSizeBytes.toLong() }
        var channelBytes = live
            .filter { it.channelIdHex == envelope.channelIdHex }
            .sumOf { it.wireSizeBytes.toLong() }

        // 1. Enforce per-foreign-channel cap (evict oldest records from this channel only)
        if (channelBytes + incomingBytes > config.maxPerChannelBytes) {
            val iter = live.iterator()
            while (iter.hasNext() && channelBytes + incomingBytes > config.maxPerChannelBytes) {
                val victim = iter.next()
                if (victim.channelIdHex == envelope.channelIdHex) {
                    val sz = victim.wireSizeBytes.toLong()
                    evictionDeletes.add(victim.key)
                    iter.remove()
                    channelBytes -= sz
                    totalBytes -= sz
                }
            }
        }

        // 2. Enforce total Relay Buffer cap (evict lowest encounterScore first, LRU within same score tier;
        // never evict higher-score records to admit a lower-score record)
        if (totalBytes + incomingBytes > config.maxTotalBytes) {
            val incomingScore = encounterScoreProvider(envelope.channelIdHex, nowMs)
            val scoreCache = HashMap<String, Int>()
            fun scoreOf(channelIdHex: String): Int =
                scoreCache.getOrPut(channelIdHex) { encounterScoreProvider(channelIdHex, nowMs) }

            live.sortWith(
                compareBy<RelayBufferEntry> { scoreOf(it.channelIdHex) }
                    .thenBy { it.receivedAtMs }
                    .thenBy { it.createdAtMs }
                    .thenBy { it.uuid },
            )

            val iter = live.iterator()
            while (iter.hasNext() && totalBytes + incomingBytes > config.maxTotalBytes) {
                val victim = iter.next()
                if (scoreOf(victim.channelIdHex) > incomingScore) {
                    break
                }
                val sz = victim.wireSizeBytes.toLong()
                evictionDeletes.add(victim.key)
                iter.remove()
                totalBytes -= sz
            }
        }

        if (totalBytes + incomingBytes > config.maxTotalBytes) {
            if (expiredToDelete.isNotEmpty()) {
                store.deleteByKeys(expiredToDelete)
            }
            return false
        }

        val allDeletes = expiredToDelete + evictionDeletes
        if (allDeletes.isNotEmpty()) {
            store.deleteByKeys(allDeletes)
        }

        store.insertIgnore(envelope.copy(isRelayBuffer = true))
    }

    /**
     * Prunes all expired foreign Records from the Relay Buffer.
     * Subscribed Channel Records are never touched.
     */
    suspend fun pruneExpired(nowMs: Long): Int = mutex.withLock {
        val config = configProvider()
        val expiredKeys = store.getRelayBufferEntries()
            .filter { env ->
                ManifestReconciler.isForeignExpired(
                    createdAtMs = env.createdAtMs,
                    receivedAtMs = env.receivedAtMs,
                    ttlSec = env.ttlSec,
                    nowMs = nowMs,
                    config = config,
                )
            }
            .map { it.key }
        if (expiredKeys.isNotEmpty()) {
            store.deleteByKeys(expiredKeys)
        }
        expiredKeys.size
    }

    /**
     * Deletes every foreign Record from the Relay Buffer and returns how many were removed.
     * Subscribed Channel Records are never touched.
     */
    suspend fun clear(): Int = mutex.withLock {
        val keys = store.getRelayBufferEntries().map { it.key }
        if (keys.isNotEmpty()) {
            store.deleteByKeys(keys)
        }
        keys.size
    }

    suspend fun snapshot(): RelayBufferSnapshot = store.getRelayBufferTotals()

    companion object {
        /** Maximum allowed future clock skew for foreign Relay Buffer Envelopes (5 minutes). */
        const val MAX_FUTURE_CLOCK_SKEW_MS = 5 * 60_000L
    }
}
