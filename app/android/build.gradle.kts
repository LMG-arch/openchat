// app/android: the single APK (spec C34). Packages the Compose client library together
// with the phone-server library and its foreground service; the run mode decides at
// runtime what actually starts. This is the only module allowed to see both sides
// (plan v1.0.2 section 3.3 dependency matrix).
// Built only when an Android SDK is configured (see settings.gradle.kts).
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "openchat.app.android"
    compileSdk = 36
    // Pin to the installed build-tools so AGP does not try to auto-download its
    // default (35.0.0) on offline / restricted networks.
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "chat.openchat.app"
        minSdk = 26   // spec: minimum Android 8.0 (API 26)
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.all {
            it.useJUnitPlatform()
        }
    }

    // Single APK merges the embedded Ktor/Netty server (spec C34). Netty jars each ship
    // META-INF/INDEX.LIST, which is a JAR index and is meaningless once merged.
    packaging {
        resources {
            excludes += "META-INF/INDEX.LIST"
            excludes += "META-INF/io.netty.versions.properties"
            excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":client:android"))
    implementation(project(":server:android"))
    // D-A-483: AndroidModeRuntime bridges the service's StateFlow fact into ModeRuntime.
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testImplementation(libs.kotest.assertions.core)
    testImplementation(libs.kotlinx.coroutines.core)
    // Loopback acceptance test drives the real client API, whose Ktor client
    // dependencies are `implementation` in :client:android and therefore not
    // exposed transitively to this module's test compile classpath.
    testImplementation(libs.ktor.client.core)
    testImplementation(libs.ktor.client.cio)
    // Real Ktor Netty engine for the combined-mode loopback acceptance test.
    testImplementation(libs.ktor.server.netty)
}
