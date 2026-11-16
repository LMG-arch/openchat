// relay/server: self-hostable public relay. TLS passthrough only - no plaintext reading (H13).
dependencies {
    api(project(":contracts"))

    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.netty)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(project(":relay:client"))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotest.assertions.core)
    testImplementation(platform("org.junit:junit-bom:5.13.4"))
    testRuntimeOnly(libs.junit.platform.launcher)
}
