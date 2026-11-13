// contracts: DTO, event envelope, error codes, API version, compatibility constants.
// Must not depend on any business module (plan 3.3).
dependencies {
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.datetime)

    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotest.assertions.core)
}
