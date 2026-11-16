package openchat.persistence

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.equals.shouldBeEqual
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import openchat.contracts.error.OchErrorCode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * T-P0-04 引导判据：全新库启动；迁移版本表正确；WAL 与完整性自检；
 * 已发布迁移不可变（R30）与降级保护（守卫失效用例）。
 */
class BootstrapMigrationTest {

    private val roots = mutableListOf<Path>()

    private fun newRoot(): DataRoot {
        val dir = TestDirs.newRoot("bootstrap")
        roots.add(dir)
        return DataRoot.of(dir, resolvedFrom = "test")
    }

    @AfterEach
    fun cleanup() {
        roots.forEach { TestDirs.delete(it) }
    }

    @Test
    fun `fresh database boots with M001-M037 applied and version table correct`() {
        val root = newRoot()
        SqliteDatabase.open(root).use { db ->
            db.schemaVersion() shouldBeEqual 37
            db.appliedMigrations().map { it.name } shouldContainExactlyInAnyOrder listOf(
                "M001_server_identity",
                "M002_backup_manifest",
                "M003_api_request",
                "M004_theme_definition",
                "M005_account",
                "M006_account_profile",
                "M007_account_presence",
                "M008_device_session",
                "M009_agent_credential",
                "M010_self_registration",
                "M011_password_credential",
                "M012_agent_credential_usage",
                "M013_registration_invite",
                "M014_registration_source_ban",
                "M015_relation",
                "M016_relation_request",
                "M017_relation_remark_block",
                "M018_write_infrastructure",
                "M019_conversation",
                "M020_message",
                "M021_message_read_position",
                "M022_message_lifecycle",
                "M023_event_delivery",
                "M024_media_asset",
                "M025_media_transcription",
                "M026_message_media_ref",
                "M027_moment_module",
                "M028_group_conversation",
                "M029_group_member",
                "M030_report",
                "M031_moderation_action",
                "M032_account_deletion",
                "M033_governance_account_ban",
                "M034_push_token",
                "M035_push_token_partial_unique",
                "M036_report_partial_unique",
                "M037_relation_request_idempotency_scope",
            )
            db.appliedMigrations().all { it.checksum.length == 64 } shouldBeEqual true
        }
    }

    @Test
    fun `fresh boot creates all business tables and migration version table`() {
        val root = newRoot()
        SqliteDatabase.open(root).use { db ->
            val tables = queryStrings(db, "SELECT name FROM sqlite_master WHERE type='table'")
            tables shouldContainExactlyInAnyOrder listOf(
                "schema_migrations",
                "server_identity",
                "backup_manifest",
                "api_request",
                "theme_definition",
                "account",
                "account_profile",
                "account_presence",
                "device_session",
                "agent_credential",
                "self_registration",
                "password_credential",
                "registration_invite",
                "registration_source_ban",
                "relation",
                "relation_request",
                "account_remark",
                "relation_block",
                "write_idempotency",
                "server_sequence",
                "conversation",
                "message",
                "message_read_position",
                "message_recall",
                "message_tombstone",
                "event",
                "event_delivery",
                "agent_subscription",
                "media_asset",
                "media_transcription",
                "message_media_ref",
                "moment",
                "moment_audience",
                "moment_media",
                "moment_comment",
                "moment_like",
                "moment_draft",
                "group_conversation",
                "group_member",
                "report",
                "moderation_action",
                "account_deletion",
                "account_deletion_confirmation",
                "governance_account_ban",
                "push_token",
            )
        }
    }

    @Test
    fun `WAL stays enabled across close and reopen`() {
        val root = newRoot()
        SqliteDatabase.open(root).use { db ->
            db.pragma("journal_mode") shouldBeEqual "wal"
            db.pragma("foreign_keys") shouldBeEqual "1"
        }
        SqliteDatabase.open(root).use { db ->
            db.pragma("journal_mode") shouldBeEqual "wal"
            // 重复引导幂等：迁移不重放，版本表不变
            db.schemaVersion() shouldBeEqual 37
            db.appliedMigrations().size shouldBeEqual 37
        }
    }

