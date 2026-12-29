plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.ksp)
    `maven-publish`
}

// compileSdk, minSdk, JVM target and publishing are shared from the root build.gradle.kts.
android {
    namespace = "org.frc2713.hawknet"

    sourceSets {
        getByName("androidTest").assets.srcDir("$projectDir/schemas")
    }

    // ConformanceVectorsTest checks this library against the language-neutral vectors in ../conformance.
    testOptions.unitTests.all { test ->
        val vectorsDir = rootProject.file("../conformance/vectors")
        test.inputs.dir(vectorsDir).withPropertyName("conformanceVectors")
        test.systemProperty("hawknet.conformanceDir", vectorsDir.absolutePath)
        // Large-N simulator runs (MeshSimLargeTest, VenueScenariosLargeTest) only run with -Phawknet.sim.large=true.
        val simLarge = providers.gradleProperty("hawknet.sim.large").getOrElse("false")
        test.systemProperty("hawknet.sim.large", simLarge)
        // Hundreds to thousands of simulated Peers each hold a full MeshEngine and store; only those runs need the big heap.
        if (simLarge == "true") {
            test.maxHeapSize = "4g"
        } else {
            test.maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceAtLeast(1)
        }
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    implementation(libs.bundles.room)
    ksp(libs.androidx.room.compiler)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
    testImplementation(libs.org.json)
    testImplementation(libs.kotlinx.coroutines.test)

    androidTestImplementation(libs.androidx.room.testing)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
}

/** Registers a Mesh simulator program from the unit test classes. Each `-P<arg>` given to Gradle is passed on to it. */
fun simTask(name: String, main: String, description: String, heap: String? = null, args: List<String> = emptyList()) =
    tasks.register<JavaExec>(name) {
        group = "verification"
        this.description = description
        dependsOn("compileDebugUnitTestKotlin", "compileDebugUnitTestJavaWithJavac", "processDebugUnitTestJavaRes")
        // AGP registers testDebugUnitTest late, so resolve its classpath lazily.
        val unitTest = tasks.withType<Test>().matching { it.name == "testDebugUnitTest" }
        classpath = files(provider { unitTest.map { it.testClassesDirs + it.classpath } })
        mainClass.set("org.frc2713.hawknet.sim.$main")
        heap?.let { maxHeapSize = it }
        workingDir = projectDir
        args(args.mapNotNull { arg -> providers.gradleProperty(arg).orNull?.let { "-P$arg=$it" } })
    }

// The simulator tasks run outside the default test task. See docs/simulation.md.

// ./gradlew :hawk-net:simRun -Pscenario=fully-connected -Ppeers=100 -Pseed=1
// ./gradlew :hawk-net:simRun -Pscenario=fully-connected -Pseeds=1..100
// Optional: -PdurationMs=<virtual ms>, -Pradio=ideal|dense, -Pfaults=true (the scenario's default seeded faults),
// -Ptrace=false (leave out routingTrace), -Pjson=all (a sweep writes every seed's JSON, not only failures),
// -Pout=<dir for metrics JSON> (default build/sim), -Prouting=<experimental routing options, comma-separated> (#76).
simTask(
    "simRun",
    "SimRunner",
    "Runs a registered Mesh simulator scenario (or a seed sweep) with metrics and invariant checks.",
    heap = "6g", // 1,000-Peer runs hold a MeshEngine and store per Peer.
    args = listOf("scenario", "peers", "seed", "seeds", "durationMs", "radio", "faults", "trace", "json", "out", "routing"),
)

// Runs the real routing and Relay Buffer rules without AES-GCM, DEFLATE/GZIP, wire chunking or coroutines.
// ./gradlew :hawk-net:fastSimRun -Pscenario=fully-connected -Ppeers=1000 -Pseed=1 -PdurationMs=60000
// ./gradlew :hawk-net:fastSimRun -Pscenario=dense-crowd-routing -Ppeers=1000 -Pseeds=1..20 -Pradio=dense
simTask(
    "fastSimRun",
    "fast.FastSimRunner",
    "Runs the fast propagation simulator (no crypto/compression/framing/coroutines) for rapid algorithm iteration.",
    heap = "4g",
    args = listOf("scenario", "peers", "seed", "seeds", "durationMs", "radio", "out", "routing"),
)

// Paths are relative to android/hawk-net. Compare mode refuses runs whose scenario, seed or Peer count differ (#88).
// ./gradlew :hawk-net:simReport -Pin=build/sim/<run>.json [-Pbaseline=<baseline run>.json] [-Pout=<report>.html]
simTask(
    "simReport",
    "SimReport",
    "Builds the offline HTML propagation report from one simRun metrics JSON, or two in compare mode.",
    args = listOf("in", "baseline", "out"),
)

// Place Peers, draw the paths people walk, watch Records spread.
// ./gradlew :hawk-net:simStudio [-Pport=2713]     then open http://localhost:2713
simTask(
    "simStudio",
    "studio.StudioServer",
    "Serves Sim Studio, the interactive Mesh simulator web app, on localhost until stopped.",
    heap = "8g",
    args = listOf("port"),
)

simTask("walkerCoverage", "WalkerCoverage", "Compare ideal time-ordered walker coverage over 20 paired stands-to-pit seeds.")

simTask("studioBatch", "studio.StudioBatch", "Run a seeded Studio layout without a browser.", heap = "8g").configure {
    for (key in listOf("teams", "scouts", "members", "walkers", "backbones", "fields", "seed", "seconds", "layout", "output", "routing")) {
        providers.gradleProperty(key).orNull?.let { systemProperty(key, it) }
    }
}

simTask("venueReplays", "studio.VenueReplays", "Records the runs shown on the website's simulator page.", heap = "4g", args = listOf("out"))
