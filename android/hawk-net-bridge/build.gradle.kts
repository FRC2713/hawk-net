plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    `maven-publish`
}

// compileSdk, minSdk, JVM target and publishing are shared from the root build.gradle.kts.
android {
    namespace = "org.frc2713.hawknet.bridge"
}

dependencies {
    api(project(":hawk-net"))
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
    testImplementation(libs.org.json)
}
