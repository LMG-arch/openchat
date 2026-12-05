// relay/server: self-hostable public relay. TLS passthrough only - no plaintext reading (H13).
dependencies {
    api(project(":contracts"))

    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.netty)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotest.assertions.core)
    testImplementation(platform("org.junit:junit-bom:5.13.4"))
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.jar {
    archiveFileName.set("openchat-relay-server.jar")
    manifest {
        attributes["Main-Class"] = "openchat.relay.RelayMainKt"
    }
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    from(configurations.runtimeClasspath.get().map { if (it.isDirectory) it else zipTree(it) })
    exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "META-INF/INDEX.LIST")
    exclude("module-info.class", "META-INF/versions/**/module-info.class")
}
