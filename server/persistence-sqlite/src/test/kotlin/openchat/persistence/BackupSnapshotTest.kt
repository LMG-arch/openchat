package openchat.persistence

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.equals.shouldBeEqual
import io.kotest.matchers.string.shouldContain
import openchat.contracts.error.OchErrorCode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager

/**
 * 备份一致性快照接口（规格 10.11 / T-P0-04 判据「备份一致性快照接口可用」）：
 * VACUUM INTO 事务一致快照、目录越界拒绝（CFG-10）、覆盖拒绝、校验值可复现。
 */
class BackupSnapshotTest {

    private val roots = mutableListOf<Path>()

    private fun newRoot(): DataRoot {
        val dir = TestDirs.newRoot("snapshot")
        roots.add(dir)
        val root = DataRoot.of(dir.resolve("data"), resolvedFrom = "test")
        SqliteDatabase.open(root).use { }
        return root
    }

    @AfterEach
    fun cleanup() {
        roots.forEach { TestDirs.delete(it) }
    }

    @Test
    fun `consistent snapshot captures committed data and verifies`() {
        val root = newRoot()
        SqliteDatabase.open(root).use { db ->
            db.connection.createStatement().use { statement ->
                statement.executeUpdate(validApiRequestInsert())
            }
            val snapshot = db.createConsistentSnapshot(root.backupDefaultDir)

            Files.exists(snapshot.file) shouldBeEqual true
            (snapshot.sizeBytes > 0) shouldBeEqual true
            snapshot.schemaVersion shouldBeEqual 21
            snapshot.sha256 shouldBeEqual MigrationRegistry.sha256Hex(Files.readAllBytes(snapshot.file))
        }
    }

    @Test
    fun `snapshot opens as a valid database with identical content`() {
        val root = newRoot()
        SqliteDatabase.open(root).use { db ->
            db.connection.createStatement().use { statement ->
                statement.executeUpdate(validApiRequestInsert())
                statement.executeUpdate(validThemeInsert())
            }
            val snapshot = db.createConsistentSnapshot(root.backupDefaultDir)
            DriverManager.getConnection("jdbc:sqlite:${snapshot.file.toAbsolutePath()}").use { copy ->
                copy.createStatement().use { statement ->
                    statement.executeQuery("PRAGMA integrity_check").use { rs ->
                        rs.next()
                        rs.getString(1) shouldBeEqual "ok"
                    }
                    statement.executeQuery("SELECT COUNT(*) FROM api_request").use { rs ->
                        rs.next()
                        rs.getInt(1) shouldBeEqual 1
                    }
                    statement.executeQuery("SELECT COUNT(*) FROM theme_definition").use { rs ->
                        rs.next()
                        rs.getInt(1) shouldBeEqual 1
                    }
                    statement.executeQuery("SELECT COALESCE(MAX(version), 0) FROM schema_migrations").use { rs ->
                        rs.next()
                        rs.getInt(1) shouldBeEqual 21
                    }
                }
            }
        }
    }

    @Test
    fun `snapshot target inside data root is refused naming CFG-10`() {
        val root = newRoot()
        SqliteDatabase.open(root).use { db ->
            for (inside in listOf(root.path.resolve("media"), root.path.resolve("backups-tmp"), root.path)) {
                val failure = shouldThrow<PersistenceException> {
                    db.createConsistentSnapshot(inside)
                }
                failure.errorCode shouldBeEqual OchErrorCode.OCH_7001
                failure.message!! shouldContain "CFG-10"
            }
        }
    }

    @Test
    fun `existing snapshot file is never overwritten`() {
        val root = newRoot()
        SqliteDatabase.open(root).use { db ->
            val targetDir = root.backupDefaultDir
            val existing = targetDir.resolve("openchat-snapshot-fixed.sqlite3")
            Files.createDirectories(targetDir)
            Files.write(existing, "not really a snapshot".toByteArray())

            val failure = shouldThrow<PersistenceException> {
                db.createConsistentSnapshot(targetDir, "openchat-snapshot-fixed.sqlite3")
            }
            failure.errorCode shouldBeEqual OchErrorCode.OCH_7001
            failure.message!! shouldContain "拒绝覆盖"
        }
    }

    @Test
    fun `failed snapshot leaves no partial file behind`() {
        val root = newRoot()
        SqliteDatabase.open(root).use { db ->
            val targetDir = root.backupDefaultDir
            Files.createDirectories(targetDir)
            val blocked = targetDir.resolve("openchat-snapshot-blocked.sqlite3")
            Files.write(blocked, "occupied".toByteArray())
            shouldThrow<PersistenceException> {
                db.createConsistentSnapshot(targetDir, "openchat-snapshot-blocked.sqlite3")
            }
            Files.readAllBytes(blocked).decodeToString() shouldBeEqual "occupied"
        }
    }

    private fun validApiRequestInsert(): String {
        val now = UtcClock.now()
        return """
            INSERT INTO api_request (
                request_id, account_id, credential_id, source, endpoint, result,
                idempotency_key, request_params_redacted, occurred_at, created_at, updated_at
            ) VALUES (
                '01948a2b-7c3d-7f21-9d4e-8f0a1b2c3d40', null, null, 'admin', 'GET /healthz', 'ok',
                null, '{}', '$now', '$now', '$now'
            )
        """.trimIndent()
    }

    private fun validThemeInsert(): String {
        val now = UtcClock.now()
        return """
            INSERT INTO theme_definition (
                theme_id, theme_version, design_tokens, resource_manifest, compat_range,
                status, created_at, updated_at, source
            ) VALUES (
                '01948a2b-7c3d-7f21-9d4e-8f0a1b2c3d41', 1, '{"color.accent":"#3355ff"}',
                '{"icons":["chat","contacts"]}', 'contract 0.1.x', 'active',
                '$now', '$now', 'admin'
            )
        """.trimIndent()
    }
}
