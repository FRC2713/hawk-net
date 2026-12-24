plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.ksp)
    `maven-publish`
}

// compileSdk, minSdk, JVM target and publishing are shared from the root build.gradle.kts.
android {
    namespace = "org.frc2713.hawknet"

    defaultConfig {
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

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
        if (simLarge == "true") test.maxHeapSize = "4g"
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

// Simulator runner (#69), outside the default test task:
//   ./gradlew :hawk-net:simRun -Pscenario=fully-connected -Ppeers=100 -Pseed=1
//   ./gradlew :hawk-net:simRun -Pscenario=fully-connected -Pseeds=1..100
// Optional: -PdurationMs=<virtual ms>, -Pradio=ideal|dense, -Pfaults=true (the scenario's default seeded faults),
// -Ptrace=false (leave out routingTrace), -Pjson=all (a sweep writes every seed's JSON, not only failures),
// -Pout=<dir for metrics JSON> (default build/sim), -Prouting=<experimental routing options, comma-separated> (#76).
// See docs/simulation.md.
tasks.register<JavaExec>("simRun") {
    group = "verification"
    description = "Runs a registered Mesh simulator scenario (or a seed sweep) with metrics and invariant checks."
    dependsOn("compileDebugUnitTestKotlin", "compileDebugUnitTestJavaWithJavac")
    // AGP registers testDebugUnitTest late, so resolve its classpath lazily.
    val unitTest = tasks.withType<Test>().matching { it.name == "testDebugUnitTest" }
    classpath = files(provider { unitTest.map { it.testClassesDirs + it.classpath } })
    mainClass.set("org.frc2713.hawknet.sim.SimRunner")
    // Large-N runs (1,000 Peers) hold a MeshEngine and store per Peer.
    maxHeapSize = "6g"
    workingDir = projectDir
    val simArgs = listOf("scenario", "peers", "seed", "seeds", "durationMs", "radio", "faults", "trace", "json", "out", "routing")
        .mapNotNull { name -> providers.gradleProperty(name).orNull?.let { "-P$name=$it" } }
    args(simArgs)
}

// Fast propagation simulator: runs real PeerTracker, ManifestReconciler, EncounterTable, SyncCandidateScorer,
// TrickleController and Relay Buffer rules without AES-GCM, DEFLATE/GZIP, wire chunking, or coroutines.
//   ./gradlew :hawk-net:fastSimRun -Pscenario=fully-connected -Ppeers=1000 -Pseed=1 -PdurationMs=60000
//   ./gradlew :hawk-net:fastSimRun -Pscenario=dense-crowd-routing -Ppeers=1000 -Pseeds=1..20 -Pradio=dense
tasks.register<JavaExec>("fastSimRun") {
    group = "verification"
    description = "Runs the fast propagation simulator (no crypto/compression/framing/coroutines) for rapid algorithm iteration."
    dependsOn("compileDebugUnitTestKotlin", "compileDebugUnitTestJavaWithJavac")
    val unitTest = tasks.withType<Test>().matching { it.name == "testDebugUnitTest" }
    classpath = files(provider { unitTest.map { it.testClassesDirs + it.classpath } })
    mainClass.set("org.frc2713.hawknet.sim.fast.FastSimRunner")
    maxHeapSize = "4g"
    workingDir = projectDir
    val simArgs = listOf("scenario", "peers", "seed", "seeds", "durationMs", "radio", "out", "routing")
        .mapNotNull { name -> providers.gradleProperty(name).orNull?.let { "-P$name=$it" } }
    args(simArgs)
}

// Offline HTML propagation report from simRun metrics JSON (#88). Paths are relative to android/hawk-net.
//   ./gradlew :hawk-net:simReport -Pin=build/sim/<run>.json [-Pbaseline=<baseline run>.json] [-Pout=<report>.html]
// Compare mode refuses runs whose scenario, seed or Peer count differ. See docs/simulation.md.
tasks.register<JavaExec>("simReport") {
    group = "verification"
    description = "Builds the offline HTML propagation report from one simRun metrics JSON, or two in compare mode."
    dependsOn("compileDebugUnitTestKotlin", "compileDebugUnitTestJavaWithJavac", "processDebugUnitTestJavaRes")
    val unitTest = tasks.withType<Test>().matching { it.name == "testDebugUnitTest" }
    classpath = files(provider { unitTest.map { it.testClassesDirs + it.classpath } })
    mainClass.set("org.frc2713.hawknet.sim.SimReport")
    workingDir = projectDir
    args(listOf("in", "baseline", "out").mapNotNull { name -> providers.gradleProperty(name).orNull?.let { "-P$name=$it" } })
}

// Interactive web app on the fast propagation simulator: place Peers, draw the paths people walk, watch Records spread.
//   ./gradlew :hawk-net:simStudio [-Pport=2713]     then open http://localhost:2713
tasks.register<JavaExec>("simStudio") {
    group = "verification"
    description = "Serves Sim Studio, the interactive Mesh simulator web app, on localhost until stopped."
    dependsOn("compileDebugUnitTestKotlin", "compileDebugUnitTestJavaWithJavac", "processDebugUnitTestJavaRes")
    val unitTest = tasks.withType<Test>().matching { it.name == "testDebugUnitTest" }
    classpath = files(provider { unitTest.map { it.testClassesDirs + it.classpath } })
    mainClass.set("org.frc2713.hawknet.sim.studio.StudioServer")
    maxHeapSize = "8g"
    workingDir = projectDir
    args(listOf("port").mapNotNull { name -> providers.gradleProperty(name).orNull?.let { "-P$name=$it" } })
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

tasks.register<JavaExec>("walkerCoverage") {
    group = "verification"
    description = "Compare ideal time-ordered walker coverage over 20 paired stands-to-pit seeds."
    dependsOn("compileDebugUnitTestKotlin", "compileDebugUnitTestJavaWithJavac")
    val unitTest = tasks.withType<Test>().matching { it.name == "testDebugUnitTest" }
    classpath = files(provider { unitTest.map { it.testClassesDirs + it.classpath } })
    mainClass.set("org.frc2713.hawknet.sim.WalkerCoverage")
}

tasks.register<JavaExec>("studioBatch") {
    group = "verification"
    description = "Run a seeded Studio layout without a browser."
    dependsOn("compileDebugUnitTestKotlin", "compileDebugUnitTestJavaWithJavac")
    val unitTest = tasks.withType<Test>().matching { it.name == "testDebugUnitTest" }
    classpath = files(provider { unitTest.map { it.testClassesDirs + it.classpath } })
    mainClass.set("org.frc2713.hawknet.sim.studio.StudioBatch")
    maxHeapSize = "8g"
    for (key in listOf("teams", "scouts", "members", "walkers", "backbones", "fields", "seed", "seconds", "layout", "output", "routing")) {
        providers.gradleProperty(key).orNull?.let { systemProperty(key, it) }
    }
}
