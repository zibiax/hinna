import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

/** local.properties for local builds, environment variables in CI (GitHub Actions secrets). */
fun prop(key: String, envKey: String, default: String? = null): String? =
    System.getenv(envKey)?.takeIf { it.isNotBlank() } ?: localProps.getProperty(key) ?: default

// CI sets these: HINNA_VERSION_CODE = run number, HINNA_VERSION_NAME = tag without the "v"
val ciVersionCode = System.getenv("HINNA_VERSION_CODE")?.toIntOrNull()
val ciVersionName = System.getenv("HINNA_VERSION_NAME")?.takeIf { it.isNotBlank() }

android {
    namespace = "se.martin.hinna"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "se.martin.hinna"
        minSdk = 26
        targetSdk = 36
        versionCode = ciVersionCode ?: 1
        versionName = ciVersionName ?: "0.1.0"
        // Only the backend URL and its app token live in the APK. Trafiklab keys stay on the server.
        buildConfigField("String", "BACKEND_URL", "\"${prop("hinna.backendUrl", "HINNA_BACKEND_URL", "http://127.0.0.1:8090")}\"")
        buildConfigField("String", "APP_TOKEN", "\"${prop("hinna.appToken", "HINNA_APP_TOKEN", "")}\"")
    }

    // Release key: a keystore file plus passwords, from local.properties or CI env. Without one,
    // release builds fall back to the debug key (installable, but not upgradable from CI builds).
    val keystore = prop("hinna.keystore", "HINNA_KEYSTORE")?.let { rootProject.file(it) }?.takeIf { it.exists() }
    signingConfigs {
        if (keystore != null) create("release") {
            storeFile = keystore
            storePassword = prop("hinna.keystorePassword", "HINNA_KEYSTORE_PASSWORD")
            keyAlias = prop("hinna.keyAlias", "HINNA_KEY_ALIAS", "hinna")
            keyPassword = prop("hinna.keyPassword", "HINNA_KEY_PASSWORD") ?: storePassword
        }
    }

    buildTypes {
        debug {
            // Dev builds install next to the release app instead of replacing it
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging {
        resources.excludes += setOf("/META-INF/{AL2.0,LGPL2.1}", "META-INF/INDEX.LIST", "META-INF/io.netty.versions.properties")
    }
}

kotlin {
    jvmToolchain(17)
}

// Hard requirement: no Google Play Services / Firebase (GrapheneOS without sandboxed Play).
configurations.all {
    exclude(group = "com.google.android.gms")
    exclude(group = "com.google.firebase")
}

val checkNoGms by tasks.registering {
    doLast {
        val bad = configurations.getByName("releaseRuntimeClasspath").resolvedConfiguration
            .resolvedArtifacts.map { it.moduleVersion.id.group }
            .filter { it.startsWith("com.google.android.gms") || it.startsWith("com.google.firebase") }
        check(bad.isEmpty()) { "Google Play Services / Firebase found: $bad" }
    }
}
tasks.named("preBuild") { dependsOn(checkNoGms) }

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2025.07.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("androidx.core:core-ktx:1.16.0")               // LocationManagerCompat
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.2")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.2")
    implementation("androidx.navigation:navigation-compose:2.9.3")
    implementation("androidx.datastore:datastore-preferences:1.1.7")

    implementation("org.maplibre.gl:android-sdk:11.11.0")

    implementation("io.ktor:ktor-client-okhttp:3.2.3")
    implementation("io.ktor:ktor-client-content-negotiation:3.2.3")
    implementation("io.ktor:ktor-serialization-kotlinx-json:3.2.3")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")

    implementation("androidx.glance:glance-appwidget:1.1.1")
    implementation("androidx.glance:glance-material3:1.1.1")
    implementation("androidx.work:work-runtime-ktx:2.10.3")
}
