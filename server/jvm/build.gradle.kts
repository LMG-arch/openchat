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
    implementation(project(":server:backup"))

    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.netty)
    implementation(libs.ktor.server.websockets)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.logback.classic)

    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotest.assertions.core)
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.ktor.client.websockets)
    // ktor-server-test-host 传递引入另一套 junit-platform 版本；对齐到工程锁定版本，
    // 避免 OutputDirectoryProvider not available（unaligned junit-platform-engine/launcher）
    testImplementation(platform("org.junit:junit-bom:5.13.4"))
    testRuntimeOnly(libs.junit.platform.launcher)
}

// T-P1-10: 统一 Web 平台静态资源由本服务器 classpath 提供（判据：静态资源由本服务器提供）。
// web/console 的 Vite 构建产物输出到 web/console/dist（不入库，.gitignore 已覆盖）；
// 打包前由 syncWebConsole 拷入 build/web-console/console 并挂为 main resources，
// 使资源位于 classpath「console」包下，经 ConsoleRoutes 在 /console 服务。
// 未执行 vite build 时该目录缺失，syncWebConsole 以 onlyIf 跳过，不影响 JVM 构建与测试（测试用夹具）。
val syncWebConsole = tasks.register<Sync>("syncWebConsole") {
    from(rootProject.file("web/console/dist"))
    into(layout.buildDirectory.dir("web-console/console"))
    onlyIf { rootProject.file("web/console/dist").exists() }
}
sourceSets.main {
    resources.srcDir(layout.buildDirectory.dir("web-console"))
}
tasks.named("processResources") {
    dependsOn(syncWebConsole)
}

// T-P2-10 AC-03：mock-agent 以「外部进程」（java -jar）参与端到端验收——真实 TCP、真实
// Webhook 投递循环、真实 WebSocket 推送，判据「不依赖 App 内部代码」。此处只是任务排序
// 依赖（先有 jar 再跑测试）与 jar 路径传递：不是 project() 依赖，不进计划书 3.3 依赖方向
// 矩阵（check-deps 只解析 project(...) 声明），mock-agent 代码不会出现在服务器任何 classpath。
tasks.test {
    dependsOn(":tools:mock-agent:jar")
    systemProperty(
        "openchat.mockagent.jar",
        rootProject.layout.projectDirectory.file("tools/mock-agent/build/libs/mock-agent.jar").asFile.absolutePath,
    )
}

// T-P7-01（AC-23）：三端部署产物。Windows / Linux / 容器三端必须跑**同一个** jar——
// 「三端相同接口与迁移版本」的前提是同一构建产物，而不是三份各自构建。
// 该 jar 是自包含 fat jar（运行时依赖全部解包），入口 openchat.server.MainKt，
// 固定文件名 openchat-server.jar（部署脚本、Dockerfile、systemd unit 都按此名引用）。
tasks.jar {
    archiveFileName.set("openchat-server.jar")
    manifest {
        attributes["Main-Class"] = "openchat.server.MainKt"
    }
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    from(configurations.runtimeClasspath.get().map { if (it.isDirectory) it else zipTree(it) })
    exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "META-INF/INDEX.LIST")
    exclude("module-info.class", "META-INF/versions/**/module-info.class")
}

// 防止自包含可执行 fat jar（openchat-*-server.jar）在编译类路径中遮蔽独立 kotlinx-serialization-core 的清单版本元数据
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    libraries.setFrom(libraries.filter { !(it.name.startsWith("openchat-") && it.name.endsWith("-server.jar")) })
}
