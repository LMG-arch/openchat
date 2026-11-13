// api/admin: /api/admin/v1 server configuration, accounts, governance, backup, storage.
dependencies {
    api(project(":contracts"))
    implementation(project(":server:core"))
    implementation(project(":server:governance"))

    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotest.assertions.core)
}
