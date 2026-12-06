package org.frc2713.hawknet.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.frc2713.hawknet.HawkNetRecord
import org.frc2713.hawknet.engine.MeshLocalStore

internal class RoomMeshLocalStore(
    private val recordDao: RecordDao,
) : MeshLocalStore {
    override fun observeAll(): Flow<List<HawkNetRecord>> {
        return recordDao.observeAll().map { list -> list.map { it.toPublic() } }
    }

    override fun observeByType(recordType: String): Flow<List<HawkNetRecord>> {
        return recordDao.observeByType(recordType).map { list -> list.map { it.toPublic() } }
    }

    override suspend fun getLatestByType(recordType: String): HawkNetRecord? {
        return recordDao.getLatestByType(recordType)?.toPublic()
    }

    override suspend fun getAllUuidsSorted(): List<String> {
        return recordDao.getAllUuidsSorted()
    }

    override suspend fun getByUuids(uuids: List<String>): List<HawkNetRecord> {
        return recordDao.getByUuids(uuids).map { it.toPublic() }
    }

    override suspend fun insertIgnore(record: HawkNetRecord): Boolean {
        return recordDao.insertIgnore(record.toEntity()) != -1L
    }

    override suspend fun deleteAll() {
        recordDao.deleteAll()
    }
}

private fun RecordEntity.toPublic(): HawkNetRecord = HawkNetRecord(
    uuid = uuid,
    recordType = recordType,
    jsonPayload = jsonPayload,
    originPeerId = originPeerId,
    hopCount = hopCount,
    createdAtMs = createdAtMs,
    receivedAtMs = receivedAtMs,
)

private fun HawkNetRecord.toEntity(): RecordEntity = RecordEntity(
    uuid = uuid,
    recordType = recordType,
    jsonPayload = jsonPayload,
    originPeerId = originPeerId,
    hopCount = hopCount,
    createdAtMs = createdAtMs,
    receivedAtMs = receivedAtMs,
)
