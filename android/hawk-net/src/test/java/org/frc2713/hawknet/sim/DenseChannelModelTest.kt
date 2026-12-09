package org.frc2713.hawknet.sim

import org.frc2713.hawknet.HawkNetRadioMode
import org.frc2713.hawknet.engine.MeshScanMode
import org.frc2713.hawknet.engine.MeshTransportCallbacks
import org.frc2713.hawknet.engine.MeshConnection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DenseChannelModelTest {

    private val noOpCallbacks = object : MeshTransportCallbacks {
        override fun onAdvertisementReceived(address: String, rssi: Int, serviceData: ByteArray) {}
        override fun onIncomingConnection(connection: MeshConnection) {}
        override fun onTransportLog(message: String) {}
    }

    /** A sim of [advertisers] started radios (no engines running) in one full-mesh room. */
    private fun room(advertisers: Int, model: DenseChannelModel, radioMode: HawkNetRadioMode = HawkNetRadioMode.ACTIVE): MeshSim {
        val sim = MeshSim(seed = 67L, topology = SimTopology.FullMesh(), channelModel = model)
        repeat(advertisers) {
            val peer = sim.addPeer()
            peer.transport.start(noOpCallbacks)
            peer.transport.updateRadioMode(radioMode)
        }
        return sim
    }

    @Test
    fun advertisementDeliveryFallsMonotonicallyAsAdvertiserDensityRises() {
        val densities = listOf(2, 20, 50, 100, 210, 500, 1_000, 2_000)
        val model = DenseChannelModel()
        val delivery = densities.map { n ->
            room(n, model, HawkNetRadioMode.QUIET).use { sim -> model.advertisementDeliveryProbability(sim.peers[0], sim.peers[1]) }
        }

        delivery.zipWithNext().forEachIndexed { i, (sparser, denser) ->
            assertTrue("delivery at ${densities[i + 1]} advertisers ($denser) should be below ${densities[i]} ($sparser)", denser < sparser)
        }
        assertTrue("2 Peers should almost always hear each other, got ${delivery.first()}", delivery.first() > 0.99)
        assertTrue("2,000 advertisers should lose most advertisements, got ${delivery.last()}", delivery.last() < 0.5)
    }

    @Test
    fun sampledAdvertisementsAreLostAtTheModelledRate() {
        val model = DenseChannelModel()
        room(500, model, HawkNetRadioMode.QUIET).use { sim ->
            val (from, to) = sim.peers[0] to sim.peers[1]
            val expected = model.advertisementDeliveryProbability(from, to)
            val random = sim.seeds.splittable("test")
            val samples = 4_000
            val delivered = (1..samples).count { model.advertisementDelayMs(from, to, -55, random) != null }
            assertEquals(expected, delivered.toDouble() / samples, 0.03)
            assertEquals(samples - delivered, model.telemetry.advertisementsLost.toInt())
        }
    }

    @Test
    fun perPacketDeliveryMatchesTheNikodemBawiecMeasurements() {
        // Sensors 2019: ~64% of one tag's packets with 2 tags, ~43% with ~210 tags at a 250 ms interval.
        val model = DenseChannelModel()
        room(2, model, HawkNetRadioMode.QUIET).use { sim ->
            assertEquals(0.64, model.advertisingPacketDeliveryProbability(sim.peers[0], sim.peers[1]), 0.03)
        }
        room(210, model, HawkNetRadioMode.QUIET).use { sim ->
            assertEquals(0.43, model.advertisingPacketDeliveryProbability(sim.peers[0], sim.peers[1]), 0.05)
        }
    }

    @Test
    fun connectionCapRefusesExtraSessionsAndCountsThem() {
        val model = DenseChannelModel(lossless.copy(maxConcurrentConnections = 1))
        var capFailures = 0
        var worstOpenLinksPerPeer = 0
        val result = MeshSimScenario(
            seed = 11L,
            peerCount = 6,
            durationMs = 120_000L,
            workload = SimWorkload.SharedChannel(publishers = 6, recordsPerPublisher = 1),
            channelModel = model,
            configure = { sim ->
                sim.addObserver { event ->
                    if (event is SimEvent.ConnectFailed && event.reason == "cap") capFailures++
                    if (event is SimEvent.Connected) {
                        val worst = sim.peers.maxOf { p -> sim.openLinks.count { it.client == p || it.server == p } }
                        worstOpenLinksPerPeer = maxOf(worstOpenLinksPerPeer, worst)
                    }
                }
            },
        ).run()

        assertNotNull("capped Mesh should still converge", result.convergedAtMs)
        assertEquals(1, worstOpenLinksPerPeer)
        assertTrue("expected some capped connects", capFailures > 0)
        assertEquals(capFailures.toLong(), model.telemetry.connectCapDenials)
    }

    @Test
    fun scanStartsBeyondTheRateLimitAreRefusedAndCounted() {
        val model = DenseChannelModel(lossless)
        room(1, model).use { sim ->
            val transport = sim.peers[0].transport // radio start was scan start #1
            val modes = listOf(MeshScanMode.BALANCED, MeshScanMode.LOW_LATENCY)
            repeat(6) { i -> transport.updateScanMode(modes[i % 2]) }

            assertEquals(2, transport.deniedScanModeChanges)
            assertEquals(2L, model.telemetry.scanStartDenials)

            sim.runFor(model.params.scanStartWindowMs)
            transport.updateScanMode(MeshScanMode.BALANCED)
            assertEquals(MeshScanMode.BALANCED, transport.currentScanMode)
            assertEquals(2L, model.telemetry.scanStartDenials)
        }
    }

    @Test
    fun aThrottledScannerHearsNothingUntilTheWindowFrees() {
        val model = DenseChannelModel(lossless)
        room(2, model).use { sim ->
            val (from, to) = sim.peers[0] to sim.peers[1]
            val random = sim.seeds.splittable("test")
            repeat(5) { i -> to.transport.updateScanMode(if (i % 2 == 0) MeshScanMode.BALANCED else MeshScanMode.LOW_LATENCY) }
            assertNull(model.advertisementDelayMs(from, to, -55, random))

            sim.runFor(model.params.scanStartWindowMs)
            assertNotNull(model.advertisementDelayMs(from, to, -55, random))
        }
    }

    @Test
    fun connectFailuresAndLatencyFollowTheParameters() {
        val alwaysFails = DenseChannelModel(lossless.copy(connectFailureProbability = 1.0))
        val failed = MeshSimScenario(seed = 5L, peerCount = 2, durationMs = 30_000L, channelModel = alwaysFails).run()
        assertNull(failed.convergedAtMs)
        assertTrue(alwaysFails.telemetry.connectFailures > 0)
        assertEquals(alwaysFails.telemetry.connectAttempts, alwaysFails.telemetry.connectFailures)

        val slow = DenseChannelModel(lossless.copy(connectLatencyMinMs = 4_000L, connectLatencyMeanExtraMs = 1_000L))
        val latencies = ArrayList<Long>()
        val attempts = HashMap<Pair<Int, Int>, Long>()
        MeshSimScenario(
            seed = 5L,
            peerCount = 2,
            durationMs = 30_000L,
            channelModel = slow,
            configure = { sim ->
                sim.addObserver { e ->
                    if (e is SimEvent.ConnectAttempt && e.server != null) attempts[e.client to e.server] = e.atMs
                    if (e is SimEvent.Connected) latencies.add(e.atMs - attempts.getValue(e.client to e.server))
                }
            },
        ).run()
        assertTrue(latencies.isNotEmpty())
        assertTrue("connect latencies $latencies", latencies.all { it >= 4_000L })
    }

    @Test
    fun framesTakeAirTimeAtTheConfiguredThroughput() {
        val model = DenseChannelModel(lossless.copy(sessionThroughputBytesPerSec = 1_000L))
        val sentAt = HashMap<Pair<Long, Int>, ArrayDeque<Long>>()
        val gaps = ArrayList<Pair<Int, Long>>()
        MeshSimScenario(
            seed = 9L,
            peerCount = 2,
            durationMs = 60_000L,
            workload = SimWorkload.SharedChannel(publishers = 2, recordsPerPublisher = 2),
            channelModel = model,
            configure = { sim ->
                sim.addObserver { e ->
                    when (e) {
                        is SimEvent.FrameSent -> sentAt.getOrPut(e.connectionId to e.from) { ArrayDeque() }.addLast(e.atMs)
                        is SimEvent.FrameDelivered -> gaps.add(e.size to e.atMs - sentAt.getValue(e.connectionId to e.from).removeFirst())
                        is SimEvent.FrameDropped -> sentAt.getValue(e.connectionId to e.from).removeFirst()
                        else -> Unit
                    }
                }
            },
        ).run()

        assertTrue(gaps.isNotEmpty())
        // 1,000 B/s: a frame of n bytes needs at least n ms on the air.
        assertTrue("frame delivery gaps $gaps", gaps.all { (size, gap) -> gap >= size })
    }

    @Test
    fun linksDropMidSessionAtTheConfiguredRate() {
        val model = DenseChannelModel(lossless.copy(meanTimeBetweenDisconnectsMs = 200L, sessionThroughputBytesPerSec = 2_000L))
        var severed = 0
        MeshSimScenario(
            seed = 13L,
            peerCount = 3,
            durationMs = 60_000L,
            workload = SimWorkload.SharedChannel(publishers = 3, recordsPerPublisher = 3),
            channelModel = model,
            configure = { sim -> sim.addObserver { e -> if (e is SimEvent.ConnectionClosed && e.by == -1) severed++ } },
        ).run()

        assertTrue("expected mid-session disconnects", severed > 0)
        assertEquals(severed.toLong(), model.telemetry.midSessionDisconnects)
    }

    @Test
    fun everyParameterDocumentsItsSourceAndCalibrationStatus() {
        val properties = DenseChannelParams::class.java.declaredFields
            .filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) }
            .map { it.name }
            .toSet()

        assertEquals(properties, DenseChannelParams.SOURCES.keys)
        DenseChannelParams.SOURCES.forEach { (name, source) -> assertTrue("$name has no source", source.source.isNotBlank()) }
    }

    /** Dense model with density loss and random failures switched off, to isolate one mechanism per test. */
    private val lossless = DenseChannelParams(
        advertisingCollisionWindowMs = 0.0,
        scanResponseCollisionWindowMs = 0.0,
        scannerDropProbability = 0.0,
        connectFailureProbability = 0.0,
        connectLatencyMinMs = 0L,
        connectLatencyMeanExtraMs = 0L,
        meanTimeBetweenDisconnectsMs = null,
        sessionThroughputBytesPerSec = 1_000_000L,
    )
}
