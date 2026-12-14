package org.frc2713.hawknet.sim

import org.frc2713.hawknet.RelayBufferConfig
import org.frc2713.hawknet.engine.MeshEngineConfig
import org.frc2713.hawknet.engine.RoutingOptions

/**
 * Inputs every registered scenario is built from. A run replays from its scenario name, these and the
 * commit; [SimRunner.replayCommand] prints all of them.
 */
internal data class SimRunParams(
    val seed: Long,
    val peers: Int,
    val durationMs: Long,
    val radio: SimRadioConfig = SimRadioConfig.Ideal,
    /** Run the scenario's default seeded fault schedule ([SimScenarioSpec.faultsFor]). */
    val faults: Boolean = false,
    /** Experimental routing options every Peer runs with (`-Prouting`, #76). */
    val routing: RoutingOptions = RoutingOptions(),
)

/** What one run of a scenario hands back to the runner. */
internal data class SimScenarioOutcome(
    val traceHash: String,
    /** Scenario-specific results, written as `scenarioMetrics` in the metrics JSON. */
    val metrics: Map<String, Any?> = emptyMap(),
)

/**
 * A scenario built for one run, plus the invariants that run must hold. [runWith] runs it once with the
 * given probes (metrics and invariants) attached.
 */
internal class RunnableSimScenario(
    val invariants: List<SimInvariant>,
    /** Relay Buffer config the Peers run with (tells Relay Buffer evictions from TTL expiries in metrics). */
    val relayConfig: RelayBufferConfig = RelayBufferConfig(),
    val runWith: (probes: List<SimProbe>) -> SimScenarioOutcome,
) {
    /** A [MeshSimScenario]; probes are appended to its own. */
    constructor(scenario: MeshSimScenario, invariants: List<SimInvariant>) : this(
        invariants = invariants,
        relayConfig = scenario.engineConfig.relayBuffer,
        runWith = { probes -> SimScenarioOutcome(scenario.copy(probes = scenario.probes + probes).run().traceHash) },
    )

    /** A venue scenario with its own invariants ([VenueScenario.invariants]) for [params]' faults. */
    constructor(scenario: VenueScenario, params: VenueScenarioParams) : this(
        invariants = scenario.invariants(params.faults),
        relayConfig = scenario.engineConfig.relayBuffer,
        runWith = { probes ->
            val result = scenario.run(params.copy(probes = params.probes + probes))
            SimScenarioOutcome(result.traceHash, result.toMap())
        },
    )
}

/**
 * A named scenario the runner can look up. [build] must derive everything from [SimRunParams] and the
 * fault schedule (all randomness from the seed) so a run replays from its replay command and commit.
 */
internal class SimScenarioSpec(
    val name: String,
    /** What the scenario stresses and which invariants it checks. */
    val description: String,
    val defaultPeers: Int,
    val defaultDurationMs: Long,
    /** The seeded faults a run with [SimRunParams.faults] gets. They must stop, so convergence has a bound. */
    private val defaultFaults: (SimRunParams) -> SimFaultSchedule = { SimFaultSchedule.NONE },
    private val build: (SimRunParams, SimFaultSchedule) -> RunnableSimScenario,
) {
    fun faultsFor(params: SimRunParams): SimFaultSchedule = if (params.faults) defaultFaults(params) else SimFaultSchedule.NONE

    fun build(params: SimRunParams): RunnableSimScenario {
        val faults = faultsFor(params)
        require(!params.faults || faults.faults.isNotEmpty()) { "Scenario '$name' has no default fault schedule" }
        return build(params, faults)
    }
}

/**
 * Registry of scenarios by name, used by [SimRunner] (`./gradlew :hawk-net:simRun -Pscenario=<name>`).
 * `init` registers [fullyConnected] and one [venue] spec per [VenueScenario] entry, so a new venue
 * scenario registers itself; any other scenario needs its own `register(...)` line in `init`.
 */
internal object SimScenarios {
    private val specs = LinkedHashMap<String, SimScenarioSpec>()

    val names: List<String> get() = specs.keys.toList()

    fun register(spec: SimScenarioSpec) {
        require(spec.name !in specs) { "Scenario '${spec.name}' is already registered" }
        specs[spec.name] = spec
    }

    /** Registers [spec] unless a scenario with that name exists (for tests that register helpers). */
    fun registerIfAbsent(spec: SimScenarioSpec) {
        if (spec.name !in specs) specs[spec.name] = spec
    }

    operator fun get(name: String): SimScenarioSpec =
        specs[name] ?: throw IllegalArgumentException("Unknown scenario '$name'. Known: ${names.joinToString()}")

    /** Registry name of a venue scenario: `STATIC_STAND` -> `static-stand`. */
    fun nameOf(scenario: VenueScenario) = scenario.name.lowercase().replace('_', '-')

    /** A venue scenario with its own defaults, invariants and fault schedule. */
    fun venue(scenario: VenueScenario) = SimScenarioSpec(
        name = nameOf(scenario),
        description = "${scenario.stresses}. Invariants: ${scenario.invariants(SimFaultSchedule.NONE).joinToString { it.name }}.",
        defaultPeers = scenario.defaultPeers,
        defaultDurationMs = scenario.defaultDurationMs,
        defaultFaults = { p -> scenario.defaultFaults(p.peers, p.durationMs) },
    ) { p, faults ->
        RunnableSimScenario(
            scenario,
            VenueScenarioParams(
                seed = p.seed,
                peerCount = p.peers,
                durationMs = p.durationMs,
                radio = p.radio,
                faults = faults,
                routing = p.routing,
            ),
        )
    }

    /**
     * The simulator's baseline: every Peer hears every other and joins one Channel; 10% of Peers (at
     * least 1, at most 20) each publish 2 Records in the first 10 s. Default faults: frame loss,
     * reordering and mid-session disconnects for the first 30 s.
     */
    fun fullyConnected() = SimScenarioSpec(
        name = "fully-connected",
        description = "Full mesh, one shared Channel, publishes in the first 10 s. " +
            "Stresses Sync Session scheduling and digest convergence at density. Checks all standard invariants.",
        defaultPeers = 50,
        defaultDurationMs = 3 * 60_000L,
        defaultFaults = {
            SimFaultSchedule(
                SimFault.FrameLoss(dropProbability = 0.05, reorderProbability = 0.05, window = SimWindow(0L, 30_000L)),
                SimFault.MidSessionDisconnect(probability = 0.2, maxDelayMs = 1_000L, window = SimWindow(0L, 30_000L)),
            )
        },
    ) { p, faults ->
        RunnableSimScenario(
            scenario = MeshSimScenario(
                seed = p.seed,
                peerCount = p.peers,
                topology = SimTopology.FullMesh(),
                durationMs = p.durationMs,
                workload = SimWorkload.SharedChannel(publishers = (p.peers / 10).coerceIn(1, 20), recordsPerPublisher = 2),
                radioModel = p.radio.build(),
                faults = faults,
                engineConfig = MeshEngineConfig(routing = p.routing),
            ),
            invariants = StandardInvariants.all(faults = faults),
        )
    }

    init {
        register(fullyConnected())
        VenueScenario.entries.forEach { register(venue(it)) }
    }
}
