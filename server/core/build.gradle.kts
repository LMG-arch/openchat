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

    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotest.assertions.core)
    testImplementation(libs.kotlinx.coroutines.test)
    testRuntimeOnly(libs.junit.platform.launcher)
}
