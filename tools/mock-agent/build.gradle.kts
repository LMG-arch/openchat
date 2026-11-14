// tools/mock-agent: standalone simulated agent. Connects ONLY through the open
// HTTP/WS interface - no build dependency on server internals (plan 3.3).
// T-P2-10: receives events over Webhook (HTTPS callback) and/or WebSocket, replies
// via REST /api/agent/v1 - the external text loop of AC-03.
dependencies {
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.cio)
    implementation(libs.ktor.client.websockets)

    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotest.assertions.core)
    testRuntimeOnly(libs.junit.platform.launcher)
}

// T-P2-10 AC-03: the E2E acceptance drives the mock agent as a real external
// process (java -jar). The jar is a self-contained fat jar with a fixed name
// (server-jvm tests locate it via the openchat.mockagent.jar system property;
// the task-ordering dependsOn there is NOT a project() dependency and does not
// touch the plan-3.3 direction matrix - mock-agent code never lands on the
// server classpath).
tasks.jar {
    archiveFileName.set("mock-agent.jar")
    manifest {
        attributes["Main-Class"] = "openchat.mockagent.MainKt"
    }
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    from(configurations.runtimeClasspath.get().map { if (it.isDirectory) it else zipTree(it) })
    exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "META-INF/INDEX.LIST")
    exclude("module-info.class", "META-INF/versions/**/module-info.class")
}
