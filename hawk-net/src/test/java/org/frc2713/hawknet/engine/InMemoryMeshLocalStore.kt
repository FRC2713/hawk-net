package org.frc2713.hawknet.engine

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import org.frc2713.hawknet.HawkNetRecord
import java.util.concurrent.ConcurrentHashMap

internal class InMemoryMeshLocalStore : MeshLocalStore {
    private val records = ConcurrentHashMap<String, HawkNetRecord>()
    private val snapshot = MutableStateFlow<List<HawkNetRecord>>(emptyList())

    override fun observeAll(): Flow<List<HawkNetRecord>> = snapshot

    override fun observeByType(recordType: String): Flow<List<HawkNetRecord>> {
        return snapshot.map { list -> list.filter { it.recordType == recordType } }
    }

    override suspend fun getLatestByType(recordType: String): HawkNetRecord? {
        return records.values
            .filter { it.recordType == recordType }
            .maxByOrNull { it.createdAtMs }
    }

    override suspend fun getAllUuidsSorted(): List<String> {
        return records.keys.sorted()
    }

    override suspend fun getByUuids(uuids: List<String>): List<HawkNetRecord> {
        val wanted = uuids.toSet()
        return records.values.filter { it.uuid in wanted }
    }

    override suspend fun insertIgnore(record: HawkNetRecord): Boolean {
        val previous = records.putIfAbsent(record.uuid, record)
        if (previous != null) return false
        emitSnapshot()
        return true
    }

    override suspend fun deleteAll() {
        records.clear()
        emitSnapshot()
    }

    private fun emitSnapshot() {
        snapshot.value = records.values.sortedByDescending { it.receivedAtMs }
    }
}
