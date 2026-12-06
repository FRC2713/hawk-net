package org.frc2713.hawknet

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import org.frc2713.hawknet.ble.AndroidBleTransport
import org.frc2713.hawknet.data.HawkNetDatabase
import org.frc2713.hawknet.data.PeerIdentityStore
import org.frc2713.hawknet.data.RoomMeshLocalStore
import org.frc2713.hawknet.engine.MeshEngine
import java.util.UUID

/**
 * Public entry point for offline BLE-only peer-to-peer JSON syncing across Android tablets.
 *
 * Typical usage:
 * 1. Create once (e.g. in Application or Activity) via [HawkNetClient.create].
 * 2. Request [REQUIRED_PERMISSIONS] at runtime before calling [start].
 * 3. Call [start] in `onStart()` and [stop] in `onStop()` for foreground-only syncing.
 * 4. Call [publish] to store and broadcast any immutable JSON record, and collect [observeRecords]
 *    or [observeRecordsByType] to react to synced data from peers.
 */
class HawkNetClient private constructor(
    private val identityStore: PeerIdentityStore,
    private val engine: MeshEngine,
) {
    val peerIdHex: String
        get() = identityStore.peerIdHex

    var displayLabel: String
        get() = identityStore.displayLabel
        set(value) {
            identityStore.displayLabel = value
        }

    val isRunning: StateFlow<Boolean>
        get() = engine.isRunning

    val localDigestHex: StateFlow<String>
        get() = engine.localDigestHex

    val peers: StateFlow<List<HawkNetPeer>>
        get() = engine.peers

    val logs: StateFlow<List<String>>
        get() = engine.logs

    fun start() = engine.start()

    fun stop() = engine.stop()

    /**
     * Persists a new immutable JSON record locally and triggers BLE mesh propagation.
     *
     * @param recordType Short non-blank type tag (e.g. [RecordTypes.MATCH_REPORT]), up to 64 chars.
     * @param jsonPayload UTF-8 JSON string, up to 32 KB.
     * @param uuid Optional UUID string; defaults to a newly generated random UUID.
     * @return The stored [HawkNetRecord].
     */
    suspend fun publish(
        recordType: String,
        jsonPayload: String,
        uuid: String = UUID.randomUUID().toString(),
    ): HawkNetRecord = engine.publish(recordType, jsonPayload, uuid)

    fun observeRecords(): Flow<List<HawkNetRecord>> = engine.observeRecords()

    fun observeRecordsByType(recordType: String): Flow<List<HawkNetRecord>> =
        engine.observeRecordsByType(recordType)

    suspend fun getLatestByType(recordType: String): HawkNetRecord? =
        engine.getLatestByType(recordType)

    /**
     * Deletes all records from this tablet's local database without propagating tombstones.
     * Nearby peers will automatically re-sync their records back to this tablet.
     */
    suspend fun clearLocalRecords() = engine.clearLocalRecords()

    companion object {
        private const val TAG = "HawkNet"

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

        fun create(context: Context, config: HawkNetConfig = HawkNetConfig()): HawkNetClient {
            val appContext = context.applicationContext
            val db = HawkNetDatabase.getInstance(appContext, config.databaseName)
            val identityStore = PeerIdentityStore(appContext)
            val localStore = RoomMeshLocalStore(db.recordDao())
            val transport = AndroidBleTransport(
                context = appContext,
                serviceUuid = config.serviceUuid,
            )
            val engine = MeshEngine(
                identity = identityStore.toPeerIdentity(),
                store = localStore,
                transport = transport,
                onLog = { line -> Log.i(TAG, line) },
            )
            return HawkNetClient(identityStore, engine)
        }
    }
}
