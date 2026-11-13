// tools/mock-agent: standalone simulated agent. Connects ONLY through the open
// HTTP/WS interface - no build dependency on server internals (plan 3.3).
dependencies {
    implementation(project(":contracts"))

    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.cio)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotest.assertions.core)
}
