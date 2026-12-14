package org.frc2713.hawknet.sim

import org.frc2713.hawknet.engine.RoutingOptions
import java.io.File
import kotlin.system.exitProcess

/** One run of a registered scenario. Null [peers] / [durationMs] use the scenario's defaults. */
internal data class SimRunRequest(
    val scenario: String,
    val peers: Int? = null,
    val seed: Long,
    val durationMs: Long? = null,
    /** [SimRadioConfig] name (`-Pradio`). */
    val radio: String = SimRadioConfig.Ideal.name,
    /** Run the scenario's default fault schedule (`-Pfaults=true`). */
    val faults: Boolean = false,
    /** Attach a [SimPathTracer] and write `routingTrace` (`-Ptrace=false` leaves it out of large runs). */
    val trace: Boolean = true,
    /** Experimental routing options (`-Prouting=a,b`, #76). */
    val routing: RoutingOptions = RoutingOptions(),
)

internal data class SimRunReport(
    val scenario: String,
    val params: SimRunParams,
    val violations: List<SimViolation>,
    /** Set when the run threw instead of finishing (counts as a failure). */
    val crash: Throwable?,
    val metricsJson: String?,
    val traceHash: String?,
    val wallMs: Long,
    /** Git commit the run was built from, when known. A replay needs the same commit. */
    val commit: String? = null,
    /** The scenario's own results ([SimScenarioOutcome.metrics]). */
    val scenarioMetrics: Map<String, Any?> = emptyMap(),
) {
    val passed: Boolean get() = violations.isEmpty() && crash == null

    val replayCommand: String get() = SimRunner.replayCommand(scenario, params)

    fun summary(): String = buildString {
        append(if (passed) "PASS" else "FAIL")
        append(" scenario=$scenario ${describe(params)} wallMs=$wallMs")
        traceHash?.let { append(" trace=${it.take(16)}") }
        val scalars = scenarioMetrics.filterValues { it !is Collection<*> && it !is Map<*, *> }
        if (scalars.isNotEmpty()) {
            appendLine()
            append("  scenario: ${scalars.entries.joinToString(" ") { (k, v) -> "$k=$v" }}")
        }
        if (!passed) {
            appendLine()
            crash?.let { appendLine("  crash: $it") }
            violations.forEach { appendLine("  $it") }
            appendLine("  seed: ${params.seed}")
            appendLine("  commit: ${commit ?: "unknown"}")
            append("  replay: $replayCommand")
        }
    }

    companion object {
        fun describe(p: SimRunParams) =
            "peers=${p.peers} seed=${p.seed} durationMs=${p.durationMs} radio=${p.radio.name} faults=${p.faults} routing=${p.routing.flagNames()}"
    }
}

internal data class SimSweepReport(val runs: List<SimRunReport>) {
    val failures: List<SimRunReport> get() = runs.filterNot { it.passed }
    val passed: Boolean get() = failures.isEmpty()

    fun summary(): String = buildString {
        val first = runs.firstOrNull()
        append("SWEEP ${if (passed) "PASS" else "FAIL"}: ${runs.size - failures.size}/${runs.size} seeds passed")
        first?.let { append(" (scenario=${it.scenario} ${SimRunReport.describe(it.params).replace(Regex("seed=\\S+ "), "")})") }
        if (!passed) {
            appendLine()
            append("  failing seeds: ${failures.joinToString { it.params.seed.toString() }}")
            failures.forEach { appendLine(); append("  seed ${it.params.seed}: ${it.replayCommand}") }
        }
    }
}

/**
 * Runs registered scenarios with metrics and invariant checks. Entry point for
 * `./gradlew :hawk-net:simRun -Pscenario=<name> [-Ppeers=N] -Pseed=S | -Pseeds=A..B [-PdurationMs=D]
 * [-Pradio=ideal|dense] [-Pfaults=true] [-Ptrace=false] [-Pjson=all] [-Pout=dir] [-Prouting=a,b]`. A sweep writes JSON for
 * failing seeds only, or for every seed with `-Pjson=all`.
 */
internal object SimRunner {

