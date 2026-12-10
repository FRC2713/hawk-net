package org.frc2713.hawknet.sim

import kotlinx.coroutines.flow.first
import org.frc2713.hawknet.RecordTypes
import org.frc2713.hawknet.RelayBufferConfig
import org.frc2713.hawknet.engine.MeshEngineConfig
import org.frc2713.hawknet.engine.MeshScanMode
import org.frc2713.hawknet.protocol.HawkNetProtocol
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SimMetricsTest {

    private fun metricsOf(scenario: MeshSimScenario, metrics: SimMetrics = SimMetrics()): JSONObject {
        scenario.copy(probes = scenario.probes + metrics).run()
        return JSONObject(metrics.toJson(mapOf("scenario" to "test")))
    }

    @Test
    fun oneRecordBetweenTwoPeersIsOneDeliveryOverOneHop() {
        val json = metricsOf(
            MeshSimScenario(
                seed = 11L,
                peerCount = 2,
                durationMs = 60_000L,
                workload = SimWorkload.SharedChannel(publishers = 1, recordsPerPublisher = 1),
            ),
        )

        assertEquals(1, json.getInt("schemaVersion"))
        val delivery = json.getJSONObject("delivery").getJSONArray("channels").getJSONObject(0)
        assertEquals(1, delivery.getInt("records"))
        assertEquals(2, delivery.getInt("members"))
        assertEquals(1, delivery.getInt("expectedDeliveries"))
        assertEquals(1, delivery.getInt("deliveries"))

        val latency = json.getJSONObject("latency")
        assertEquals(1, latency.getInt("arrivals"))
        assertEquals(1, latency.getJSONObject("hops").getInt("max"))
        assertTrue(latency.getJSONObject("propagationMs").getLong("max") >= 0L)

        assertFalse(json.getJSONObject("convergence").isNull("convergedAtMs"))

        val sessions = json.getJSONObject("syncSessions")
        assertTrue(sessions.getInt("completed") >= 1)
        assertEquals(0, sessions.getInt("incomplete"))
        assertEquals(0, sessions.getInt("connectFailures"))

        val wire = json.getJSONObject("wire")
        val recordFrames = wire.getJSONObject("byFrameType").getJSONObject("RECORD")
        assertEquals(1, recordFrames.getInt("frames"))
        assertEquals(wire.getLong("totalBytes").toDouble(), wire.getDouble("bytesPerDeliveredRecord"), 1e-9)
        assertTrue(wire.getDouble("estimatedGattAirtimeMs") > 0.0)
    }

    @Test
    fun connectFailuresAreCountedPerPeer() {
        val json = metricsOf(
            MeshSimScenario(
                seed = 12L,
                peerCount = 2,
                durationMs = 30_000L,
                workload = SimWorkload.SharedChannel(publishers = 1, recordsPerPublisher = 1),
                configure = { sim -> sim.setLinkConnectFailure(sim.peers[0], sim.peers[1], true) },
            ),
        )

        val sessions = json.getJSONObject("syncSessions")
        assertTrue(sessions.getInt("connectFailures") > 0)
        assertEquals(0, sessions.getInt("sessions"))
        assertEquals(0.0, json.getJSONObject("delivery").getDouble("deliveryRatio"), 0.0)
    }

    /** Peers 0 and 1 share Channel "a" and Peer 0 publishes; Peer 2 is only in Channel "b", so it relays. */
    private class ForeignTraffic(private val records: Int) : SimWorkload {
        override fun install(sim: MeshSim): SimWorkloadPlan {
            fun key(name: String) = ByteArray(HawkNetProtocol.CHANNEL_KEY_BYTES).also { sim.seeds.javaRandom("test/$name").nextBytes(it) }
            val a = key("a")
            val channelA = sim.call(sim.peers[0]) { joinChannel(a, "a") }.channelIdHex
            sim.call(sim.peers[1]) { joinChannel(a, "a") }
            sim.call(sim.peers[2]) { joinChannel(key("b"), "b") }
            repeat(records) { n ->
                sim.scheduleAt(1_000L + n * 500L, "publish $n") {
                    sim.peers[0].launch { publish(channelA, RecordTypes.MATCH_REPORT, """{"n":$n,"pad":"${"x".repeat(200)}"}""") }
                }
            }
            return object : SimWorkloadPlan {
                override fun isConverged(sim: MeshSim) = false
                override fun subscribedRecordCount(sim: MeshSim, peer: SimPeer) =
                    sim.call(peer) { observeRawEnvelopes().first().count { !it.isRelayBuffer } }
            }
        }
    }

    @Test
    fun relayBufferOccupancyEvictionsAndExpiriesAreReported() {
        val relay = RelayBufferConfig(maxTotalBytes = 2_000L, maxPerChannelBytes = 2_000L, foreignTtlSec = 30)
        val json = metricsOf(
            MeshSimScenario(
                seed = 13L,
                peerCount = 3,
                durationMs = 120_000L,
                workload = ForeignTraffic(records = 20),
                engineConfig = MeshEngineConfig(relayBuffer = relay),
            ),
            SimMetrics(relayConfig = relay),
        )

        val buffer = json.getJSONObject("relayBuffer")
        assertTrue(buffer.toString(), buffer.getLong("stored") > 0L)
        assertTrue(buffer.toString(), buffer.getLong("evictions") > 0L)
        assertTrue(buffer.toString(), buffer.getLong("expirations") > 0L)
        assertTrue(buffer.getLong("maxPeerRecords") > 0L)
        assertTrue(buffer.getLong("maxTotalBytes") <= 2_000L)
        // Peer 2 is not a member of Channel "a": only Peer 1 counts towards its delivery.
        val channel = json.getJSONObject("delivery").getJSONArray("channels").getJSONObject(0)
        assertEquals(2, channel.getInt("members"))
        assertEquals(20, channel.getInt("expectedDeliveries"))
    }

    @Test
    fun scanStartAndConnectionCapDenialsAreReportedApartFromRadioConnectFailures() {
        val model = DenseRadioModel(
            DenseRadioParams(maxConcurrentConnections = 1, maxScanStartsPerWindow = 1, connectFailureProbability = 0.0),
        )
        val json = metricsOf(
            MeshSimScenario(
                seed = 5L,
                peerCount = 6,
                durationMs = 120_000L,
                workload = SimWorkload.SharedChannel(publishers = 3, recordsPerPublisher = 2),
                radioModel = model,
                configure = { sim ->
                    // A scan-mode switch right after start uses a second scan start inside the window: denied.
                    sim.scheduleAt(1_000L, "switch scan mode") { sim.peers[0].transport.updateScanMode(MeshScanMode.BALANCED) }
                },
            ),
        )

        val limits = json.getJSONObject("radioLimits")
        assertEquals(1L, model.telemetry.scanStartDenials)
        assertEquals(1L, limits.getLong("scanStartDenials"))
        assertTrue("one connection per Peer forces cap denials", model.telemetry.connectCapDenials > 0)
        assertEquals(model.telemetry.connectCapDenials, limits.getLong("connectCapDenials"))
        // connectFailures still counts every failed connect; with connectFailureProbability = 0 that is only the cap denials.
        assertEquals(model.telemetry.connectCapDenials, json.getJSONObject("syncSessions").getLong("connectFailures"))
    }
}
