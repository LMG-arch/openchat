// relay/client: server-side tunnel client. End-to-end TLS passthrough; the relay
// never sees business plaintext (H13). Server identity is independent of relay address.
dependencies {
    api(project(":contracts"))

    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.cio)
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotest.assertions.core)
    testImplementation(platform("org.junit:junit-bom:5.13.4"))
    testRuntimeOnly(libs.junit.platform.launcher)
}
