// server/jvm: Windows/Linux Ktor bootstrap, configuration, container entry point.
dependencies {
    implementation(project(":contracts"))
    implementation(project(":server:core"))
    implementation(project(":server:registration"))
    implementation(project(":server:group"))
    implementation(project(":server:governance"))
    implementation(project(":server:persistence-sqlite"))
    implementation(project(":api:app"))
    implementation(project(":api:agent"))
    implementation(project(":api:admin"))
    implementation(project(":relay:server"))
    implementation(project(":adapters:push"))
    implementation(project(":adapters:media-asr"))

    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.netty)
    implementation(libs.ktor.server.websockets)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.logback.classic)

    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotest.assertions.core)
}
