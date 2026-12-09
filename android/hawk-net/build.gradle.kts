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
        // Large-N simulator runs (MeshSimLargeTest) only run with -Phawknet.sim.large=true.
        test.systemProperty("hawknet.sim.large", providers.gradleProperty("hawknet.sim.large").getOrElse("false"))
        test.maxHeapSize = "4g"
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
