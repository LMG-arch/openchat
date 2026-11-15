// adapters/push: pluggable push adapters (FCM / CN vendors). Unconfigured = core chat unaffected.
dependencies {
    api(project(":contracts"))

    implementation(libs.kotlinx.coroutines.core)

    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotest.assertions.core)
    // 与其它模块同一测试运行器版本（避免 OutputDirectoryProvider not available）
    testRuntimeOnly(libs.junit.platform.launcher)
}
