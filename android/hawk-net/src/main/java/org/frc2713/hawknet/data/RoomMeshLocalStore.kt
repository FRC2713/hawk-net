package org.frc2713.hawknet.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.frc2713.hawknet.engine.EnvelopeHeader
import org.frc2713.hawknet.engine.MeshLocalStore
import org.frc2713.hawknet.engine.RecordKey
import org.frc2713.hawknet.engine.RelayBufferEntry
import org.frc2713.hawknet.engine.RelayBufferSnapshot
import org.frc2713.hawknet.engine.StoredChannel
import org.frc2713.hawknet.engine.StoredEnvelope
import org.frc2713.hawknet.engine.StoredRecordKey

internal class RoomMeshLocalStore(
    private val recordDao: RecordDao,
    private val channelDao: ChannelDao,
    private val keyProtector: ChannelKeyProtector,
) : MeshLocalStore {
    override suspend fun getAllChannels(): List<StoredChannel> {
        return channelDao.getAll().map { entity ->
            val unwrappedKey = keyProtector.unwrap(entity.channelIdHex, entity.keyBytes)
            if (!keyProtector.isWrapped(entity.keyBytes)) {
                // Transparently upgrade legacy plaintext rows at rest on first load.
                channelDao.upsert(
                    entity.copy(keyBytes = keyProtector.wrap(entity.channelIdHex, unwrappedKey)),
                )
            }
            StoredChannel(
                channelIdHex = entity.channelIdHex,
                keyBytes = unwrappedKey,
                name = entity.name,
                joinedAtMs = entity.joinedAtMs,
            )
        }
    }

    override suspend fun upsertChannel(channel: StoredChannel) {
        val wrappedKey = keyProtector.wrap(channel.channelIdHex, channel.keyBytes)
        channelDao.upsert(
            ChannelEntity(
                channelIdHex = channel.channelIdHex,
                keyBytes = wrappedKey,
                name = channel.name,
                joinedAtMs = channel.joinedAtMs,
            ),
        )
    }

    override suspend fun deleteChannel(channelIdHex: String) {
        channelDao.deleteById(channelIdHex)
    }

    override fun observeAllEnvelopes(): Flow<List<StoredEnvelope>> {
        return recordDao.observeAll().map { list -> list.map { it.toStored() } }
    }

    override fun observeEnvelopesByChannel(channelIdHex: String): Flow<List<StoredEnvelope>> {
        return recordDao.observeByChannel(channelIdHex).map { list -> list.map { it.toStored() } }
    }

    override suspend fun getEnvelopesByChannel(channelIdHex: String): List<StoredEnvelope> {
        return recordDao.getByChannel(channelIdHex).map { it.toStored() }
    }

    override suspend fun getManifestMetadata(): List<EnvelopeHeader> = recordDao.getManifestMetadata()

    override suspend fun getAllEnvelopes(): List<StoredEnvelope> {
        return recordDao.getAll().map { it.toStored() }
    }

    override suspend fun getRelayBufferEnvelopes(): List<StoredEnvelope> {
        return recordDao.getRelayBufferOldestFirst().map { it.toStored() }
    }

    override suspend fun getRelayBufferEntries(): List<RelayBufferEntry> {
        return recordDao.getRelayBufferEntriesOldestFirst().map {
            RelayBufferEntry(
                uuid = it.uuid,
                channelIdHex = it.channelIdHex,
                createdAtMs = it.createdAtMs,
                ttlSec = it.ttlSec,
                receivedAtMs = it.receivedAtMs,
                wireSizeBytes = it.wireSizeBytes,
            )
        }
    }

    override suspend fun getRelayBufferTotals(): RelayBufferSnapshot {
        val totals = recordDao.getRelayBufferTotals()
        return RelayBufferSnapshot(recordCount = totals.recordCount, totalBytes = totals.totalBytes)
    }

    override suspend fun countSubscribedRecords(subscribedChannelIds: Set<String>): Int {
        if (subscribedChannelIds.isEmpty()) return 0
        return recordDao.countNonRelayByChannel()
            .sumOf { if (it.channelIdHex in subscribedChannelIds) it.recordCount else 0 }
    }

    override suspend fun containsRecord(key: RecordKey): Boolean =
        recordDao.contains(key.channelIdHex, key.uuid)

    override suspend fun getAllRecordKeys(): List<StoredRecordKey> {
        return recordDao.getAllRecordKeys().map {
            StoredRecordKey(it.channelIdHex, it.uuid, it.isRelayBuffer)
        }
    }

    override suspend fun getAllUuidsSorted(): List<String> {
        return recordDao.getAllUuidsSorted()
    }

    override suspend fun getWantedKeys(uuids: List<String>): List<StoredRecordKey> =
        uuids.chunked(500).flatMap { chunk ->
            recordDao.getWantedKeys(chunk).map { StoredRecordKey(it.channelIdHex, it.uuid, it.isRelayBuffer) }
        }

    override suspend fun getByKeys(keys: List<RecordKey>): List<StoredEnvelope> =
        keys.groupBy({ it.channelIdHex }, { it.uuid }).flatMap { (channel, uuids) ->
            recordDao.getByChannelAndUuids(channel, uuids).map { it.toStored() }
        }

    override suspend fun getByUuids(uuids: List<String>): List<StoredEnvelope> {
        if (uuids.isEmpty()) return emptyList()
        return uuids.chunked(500).flatMap { chunk ->
            recordDao.getByUuids(chunk).map { it.toStored() }
        }
    }

    override suspend fun insertIgnore(envelope: StoredEnvelope): Boolean {
        return recordDao.insertIgnore(envelope.toEntity()) != -1L
    }

    override suspend fun deleteRelayEntry(key: RecordKey) {
        recordDao.deleteRelayEntry(key.channelIdHex, key.uuid)
    }

    override suspend fun deleteByKeys(keys: List<RecordKey>) {
        if (keys.isEmpty()) return
        keys.groupBy({ it.channelIdHex }, { it.uuid }).forEach { (channelIdHex, uuids) ->
            uuids.chunked(500).forEach { chunk ->
                recordDao.deleteByChannelAndUuids(channelIdHex, chunk)
            }
        }
    }

    override suspend fun markChannelSubscribed(channelIdHex: String) {
        recordDao.markChannelSubscribed(channelIdHex)
    }

    override suspend fun deleteByChannel(channelIdHex: String) {
        recordDao.deleteByChannel(channelIdHex)
    }

    override suspend fun deleteAll() {
        recordDao.deleteAll()
    }
}

// Room materializes a fresh ByteArray per cursor row and copies on bind, so record payloads are passed
// through without defensive copies (payloads up to ~33 KB each).
private fun RecordEntity.toStored(): StoredEnvelope = StoredEnvelope(
    uuid = uuid,
    channelIdHex = channelIdHex,
    protocolVersion = protocolVersion,
    flags = flags,
    createdAtMs = createdAtMs,
    ttlSec = ttlSec,
    hopCount = hopCount,
    maxHops = maxHops,
    payloadBytes = payloadBytes,
    receivedAtMs = receivedAtMs,
    isRelayBuffer = isRelayBuffer,
)

private fun StoredEnvelope.toEntity(): RecordEntity = RecordEntity(
    uuid = uuid,
    channelIdHex = channelIdHex,
    protocolVersion = protocolVersion,
    flags = flags,
    createdAtMs = createdAtMs,
    ttlSec = ttlSec,
    hopCount = hopCount,
    maxHops = maxHops,
    payloadBytes = payloadBytes,
    receivedAtMs = receivedAtMs,
    isRelayBuffer = isRelayBuffer,
)