    @Test
    fun `data root structure holds the ten fixed subdirs and derived db path`() {
        val root = newRoot()
        SqliteDatabase.open(root).use { }
        root.requiredSubdirs.forEach { subdir ->
            Files.isDirectory(root.path.resolve(subdir)) shouldBeEqual true
        }
        Files.exists(root.dbFile) shouldBeEqual true
        root.dbFile.toString() shouldContain "db"
        root.dbFile.toString() shouldContain "openchat.sqlite3"
    }

    @Test
    fun `tmp subdir is cleared on every boot`() {
        val root = newRoot()
        SqliteDatabase.open(root).use { }
        Files.write(root.path.resolve("tmp").resolve("leftover.bin"), byteArrayOf(1))
        Files.createDirectories(root.path.resolve("tmp").resolve("partial-upload"))
        Files.write(root.path.resolve("tmp/partial-upload").resolve("chunk"), byteArrayOf(2))
        SqliteDatabase.open(root).use { }
        Files.exists(root.path.resolve("tmp").resolve("leftover.bin")) shouldBeEqual false
        Files.exists(root.path.resolve("tmp").resolve("partial-upload")) shouldBeEqual false
    }

    @Test
    fun `tampered applied migration checksum refuses startup with OCH-7002`() {
        // 守卫失效用例：证明迁移哈希比对真的会拦，而不是永远通过
        val root = newRoot()
        SqliteDatabase.open(root).use { db ->
            db.connection.createStatement().use { statement ->
                statement.executeUpdate(
                    "UPDATE schema_migrations SET checksum = '${"f".repeat(64)}' WHERE version = 1",
                )
            }
        }
        val failure = shouldThrow<PersistenceException> {
            SqliteDatabase.open(root)
        }
        failure.errorCode shouldBeEqual OchErrorCode.OCH_7002
        failure.message!! shouldContain "已应用迁移被修改"
        failure.message!! shouldContain "M001_server_identity"
    }

    @Test
    fun `downgrade to older program version refuses startup with OCH-7002`() {
        val root = newRoot()
        SqliteDatabase.open(root).use { db ->
            db.connection.createStatement().use { statement ->
                statement.executeUpdate(
                    "INSERT INTO schema_migrations (version, name, checksum, applied_at) " +
                        "VALUES (38, 'M038_future', '${"0".repeat(64)}', '${UtcClock.now()}')",
                )
            }
        }
        val failure = shouldThrow<PersistenceException> {
            SqliteDatabase.open(root)
        }
        failure.errorCode shouldBeEqual OchErrorCode.OCH_7002
        failure.message!! shouldContain "禁止降级运行"
    }

    @Test
    fun `corrupted database file refuses startup with OCH-7002 naming the file`() {
        val root = newRoot()
        SqliteDatabase.open(root).use { }
        // 写入非 SQLite 内容，模拟文件损坏（R80 文件损坏类异常）
        Files.write(root.dbFile, "not a sqlite database".toByteArray())
        val failure = shouldThrow<PersistenceException> {
            SqliteDatabase.open(root)
        }
        failure.errorCode shouldBeEqual OchErrorCode.OCH_7002
        failure.message!! shouldContain root.dbFile.toString()
    }

    @Test
    fun `failed migration rolls back completely and database stays bootable`() {
        val root = newRoot()
        // 注入一个语法非法的 M038（仅测试注入，不进 MANIFEST；M037 已是内嵌真实迁移）
        val bad = Migration(38, "M038_broken", "M038_broken.sql", "CREATE TABLE broken (", "f".repeat(64))
        val registry = MigrationRegistry.ofMigrations(MigrationRegistry.embedded().migrations + bad)
        shouldThrow<PersistenceException> { SqliteDatabase.open(root, registry) }
        // 半迁移被整体回滚：M001—M037 正常应用，版本停在 M037，broken 表不存在，
        // 随后可用内嵌注册表正常启动
        SqliteDatabase.open(root).use { db ->
            db.schemaVersion() shouldBeEqual 37
            queryStrings(db, "SELECT name FROM sqlite_master WHERE type='table'") shouldNotContain "broken"
        }
    }

    private fun queryStrings(db: SqliteDatabase, sql: String): List<String> =
        db.connection.createStatement().use { statement ->
            statement.executeQuery(sql).use { rs ->
                val out = mutableListOf<String>()
                while (rs.next()) out.add(rs.getString(1))
                out
            }
        }
}
