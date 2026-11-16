package openchat.persistence

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.equals.shouldBeEqual
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldMatch
import openchat.contracts.error.OchErrorCode
import org.junit.jupiter.api.Test

/** 迁移注册表守卫：清单哈希比对、版本连续性、缺失文件（R30 / R81 的守卫失效用例）。 */
class MigrationRegistryTest {

    @Test
    fun `embedded registry holds thirty-five contiguous migrations with hex checksums`() {
        val registry = MigrationRegistry.embedded()
        registry.migrations shouldHaveSize 37
        registry.latestVersion shouldBeEqual 37
        registry.migrations.forEachIndexed { index, migration ->
            migration.version shouldBeEqual index + 1
            migration.checksum shouldMatch Regex("^[0-9a-f]{64}$")
            // 每个迁移必须是**真实的结构变更**（空迁移 / 仅注释的迁移不得混入注册表）。
            // 允许的形态：建表、改表、建索引（含部分唯一索引，M035 / M036；M037 为表重建）、删索引（配套重建）。
            listOf("CREATE TABLE", "ALTER TABLE", "CREATE UNIQUE INDEX", "CREATE INDEX", "DROP INDEX")
                .any { it in migration.sql } shouldBeEqual true
        }
    }

    @Test
    fun `sha256 helper produces the standard test vector`() {
        MigrationRegistry.sha256Hex("abc".toByteArray(Charsets.UTF_8)) shouldBeEqual
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    }

    @Test
    fun `tampered manifest checksum is rejected as modified published migration`() {
        // 守卫失效用例：登记值与文件内容不一致时必须拒绝，不能静默放行
        val failure = shouldThrow<PersistenceException> {
            MigrationRegistry.fromManifestText("M001_server_identity.sql ${"0".repeat(64)}") { _ ->
                "CREATE TABLE server_identity (id INTEGER PRIMARY KEY)"
            }
        }
        failure.errorCode shouldBeEqual OchErrorCode.OCH_7002
        failure.message!! shouldContain "已发布迁移被修改"
    }

    @Test
    fun `manifest entry without a checksum column is rejected`() {
        shouldThrow<PersistenceException> {
            MigrationRegistry.fromManifestText("M001_server_identity.sql") { _ -> "CREATE TABLE t (id INTEGER)" }
        }.message!! shouldContain "格式非法"
    }

    @Test
    fun `manifest entry for missing migration file is rejected`() {
        shouldThrow<PersistenceException> {
            MigrationRegistry.fromManifestText("M001_server_identity.sql ${"a".repeat(64)}") { _ ->
                throw java.io.IOException("missing")
            }
        }.message!! shouldContain "迁移文件缺失"
    }

    @Test
    fun `version gap in registry is rejected`() {
        val m1 = Migration(1, "M001_ok", "M001_ok.sql", "CREATE TABLE t (id INTEGER)", "b".repeat(64))
        val m3 = Migration(3, "M003_gap", "M003_gap.sql", "CREATE TABLE t2 (id INTEGER)", "c".repeat(64))
        shouldThrow<PersistenceException> {
            MigrationRegistry.ofMigrations(listOf(m1, m3))
        }.message!! shouldContain "连续无缺口"
    }

    @Test
    fun `non migration file name in manifest is rejected`() {
        shouldThrow<PersistenceException> {
            MigrationRegistry.fromManifestText("V001_renamed.sql ${"a".repeat(64)}") { _ -> "CREATE TABLE t (id INTEGER)" }
        }.message!! shouldContain "文件名不符合"
    }
}
