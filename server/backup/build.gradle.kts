// server/backup: full portable backup module (spec 10.11 / T-P7-06).
// Reads a consistent DB snapshot and chunks media; depends on persistence for the
// snapshot primitive only, never on business domains (operations module).
dependencies {
    api(project(":contracts"))
    implementation(project(":server:persistence-sqlite"))

    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotest.assertions.core)
    testImplementation(platform("org.junit:junit-bom:5.13.4"))
    testRuntimeOnly(libs.junit.platform.launcher)
}
