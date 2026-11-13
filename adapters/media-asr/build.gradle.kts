// adapters/media-asr: media processing and transcription adapters.
// Local mock transcription adapter supports full development and testing.
dependencies {
    api(project(":contracts"))

    implementation(libs.kotlinx.coroutines.core)

    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotest.assertions.core)
}
