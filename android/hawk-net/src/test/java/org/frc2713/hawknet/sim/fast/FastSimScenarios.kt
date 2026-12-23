package org.frc2713.hawknet.sim.fast

import org.frc2713.hawknet.RelayBufferConfig
import org.frc2713.hawknet.engine.MeshEngineConfig
import org.frc2713.hawknet.engine.RoutingOptions
import org.frc2713.hawknet.protocol.HawkNetCrypto
import org.frc2713.hawknet.protocol.HawkNetProtocol
import org.frc2713.hawknet.sim.DenseRadioParams
import org.frc2713.hawknet.sim.SimSeeds
import org.frc2713.hawknet.sim.StandsToPitLayout
import org.frc2713.hawknet.sim.VenueScenario
import org.frc2713.hawknet.sim.deliveryMetrics
import org.frc2713.hawknet.sim.forEachTeamPublish
import java.util.SplittableRandom
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.sqrt

internal enum class FastRadioChoice(val cliName: String) {
    IDEAL("ideal"),
    DENSE("dense");

    fun build(): FastRadioModel = when (this) {
        IDEAL -> FastIdealRadio()
        DENSE -> FastDenseRadio(DenseRadioParams())
    }

    companion object {
        val NAMES: List<String> = entries.map { it.cliName }

        fun named(name: String): FastRadioChoice = entries.firstOrNull { it.cliName == name }
            ?: throw IllegalArgumentException("Unknown radio '$name'. Known: ${NAMES.joinToString()}")
    }
}

internal data class FastSimRunParams(
    val seed: Long,
    val peers: Int,
    val durationMs: Long,
    val radio: FastRadioChoice = FastRadioChoice.IDEAL,
    val sampleIntervalMs: Long = 5_000L,
    /** Experimental routing options every Peer runs with (`-Prouting`, #76). */
    val routing: RoutingOptions = RoutingOptions(),
)

internal class FastSimChannel(
    val name: String,
    val channelIdHex: String,
) {
    val members = ArrayList<FastPropagationNode>()
    val expectedUuids = ArrayList<String>()
    val publishedAtMs = HashMap<String, Long>()
}

internal data class FastSimOutcome(
    val scenario: String,
    val params: FastSimRunParams,
    val peerCount: Int,
    val deliveryRatio: Double,
    val convergedAtMs: Long?,
    val processedEvents: Long,
    val wallMs: Long,
    val metrics: FastSimMetrics,
    val scenarioMetrics: Map<String, Any?>,
    val passed: Boolean,
    val failureReason: String? = null,
) {
    fun summary(): String = buildString {
        append(if (passed) "PASS" else "FAIL")
        append(" [fast] scenario=$scenario peers=$peerCount seed=${params.seed} durationMs=${params.durationMs} radio=${params.radio.cliName}")
        append(" delivery=${"%.4f".format(deliveryRatio)} convergedAtMs=$convergedAtMs")
        append(" sessions=${metrics.syncCompleted} events=${processedEvents} wallMs=$wallMs")
        val scalars = scenarioMetrics.filterValues { it !is Collection<*> && it !is Map<*, *> }
        if (scalars.isNotEmpty()) {
            appendLine()
            append("  scenario: ${scalars.entries.joinToString(" ") { (k, v) -> "$k=$v" }}")
        }
        if (failureReason != null) {
            appendLine()
            append("  failure: $failureReason")
        }
    }
}

internal class FastSimScenarioSpec(
    val name: String,
    val description: String,
    val defaultPeers: Int,
    val defaultDurationMs: Long,
    val run: (FastSimRunParams) -> FastSimOutcome,
)

/**
 * Registry of propagation scenarios for [FastPropagationSim], mirroring [org.frc2713.hawknet.sim.SimScenarios].
 */
