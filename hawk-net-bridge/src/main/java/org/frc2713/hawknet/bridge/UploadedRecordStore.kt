package org.frc2713.hawknet.bridge

import android.content.Context
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/**
 * Local deduplication store tracking Record UUIDs that have already been uploaded to an endpoint.
 */
interface UploadedRecordStore {
    suspend fun isUploaded(endpointKey: String, uuid: String): Boolean
    suspend fun markUploaded(endpointKey: String, uuid: String)
    suspend fun clear(endpointKey: String? = null)
}

/**
 * Pure-JVM thread-safe [UploadedRecordStore] for unit tests and ephemeral sessions.
 */
class InMemoryUploadedRecordStore : UploadedRecordStore {
    private val uploadedByEndpoint = ConcurrentHashMap<String, MutableSet<String>>()

    override suspend fun isUploaded(endpointKey: String, uuid: String): Boolean {
        return uploadedByEndpoint[endpointKey]?.contains(uuid) == true
    }

    override suspend fun markUploaded(endpointKey: String, uuid: String) {
        val set = uploadedByEndpoint.computeIfAbsent(endpointKey) { ConcurrentHashMap.newKeySet() }
        set.add(uuid)
    }

    override suspend fun clear(endpointKey: String?) {
        if (endpointKey == null) {
            uploadedByEndpoint.clear()
        } else {
            uploadedByEndpoint.remove(endpointKey)
        }
    }
}

/**
 * Durable Android [UploadedRecordStore] backed by [android.content.SharedPreferences].
 */
class SharedPreferencesUploadedRecordStore(
    context: Context,
    prefsName: String = "hawk_net_bridge_uploads",
) : UploadedRecordStore {
    private val prefs = context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
    private val mutex = Mutex()

    override suspend fun isUploaded(endpointKey: String, uuid: String): Boolean = mutex.withLock {
        val current = prefs.getStringSet(prefKey(endpointKey), null) ?: return false
        uuid in current
    }

    override suspend fun markUploaded(endpointKey: String, uuid: String) {
        mutex.withLock {
            val key = prefKey(endpointKey)
            val updated = prefs.getStringSet(key, null)?.toMutableSet() ?: mutableSetOf()
            if (updated.add(uuid)) {
                prefs.edit().putStringSet(key, updated).apply()
            }
        }
    }

    override suspend fun clear(endpointKey: String?) {
        mutex.withLock {
            if (endpointKey == null) {
                prefs.edit().clear().apply()
            } else {
                prefs.edit().remove(prefKey(endpointKey)).apply()
            }
        }
    }

    private fun prefKey(endpointKey: String): String = "uploaded::$endpointKey"
}
