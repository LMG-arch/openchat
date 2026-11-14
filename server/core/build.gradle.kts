// server/core: domain services shared by every interface layer.
// Depends on contracts and persistence-sqlite (direction: api-* -> core -> persistence). Plan 3.3.
// persistence-sqlite is exposed as api: downstream domain modules (server/registration,
// server/group, ...) are DB-backed domain services too (plan 3.3), and the dependency
// matrix only allows them to depend on core, so they reach SqliteDatabase / UtcClock
// through this transitive api surface.
dependencies {
    api(project(":contracts"))
    api(project(":server:persistence-sqlite"))

    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.datetime)
    implementation(libs.kotlinx.serialization.json)

    // 语音转写适配器 SPI（T-P3-04 / 计划书 3.3 合法路径 core → 外部适配器；D-A-064）。
    // media-asr 只依赖 contracts，方向无环。
    implementation(project(":adapters:media-asr"))

    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotest.assertions.core)
    testImplementation(libs.kotlinx.coroutines.test)
    testRuntimeOnly(libs.junit.platform.launcher)
}