internal object FastSimScenarios {
    private const val MINUTE = 60_000L
    private const val MATCH_CADENCE_MS = 7 * MINUTE
    private const val RELAY_CAP_BYTES = VenueScenario.RELAY_CAP_BYTES
    private const val CORRIDOR_LENGTH = VenueScenario.CORRIDOR_LENGTH
    private const val SPRAY_REACH = VenueScenario.SPRAY_REACH

    private val specs = LinkedHashMap<String, FastSimScenarioSpec>()

    val names: List<String> get() = specs.keys.toList()

    operator fun get(name: String): FastSimScenarioSpec =
        specs[name] ?: throw IllegalArgumentException("Unknown scenario '$name'. Known: ${names.joinToString()}")

    private fun register(spec: FastSimScenarioSpec) {
        specs[spec.name] = spec
    }

    private fun <T> pickRandom(pool: List<T>, count: Int, random: SplittableRandom): List<T> {
        val copy = ArrayList(pool)
        val n = minOf(count, copy.size)
        val out = ArrayList<T>(n)
        for (i in 0 until n) {
            val pick = i + random.nextInt(copy.size - i)
            val tmp = copy[i]
            copy[i] = copy[pick]
            copy[pick] = tmp
            out.add(copy[i])
        }
        return out
    }

    private fun newChannel(sim: FastPropagationSim, name: String): FastSimChannel {
        val key = ByteArray(HawkNetProtocol.CHANNEL_KEY_BYTES)
        sim.seeds.javaRandom("${SimSeeds.WORKLOAD}/channel/$name").nextBytes(key)
        return FastSimChannel(name, HawkNetCrypto.deriveChannelIdHex(key))
    }

    private fun join(peer: FastPropagationNode, ch: FastSimChannel) {
        peer.joinChannel(ch.channelIdHex)
        ch.members.add(peer)
    }

    private fun schedulePublish(
        sim: FastPropagationSim,
        peer: FastPropagationNode,
        ch: FastSimChannel,
        atMs: Long,
        payloadBytes: Int = FastPropagationNode.DEFAULT_MODEL_PAYLOAD_BYTES,
        ttlSec: Int = HawkNetProtocol.DEFAULT_TTL_SEC,
    ): String {
        val uuid = sim.newRecordUuid(peer.index)
        ch.expectedUuids.add(uuid)
        ch.publishedAtMs[uuid] = atMs
        sim.scheduleAt(atMs) {
            peer.publish(ch.channelIdHex, uuid, payloadBytes = payloadBytes, ttlSec = ttlSec)
        }
        return uuid
    }

    private fun deliveryRatio(channels: List<FastSimChannel>): Double {
        var expectedPairs = 0L
        var deliveredPairs = 0L
        for (ch in channels) {
            if (ch.expectedUuids.isEmpty() || ch.members.isEmpty()) continue
            val expectedSet = ch.expectedUuids.toHashSet()
            expectedPairs += ch.members.size.toLong() * expectedSet.size
            for (member in ch.members) {
                for (uuid in member.subscribedRecordUuids(ch.channelIdHex)) {
                    if (uuid in expectedSet) deliveredPairs++
                }
            }
        }
        return if (expectedPairs == 0L) 1.0 else deliveredPairs.toDouble() / expectedPairs
    }

    private fun channelDeliveryRatio(ch: FastSimChannel): Double {
        if (ch.expectedUuids.isEmpty() || ch.members.isEmpty()) return 1.0
        val expectedSet = ch.expectedUuids.toHashSet()
        var delivered = 0L
        for (member in ch.members) {
            for (uuid in member.subscribedRecordUuids(ch.channelIdHex)) {
                if (uuid in expectedSet) delivered++
            }
        }
        return delivered.toDouble() / (ch.members.size.toLong() * expectedSet.size)
    }

    private fun allDelivered(channels: List<FastSimChannel>): Boolean = channels.all { ch ->
        if (ch.expectedUuids.isEmpty()) true
        else ch.members.all { m -> m.subscribedRecordCount(ch.channelIdHex) >= ch.expectedUuids.size }
    }

