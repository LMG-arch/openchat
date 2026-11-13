// server/persistence-sqlite: migrations, transactions, WAL, backup-consistent snapshots.
// One migration version line shared by Android and JVM.
dependencies {
    api(project(":contracts"))
    implementation(libs.sqlite.jdbc)

    implementation(libs.kotlinx.coroutines.core)

    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotest.assertions.core)
    testRuntimeOnly(libs.junit.platform.launcher)
}
