// Root build: shared conventions only. No business logic at this level.
plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    // Android plugins are declared here (apply false) so their versions are on the
    // root buildscript classpath. Without this, an Android subproject requesting the
    // same plugin id with a version from the catalog fails with "already on the
    // classpath with an unknown version" (kotlin-gradle-plugin is shared by the JVM
    // and Android plugin markers). Declare once at root, apply in the subprojects.
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.compose.compiler) apply false
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
}

// Android modules use the Android plugins instead of the JVM convention.
val androidModules = setOf(":server:android", ":client:android", ":app:android")

subprojects {
    if (path in androidModules) {
        return@subprojects
    }
    apply(plugin = "org.jetbrains.kotlin.jvm")
    apply(plugin = "org.jetbrains.kotlin.plugin.serialization")

    the<JavaPluginExtension>().toolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }

    tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
        compilerOptions {
            freeCompilerArgs.add("-Xjsr305=strict")
        }
    }

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        testLogging {
            events("passed", "failed", "skipped")
        }
    }
}