    private fun runLoop(
        name: String,
        params: FastSimRunParams,
        topology: FastTopology,
        requireConvergence: Boolean = true,
        checkExtra: (FastPropagationSim, List<FastSimChannel>) -> String? = { _, _ -> null },
        setUp: (
            sim: FastPropagationSim,
            channels: MutableList<FastSimChannel>,
            deferredStarts: MutableMap<FastPropagationNode, Long>,
            onSample: MutableList<() -> Unit>,
        ) -> () -> Map<String, Any?>,
    ): FastSimOutcome {
        val wallStart = System.nanoTime()
        val sim = FastPropagationSim(params.seed, topology, params.radio.build(), params.routing)
        val channels = ArrayList<FastSimChannel>()
        val deferredStarts = HashMap<FastPropagationNode, Long>()
        val sampleHooks = ArrayList<() -> Unit>()
        val buildScenarioMetrics = setUp(sim, channels, deferredStarts, sampleHooks)

        for (peer in sim.peers) {
            val deferredAt = deferredStarts[peer]
            if (deferredAt == null) {
                peer.start()
            } else {
                sim.scheduleAt(deferredAt) { peer.start() }
            }
        }

        val lastPublishMs = channels.flatMap { it.publishedAtMs.values }.maxOrNull() ?: 0L
        var convergedAtMs: Long? = null
        while (sim.nowMs < params.durationMs) {
            sim.runFor(minOf(params.sampleIntervalMs, params.durationMs - sim.nowMs))
            for (hook in sampleHooks) hook()
            if (convergedAtMs == null && sim.nowMs >= lastPublishMs && allDelivered(channels)) {
                convergedAtMs = sim.nowMs
            }
        }

        val ratio = deliveryRatio(channels)
        val extraMetrics = buildScenarioMetrics()
        val wallMs = (System.nanoTime() - wallStart) / 1_000_000L

        val failure = when {
            sim.metrics.subscribedRemovals > 0 -> "subscribedRemovals=${sim.metrics.subscribedRemovals}"
            requireConvergence && ratio < 1.0 -> "deliveryRatio=$ratio < 1.0"
            else -> checkExtra(sim, channels)
        }

        return FastSimOutcome(
            scenario = name,
            params = params,
            peerCount = sim.peers.size,
            deliveryRatio = ratio,
            convergedAtMs = convergedAtMs,
            processedEvents = sim.queue.processedEvents,
            wallMs = wallMs,
            metrics = sim.metrics,
            scenarioMetrics = extraMetrics,
            passed = failure == null,
            failureReason = failure,
        )
    }

    private fun standsToPit(params: FastSimRunParams, staggered: Boolean): FastSimOutcome {
        val seeds = SimSeeds(params.seed)
        val layout = StandsToPitLayout.seeded(params.peers, params.durationMs, params.seed, staggered)
        val topology = FastWalkingTopology(layout, params.seed)
        val name = if (staggered) "stands-to-pit-staggered" else "stands-to-pit"
        return runLoop(name, params, topology, requireConvergence = false) { sim, channels, _, samples ->
            val peers = List(layout.peerCount) { sim.addPeer() }
            val random = seeds.splittable("${SimSeeds.WORKLOAD}/publish")
            repeat(layout.teams) { t ->
                val channel = newChannel(sim, "team-$t")
                channels.add(channel)
                (layout.near[t] + layout.far[t]).forEach { join(peers[it], channel) }
                forEachTeamPublish(random, params.durationMs) { at, size ->
                    schedulePublish(sim, peers[layout.near[t].first()], channel, at, size)
                }
            }
            fun walk() {
                topology.move(sim.nowMs)
                sim.queue.schedule(VenueScenario.WALK_STEP_MS) { walk() }
            }
            walk()
            val relayBytes = ArrayList<Double>()
            val anchorCounts = ArrayList<Double>()
            val relays = layout.spectators + layout.walkers.map { it.peer }
            samples.add {
                peers.forEach { relayBytes.add(it.currentRelayBufferBytes().toDouble()) }
                relays.forEach { anchorCounts.add(peers[it].encounterTable.anchorCount().toDouble()) }
            }
            return@runLoop {
                layout.deliveryMetrics(channels.map { it.expectedUuids.size }, sim.metrics.modeledWireBytes, relayBytes, anchorCounts) { t, m ->
                    peers[m].subscribedLatencies(channels[t].channelIdHex)
                }
            }
        }
    }

