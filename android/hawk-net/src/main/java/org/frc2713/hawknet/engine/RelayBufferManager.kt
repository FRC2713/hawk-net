package org.frc2713.hawknet.engine

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.frc2713.hawknet.RelayBufferConfig

internal data class RelayBufferSnapshot(
    val recordCount: Int,
    val totalBytes: Long,
)

internal data class RelayAdmission(val inserted: Boolean, val changed: Boolean = inserted)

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
    suspend fun storeForeignEnvelope(envelope: StoredEnvelope, nowMs: Long): RelayAdmission = mutex.withLock {
        val config = configProvider()
        val bytes = envelope.wireSizeBytes()
        if (!RelayPolicy.eligible(envelope, bytes, nowMs, config) ||
            store.containsRecord(RecordKey(envelope.channelIdHex, envelope.uuid))
        ) return RelayAdmission(false)

        val plan = RelayPolicy.plan(
            envelope.channelIdHex, bytes.toLong(), store.getRelayBufferEntries(), nowMs, config, encounterScoreProvider,
        )
        val deletes = plan.expired + plan.evicted
        if (deletes.isNotEmpty()) store.deleteByKeys(deletes)
        val inserted = plan.accepted && store.insertIgnore(envelope.copy(isRelayBuffer = true))
        RelayAdmission(inserted, changed = inserted || deletes.isNotEmpty())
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
