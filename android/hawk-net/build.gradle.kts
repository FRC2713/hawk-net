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
// -Pout=<dir for metrics JSON> (default build/sim). See docs/simulation.md.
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
    val simArgs = listOf("scenario", "peers", "seed", "seeds", "durationMs", "radio", "faults", "out")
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
    val simArgs = listOf("scenario", "peers", "seed", "seeds", "durationMs", "radio", "out")
        .mapNotNull { name -> providers.gradleProperty(name).orNull?.let { "-P$name=$it" } }
    args(simArgs)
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