    fun run(request: SimRunRequest): SimRunReport {
        val spec = SimScenarios[request.scenario]
        val params = SimRunParams(
            seed = request.seed,
            peers = request.peers ?: spec.defaultPeers,
            durationMs = request.durationMs ?: spec.defaultDurationMs,
            radio = SimRadioConfig.named(request.radio),
            faults = request.faults,
            routing = request.routing,
        )
        val wallStart = System.nanoTime()
        val scenario = spec.build(params)
        val metrics = SimMetrics(relayConfig = scenario.relayConfig)
        val tracer = if (request.trace) SimPathTracer() else null
        val outcome = runCatching { scenario.runWith(listOfNotNull(metrics, tracer) + scenario.invariants) }
        val wallMs = (System.nanoTime() - wallStart) / 1_000_000L
        val commit = gitCommit
        val violations = scenario.invariants.flatMap { it.violations }
        val crash = outcome.exceptionOrNull()
        val scenarioMetrics = outcome.getOrNull()?.metrics.orEmpty()
        val metricsJson = if (crash == null) {
            val run = linkedMapOf(
                "scenario" to spec.name,
                "peers" to params.peers,
                "seed" to params.seed,
                "durationMs" to params.durationMs,
                "radio" to params.radio.name,
                "faults" to params.faults,
                "routing" to params.routing.flagNames(),
                "commit" to commit,
                "wallMs" to wallMs,
                "passed" to violations.isEmpty(),
                "violations" to scenario.invariants.associate { it.name to it.violationCount },
                "replay" to replayCommand(spec.name, params),
            )
            SimJson.write(
                metrics.toMap(run) + ("scenarioMetrics" to scenarioMetrics) +
                    (tracer?.let { mapOf("routingTrace" to it.toMap()) } ?: emptyMap()),
            )
        } else {
            null
        }
        return SimRunReport(
            scenario = spec.name,
            params = params,
            violations = violations,
            crash = crash,
            metricsJson = metricsJson,
            traceHash = outcome.getOrNull()?.traceHash,
            wallMs = wallMs,
            commit = commit,
            scenarioMetrics = scenarioMetrics,
        )
    }

    fun sweep(request: SimRunRequest, seeds: LongRange, onRun: (SimRunReport) -> Unit = {}): SimSweepReport =
        SimSweepReport(seeds.map { seed -> run(request.copy(seed = seed)).also(onRun) })

    /** The exact command that replays one run (at the same commit). */
    fun replayCommand(scenario: String, params: SimRunParams): String =
        "cd android && ./gradlew :hawk-net:simRun -Pscenario=$scenario -Ppeers=${params.peers} " +
            "-Pseed=${params.seed} -PdurationMs=${params.durationMs} -Pradio=${params.radio.name} -Pfaults=${params.faults}" +
            routingFlag(params.routing)

    /** ` -Prouting=<flags>` when any routing option is on, so v1 replays keep their existing form. */
    fun routingFlag(routing: RoutingOptions): String =
        routing.flagNames().let { if (it == "none") "" else " -Prouting=$it" }

    /** Parses the `-Pname=value` pairs of a [replayCommand] (or runner arguments) back into a request. */
    fun parseRequest(args: Map<String, String>): SimRunRequest = SimRunRequest(
        scenario = args["scenario"] ?: throw IllegalArgumentException("missing scenario"),
        peers = args["peers"]?.toInt(),
        seed = args["seed"]?.toLong() ?: args["seeds"]?.let { parseSeeds(it).first } ?: throw IllegalArgumentException("missing seed"),
        durationMs = args["durationMs"]?.toLong(),
        radio = args["radio"] ?: SimRadioConfig.Ideal.name,
        faults = args["faults"]?.toBooleanStrict() ?: false,
        trace = args["trace"]?.toBooleanStrict() ?: true,
        routing = RoutingOptions.parse(args["routing"]),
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
        val p = report.params
        val faults = if (p.faults) "-faults" else ""
        val routing = p.routing.flagNames().let { if (it == "none") "" else "-$it" }
        val file = File(outDir, "${report.scenario}-p${p.peers}-s${p.seed}-${p.radio.name}$faults$routing.json")
        file.writeText(json + "\n")
        println("  metrics: ${file.absolutePath}")
    }

    /** Process entry point. Exit code 0 = every run passed, 1 = a run failed, 2 = bad arguments. */
    @JvmStatic
    fun main(argv: Array<String>) {
        val args = parseArgs(argv.toList())
        if (args["json"] != null && args["json"] != "all") {
            System.err.println("-Pjson takes only 'all' (write every seed's JSON in a sweep)")
            exitProcess(2)
        }
        val outDir = File(args["out"] ?: "build/sim")
        val request = runCatching { parseRequest(args).also { SimScenarios[it.scenario]; SimRadioConfig.named(it.radio) } }.getOrElse {
            System.err.println(
                "${it.message}\n" +
                    "usage: simRun -Pscenario=<name> [-Ppeers=N] (-Pseed=S | -Pseeds=A..B) [-PdurationMs=D] " +
                    "[-Pradio=${SimRadioConfig.NAMES.joinToString("|")}] [-Pfaults=true] [-Ptrace=false] [-Pjson=all] [-Pout=dir] " +
                    "[-Prouting=${RoutingOptions.FLAGS.keys.joinToString(",")}]\n" +
                    "scenarios: ${SimScenarios.names.joinToString()}",
            )
            exitProcess(2)
        }
        val ok = if (args["seeds"] != null) {
            val report = sweep(request, parseSeeds(args.getValue("seeds"))) {
                println(it.summary())
                if (!it.passed || args["json"] == "all") writeJson(outDir, it)
            }
            println(report.summary())
            report.passed
        } else {
            val report = run(request)
            println(report.summary())
            report.crash?.printStackTrace()
            writeJson(outDir, report)
            report.passed
        }
        exitProcess(if (ok) 0 else 1)
    }
}
