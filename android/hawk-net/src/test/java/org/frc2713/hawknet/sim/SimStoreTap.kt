package org.frc2713.hawknet.sim

import org.frc2713.hawknet.engine.MeshLocalStore
import org.frc2713.hawknet.engine.RecordKey
import org.frc2713.hawknet.engine.StoredEnvelope

/** Why a stored Record left a Peer's store, as seen through [SimStoreTap]. */
internal enum class SimRemovalCause {
    /** `deleteRelayEntry`: a Relay Buffer row replaced by the subscribed copy of the same Record. */
    RELAY_REPLACED,

    /** `deleteByKeys`: Relay Buffer eviction or TTL expiry, or invalid buffered rows dropped on join. */
    DELETED_BY_KEY,

    /** `deleteByChannel`: the app left the Channel or cleared its Records. */
    CHANNEL_CLEARED,

    /** `deleteAll`: full wipe. */
    WIPED,
}

/** Callbacks from [SimStoreTap]. Called synchronously on the simulator thread. */
internal interface SimStoreListener {
    /** [envelope] is now stored. [promoted] = an existing Relay Buffer row became subscribed on Channel join. */
    fun onStored(peerIndex: Int, envelope: StoredEnvelope, promoted: Boolean) {}

    fun onRemoved(peerIndex: Int, envelope: StoredEnvelope, cause: SimRemovalCause) {}
}

/**
 * Decorates the store a Peer's engine is constructed with and reports every Record that enters or
 * leaves it. Pure delegation: the engine sees exactly the wrapped store's behaviour.
 */
internal class SimStoreTap(
    private val inner: MeshLocalStore,
    private val peerIndex: Int,
    private val listener: SimStoreListener,
) : MeshLocalStore by inner {

    override suspend fun insertIgnore(envelope: StoredEnvelope): Boolean {
        val inserted = inner.insertIgnore(envelope)
        if (inserted) listener.onStored(peerIndex, envelope, promoted = false)
        return inserted
    }

    override suspend fun deleteRelayEntry(key: RecordKey) {
        val existing = find(listOf(key)).filter { it.isRelayBuffer }
        inner.deleteRelayEntry(key)
        existing.forEach { listener.onRemoved(peerIndex, it, SimRemovalCause.RELAY_REPLACED) }
    }

    override suspend fun deleteByKeys(keys: List<RecordKey>) {
        val existing = find(keys)
        inner.deleteByKeys(keys)
        existing.forEach { listener.onRemoved(peerIndex, it, SimRemovalCause.DELETED_BY_KEY) }
    }

    override suspend fun markChannelSubscribed(channelIdHex: String) {
        val promoted = inner.getEnvelopesByChannel(channelIdHex).filter { it.isRelayBuffer }
        inner.markChannelSubscribed(channelIdHex)
        promoted.forEach { listener.onStored(peerIndex, it.copy(isRelayBuffer = false), promoted = true) }
    }

    override suspend fun deleteByChannel(channelIdHex: String) {
        val existing = inner.getEnvelopesByChannel(channelIdHex)
        inner.deleteByChannel(channelIdHex)
        existing.forEach { listener.onRemoved(peerIndex, it, SimRemovalCause.CHANNEL_CLEARED) }
    }

    override suspend fun deleteAll() {
        val existing = inner.getAllEnvelopes()
        inner.deleteAll()
        existing.forEach { listener.onRemoved(peerIndex, it, SimRemovalCause.WIPED) }
    }

    private suspend fun find(keys: List<RecordKey>): List<StoredEnvelope> {
        if (keys.isEmpty()) return emptyList()
        val wanted = keys.toHashSet()
        return inner.getByUuids(keys.map { it.uuid }.distinct())
            .filter { RecordKey(it.channelIdHex, it.uuid) in wanted }
    }
}
