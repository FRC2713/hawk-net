package org.frc2713.hawknet.sim

import java.io.File
import kotlin.system.exitProcess

/** One run of a registered scenario. Null [peers] / [durationMs] use the scenario's defaults. */
internal data class SimRunRequest(
    val scenario: String,
    val peers: Int? = null,
    val seed: Long,
    val durationMs: Long? = null,
)

internal data class SimRunReport(
    val scenario: String,
    val peers: Int,
    val seed: Long,
    val durationMs: Long,
    val violations: List<SimViolation>,
    /** Set when the run threw instead of finishing (counts as a failure). */
    val crash: Throwable?,
    val metricsJson: String?,
    val traceHash: String?,
    val wallMs: Long,
    val replayCommand: String,
    /** Git commit the run was built from, when known. A replay needs the same commit. */
    val commit: String? = null,
) {
    val passed: Boolean get() = violations.isEmpty() && crash == null

    fun summary(): String = buildString {
        append(if (passed) "PASS" else "FAIL")
        append(" scenario=$scenario peers=$peers seed=$seed durationMs=$durationMs wallMs=$wallMs")
        traceHash?.let { append(" trace=${it.take(16)}") }
        if (!passed) {
            appendLine()
            crash?.let { appendLine("  crash: $it") }
            violations.forEach { appendLine("  $it") }
            appendLine("  seed: $seed")
            appendLine("  commit: ${commit ?: "unknown"}")
            append("  replay: $replayCommand")
        }
    }
}

internal data class SimSweepReport(val runs: List<SimRunReport>) {
    val failures: List<SimRunReport> get() = runs.filterNot { it.passed }
    val passed: Boolean get() = failures.isEmpty()

    fun summary(): String = buildString {
        val first = runs.firstOrNull()
        append("SWEEP ${if (passed) "PASS" else "FAIL"}: ${runs.size - failures.size}/${runs.size} seeds passed")
        first?.let { append(" (scenario=${it.scenario} peers=${it.peers} durationMs=${it.durationMs})") }
        if (!passed) {
            appendLine()
            append("  failing seeds: ${failures.joinToString { it.seed.toString() }}")
            failures.forEach { appendLine(); append("  seed ${it.seed}: ${it.replayCommand}") }
        }
    }
}

/**
 * Runs registered scenarios with metrics and invariant checks. Entry point for
 * `./gradlew :hawk-net:simRun -Pscenario=<name> [-Ppeers=N] -Pseed=S | -Pseeds=A..B [-PdurationMs=D] [-Pout=dir]`.
 */
internal object SimRunner {

    fun run(request: SimRunRequest): SimRunReport {
        val spec = SimScenarios[request.scenario]
        val params = SimRunParams(
            seed = request.seed,
            peers = request.peers ?: spec.defaultPeers,
            durationMs = request.durationMs ?: spec.defaultDurationMs,
        )
        val replay = replayCommand(spec.name, params)
        val wallStart = System.nanoTime()
        val setup = spec.build(params)
        val metrics = SimMetrics(relayConfig = setup.scenario.engineConfig.relayBuffer)
        val scenario = setup.scenario.copy(probes = setup.scenario.probes + metrics + setup.invariants)
        val outcome = runCatching { scenario.run() }
        val wallMs = (System.nanoTime() - wallStart) / 1_000_000L
        val commit = gitCommit
        val violations = setup.invariants.flatMap { it.violations }
        val crash = outcome.exceptionOrNull()
        val metricsJson = if (crash == null) {
            metrics.toJson(
                linkedMapOf(
                    "scenario" to spec.name,
                    "peers" to params.peers,
                    "seed" to params.seed,
                    "durationMs" to params.durationMs,
                    "commit" to commit,
                    "wallMs" to wallMs,
                    "passed" to violations.isEmpty(),
                    "violations" to setup.invariants.associate { it.name to it.violationCount },
                    "replay" to replay,
                ),
            )
        } else {
            null
        }
        return SimRunReport(
            scenario = spec.name,
            peers = params.peers,
            seed = params.seed,
            durationMs = params.durationMs,
            violations = violations,
            crash = crash,
            metricsJson = metricsJson,
            traceHash = outcome.getOrNull()?.traceHash,
            wallMs = wallMs,
            replayCommand = replay,
            commit = commit,
        )
    }

