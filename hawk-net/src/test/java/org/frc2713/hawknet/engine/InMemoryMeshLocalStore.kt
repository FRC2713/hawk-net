package org.frc2713.hawknet.engine

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import java.util.concurrent.ConcurrentHashMap

internal class InMemoryMeshLocalStore : MeshLocalStore {
    private val channels = ConcurrentHashMap<String, StoredChannel>()
    private val envelopes = ConcurrentHashMap<String, StoredEnvelope>()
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

    override suspend fun getAllUuidsSorted(): List<String> {
        return envelopes.keys.sorted()
    }

    override suspend fun getByUuids(uuids: List<String>): List<StoredEnvelope> {
        val wanted = uuids.toSet()
        return envelopes.values.filter { it.uuid in wanted }
    }

    override suspend fun insertIgnore(envelope: StoredEnvelope): Boolean {
        val previous = envelopes.putIfAbsent(envelope.uuid, envelope)
        if (previous != null) return false
        emitSnapshot()
        return true
    }

    override suspend fun deleteByUuids(uuids: List<String>) {
        if (uuids.isEmpty()) return
        var removed = false
        for (uuid in uuids) {
            if (envelopes.remove(uuid) != null) removed = true
        }
        if (removed) emitSnapshot()
    }

    override suspend fun markChannelSubscribed(channelIdHex: String) {
        var changed = false
        for ((uuid, env) in envelopes.entries) {
            if (env.channelIdHex == channelIdHex && env.isRelayBuffer) {
                envelopes[uuid] = env.copy(isRelayBuffer = false)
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

    private fun emitSnapshot() {
        snapshot.value = envelopes.values.sortedByDescending { it.receivedAtMs }
    }
}
