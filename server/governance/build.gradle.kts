// server/governance: reports, blocks, bans, disposition states. Bidirectional for all subject pairs.
dependencies {
    api(project(":contracts"))
    implementation(project(":server:core"))

    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.datetime)

    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotest.assertions.core)
    testImplementation(libs.kotlinx.coroutines.test)
}
