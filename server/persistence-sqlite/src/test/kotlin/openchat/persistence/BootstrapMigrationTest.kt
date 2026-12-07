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
            db.schemaVersion() shouldBeEqual 38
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
                "M038_account_profile_social_fields",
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
            db.schemaVersion() shouldBeEqual 38
            db.appliedMigrations().size shouldBeEqual 38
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
                        "VALUES (39, 'M039_future', '${"0".repeat(64)}', '${UtcClock.now()}')",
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
        // 注入一个语法非法的 M039（仅测试注入，不进 MANIFEST；M038 已是内嵌真实迁移）
        val bad = Migration(39, "M039_broken", "M039_broken.sql", "CREATE TABLE broken (", "f".repeat(64))
        val registry = MigrationRegistry.ofMigrations(MigrationRegistry.embedded().migrations + bad)
        shouldThrow<PersistenceException> { SqliteDatabase.open(root, registry) }
        // 半迁移被整体回滚：M001—M038 正常应用，版本停在 M038，broken 表不存在，
        // 随后可用内嵌注册表正常启动
        SqliteDatabase.open(root).use { db ->
            db.schemaVersion() shouldBeEqual 38
            queryStrings(db, "SELECT name FROM sqlite_master WHERE type='table'") shouldNotContain "broken"
        }
    }

    // ---------------- D-A-227：迁移后连接状态与外键目标表（封闭守卫） ----------------

    /**
     * 迁移完成后 PRAGMA 状态必须归位：`foreign_keys=ON`（运行期全程常开）且
     * `legacy_alter_table=OFF`。
     *
     * 后者是实测缺陷：M037 表重建时 `PRAGMA legacy_alter_table=ON` 后**未自恢复**，
     * 而 PRAGMA 是连接级状态——迁移完成后的长连接会一直沿用「RENAME 不改写子表
     * REFERENCES」的旧语义，未来任何 RENAME 重构都会把子表外键指向不存在的表名
     * （静默缺陷，运行期才以 `no such table` 爆发）。修复点在 `SqliteDatabase.applyOne`
     * 的 finally 里统一复位（不改任何已应用迁移，不触发校验和变动）。
     */
    @Test
    fun `migration leaves the connection with foreign keys on and legacy alter off`() {
        val root = newRoot()
        SqliteDatabase.open(root).use { db ->
            queryStrings(db, "PRAGMA foreign_keys").single() shouldBeEqual "1"
            queryStrings(db, "PRAGMA legacy_alter_table").single() shouldBeEqual "0"
        }
    }

    /**
     * 运行库的**每个**外键目标表都必须真实存在（双向封闭的另一半：只查
     * `foreign_key_check` 不够——它只检查有数据的悬空引用，空库 / 空表时不报）。
     *
     * 该判据直接覆盖「表重建迁移后子表仍指向 `*_pre_mNNN` 中间表名」这一族缺陷：
     * 中间表在重建末尾被 DROP，`foreign_key_list` 若仍指向它，则此处必红；
     * 同时来源取 `sqlite_master.sql`（迁移实际落库的 DDL 原文），不依赖 PRAGMA 的
     * 名称改写行为，故无论 `legacy_alter_table` 取值如何都成立。
     */
    @Test
    fun `every foreign key target table exists after all migrations`() {
        val root = newRoot()
        SqliteDatabase.open(root).use { db ->
            danglingForeignKeyTargets(db) shouldBeEqual emptyList()
        }
    }

    /** 负向自证：指向不存在表的外键必须被点名（证明上一条判据非恒真）。 */
    @Test
    fun `guard reports foreign keys that point at a missing table`() {
        val root = newRoot()
        SqliteDatabase.open(root).use { db ->
            db.connection.createStatement().use { statement ->
                statement.execute(
                    "CREATE TABLE probe_child (id TEXT PRIMARY KEY, parent_id TEXT REFERENCES ghost_parent (id))",
                )
            }
            danglingForeignKeyTargets(db) shouldBeEqual listOf("probe_child" to "ghost_parent")
        }
    }

    /** 返回 [(子表, 外键目标表)]：目标表不在运行库中的全部外键。 */
    private fun danglingForeignKeyTargets(db: SqliteDatabase): List<Pair<String, String>> {
        val tables = queryStrings(db, "SELECT name FROM sqlite_master WHERE type='table'").toSet()
        return tables.sorted().flatMap { table ->
            db.connection.createStatement().use { statement ->
                statement.executeQuery("PRAGMA foreign_key_list($table)").use { rs ->
                    val out = mutableListOf<Pair<String, String>>()
                    while (rs.next()) out.add(table to rs.getString("table"))
                    out
                }
            }
        }.filter { (_, target) -> target !in tables }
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
