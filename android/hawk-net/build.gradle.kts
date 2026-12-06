plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.ksp)
    `maven-publish`
}

// compileSdk, minSdk, JVM target and publishing are shared from the root build.gradle.kts.
android {
    namespace = "org.frc2713.hawknet"

    // ConformanceVectorsTest checks this library against the language-neutral vectors in ../conformance.
    testOptions.unitTests.all { test ->
        val vectorsDir = rootProject.file("../conformance/vectors")
        test.inputs.dir(vectorsDir).withPropertyName("conformanceVectors")
        test.systemProperty("hawknet.conformanceDir", vectorsDir.absolutePath)
    }
}

dependencies {
    implementation(libs.bundles.room)
    ksp(libs.androidx.room.compiler)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
    testImplementation(libs.org.json)
}
