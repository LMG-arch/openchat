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
val syncWebConsole = tasks.register<Copy>("syncWebConsole") {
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
