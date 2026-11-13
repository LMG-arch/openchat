// server/core: domain services shared by every interface layer.
// Depends on contracts and persistence-sqlite (direction: api-* -> core -> persistence). Plan 3.3.
dependencies {
    api(project(":contracts"))
    implementation(project(":server:persistence-sqlite"))

    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.datetime)

    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotest.assertions.core)
    testImplementation(libs.kotlinx.coroutines.test)
    testRuntimeOnly(libs.junit.platform.launcher)
}
