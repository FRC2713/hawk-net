package org.frc2713.hawknet.engine

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.frc2713.hawknet.RelayBufferConfig
import org.frc2713.hawknet.protocol.ChannelManifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EnvelopeTransferTest {
    @Test
    fun largeWantLoadsOnlyOneBatchBeforeFirstSendAndStopsOnCancellation() = runBlocking {
        var loaded = 0
        val ids = List(1_000) { "record-$it" }
        val store = object : MeshLocalStore by InMemoryMeshLocalStore() {
            override suspend fun getWantedKeys(uuids: List<String>) =
                uuids.reversed().map { StoredRecordKey("local", it, false) }

            override suspend fun getByKeys(keys: List<RecordKey>): List<StoredEnvelope> {
                assertTrue(keys.size <= TRANSFER_BATCH_SIZE)
                loaded += keys.size
                return keys.reversed().map {
                    StoredEnvelope(it.uuid, it.channelIdHex, 1, 0, 0, 60, 0, 8, ByteArray(32_768), 0)
                }
            }
        }
        val stream = store.forwardableEnvelopes(ids, emptyList(), null, RoutingOptions(), RelayBufferConfig()) { 0L }
        assertEquals(ids.first(), stream.first().uuid)
        assertEquals(TRANSFER_BATCH_SIZE, loaded)
        loaded = 0
        var sent = 0
        stream.collect {
            assertEquals(ids[sent++], it.uuid)
            assertTrue(loaded - sent < TRANSFER_BATCH_SIZE)
        }
        assertEquals(ids.size, sent)
        assertEquals(ids.size, loaded)
    }

    @Test
    fun focusAppliesAcrossBatchesAndSubscriberWinsTiesForSameUuid() = runBlocking {
        val store = InMemoryMeshLocalStore()
        val destination = "0123456789abcdef"
        val remote = listOf(ChannelManifest.fromUuids(destination, true, emptyList()))
        val focus = FocusSession(FocusMode.RANKED, FocusHistory(), "peer", emptyList(), remote)
        val ids = List(TRANSFER_BATCH_SIZE + 2) { "id-$it" }
        val base = StoredEnvelope(ids.first(), "local", 1, 0, 0, 60, 0, 8, ByteArray(32), 0)
        ids.forEach { store.insertIgnore(base.copy(uuid = it)) }
        store.insertIgnore(base.copy(channelIdHex = "relay", isRelayBuffer = true))
        store.insertIgnore(base.copy(channelIdHex = destination, uuid = ids.last()))
        val out = store.forwardableEnvelopes(ids, remote, focus, RoutingOptions(), RelayBufferConfig()) { 0L }.toList()
        assertEquals(listOf(destination, "local", "relay"), out.take(3).map { it.channelIdHex })
        assertEquals(ids, out.filter { it.channelIdHex == "local" }.map { it.uuid })
    }
}
