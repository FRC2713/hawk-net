import com.android.build.api.dsl.CommonExtension
import com.android.build.gradle.LibraryExtension
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinAndroidProjectExtension

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.ksp) apply false
}

// JitPack passes -Pgroup/-Pversion or exports GROUP/VERSION env vars; local builds fall back to defaults.
val publishGroup = providers.gradleProperty("group").orNull?.takeIf { it.isNotBlank() }
    ?: providers.environmentVariable("GROUP").orNull?.takeIf { it.isNotBlank() }
    ?: "com.github.FRC2713.hawk-net"
val publishVersion = providers.gradleProperty("version").orNull
    ?.takeIf { it != "unspecified" && it.isNotBlank() }
    ?: providers.environmentVariable("VERSION").orNull
        ?.takeIf { it != "unspecified" && it.isNotBlank() }
    ?: "1.0.0-alpha.3"

subprojects {
    plugins.withId("org.jetbrains.kotlin.android") {
        extensions.configure<KotlinAndroidProjectExtension> {
            compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
        }
    }

    // Shared config for every Android module, apps and libraries. A module can override it, as :relay does compileSdk.
    plugins.withId("com.android.base") {
        extensions.configure<CommonExtension<*, *, *, *, *, *>>("android") {
            compileSdk = 35
            defaultConfig {
                minSdk = 31
                testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
            }
            compileOptions {
                sourceCompatibility = JavaVersion.VERSION_17
                targetCompatibility = JavaVersion.VERSION_17
            }
        }
    }

    // Shared config for the published HawkNet libraries (:hawk-net, :hawk-net-ui, :hawk-net-bridge).
    plugins.withId("com.android.library") {
        extensions.configure<LibraryExtension> {
            defaultConfig { consumerProguardFiles("consumer-rules.pro") }
            publishing {
                singleVariant("release") { withSourcesJar() }
            }
        }
    }

    plugins.withId("maven-publish") {
        group = publishGroup
        version = publishVersion
        afterEvaluate {
            extensions.configure<PublishingExtension> {
                publications {
                    create<MavenPublication>("release") {
                        from(components["release"])
                        groupId = publishGroup
                        artifactId = project.name
                        version = publishVersion
                    }
                }
            }
        }
    }
}
