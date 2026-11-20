// client/android: Compose UI, local cache, sync, recording, navigation, theme.
// Built only when an Android SDK is configured (see settings.gradle.kts).
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.compose.compiler)
}

android {
    namespace = "openchat.client.android"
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

    buildFeatures {
        compose = true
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
    implementation(project(":contracts"))
    // Single APK (spec C34): the phone-server library and its foreground service are
    // merged into the client APK; the run mode decides at runtime what actually starts.
    implementation(project(":server:android"))

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)

    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.cio)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)

    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testImplementation(libs.kotest.assertions.core)
    testImplementation(libs.kotlinx.coroutines.test)
    // Real Ktor Netty engine for the combined-mode loopback acceptance test.
    testImplementation(libs.ktor.server.netty)
}
