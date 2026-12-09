package org.frc2713.hawknet.sim

import org.frc2713.hawknet.RelayBufferConfig

/** Inputs every registered scenario is built from. */
internal data class SimRunParams(
    val seed: Long,
    val peers: Int,
    val durationMs: Long,
)

/**
 * A built scenario plus the invariants its runs must hold. [runWith] runs it once with the given probes
 * (metrics and invariants) attached and returns the run's trace hash.
 */
internal class SimScenarioSetup(
    val invariants: List<SimInvariant>,
    /** Relay Buffer config the Peers run with (tells Relay Buffer evictions from TTL expiries in metrics). */
    val relayConfig: RelayBufferConfig = RelayBufferConfig(),
    val runWith: (probes: List<SimProbe>) -> String,
) {
    /** A [MeshSimScenario]; probes are appended to its own. */
    constructor(scenario: MeshSimScenario, invariants: List<SimInvariant>) : this(
        invariants = invariants,
        relayConfig = scenario.engineConfig.relayBuffer,
        runWith = { probes -> scenario.copy(probes = scenario.probes + probes).run().traceHash },
    )

    /** A #68 venue scenario. */
    constructor(scenario: VenueScenario, params: VenueScenarioParams, invariants: List<SimInvariant>) : this(
        invariants = invariants,
        runWith = { probes -> scenario.run(params.copy(probes = params.probes + probes)).traceHash },
    )
}

/**
 * A named scenario the runner can look up. [build] must derive everything from [SimRunParams]
 * (all randomness from the seed) so a run replays from `scenario + peers + seed + durationMs + commit`.
 */
internal class SimScenarioSpec(
    val name: String,
    /** What the scenario stresses and which invariants it checks. */
    val description: String,
    val defaultPeers: Int,
    val defaultDurationMs: Long,
    val build: (SimRunParams) -> SimScenarioSetup,
)

/**
 * Registry of scenarios by name, used by [SimRunner] (`./gradlew :hawk-net:simRun -Pscenario=<name>`).
 * Built-in scenarios register in `init`; venue scenarios (#68) add a `register(...)` line there.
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

    /**
     * A #68 venue scenario with the standard invariants, bounded convergence measured from its last
     * publish. Dense-crowd routing drops bounded convergence: whether focus routing converges there is
     * what the scenario measures, not an invariant. Default sizes are small enough for a sweep.
     */
    fun venue(scenario: VenueScenario) = SimScenarioSpec(
        name = nameOf(scenario),
        description = "${scenario.stresses}. Scenario checks: ${scenario.invariants.joinToString("; ")}.",
        defaultPeers = VENUE_DEFAULT_PEERS.getValue(scenario),
        defaultDurationMs = VENUE_DEFAULT_DURATION_MS.getValue(scenario),
    ) { p ->
        val invariants = SimInvariants.standard().let { all ->
            if (scenario == VenueScenario.DENSE_CROWD_ROUTING) all.filterNot { it is SimInvariants.BoundedConvergence } else all
        }
        SimScenarioSetup(scenario, VenueScenarioParams(seed = p.seed, peerCount = p.peers, durationMs = p.durationMs), invariants)
    }

    private val VENUE_DEFAULT_PEERS = mapOf(
        VenueScenario.STATIC_STAND to 30,
        VenueScenario.MANY_PUBLISHERS to 12,
        VenueScenario.RELAY_BUFFER_PRESSURE to 10,
        VenueScenario.LATE_JOINER to 6,
        VenueScenario.SPARSE_BRIDGE to 11,
        VenueScenario.DENSE_CROWD_ROUTING to 24,
    )

    private val VENUE_DEFAULT_DURATION_MS = mapOf(
        VenueScenario.STATIC_STAND to 30 * 60_000L,
        VenueScenario.MANY_PUBLISHERS to 30 * 60_000L,
        VenueScenario.RELAY_BUFFER_PRESSURE to 10 * 60_000L,
        VenueScenario.LATE_JOINER to 25 * 60_000L,
        VenueScenario.SPARSE_BRIDGE to 10 * 60_000L,
        VenueScenario.DENSE_CROWD_ROUTING to 15 * 60_000L,
    )

    /**
     * The simulator's baseline: every Peer hears every other on an ideal channel and joins one Channel;
     * 10% of Peers (at least 1, at most 20) each publish 2 Records in the first 10 s.
     */
    fun fullyConnected() = SimScenarioSpec(
        name = "fully-connected",
        description = "Full mesh, ideal channel, one shared Channel, publishes in the first 10 s. " +
            "Stresses Sync Session scheduling and digest convergence at density. Checks all standard invariants.",
        defaultPeers = 50,
        defaultDurationMs = 3 * 60_000L,
    ) { p ->
        SimScenarioSetup(
            scenario = MeshSimScenario(
                seed = p.seed,
                peerCount = p.peers,
                topology = SimTopology.FullMesh(),
                durationMs = p.durationMs,
                workload = SimWorkload.SharedChannel(publishers = (p.peers / 10).coerceIn(1, 20), recordsPerPublisher = 2),
            ),
            invariants = SimInvariants.standard(),
        )
    }

    // Last, so the default maps above are initialised before scenarios register.
    init {
        register(fullyConnected())
        VenueScenario.entries.forEach { register(venue(it)) }
    }
}
