// api/app: /api/app/v1 controllers for the human client and web entry.
// Reuses the same domain services as api/agent - never a second rule set (H03).
dependencies {
    api(project(":contracts"))
    implementation(project(":server:core"))
    implementation(project(":server:registration"))

    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotest.assertions.core)
}
