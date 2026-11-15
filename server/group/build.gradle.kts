// server/group: groups, membership, roles, group message ordering.
// Reuses the shared Message domain service from core - no second message rule set (H09).
dependencies {
    api(project(":contracts"))
    implementation(project(":server:core"))

    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.datetime)

    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotest.assertions.core)
    testImplementation(libs.kotlinx.coroutines.test)
    testRuntimeOnly(libs.junit.platform.launcher)
}