    init {
        val pit = VenueScenario.STANDS_TO_PIT
        register(FastSimScenarioSpec("stands-to-pit", pit.stresses, pit.defaultPeers, pit.defaultDurationMs) { standsToPit(it, false) })
        val shuttle = VenueScenario.STANDS_TO_PIT_STAGGERED
        register(FastSimScenarioSpec("stands-to-pit-staggered", shuttle.stresses, shuttle.defaultPeers, shuttle.defaultDurationMs) {
            standsToPit(it, true)
        })
        register(
            FastSimScenarioSpec(
                name = "fully-connected",
                description = "Full mesh, one shared Channel, 10% of Peers (max 20) each publish 2 Records in first 10 s.",
                defaultPeers = 100,
                defaultDurationMs = 3 * MINUTE,
            ) { params ->
                runLoop("fully-connected", params.copy(sampleIntervalMs = 1_000L), FastTopology.FullMesh()) { sim, channels, _, _ ->
                    repeat(params.peers) { sim.addPeer() }
                    val ch = newChannel(sim, "shared").also { channels.add(it) }
                    sim.peers.forEach { join(it, ch) }
                    val random = sim.seeds.splittable(SimSeeds.WORKLOAD)
                    val publishers = (params.peers / 10).coerceIn(1, 20)
                    for (p in sim.peers.take(publishers)) {
                        repeat(2) { schedulePublish(sim, p, ch, atMs = random.nextLong(10_000L)) }
                    }
                    { mapOf("publishers" to publishers, "records" to ch.expectedUuids.size) }
                }
            },
        )

        register(
            FastSimScenarioSpec(
                name = "static-stand",
                description = "Stand seating grid (range 3 seats); one team block (10%) publishes at 7-min match cadence.",
                defaultPeers = 100,
                defaultDurationMs = 30 * MINUTE,
            ) { params ->
                val grid = FastTopology.SeatingGrid.forPeerCount(params.peers, rangeSeats = 3)
                runLoop("static-stand", params, grid) { sim, channels, _, _ ->
                    val peers = List(params.peers) { sim.addPeer() }
                    val teamSize = max(3, params.peers / 10)
                    val blockWidth = minOf(grid.columns, ceil(sqrt(teamSize.toDouble())).toInt())
                    val blockRows = minOf(grid.rows, ceil(teamSize.toDouble() / blockWidth).toInt())
                    val random = sim.seeds.splittable("${SimSeeds.WORKLOAD}/team")
                    val left = random.nextInt(grid.columns - blockWidth + 1)
                    val top = random.nextInt(grid.rows - blockRows + 1)
                    val team = (0 until blockRows).flatMap { r -> (0 until blockWidth).map { c -> grid.indexOf(left + c, top + r) } }
                        .filter { it < peers.size }
                        .take(teamSize)
                        .map { peers[it] }
                    val ch = newChannel(sim, "team").also { channels.add(it) }
                    team.forEach { join(it, ch) }
                    val scouts = team.take(2)
                    var matchAt = MINUTE
                    while (matchAt <= params.durationMs - 3 * MINUTE) {
                        scouts.forEach { schedulePublish(sim, it, ch, atMs = matchAt + 1_000L * it.index % 30_000L) }
                        matchAt += MATCH_CADENCE_MS
                    }
                    { mapOf("grid" to "${grid.columns}x${grid.rows}", "teamSize" to teamSize, "records" to ch.expectedUuids.size) }
                }
            },
        )

        register(
            FastSimScenarioSpec(
                name = "many-publishers",
                description = "Full mesh with up to 40 teams on separate Channels publishing at 7-min match cadence.",
                defaultPeers = 60,
                defaultDurationMs = 30 * MINUTE,
            ) { params ->
                runLoop("many-publishers", params, FastTopology.FullMesh()) { sim, channels, _, _ ->
                    val peers = List(params.peers) { sim.addPeer() }
                    val teams = (params.peers / 3).coerceIn(2, 40)
                    val random = sim.seeds.splittable("${SimSeeds.WORKLOAD}/phase")
                    for (t in 0 until teams) {
                        val ch = newChannel(sim, "team-$t").also { channels.add(it) }
                        val members = peers.filterIndexed { i, _ -> i % teams == t }
                        members.forEach { join(it, ch) }
                        var at = random.nextLong(MATCH_CADENCE_MS)
                        while (at <= params.durationMs - 3 * MINUTE) {
                            schedulePublish(sim, members.first(), ch, atMs = at)
                            at += MATCH_CADENCE_MS
                        }
                    }
                    {
                        mapOf(
                            "teams" to teams,
                            "records" to channels.sumOf { it.expectedUuids.size },
                            "minChannelDelivery" to channels.minOf { channelDeliveryRatio(it) },
                        )
                    }
                }
            },
        )

        register(
            FastSimScenarioSpec(
                name = "relay-buffer-pressure",
                description = "Full mesh with 16 KB Relay Buffer cap; foreign 1 KB Records exceed caps while home Channel stays 100%.",
                defaultPeers = 20,
                defaultDurationMs = 10 * MINUTE,
            ) { params ->
                val cfg = MeshEngineConfig(
                    relayBuffer = RelayBufferConfig(maxTotalBytes = RELAY_CAP_BYTES, maxPerChannelBytes = RELAY_CAP_BYTES / 2),
                )
                var homeChannel: FastSimChannel? = null
                runLoop(
                    name = "relay-buffer-pressure",
                    params = params,
                    topology = FastTopology.FullMesh(),
                    requireConvergence = false,
                    checkExtra = { sim, _ ->
                        when {
                            sim.metrics.maxRelayBufferBytes > RELAY_CAP_BYTES ->
                                "maxRelayBufferBytes=${sim.metrics.maxRelayBufferBytes} > cap=$RELAY_CAP_BYTES"
                            channelDeliveryRatio(homeChannel!!) < 1.0 ->
                                "homeDelivery=${channelDeliveryRatio(homeChannel!!)} < 1.0"
                            else -> null
                        }
                    },
                ) { sim, channels, _, _ ->
                    val peers = List(params.peers) { sim.addPeer(config = cfg) }
                    val home = newChannel(sim, "home").also { channels.add(it); homeChannel = it }
                    val (homeMembers, others) = peers.partition { it.index % 2 == 0 }
                    homeMembers.forEach { join(it, home) }
                    homeMembers.take(2).forEach { p ->
                        repeat(5) { n -> schedulePublish(sim, p, home, atMs = 30_000L + n * 20_000L, payloadBytes = 1024) }
                    }
                    val foreign = (0 until 4).map { newChannel(sim, "foreign-$it").also { ch -> channels.add(ch) } }
                    others.forEachIndexed { i, p ->
                        val ch = foreign[i % foreign.size]
                        join(p, ch)
                        repeat(20) { n -> schedulePublish(sim, p, ch, atMs = 10_000L + n * 5_000L + p.index, payloadBytes = 1024) }
                    }
                    return@runLoop {
                        mapOf(
                            "relayBufferCapBytes" to RELAY_CAP_BYTES,
                            "maxRelayBufferBytes" to sim.metrics.maxRelayBufferBytes,
                            "relayEvictions" to sim.metrics.relayEvictions,
                            "homeDelivery" to channelDeliveryRatio(home),
                        )
                    }
                }
            },
        )

        register(
            FastSimScenarioSpec(
                name = "late-joiner",
                description = "Full mesh builds >32-Record history (bucketed Manifests), then a late Peer joins and catches up.",
                defaultPeers = 10,
                defaultDurationMs = 25 * MINUTE,
            ) { params ->
                runLoop("late-joiner", params, FastTopology.FullMesh()) { sim, channels, deferredStarts, sampleHooks ->
                    val peers = List(params.peers) { sim.addPeer() }
                    val late = peers.last()
                    val ch = newChannel(sim, "event").also { channels.add(it) }
                    peers.forEach { join(it, ch) }
                    val historyMs = max(MINUTE, params.durationMs - 5 * MINUTE)
                    deferredStarts[late] = historyMs
                    val publishers = peers.dropLast(1).take(3)
                    var at = 1_000L
                    var n = 0
                    while (at < historyMs) {
                        schedulePublish(sim, publishers[n++ % publishers.size], ch, atMs = at)
                        at += 20_000L
                    }
                    var caughtUpAt: Long? = null
                    sampleHooks.add {
                        if (caughtUpAt == null && sim.nowMs >= historyMs &&
                            late.subscribedRecordCount(ch.channelIdHex) >= ch.expectedUuids.size
                        ) {
                            caughtUpAt = sim.nowMs
                        }
                    }
                    return@runLoop {
                        mapOf(
                            "historyRecords" to ch.expectedUuids.size,
                            "catchUpMs" to caughtUpAt?.let { it - historyMs },
                            "bucketedSyncChannels" to sim.metrics.bucketedSyncChannels,
                        )
                    }
                }
            },
        )

        register(
            FastSimScenarioSpec(
                name = "sparse-bridge",
                description = "Two dense clusters joined by a 4-Peer Relay corridor; tests multi-hop relay and hop limit.",
                defaultPeers = 20,
                defaultDurationMs = 10 * MINUTE,
            ) { params ->
                val topology = FastTopology.Explicit()
                runLoop(
                    name = "sparse-bridge",
                    params = params,
                    topology = topology,
                    checkExtra = { sim, _ ->
                        // Member Sync (#79) stores subscriber copies past the limit by design.
                        val limit = params.routing.hopLimit ?: HawkNetProtocol.DEFAULT_MAX_HOPS
                        val maxHop = sim.peers.maxOf { it.maxStoredHopCount() }
                        if (!params.routing.memberSyncIgnoresHopLimit && maxHop > limit) "maxStoredHopCount=$maxHop > $limit" else null
                    },
                ) { sim, channels, _, _ ->
                    val clusterSize = max(2, (params.peers - CORRIDOR_LENGTH) / 2)
                    val peers = List(clusterSize * 2 + CORRIDOR_LENGTH) { sim.addPeer() }
                    val a = peers.subList(0, clusterSize)
                    val corridor = peers.subList(clusterSize, clusterSize + CORRIDOR_LENGTH)
                    val b = peers.subList(clusterSize + CORRIDOR_LENGTH, peers.size)
                    for (cluster in listOf(a, b)) {
                        for (i in cluster.indices) {
                            for (j in i + 1 until cluster.size) {
                                topology.setLink(cluster[i].index, cluster[j].index, rssi = -50)
                            }
                        }
                    }
                    val chain = listOf(a.last()) + corridor + listOf(b.first())
                    chain.zipWithNext().forEach { (x, y) -> topology.setLink(x.index, y.index, rssi = -80) }
                    val ch = newChannel(sim, "team").also { channels.add(it) }
                    (a + b).forEach { join(it, ch) }
                    repeat(5) { n -> schedulePublish(sim, a.first(), ch, atMs = 10_000L + n * 10_000L) }
                    return@runLoop {
                        mapOf(
                            "corridorLength" to CORRIDOR_LENGTH,
                            "maxStoredHopCount" to sim.peers.maxOf { it.maxStoredHopCount() },
                            "hopLimit" to (params.routing.hopLimit ?: HawkNetProtocol.DEFAULT_MAX_HOPS),
                        )
                    }
                }
            },
        )

        register(
            FastSimScenarioSpec(
                name = "dense-crowd-routing",
                description = "8-neighbor seating grid; one edge publisher, subscribers at hop distances 1..7 to test PRoPHET focus routing.",
                defaultPeers = 200,
                defaultDurationMs = 15 * MINUTE,
            ) { params ->
                val grid = FastTopology.SeatingGrid.forPeerCount(params.peers, rangeSeats = 1)
                runLoop("dense-crowd-routing", params, grid, requireConvergence = false) { sim, channels, _, sampleHooks ->
                    val peers = List(grid.seats) { sim.addPeer() }
                    val publisher = peers[grid.indexOf(column = 0, row = grid.rows / 2)]
                    val random = sim.seeds.splittable("${SimSeeds.WORKLOAD}/subscribers")
                    val maxDistance = minOf(grid.columns - 1, HawkNetProtocol.DEFAULT_MAX_HOPS - 1)
                    val perDistance = max(1, grid.rows / 6)
                    val subscribersByDistance = (1..maxDistance).associateWith { d ->
                        val rows = (0 until grid.rows).filter { abs(it - grid.rows / 2) <= d }
                        pickRandom(rows.map { peers[grid.indexOf(d, it)] }, perDistance, random)
                    }
                    val ch = newChannel(sim, "team").also { channels.add(it) }
                    join(publisher, ch)
                    subscribersByDistance.values.flatten().forEach { join(it, ch) }
                    repeat(5) { n -> schedulePublish(sim, publisher, ch, atMs = 30_000L + n * 30_000L) }
                    var firstBeyond: Long? = null
                    val beyond = subscribersByDistance.filterKeys { it > SPRAY_REACH }.values.flatten()
                    sampleHooks.add {
                        if (firstBeyond == null && beyond.any { it.subscribedRecordCount(ch.channelIdHex) > 0 }) {
                            firstBeyond = sim.nowMs
                        }
                    }
                    return@runLoop {
                        val expected = ch.expectedUuids.toHashSet()
                        fun delivered(subs: List<FastPropagationNode>) = subs.sumOf { s ->
                            s.subscribedRecordUuids(ch.channelIdHex).count { it in expected }
                        }
                        fun ratio(subs: List<FastPropagationNode>) = delivered(subs).toDouble() / (subs.size * expected.size)
                        val beyondDelivered = delivered(beyond)
                        val beyondPairs = beyond.size * expected.size
                        val converged = beyond.isNotEmpty() && beyondDelivered == beyondPairs
                        linkedMapOf<String, Any?>(
                            "grid" to "${grid.columns}x${grid.rows}",
                            "focusRouting" to if (beyond.isEmpty()) {
                                "not measured"
                            } else {
                                "${if (converged) "converged" else "not converged"}: $beyondDelivered/$beyondPairs"
                            },
                            "deliveryByHopDistance" to subscribersByDistance.mapValues { (_, subs) -> ratio(subs) },
                            "beyondSprayDelivery" to if (beyond.isEmpty()) null else ratio(beyond),
                            "gradientRoutingConverged" to converged,
                            "firstBeyondSprayDeliveryMs" to firstBeyond,
                            "maxHopCountByHopDistance" to subscribersByDistance.mapValues { (_, subs) ->
                                subs.maxOf { it.maxHopCountForChannel(ch.channelIdHex) }
                            },
                        )
                    }
                }
            },
        )
    }
}
