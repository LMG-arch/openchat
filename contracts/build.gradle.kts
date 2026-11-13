// contracts: DTO, event envelope, error codes, API version, compatibility constants.
// Must not depend on any business module (plan 3.3).
//
// Kotlin DTOs under generated/kotlin are produced by `openchatctl contract generate`
// (manual 3.3: one generator produces DTOs, docs source, route list). The directory
// is read-only: regenerate instead of editing; `openchatctl contract check` enforces
// byte-reproducibility and flags hand edits as CK-02 failures.

sourceSets {
    main {
        kotlin.srcDir("generated/kotlin")
    }
}

dependencies {
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testImplementation(libs.kotest.assertions.core)
}
