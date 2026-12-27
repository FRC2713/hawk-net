plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

// compileSdk, minSdk and JVM target are shared from the root build.gradle.kts.
android {
    namespace = "org.frc2713.scouting"

    defaultConfig {
        applicationId = "org.frc2713.scouting"
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0-poc"
    }

    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(project(":hawk-net"))
    implementation(project(":hawk-net-ui"))

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.bundles.compose.ui)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.android)
}
