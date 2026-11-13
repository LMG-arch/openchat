// api/agent: /api/agent/v1, /ws/agent/v1, webhook delivery, credential binding,
// source tagging, resource protection. Shares domain services with api/app.
dependencies {
    api(project(":contracts"))
    implementation(project(":server:core"))
    implementation(project(":server:registration"))

    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.websockets)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.ktor.client.core)
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotest.assertions.core)
}
