package openchat.persistence

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.equals.shouldBeEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.sql.SQLException

/**
 * M001—M004 表结构与列清单守卫：实际列集合必须与 `docs/data/schema.md` 登记的列清单一致，
 * CHECK 约束必须真的拒绝非法数据（守卫失效用例：UUID v7 / RFC 3339 时间 / 枚举值 / 单行身份）。
 */
class SchemaConstraintsTest {

    private val roots = mutableListOf<Path>()
    private val now = UtcClock.now()
    private val uuid7 = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c3d4e"

    private fun openDb(): SqliteDatabase {
        val dir = TestDirs.newRoot("schema")
        roots.add(dir)
        return SqliteDatabase.open(DataRoot.of(dir, resolvedFrom = "test"))
    }

    @AfterEach
    fun cleanup() {
        roots.forEach { TestDirs.delete(it) }
    }

    @Test
    fun `actual column sets match the documented registry`() {
        openDb().use { db ->
            columnsOf(db, "server_identity") shouldContainExactlyInAnyOrder listOf(
                "id", "server_id", "identity_public_key", "cert_fingerprint", "status",
                "created_at", "updated_at", "row_version",
            )
            columnsOf(db, "backup_manifest") shouldContainExactlyInAnyOrder listOf(
                "backup_id", "format_version", "server_id", "migration_version", "scope",
                "checksums", "encryption_info", "created_at", "updated_at", "row_version",
                "source", "credential_id",
            )
            columnsOf(db, "api_request") shouldContainExactlyInAnyOrder listOf(
                "request_id", "account_id", "credential_id", "source", "endpoint", "result",
                "idempotency_key", "request_params_redacted", "occurred_at",
                "created_at", "updated_at", "row_version",
            )
            columnsOf(db, "theme_definition") shouldContainExactlyInAnyOrder listOf(
                "theme_id", "theme_version", "design_tokens", "resource_manifest", "compat_range",
                "status", "created_at", "updated_at", "row_version", "source", "credential_id",
            )
            columnsOf(db, "schema_migrations") shouldContainExactlyInAnyOrder listOf(
                "version", "name", "checksum", "applied_at",
            )
        }
    }

    @Test
    fun `server_identity accepts exactly one valid row`() {
        openDb().use { db ->
            db.connection.createStatement().use { statement ->
                statement.executeUpdate(
                    """
                    INSERT INTO server_identity (
                        id, server_id, identity_public_key, cert_fingerprint, status,
                        created_at, updated_at
                    ) VALUES (1, '$uuid7', 'ed25519-pub-dummy', 'sha256:certfp-dummy', 'active',
                               '$now', '$now')
                    """.trimIndent(),
                )
                // 守卫失效用例：第二个身份行（id=2）必须被单行约束拒绝
                shouldThrow<SQLException> {
                    statement.executeUpdate(
                        """
                        INSERT INTO server_identity (
                            id, server_id, identity_public_key, cert_fingerprint, status,
                            created_at, updated_at
                        ) VALUES (2, '$uuid7', 'x', 'y', 'active', '$now', '$now')
                        """.trimIndent(),
                    )
                }
            }
        }
    }

    @Test
    fun `non UUIDv7 or malformed timestamp values are rejected by CHECK constraints`() {
        openDb().use { db ->
            db.connection.createStatement().use { statement ->
                // 守卫失效用例：UUID v7 以外的 ID（v4）必须被拒绝
                shouldThrow<SQLException> {
                    statement.executeUpdate(
                        """
                        INSERT INTO server_identity (
                            id, server_id, identity_public_key, cert_fingerprint, status,
                            created_at, updated_at
                        ) VALUES (1, '7b2c3e9a-1f2d-4c5b-8a90-1234567890ab', 'p', 'f', 'active',
                                   '$now', '$now')
                        """.trimIndent(),
                    )
                }
                // 守卫失效用例：缺毫秒精度的时间戳必须被拒绝
                shouldThrow<SQLException> {
                    statement.executeUpdate(
                        """
                        INSERT INTO server_identity (
                            id, server_id, identity_public_key, cert_fingerprint, status,
                            created_at, updated_at
                        ) VALUES (1, '$uuid7', 'p', 'f', 'active',
                                   '2026-11-14T08:30:00Z', '$now')
                        """.trimIndent(),
                    )
                }
            }
        }
    }

    @Test
    fun `source enum and required fields are enforced`() {
        openDb().use { db ->
            db.connection.createStatement().use { statement ->
                // 守卫失效用例：source 枚举外的值必须被拒绝
                shouldThrow<SQLException> {
                    statement.executeUpdate(
                        """
                        INSERT INTO backup_manifest (
                            backup_id, format_version, server_id, migration_version, scope,
                            checksums, encryption_info, created_at, updated_at, source
                        ) VALUES ('$uuid7', 1, 'srv', 4, '["db"]', '{}', '{"encrypted":true}',
                                  '$now', '$now', 'system')
                        """.trimIndent(),
                    )
                }
                // 空校验值 JSON 必须被拒绝
                shouldThrow<SQLException> {
                    statement.executeUpdate(
                        """
                        INSERT INTO backup_manifest (
                            backup_id, format_version, server_id, migration_version, scope,
                            checksums, encryption_info, created_at, updated_at, source
                        ) VALUES ('$uuid7', 1, 'srv', 4, '["db"]', '', '{"encrypted":true}',
                                  '$now', '$now', 'admin')
                        """.trimIndent(),
                    )
                }
                // 合法行可以写入并读回
                statement.executeUpdate(
                    """
                    INSERT INTO backup_manifest (
                        backup_id, format_version, server_id, migration_version, scope,
                        checksums, encryption_info, created_at, updated_at, source
                    ) VALUES ('$uuid7', 1, 'srv', 4, '["db"]', '{"db":"sha256"}', '{"encrypted":true}',
                              '$now', '$now', 'admin')
                    """.trimIndent(),
                )
                statement.executeQuery(
                    "SELECT source, credential_id FROM backup_manifest WHERE backup_id = '$uuid7'",
                ).use { rs ->
                    rs.next()
                    rs.getString(1) shouldBeEqual "admin"
                    rs.getString(2).shouldBeNull()
                }
            }
        }
    }

    private fun columnsOf(db: SqliteDatabase, table: String): Set<String> =
        db.connection.createStatement().use { statement ->
            statement.executeQuery("PRAGMA table_info($table)").use { rs ->
                val names = mutableSetOf<String>()
                while (rs.next()) names.add(rs.getString(2))
                names
            }
        }
}
