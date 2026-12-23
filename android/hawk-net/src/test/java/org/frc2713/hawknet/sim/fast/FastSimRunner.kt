package org.frc2713.hawknet.sim.fast

import org.frc2713.hawknet.engine.RoutingOptions
import org.frc2713.hawknet.sim.SimRunner
import java.io.File
import kotlin.system.exitProcess

/**
 * CLI entry point for `./gradlew :hawk-net:fastSimRun -Pscenario=<name> [-Ppeers=N] (-Pseed=S | -Pseeds=A..B)
 * [-PdurationMs=D] [-Pradio=ideal|dense] [-Pout=dir] [-Prouting=a,b]`.
 */
internal object FastSimRunner {
    fun run(
        scenario: String,
        seed: Long,
        peers: Int? = null,
        durationMs: Long? = null,
        radio: String = FastRadioChoice.IDEAL.cliName,
        routing: RoutingOptions = RoutingOptions(),
    ): FastSimOutcome {
        val spec = FastSimScenarios[scenario]
        val params = FastSimRunParams(
            seed = seed,
            peers = peers ?: spec.defaultPeers,
            durationMs = durationMs ?: spec.defaultDurationMs,
            radio = FastRadioChoice.named(radio),
            routing = routing,
        )
        return spec.run(params)
    }

    private fun writeJson(outDir: File, outcome: FastSimOutcome) {
        outDir.mkdirs()
        val p = outcome.params
        val routing = p.routing.flagNames().let { if (it == "none") "" else "-$it" }
        val file = File(outDir, "fast-${outcome.scenario}-p${outcome.peerCount}-s${p.seed}-${p.radio.cliName}$routing.json")
        val runInfo = linkedMapOf<String, Any?>(
            "scenario" to outcome.scenario,
            "peers" to outcome.peerCount,
            "seed" to p.seed,
            "durationMs" to p.durationMs,
            "radio" to p.radio.cliName,
            "routing" to p.routing.flagNames(),
            "wallMs" to outcome.wallMs,
            "passed" to outcome.passed,
            "failureReason" to outcome.failureReason,
        )
        val json = outcome.metrics.toJson(
            runInfo = runInfo,
            peerCount = outcome.peerCount,
            deliveryRatio = outcome.deliveryRatio,
            convergedAtMs = outcome.convergedAtMs,
            processedEvents = outcome.processedEvents,
            scenarioMetrics = outcome.scenarioMetrics,
        )
        file.writeText(json + "\n")
        println("  metrics: ${file.absolutePath}")
    }

    @JvmStatic
    fun main(argv: Array<String>) {
        val args = SimRunner.parseArgs(argv.toList())
        val outDir = File(args["out"] ?: "build/sim-fast")
        val scenario = args["scenario"]
        val seedStr = args["seed"]
        val seedsStr = args["seeds"]
        if (scenario == null || (seedStr == null && seedsStr == null)) {
            System.err.println(
                "usage: fastSimRun -Pscenario=<name> [-Ppeers=N] (-Pseed=S | -Pseeds=A..B) [-PdurationMs=D] " +
                    "[-Pradio=${FastRadioChoice.NAMES.joinToString("|")}] [-Pout=dir] " +
                    "[-Prouting=${RoutingOptions.FLAGS.keys.joinToString(",")}]\n" +
                    "scenarios: ${FastSimScenarios.names.joinToString()}",
            )
            exitProcess(2)
        }
        val peers = args["peers"]?.toInt()
        val durationMs = args["durationMs"]?.toLong()
        val radio = args["radio"] ?: FastRadioChoice.IDEAL.cliName
        val routing = RoutingOptions.parse(args["routing"])

        val ok = if (seedsStr != null) {
            val range = SimRunner.parseSeeds(seedsStr)
            val outcomes = range.map { seed ->
                run(scenario, seed, peers, durationMs, radio, routing).also { outcome ->
                    println(outcome.summary())
                    if (!outcome.passed || scenario.startsWith("stands-to-pit")) writeJson(outDir, outcome)
                }
            }
            val passedCount = outcomes.count { it.passed }
            val totalWallMs = outcomes.sumOf { it.wallMs }
            println("FAST SWEEP ${if (passedCount == outcomes.size) "PASS" else "FAIL"}: $passedCount/${outcomes.size} seeds passed (totalWallMs=$totalWallMs)")
            passedCount == outcomes.size
        } else {
            val outcome = run(scenario, seedStr!!.toLong(), peers, durationMs, radio, routing)
            println(outcome.summary())
            writeJson(outDir, outcome)
            outcome.passed
        }
        exitProcess(if (ok) 0 else 1)
    }
}