    fun sweep(scenario: String, peers: Int?, seeds: LongRange, durationMs: Long? = null, onRun: (SimRunReport) -> Unit = {}): SimSweepReport =
        SimSweepReport(seeds.map { seed -> run(SimRunRequest(scenario, peers, seed, durationMs)).also(onRun) })

    /** The exact command that replays one run (at the same commit). */
    fun replayCommand(scenario: String, params: SimRunParams): String =
        "cd android && ./gradlew :hawk-net:simRun -Pscenario=$scenario -Ppeers=${params.peers} " +
            "-Pseed=${params.seed} -PdurationMs=${params.durationMs}"

    /** Parses the `-Pname=value` pairs of a [replayCommand] (or runner arguments) back into a request. */
    fun parseRequest(args: Map<String, String>): SimRunRequest = SimRunRequest(
        scenario = args["scenario"] ?: throw IllegalArgumentException("missing scenario"),
        peers = args["peers"]?.toInt(),
        seed = args["seed"]?.toLong() ?: throw IllegalArgumentException("missing seed"),
        durationMs = args["durationMs"]?.toLong(),
    )

    /** `-Pname=value` (or `name=value`) tokens of a command line, keyed by name. */
    fun parseArgs(tokens: List<String>): Map<String, String> = tokens
        .map { it.removePrefix("-P") }
        .filter { '=' in it }
        .associate { it.substringBefore('=') to it.substringAfter('=') }
        .filterValues { it.isNotEmpty() }

    /** `A..B` or `A` (inclusive). */
    fun parseSeeds(text: String): LongRange {
        val parts = text.split("..")
        return if (parts.size == 2) parts[0].trim().toLong()..parts[1].trim().toLong() else text.trim().toLong()..text.trim().toLong()
    }

    private val gitCommit: String? by lazy { readGitCommit() }

    private fun readGitCommit(): String? = runCatching {
        val process = ProcessBuilder("git", "rev-parse", "HEAD").redirectErrorStream(true).start()
        val out = process.inputStream.bufferedReader().readText().trim()
        if (process.waitFor() == 0 && out.length == 40) out else null
    }.getOrNull()

    private fun writeJson(outDir: File, report: SimRunReport) {
        val json = report.metricsJson ?: return
        outDir.mkdirs()
        val file = File(outDir, "${report.scenario}-p${report.peers}-s${report.seed}.json")
        file.writeText(json + "\n")
        println("  metrics: ${file.absolutePath}")
    }

    /** Process entry point. Exit code 0 = every run passed, 1 = a run failed, 2 = bad arguments. */
    @JvmStatic
    fun main(argv: Array<String>) {
        val args = parseArgs(argv.toList())
        val outDir = File(args["out"] ?: "build/sim")
        val scenario = args["scenario"]
        if (scenario == null || (args["seed"] == null && args["seeds"] == null)) {
            System.err.println(
                "usage: simRun -Pscenario=<name> [-Ppeers=N] (-Pseed=S | -Pseeds=A..B) [-PdurationMs=D] [-Pout=dir]\n" +
                    "scenarios: ${SimScenarios.names.joinToString()}",
            )
            exitProcess(2)
        }
        val ok = if (args["seeds"] != null) {
            val report = sweep(scenario, args["peers"]?.toInt(), parseSeeds(args.getValue("seeds")), args["durationMs"]?.toLong()) {
                println(it.summary())
                if (!it.passed) writeJson(outDir, it)
            }
            println(report.summary())
            report.passed
        } else {
            val report = run(parseRequest(args))
            println(report.summary())
            report.crash?.printStackTrace()
            writeJson(outDir, report)
            report.passed
        }
        exitProcess(if (ok) 0 else 1)
    }
}
