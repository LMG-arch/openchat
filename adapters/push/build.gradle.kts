// adapters/push: pluggable push adapters (FCM / CN vendors). Unconfigured = core chat unaffected.
dependencies {
    api(project(":contracts"))

    implementation(libs.kotlinx.coroutines.core)

    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotest.assertions.core)
}
