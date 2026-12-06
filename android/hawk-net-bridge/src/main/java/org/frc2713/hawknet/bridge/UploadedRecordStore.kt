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

    /**
     * Records every UUID in [uuids] as uploaded to [endpointKey]. Durable stores should override this to
     * persist the whole batch in one write.
     */
    suspend fun markUploaded(endpointKey: String, uuids: Collection<String>) {
        for (uuid in uuids) markUploaded(endpointKey, uuid)
    }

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

    override suspend fun markUploaded(endpointKey: String, uuids: Collection<String>) {
        if (uuids.isEmpty()) return
        uploadedByEndpoint.computeIfAbsent(endpointKey) { ConcurrentHashMap.newKeySet() }.addAll(uuids)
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
 *
 * Each endpoint's UUID set is read from disk once and kept in memory. SharedPreferences rewrites a whole
 * string set on every change, so the batch [markUploaded] overload persists an entire upload pass in a
 * single write instead of one O(N) rewrite per Record.
 */
class SharedPreferencesUploadedRecordStore(
    context: Context,
    prefsName: String = "hawk_net_bridge_uploads",
) : UploadedRecordStore {
    private val prefs = context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
    private val mutex = Mutex()
    private val cache = HashMap<String, MutableSet<String>>()

    private fun loadedSet(endpointKey: String): MutableSet<String> = cache.getOrPut(endpointKey) {
        // getStringSet's result must not be mutated; copy once into our own set.
        HashSet(prefs.getStringSet(prefKey(endpointKey), null) ?: emptySet())
    }

    override suspend fun isUploaded(endpointKey: String, uuid: String): Boolean = mutex.withLock {
        uuid in loadedSet(endpointKey)
    }

    override suspend fun markUploaded(endpointKey: String, uuid: String) {
        markUploaded(endpointKey, listOf(uuid))
    }

    override suspend fun markUploaded(endpointKey: String, uuids: Collection<String>) {
        if (uuids.isEmpty()) return
        mutex.withLock {
            val set = loadedSet(endpointKey)
            if (set.addAll(uuids)) {
                // Hand SharedPreferences its own copy: it keeps a reference to the set it is given.
                prefs.edit().putStringSet(prefKey(endpointKey), HashSet(set)).apply()
            }
        }
    }

    override suspend fun clear(endpointKey: String?) {
        mutex.withLock {
            if (endpointKey == null) {
                cache.clear()
                prefs.edit().clear().apply()
            } else {
                cache.remove(endpointKey)
                prefs.edit().remove(prefKey(endpointKey)).apply()
            }
        }
    }

    private fun prefKey(endpointKey: String): String = "uploaded::$endpointKey"
}
