package org.frc2713.hawknet.sim

import org.json.JSONObject
import java.io.File
import kotlin.system.exitProcess

/**
 * Builds the self-contained, offline HTML propagation report (#88) from one run's metrics JSON, or from two runs
 * of the same scenario and seed in compare mode. The page embeds the JSON and its own script and styles
 * (`src/test/resources/sim-report.html`); it fetches nothing.
 *
 * `./gradlew :hawk-net:simReport -Pin=<run.json> [-Pbaseline=<run.json>] [-Pout=<report.html>]`
 */
internal object SimReport {
    private const val DATA_MARKER = "<!--RUN-DATA-->"

    /** [run] is the run under test; [baseline] (compare mode) is what it is compared against, shown first. */
    fun render(run: String, baseline: String? = null): String {
        val a = JSONObject(run).getJSONObject("run")
        if (baseline != null) {
            val b = JSONObject(baseline).getJSONObject("run")
            for (key in listOf("scenario", "seed", "peers")) {
                require(a.opt(key)?.toString() == b.opt(key)?.toString()) {
                    "compare mode needs runs of the same scenario, seed and Peer count: $key is ${b.opt(key)} in the baseline and ${a.opt(key)} in the run"
                }
            }
        }
        val template = checkNotNull(SimReport::class.java.getResource("/sim-report.html")) { "sim-report.html missing" }.readText()
        val data = buildString {
            if (baseline != null) append(embed("run-a", baseline)).append('\n')
            append(embed(if (baseline != null) "run-b" else "run-a", run))
        }
        return template.replace(DATA_MARKER, data)
    }

    /** Embeds [json] compactly as an inert data block; `</` is escaped so the JSON cannot close the script element. */
    private fun embed(id: String, json: String) =
        """<script type="application/json" id="$id">${JSONObject(json).toString().replace("</", "<\\/")}</script>"""

    @JvmStatic
    fun main(argv: Array<String>) {
        val args = SimRunner.parseArgs(argv.toList())
        val input = args["in"]
        if (input == null) {
            System.err.println("usage: simReport -Pin=<run.json> [-Pbaseline=<run.json>] [-Pout=<report.html>]")
            exitProcess(2)
        }
        val html = runCatching {
            render(File(input).readText(), args["baseline"]?.let { File(it).readText() })
        }.getOrElse {
            System.err.println(it.message)
            exitProcess(2)
        }
        val out = File(args["out"] ?: input.removeSuffix(".json") + ".html")
        out.parentFile?.mkdirs()
        out.writeText(html)
        println("report: ${out.absolutePath}")
    }
}
