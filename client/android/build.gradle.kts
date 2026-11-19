// client/android: Compose UI, local cache, sync, recording, navigation, theme.
// Built only when an Android SDK is configured (see settings.gradle.kts).
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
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
}

dependencies {
    implementation(project(":contracts"))

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
}
