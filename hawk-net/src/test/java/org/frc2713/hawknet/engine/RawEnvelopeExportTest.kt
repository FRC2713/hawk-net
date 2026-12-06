package org.frc2713.hawknet.engine

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.frc2713.hawknet.HawkNetEnvelope
import org.frc2713.hawknet.RecordTypes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RawEnvelopeExportTest {

    @Test
    fun subscribedChannelAndForeignRelayBufferEnvelopesAreObservableRaw() = runBlocking {
        val bus = SimulatedMeshBus()
        val idTeamA = PeerIdentity.fromHex("aaaa0001")
        val idTeamB = PeerIdentity.fromHex("bbbb0002")

        val engineA = MeshEngine(
            identity = idTeamA,
            store = InMemoryMeshLocalStore(),
            transport = bus.registerPeer(idTeamA.peerIdHex, "SIM:A"),
            config = fastTestConfig(),
        )
        val engineB = MeshEngine(
            identity = idTeamB,
            store = InMemoryMeshLocalStore(),
            transport = bus.registerPeer(idTeamB.peerIdHex, "SIM:B"),
            config = fastTestConfig(),
        )

        try {
            val channelA = engineA.createChannel(name = "Team 2713")
            val secretPayload = """{"match":12,"team":2713,"secretNote":"climb-fast"}"""
            val published = channelA.publish(
                recordType = RecordTypes.MATCH_REPORT,
                jsonPayload = secretPayload,
                uuid = "env-export-0001",
            )

            // Peer A observes both decrypted Record and raw Envelope on its own Channel
            val rawOnChannelA: List<HawkNetEnvelope> = channelA.observeRawEnvelopes().first()
            assertEquals(1, rawOnChannelA.size)
            val envA = rawOnChannelA.single()
            assertEquals(published.uuid, envA.uuid)
            assertEquals(channelA.channelIdHex, envA.channelIdHex)
            assertEquals(0, envA.hopCount)
            assertFalse(envA.isRelayBuffer)
            assertFalse(
                "Raw Envelope payloadBytes must stay encrypted and never contain cleartext",
                envA.payloadBytes.toString(Charsets.UTF_8).contains("climb-fast"),
            )

            // Sync Peer A -> Peer B (Peer B is NOT subscribed to Team A's Channel)
            engineA.start()
            engineB.start()
            awaitUntil { engineB.observeRawEnvelopes().first().any { it.uuid == published.uuid } }

            // Peer B observes the foreign Relay Buffer Envelope via both global and per-channel hooks
            val allRawOnB = engineB.observeRawEnvelopes().first()
            val foreignEnv = allRawOnB.single { it.uuid == published.uuid }
            assertEquals(channelA.channelIdHex, foreignEnv.channelIdHex)
            assertEquals(1, foreignEnv.hopCount)
            assertTrue(foreignEnv.isRelayBuffer)
            assertTrue(foreignEnv.payloadBytes.contentEquals(envA.payloadBytes))

            val byChannelOnB = engineB.observeRawEnvelopes(channelA.channelIdHex).first()
            assertEquals(listOf(foreignEnv), byChannelOnB)
        } finally {
            engineA.stop()
            engineB.stop()
        }
    }

    private fun fastTestConfig(): MeshEngineConfig = MeshEngineConfig(
        schedulerIntervalMs = 25L,
        stalePeerTimeoutMs = 30_000L,
        syncRetryCooldownMs = 50L,
        digestDebounceMs = 15L,
        sessionTimeoutMs = 5_000L,
    )

    private suspend fun awaitUntil(timeoutMs: Long = 5_000L, condition: suspend () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            delay(20L)
        }
        assertTrue("Condition not met within ${timeoutMs}ms", condition())
    }
}
