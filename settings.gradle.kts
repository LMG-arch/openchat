// openchat multi-module build.
// Module layout mirrors the plan (plan v1.0.2 section 3.3 / spec appendix B).
// Dependency direction (only legal path):
//   client / api-* / web-console -> server-core -> persistence / media / external adapters
// Android modules are included only when an Android SDK is configured, so the
// JVM + contracts + tooling pipeline stays runnable on Windows/Linux without it.

// Repositories: regional mirrors first (fast on this network), official sources
// as fallback. Same artifact sets; nothing is resolved outside these.
pluginManagement {
    repositories {
        maven { url = uri("https://maven.aliyun.com/repository/gradle-plugin") }
        maven { url = uri("https://maven.aliyun.com/repository/public") }
        maven { url = uri("https://maven.aliyun.com/repository/google") }
        gradlePluginPortal()
        mavenCentral()
        google()
    }
}

dependencyResolutionManagement {
    repositories {
        maven { url = uri("https://maven.aliyun.com/repository/public") }
        maven { url = uri("https://maven.aliyun.com/repository/google") }
        mavenCentral()
        google()
    }
}

rootProject.name = "openchat"

include(
    ":contracts",
    ":server:core",
    ":server:registration",
    ":server:group",
    ":server:governance",
    ":server:persistence-sqlite",
    ":server:backup",
    ":server:jvm",
    ":api:app",
    ":api:agent",
    ":api:admin",
    ":relay:client",
    ":relay:server",
    ":adapters:push",
    ":adapters:media-asr",
    ":tools:mock-agent",
)

fun hasAndroidSdk(): Boolean {
    val env = System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT")
    if (!env.isNullOrBlank()) return true
    // settings scripts have no `rootProject`; resolve against the settings dir.
    val localProps = file("local.properties")
    if (localProps.exists()) {
        val line = localProps.readLines().firstOrNull { it.trimStart().startsWith("sdk.dir=") }
        if (line != null && line.substringAfter("sdk.dir=").isNotBlank()) return true
    }
    return false
}

if (hasAndroidSdk()) {
    include(":server:android", ":client:android", ":app:android")
    logger.lifecycle("Android SDK detected: including :server:android, :client:android and :app:android")
} else {
    logger.lifecycle("Android SDK not configured: :server:android, :client:android and :app:android are excluded (JVM pipeline only)")
}
