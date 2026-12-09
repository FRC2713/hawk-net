package org.frc2713.hawknet.sim

/** Inputs every registered scenario is built from. */
internal data class SimRunParams(
    val seed: Long,
    val peers: Int,
    val durationMs: Long,
)

/** A built scenario plus the invariants its runs must hold. */
internal class SimScenarioSetup(
    val scenario: MeshSimScenario,
    val invariants: List<SimInvariant>,
)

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

    init {
        register(fullyConnected())
    }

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
}
