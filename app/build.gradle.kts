import java.util.Properties

// The number of commits, so that every change makes a newer version.
// -PbuildNumber pretends to be an older one, to try the update notice.
val build = providers.gradleProperty("buildNumber").map { it.toInt() }.orNull
    ?: providers.exec { commandLine("git", "rev-list", "--count", "HEAD") }
        .standardOutput.asText.map { it.trim().toInt() }.getOrElse(1)

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "app.archivist"
    compileSdk { version = release(37) { minorApiLevel = 1 } }

    defaultConfig {
        applicationId = "app.archivist"
        // -PidSuffix=.check builds a separate copy, to test on a real phone without touching the installed app.
        applicationIdSuffix = providers.gradleProperty("idSuffix").orNull
        minSdk = 30
        targetSdk = 37
        versionCode = build
        versionName = "0.1.$build"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        externalNativeBuild { cmake { arguments += "-DANDROID_STL=c++_static" } }
    }
    ndkVersion = "29.0.14206865"
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.6"
        }
    }
    // The key that signs the version people install, and its password, live outside this repository.
    // A copy of the project elsewhere signs with that computer's own key instead.
    val keys = File(System.getProperty("user.home"), "Archivist signing key")
    val secrets = File(keys, "signing.properties")
    if (secrets.exists()) {
        val named = Properties().apply { secrets.inputStream().use(::load) }
        signingConfigs.create("release") {
            storeFile = File(keys, "archivist.jks")
            storePassword = named.getProperty("storePassword")
            keyAlias = named.getProperty("keyAlias")
            keyPassword = named.getProperty("keyPassword")
        }
    }
    buildTypes {
        release { signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug") }
    }
    buildFeatures { compose = true; buildConfig = true }
    // Media3 marks its editing tools "unstable": they may change between versions. The tests catch that.
    lint { disable += "UnsafeOptInUsageError" }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// Only Google's own libraries (plus JUnit for tests), so updates are version bumps.
dependencies {
    val media3 = "1.11.2"
    implementation("androidx.media3:media3-transformer:$media3")
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-ui:$media3")
    implementation("androidx.media3:media3-effect:$media3")
    implementation("androidx.media3:media3-muxer:$media3")
    implementation("androidx.media3:media3-container:$media3")
    implementation("androidx.work:work-runtime:2.12.0")

    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.core:core:1.20.0")

    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test:rules:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
}
