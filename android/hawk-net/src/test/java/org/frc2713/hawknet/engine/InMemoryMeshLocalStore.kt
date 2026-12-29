package org.frc2713.hawknet.engine

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import java.util.concurrent.ConcurrentHashMap

internal class InMemoryMeshLocalStore : MeshLocalStore {
    private val channels = ConcurrentHashMap<String, StoredChannel>()
    private val envelopes = ConcurrentHashMap<RecordKey, StoredEnvelope>()
    private val snapshot = MutableStateFlow<List<StoredEnvelope>>(emptyList())

    override suspend fun getAllChannels(): List<StoredChannel> {
        return channels.values.sortedBy { it.joinedAtMs }
    }

    override suspend fun upsertChannel(channel: StoredChannel) {
        channels[channel.channelIdHex] = channel
    }

    override suspend fun deleteChannel(channelIdHex: String) {
        channels.remove(channelIdHex)
    }

    override fun observeAllEnvelopes(): Flow<List<StoredEnvelope>> = snapshot

    override fun observeEnvelopesByChannel(channelIdHex: String): Flow<List<StoredEnvelope>> {
        return snapshot.map { list -> list.filter { it.channelIdHex == channelIdHex } }
    }

    override suspend fun getEnvelopesByChannel(channelIdHex: String): List<StoredEnvelope> {
        return envelopes.values
            .filter { it.channelIdHex == channelIdHex }
            .sortedByDescending { it.receivedAtMs }
    }

    override suspend fun getAllEnvelopes(): List<StoredEnvelope> {
        return envelopes.values.toList()
    }

    override suspend fun getRelayBufferEnvelopes(): List<StoredEnvelope> {
        return envelopes.values
            .filter { it.isRelayBuffer }
            .sortedWith(compareBy<StoredEnvelope> { it.receivedAtMs }.thenBy { it.uuid })
    }

    override suspend fun containsRecord(key: RecordKey): Boolean {
        return envelopes.containsKey(key)
    }

    override suspend fun getAllRecordKeys(): List<StoredRecordKey> {
        return envelopes.values.map { StoredRecordKey(it.channelIdHex, it.uuid, it.isRelayBuffer) }
    }

    override suspend fun getAllUuidsSorted(): List<String> {
        // Read the published list, so a State Digest never covers a Record that observers cannot see yet.
        return snapshot.value.map { it.uuid }.distinct().sorted()
    }

    override suspend fun getByUuids(uuids: List<String>): List<StoredEnvelope> {
        val wanted = uuids.toSet()
        return envelopes.values.filter { it.uuid in wanted }
    }

    override suspend fun getWantedKeys(uuids: List<String>): List<StoredRecordKey> {
        val wanted = uuids.toHashSet()
        return envelopes.values.filter { it.uuid in wanted }.map { StoredRecordKey(it.channelIdHex, it.uuid, it.isRelayBuffer) }
    }

    override suspend fun getByKeys(keys: List<RecordKey>): List<StoredEnvelope> = keys.mapNotNull(envelopes::get)

    override suspend fun insertIgnore(envelope: StoredEnvelope): Boolean {
        val key = RecordKey(envelope.channelIdHex, envelope.uuid)
        val previous = envelopes.putIfAbsent(key, envelope)
        if (previous != null) return false
        emitSnapshot()
        return true
    }

    override suspend fun deleteRelayEntry(key: RecordKey) {
        val existing = envelopes[key]
        if (existing != null && existing.isRelayBuffer && envelopes.remove(key, existing)) {
            emitSnapshot()
        }
    }

    override suspend fun deleteByKeys(keys: List<RecordKey>) {
        if (keys.isEmpty()) return
        var removed = false
        for (key in keys) {
            if (envelopes.remove(key) != null) removed = true
        }
        if (removed) emitSnapshot()
    }

    override suspend fun markChannelSubscribed(channelIdHex: String) {
        var changed = false
        for ((key, env) in envelopes.entries) {
            if (key.channelIdHex == channelIdHex && env.isRelayBuffer) {
                envelopes[key] = env.copy(isRelayBuffer = false)
                changed = true
            }
        }
        if (changed) emitSnapshot()
    }

    override suspend fun deleteByChannel(channelIdHex: String) {
        val removed = envelopes.entries.removeIf { it.value.channelIdHex == channelIdHex }
        if (removed) emitSnapshot()
    }

    override suspend fun deleteAll() {
        envelopes.clear()
        emitSnapshot()
    }

    // Reading the map and publishing it must be one step, or a slower thread can publish an older list last.
    @Synchronized
    private fun emitSnapshot() {
        snapshot.value = envelopes.values.sortedByDescending { it.receivedAtMs }
    }
}
