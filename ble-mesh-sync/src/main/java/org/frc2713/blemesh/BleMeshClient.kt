package org.frc2713.blemesh

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import org.frc2713.blemesh.ble.BleMeshManager
import org.frc2713.blemesh.data.MeshDatabase
import org.frc2713.blemesh.data.PeerIdentityStore
import org.frc2713.blemesh.data.RecordEntity
import org.frc2713.blemesh.protocol.MeshProtocol
import java.util.UUID

/**
 * Public entry point for offline BLE-only peer-to-peer JSON syncing across Android tablets.
 *
 * Typical usage:
 * 1. Create once (e.g. in Application or Activity) via [BleMeshClient.create].
 * 2. Request [REQUIRED_PERMISSIONS] at runtime before calling [start].
 * 3. Call [start] in `onStart()` and [stop] in `onStop()` for foreground-only syncing.
 * 4. Call [publish] to store and broadcast any immutable JSON record, and collect [observeRecords]
 *    or [observeRecordsByType] to react to synced data from peers.
 */
class BleMeshClient private constructor(
    private val db: MeshDatabase,
    private val identityStore: PeerIdentityStore,
    private val manager: BleMeshManager,
) {
    val peerIdHex: String
        get() = identityStore.peerIdHex

    var displayLabel: String
        get() = identityStore.displayLabel
        set(value) {
            identityStore.displayLabel = value
        }

    val isRunning: StateFlow<Boolean>
        get() = manager.isRunning

    val localDigestHex: StateFlow<String>
        get() = manager.localDigestHex

    val peers: StateFlow<List<MeshPeer>>
        get() = manager.peers

    val logs: StateFlow<List<String>>
        get() = manager.logs

    fun start() = manager.start()

    fun stop() = manager.stop()

    /**
     * Persists a new immutable JSON record locally and triggers BLE mesh propagation.
     *
     * @param recordType Short non-blank type tag (e.g. [RecordTypes.MATCH_REPORT]), up to 64 chars.
     * @param jsonPayload UTF-8 JSON string, up to 32 KB.
     * @param uuid Optional UUID string; defaults to a newly generated random UUID.
     * @return The stored [MeshRecord].
     */
    suspend fun publish(
        recordType: String,
        jsonPayload: String,
        uuid: String = UUID.randomUUID().toString(),
    ): MeshRecord {
        require(recordType.isNotBlank() && recordType.length <= 64) {
            "recordType must be 1..64 non-blank characters"
        }
        require(jsonPayload.toByteArray(Charsets.UTF_8).size <= MeshProtocol.MAX_RECORD_JSON_BYTES) {
            "jsonPayload exceeds ${MeshProtocol.MAX_RECORD_JSON_BYTES} bytes"
        }
        val now = System.currentTimeMillis()
        val entity = RecordEntity(
            uuid = uuid,
            recordType = recordType,
            jsonPayload = jsonPayload,
            originPeerId = identityStore.peerIdHex,
            hopCount = 0,
            createdAtMs = now,
            receivedAtMs = now,
        )
        db.recordDao().insertIgnore(entity)
        manager.onLocalRecordsChanged()
        return entity.toPublic()
    }

    fun observeRecords(): Flow<List<MeshRecord>> {
        return db.recordDao().observeAll().map { list -> list.map { it.toPublic() } }
    }

    fun observeRecordsByType(recordType: String): Flow<List<MeshRecord>> {
        return db.recordDao().observeByType(recordType).map { list -> list.map { it.toPublic() } }
    }

    suspend fun getLatestByType(recordType: String): MeshRecord? {
        return db.recordDao().getLatestByType(recordType)?.toPublic()
    }

    /**
     * Deletes all records from this tablet's local database without propagating tombstones.
     * Nearby peers will automatically re-sync their records back to this tablet.
     */
    suspend fun clearLocalRecords() {
        db.recordDao().deleteAll()
        manager.onLocalRecordsChanged()
    }

    companion object {
        val REQUIRED_PERMISSIONS: Array<String> = arrayOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_ADVERTISE,
            Manifest.permission.BLUETOOTH_CONNECT,
        )

        fun hasRequiredPermissions(context: Context): Boolean {
            return REQUIRED_PERMISSIONS.all { perm ->
                context.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED
            }
        }

        fun create(context: Context, config: MeshConfig = MeshConfig()): BleMeshClient {
            val appContext = context.applicationContext
            val db = MeshDatabase.getInstance(appContext, config.databaseName)
            val identityStore = PeerIdentityStore(appContext)
            val manager = BleMeshManager(
                context = appContext,
                recordDao = db.recordDao(),
                identityStore = identityStore,
                serviceUuid = config.serviceUuid,
            )
            return BleMeshClient(db, identityStore, manager)
        }
    }
}

private fun RecordEntity.toPublic(): MeshRecord = MeshRecord(
    uuid = uuid,
    recordType = recordType,
    jsonPayload = jsonPayload,
    originPeerId = originPeerId,
    hopCount = hopCount,
    createdAtMs = createdAtMs,
    receivedAtMs = receivedAtMs,
)
