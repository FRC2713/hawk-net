import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

val keystoreProperties = Properties().apply {
    // Lives in this module, not the shared android/ root: only the relay is signed.
    val file = project.file("keystore.properties")
    if (file.exists()) {
        file.inputStream().use { load(it) }
    }
}

fun signingProp(propKey: String, envKey: String): String? {
    return keystoreProperties.getProperty(propKey)?.takeIf { it.isNotBlank() }
        ?: System.getenv(envKey)?.takeIf { it.isNotBlank() }
}

val releaseStoreFilePath = signingProp("storeFile", "HAWKNET_KEYSTORE_FILE")
val releaseStorePassword = signingProp("storePassword", "HAWKNET_KEYSTORE_PASSWORD")
val releaseKeyAlias = signingProp("keyAlias", "HAWKNET_KEY_ALIAS")
val releaseKeyPassword = signingProp("keyPassword", "HAWKNET_KEY_PASSWORD")
val hasReleaseSigning = !releaseStoreFilePath.isNullOrBlank() &&
    !releaseStorePassword.isNullOrBlank() &&
    !releaseKeyAlias.isNullOrBlank() &&
    !releaseKeyPassword.isNullOrBlank()

android {
    namespace = "org.frc2713.hawknet.relay"
    compileSdk = 36

    defaultConfig {
        applicationId = "org.frc2713.hawknet.relay"
        minSdk = 31
        targetSdk = 36
        // CI passes -PrelayVersion=<x.y.z> from the relay-v* tag; versionCode is then
        // major*10000 + minor*100 + patch, which stays above the hand-set codes (<= 5).
        val tagVersion = (findProperty("relayVersion") as String?)?.takeIf { it.isNotBlank() }
        if (tagVersion != null) {
            val parts = Regex("""^(\d+)\.(\d+)\.(\d+)$""").matchEntire(tagVersion)?.destructured?.toList()
                ?: error("relayVersion must be x.y.z, got '$tagVersion'")
            val (major, minor, patch) = parts.map { it.toInt() }
            require(minor < 100 && patch < 100) { "relayVersion minor and patch must be < 100" }
            versionCode = major * 10000 + minor * 100 + patch
            versionName = tagVersion
        } else {
            versionCode = 5
            versionName = "1.0.3"
        }

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(releaseStoreFilePath!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    // Only the core library: :hawk-net-bridge merges INTERNET and :hawk-net-ui merges CAMERA.
    implementation(project(":hawk-net"))

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.bundles.compose.ui)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.kotlinx.coroutines.android)

    debugImplementation(libs.androidx.compose.ui.tooling)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
