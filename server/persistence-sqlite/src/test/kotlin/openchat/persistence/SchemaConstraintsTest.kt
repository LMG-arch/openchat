package openchat.persistence

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.equals.shouldBeEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.string.shouldContain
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
    private val uuid7b = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c3d4f"
    private val uuid7c = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c3d41"
    private val uuid7d = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c3d42"
    private val uuid7e = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c3d43"
    private val uuid7f = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c3d44"
    private val uuid7g = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c3d45"
    private val uuid7h = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c3d46"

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
                "server_seq", "client",
                "created_at", "updated_at", "row_version",
            )
            columnsOf(db, "theme_definition") shouldContainExactlyInAnyOrder listOf(
                "theme_id", "theme_version", "design_tokens", "resource_manifest", "compat_range",
                "status", "created_at", "updated_at", "row_version", "source", "credential_id",
            )
            columnsOf(db, "schema_migrations") shouldContainExactlyInAnyOrder listOf(
                "version", "name", "checksum", "applied_at",
            )
            columnsOf(db, "account") shouldContainExactlyInAnyOrder listOf(
                "account_id", "actor_type", "status", "register_channel",
                "created_at", "updated_at", "row_version",
            )
            columnsOf(db, "account_profile") shouldContainExactlyInAnyOrder listOf(
                "account_id", "display_name", "avatar_media_id", "signature", "bio",
                "profile_version", "source", "credential_id",
                "created_at", "updated_at", "row_version",
                "cover_media_id", "gender", "birthday", "region", "occupation", "website", "tags_json",
            )
            columnsOf(db, "account_presence") shouldContainExactlyInAnyOrder listOf(
                "account_id", "presence_state", "source", "credential_id",
                "created_at", "updated_at", "row_version",
            )
            columnsOf(db, "device_session") shouldContainExactlyInAnyOrder listOf(
                "session_id", "account_id", "device_id", "access_token_hash",
                "refresh_token_hash", "expires_at", "revoked_at",
                "created_at", "updated_at", "row_version",
            )
            columnsOf(db, "agent_credential") shouldContainExactlyInAnyOrder listOf(
                "credential_id", "account_id", "permission_set", "source", "token_hash",
                "expires_at", "revoked_at", "last_used_at", "disabled_at", "previous_token_hash",
                "created_at", "updated_at", "row_version",
            )
            columnsOf(db, "self_registration") shouldContainExactlyInAnyOrder listOf(
                "registration_id", "source_identifier", "invite_digest", "account_id",
                "result", "occurred_at", "created_at", "updated_at", "row_version",
            )
            columnsOf(db, "password_credential") shouldContainExactlyInAnyOrder listOf(
                "account_id", "username", "password_hash", "password_salt", "hash_params",
                "created_at", "updated_at", "row_version",
            )
            columnsOf(db, "registration_invite") shouldContainExactlyInAnyOrder listOf(
                "invite_id", "method", "code_digest", "max_uses", "used_count",
                "expires_at", "revoked_at", "created_at", "updated_at", "row_version",
            )
            columnsOf(db, "registration_source_ban") shouldContainExactlyInAnyOrder listOf(
                "source_identifier", "reason", "expires_at",
                "created_at", "updated_at", "row_version",
            )
            columnsOf(db, "relation") shouldContainExactlyInAnyOrder listOf(
                "relation_id", "account_a_id", "account_b_id", "status", "established_at",
                "dissolved_at", "created_at", "updated_at", "row_version",
            )
            columnsOf(db, "relation_request") shouldContainExactlyInAnyOrder listOf(
                "request_id", "requester_account_id", "recipient_account_id", "status", "message",
                "idempotency_key", "resolved_at", "created_at", "updated_at", "row_version",
            )
            columnsOf(db, "account_remark") shouldContainExactlyInAnyOrder listOf(
                "owner_account_id", "target_account_id", "remark",
                "created_at", "updated_at", "row_version",
            )
            columnsOf(db, "relation_block") shouldContainExactlyInAnyOrder listOf(
                "blocker_account_id", "blocked_account_id",
                "created_at", "updated_at", "row_version",
            )
            columnsOf(db, "write_idempotency") shouldContainExactlyInAnyOrder listOf(
                "caller_scope", "idempotency_key", "account_id", "endpoint",
                "request_fingerprint", "result_json", "meta_json",
                "created_at", "expires_at", "updated_at", "row_version",
            )
            columnsOf(db, "server_sequence") shouldContainExactlyInAnyOrder listOf(
                "seq_name", "current_value", "updated_at", "row_version",
            )
            columnsOf(db, "conversation") shouldContainExactlyInAnyOrder listOf(
                "conversation_id", "type", "account_a_id", "account_b_id", "created_by",
                "last_seq", "last_message_at", "created_at", "updated_at", "row_version",
            )
            columnsOf(db, "message") shouldContainExactlyInAnyOrder listOf(
                "message_id", "conversation_id", "sender_account_id", "type", "content",
                "server_seq", "status", "source", "credential_id",
                "quoted_message_id", "quote_summary", "forward_from_message_id",
                "created_at", "updated_at", "row_version",
            )
            columnsOf(db, "message_media_ref") shouldContainExactlyInAnyOrder listOf(
                "message_id", "media_id", "position", "created_at",
            )
            columnsOf(db, "message_recall") shouldContainExactlyInAnyOrder listOf(
                "message_id", "recalled_by", "server_seq", "source", "credential_id", "recalled_at",
            )
            columnsOf(db, "message_tombstone") shouldContainExactlyInAnyOrder listOf(
                "message_id", "account_id", "delete_type", "server_seq", "source",
                "credential_id", "deleted_at",
            )
            columnsOf(db, "event") shouldContainExactlyInAnyOrder listOf(
                "event_id", "event_type", "event_version", "server_id", "occurred_at", "server_seq",
                "recipient_account_id", "actor_account_id", "source", "resource_type", "resource_id",
                "signature", "trace_id", "payload",
            )
            columnsOf(db, "event_delivery") shouldContainExactlyInAnyOrder listOf(
                "event_id", "subscription_id", "status", "attempts", "next_retry_at", "error",
                "created_at", "updated_at",
            )
            columnsOf(db, "agent_subscription") shouldContainExactlyInAnyOrder listOf(
                "subscription_id", "account_id", "channel", "target_config", "event_types", "version",
                "status", "created_at", "updated_at", "row_version",
            )
            columnsOf(db, "message_read_position") shouldContainExactlyInAnyOrder listOf(
                "conversation_id", "account_id", "last_read_seq", "server_seq", "source",
                "credential_id", "created_at", "updated_at", "row_version",
            )
            columnsOf(db, "media_asset") shouldContainExactlyInAnyOrder listOf(
                "media_id", "owner_account_id", "media_type", "format", "storage_key",
                "size_bytes", "width", "height", "duration_ms", "sha256", "status",
                "source", "credential_id", "created_at", "updated_at", "row_version",
            )
            columnsOf(db, "media_transcription") shouldContainExactlyInAnyOrder listOf(
                "media_id", "state", "text", "reason", "adapter",
                "created_at", "updated_at", "row_version",
            )
            columnsOf(db, "moment") shouldContainExactlyInAnyOrder listOf(
                "moment_id", "author_account_id", "content", "audience_scope",
                "current_audience_version", "status", "source", "credential_id",
                "created_at", "updated_at", "row_version",
            )
            columnsOf(db, "moment_audience") shouldContainExactlyInAnyOrder listOf(
                "moment_id", "snapshot_version", "scope", "target_account_id", "created_at",
            )
            columnsOf(db, "moment_media") shouldContainExactlyInAnyOrder listOf(
                "moment_id", "position", "media_id",
            )
            columnsOf(db, "moment_comment") shouldContainExactlyInAnyOrder listOf(
                "comment_id", "moment_id", "author_account_id", "content", "status",
                "source", "credential_id", "created_at", "updated_at",
            )
            columnsOf(db, "moment_like") shouldContainExactlyInAnyOrder listOf(
                "moment_id", "account_id", "source", "credential_id", "created_at",
            )
            columnsOf(db, "moment_draft") shouldContainExactlyInAnyOrder listOf(
                "owner_account_id", "draft_type", "content", "media_ids", "updated_at",
            )
        }
    }

    @Test
    fun `message_read_position enforces per-account singleton seq floors and source enum`() {
        openDb().use { db ->
            db.connection.createStatement().use { statement ->
                statement.executeUpdate(
                    "INSERT INTO account (account_id, actor_type, status, register_channel, created_at, updated_at) " +
                        "VALUES ('$uuid7', 'human', 'active', 'human', '$now', '$now')",
                )
                statement.executeUpdate(
                    "INSERT INTO account (account_id, actor_type, status, register_channel, created_at, updated_at) " +
                        "VALUES ('$uuid7b', 'human', 'active', 'human', '$now', '$now')",
                )
                statement.executeUpdate(
                    "INSERT INTO conversation (conversation_id, type, account_a_id, account_b_id, " +
                        "created_by, created_at, updated_at) " +
                        "VALUES ('$uuid7c', 'direct', '$uuid7', '$uuid7b', '$uuid7', '$now', '$now')",
                )
                fun insertReadPosition(conversation: String, account: String, lastReadSeq: Long,
                                       serverSeq: Long, source: String = "app") {
                    statement.executeUpdate(
                        "INSERT INTO message_read_position (conversation_id, account_id, last_read_seq, " +
                            "server_seq, source, created_at, updated_at) " +
                            "VALUES ('$conversation', '$account', $lastReadSeq, $serverSeq, '$source', '$now', '$now')",
                    )
                }
                insertReadPosition(uuid7c, uuid7, 3, 10)
                // 守卫失效用例：同一（会话, 账号）只允许一行（FR-MSG-019 服务端唯一事实源）
                shouldThrow<SQLException> { insertReadPosition(uuid7c, uuid7, 5, 11) }
                // 守卫失效用例：非参与者不得有已读位置行（FK 底线：参与者约束由领域层守卫，
                // FK 保证会话与账号真实存在；此处验证 FK 拒绝悬挂引用）
                shouldThrow<SQLException> { insertReadPosition(uuid7d, uuid7, 3, 12) }
                shouldThrow<SQLException> { insertReadPosition(uuid7c, uuid7d, 3, 12) }
                // 守卫失效用例：序号必须为正（已读位置与同步游标锚点均不得为 0 / 负）
                shouldThrow<SQLException> { insertReadPosition(uuid7c, uuid7b, 0, 12) }
                shouldThrow<SQLException> { insertReadPosition(uuid7c, uuid7b, 1, 0) }
                // 守卫失效用例：source 超出登记枚举拒绝
                shouldThrow<SQLException> { insertReadPosition(uuid7c, uuid7b, 1, 12, source = "widget") }
                // 守卫失效用例：畸形 UUID v7 拒绝
                shouldThrow<SQLException> {
                    statement.executeUpdate(
                        "INSERT INTO message_read_position (conversation_id, account_id, last_read_seq, " +
                            "server_seq, source, created_at, updated_at) " +
                            "VALUES ('$uuid7c', 'not-a-uuid', 1, 12, 'app', '$now', '$now')",
                    )
                }
            }
        }
    }

    @Test
    fun `write infrastructure tables enforce idempotency uniqueness sequence and audit columns`() {
        openDb().use { db ->
            db.connection.createStatement().use { statement ->
                // 前置：幂等表外键指向 account，需要先建账号
                statement.executeUpdate(
                    "INSERT INTO account (account_id, actor_type, status, register_channel, created_at, updated_at) " +
                        "VALUES ('$uuid7', 'human', 'active', 'human', '$now', '$now')",
                )
            }
            fun insertIdempotency(scope: String, key: String, fingerprint: String = "a".repeat(64)) {
                db.connection.prepareStatement(
                    "INSERT INTO write_idempotency (caller_scope, idempotency_key, account_id, endpoint, " +
                        "request_fingerprint, result_json, meta_json, created_at, expires_at, updated_at) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                ).use { statement ->
                    statement.setString(1, scope)
                    statement.setString(2, key)
                    statement.setString(3, uuid7)
                    statement.setString(4, "POST /api/app/v1/thing")
                    statement.setString(5, fingerprint)
                    statement.setString(6, "{\"ok\":true}")
                    statement.setString(7, "{\"server_seq\":1}")
                    statement.setString(8, now)
                    statement.setString(9, now)
                    statement.setString(10, now)
                    statement.executeUpdate()
                }
            }
            insertIdempotency("cred-1", "key-a")
            insertIdempotency("cred-2", "key-a") // 同键不同凭证允许：幂等键按「凭证 ID + 幂等键」隔离
            // 守卫失效用例：同一凭证下幂等键唯一（手册 2.7），重复写入必须被主键拒绝
            shouldThrow<SQLException> { insertIdempotency("cred-1", "key-a") }
            // 守卫失效用例：参数指纹必须是 64 位 sha256 hex
            shouldThrow<SQLException> { insertIdempotency("cred-1", "key-b", fingerprint = "short") }
            // 守卫失效用例：幂等键不得为空
            shouldThrow<SQLException> { insertIdempotency("cred-1", "") }
            // 守卫失效用例：account_id 外键必须指向真实账号
            shouldThrow<SQLException> {
                db.connection.prepareStatement(
                    "INSERT INTO write_idempotency (caller_scope, idempotency_key, account_id, endpoint, " +
                        "request_fingerprint, result_json, meta_json, created_at, expires_at, updated_at) " +
                        "VALUES ('s', 'k', '$uuid7b', 'e', '${"b".repeat(64)}', '{}', '{}', '$now', '$now', '$now')",
                ).use { it.executeUpdate() }
            }

            // server_sequence：全局单行计数器，序号单调分配（分配语句与领域层 allocator 同口径）
            fun allocate(): Long {
                db.connection.prepareStatement(
                    "INSERT INTO server_sequence (seq_name, current_value, updated_at) " +
                        "VALUES ('global', 0, ?) ON CONFLICT(seq_name) DO NOTHING",
                ).use { it.setString(1, now); it.executeUpdate() }
                db.connection.prepareStatement(
                    "UPDATE server_sequence SET current_value = current_value + 1, updated_at = ? " +
                        "WHERE seq_name = 'global'",
                ).use { it.setString(1, now); it.executeUpdate() }
                db.connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT current_value FROM server_sequence WHERE seq_name = 'global'")
                        .use { rs -> rs.next(); return rs.getLong(1) }
                }
            }
            allocate() shouldBeEqual 1L
            allocate() shouldBeEqual 2L
            // 守卫失效用例：只允许 global 单行，禁止第二计数器
            shouldThrow<SQLException> {
                db.connection.createStatement().use { statement ->
                    statement.executeUpdate(
                        "INSERT INTO server_sequence (seq_name, current_value, updated_at) " +
                            "VALUES ('other', 0, '$now')",
                    )
                }
            }
            // 守卫失效用例：计数器不得回退为负
            shouldThrow<SQLException> {
                db.connection.createStatement().use { statement ->
                    statement.executeUpdate("UPDATE server_sequence SET current_value = -1 WHERE seq_name = 'global'")
                }
            }

            // api_request 追加列：server_seq / client 可空（读请求无序号）
            db.connection.prepareStatement(
                "INSERT INTO api_request (request_id, source, endpoint, result, request_params_redacted, " +
                    "occurred_at, created_at, updated_at, server_seq, client) " +
                    "VALUES ('$uuid7c', 'app', 'GET /api/app/v1/x', 'ok', '{}', '$now', '$now', '$now', NULL, 'cli/0.1')",
            ).use { it.executeUpdate() }
            db.connection.prepareStatement("SELECT server_seq, client FROM api_request WHERE request_id = ?").use { statement ->
                statement.setString(1, uuid7c)
                statement.executeQuery().use { rs ->
                    rs.next()
                    rs.getObject(1).shouldBeNull()
                    rs.getString(2) shouldBeEqual "cli/0.1"
                }
            }
        }
    }

    @Test
    fun `relation tables enforce canonical pair status enum and pending uniqueness`() {
        openDb().use { db ->
            db.connection.createStatement().use { statement ->
                statement.executeUpdate(
                    "INSERT INTO account (account_id, actor_type, status, register_channel, created_at, updated_at) " +
                        "VALUES ('$uuid7', 'human', 'active', 'human', '$now', '$now')",
                )
                statement.executeUpdate(
                    "INSERT INTO account (account_id, actor_type, status, register_channel, created_at, updated_at) " +
                        "VALUES ('$uuid7b', 'ai', 'active', 'agent', '$now', '$now')",
                )
                // 守卫失效用例：同一账号自为双方必须被拒绝（relation / relation_request / 两张 M017 表同口径）
                for (table in listOf("relation", "relation_request", "relation_block", "account_remark")) {
                    val cols = when (table) {
                        "relation" -> "relation_id, account_a_id, account_b_id, status, established_at"
                        "relation_request" -> "request_id, requester_account_id, recipient_account_id, status, idempotency_key"
                        "relation_block" -> "blocker_account_id, blocked_account_id"
                        else -> "owner_account_id, target_account_id, remark"
                    }
                    val vals = when (table) {
                        "relation" -> "'$uuid7', '$uuid7', '$uuid7', 'established', '$now'"
                        "relation_request" -> "'$uuid7', '$uuid7', '$uuid7', 'pending', 'k'"
                        "relation_block" -> "'$uuid7', '$uuid7'"
                        else -> "'$uuid7', '$uuid7', 'x'"
                    }
                    shouldThrow<SQLException> {
                        statement.executeUpdate(
                            "INSERT INTO $table ($cols, created_at, updated_at) VALUES ($vals, '$now', '$now')",
                        )
                    }
                }
                // 守卫失效用例：无序对规范化底线（account_a_id < account_b_id）
                shouldThrow<SQLException> {
                    statement.executeUpdate(
                        "INSERT INTO relation (relation_id, account_a_id, account_b_id, status, " +
                            "established_at, created_at, updated_at) " +
                            "VALUES ('$uuid7d', '$uuid7b', '$uuid7', 'established', '$now', '$now', '$now')",
                    )
                }
                // dissolved 状态必须携带 dissolved_at（状态互斥的可审计底线）
                shouldThrow<SQLException> {
                    statement.executeUpdate(
                        "INSERT INTO relation (relation_id, account_a_id, account_b_id, status, " +
                            "established_at, created_at, updated_at) " +
                            "VALUES ('$uuid7d', '$uuid7', '$uuid7b', 'dissolved', '$now', '$now', '$now')",
                    )
                }
                // 守卫失效用例：同一双方第二条 pending 申请必须被部分唯一索引拒绝（OCH-4005 底线）
                statement.executeUpdate(
                    "INSERT INTO relation_request (request_id, requester_account_id, recipient_account_id, " +
                        "status, idempotency_key, created_at, updated_at) " +
                        "VALUES ('$uuid7e', '$uuid7', '$uuid7b', 'pending', 'k1', '$now', '$now')",
                )
                shouldThrow<SQLException> {
                    statement.executeUpdate(
                        "INSERT INTO relation_request (request_id, requester_account_id, recipient_account_id, " +
                            "status, idempotency_key, created_at, updated_at) " +
                            "VALUES ('$uuid7f', '$uuid7b', '$uuid7', 'pending', 'k2', '$now', '$now')",
                    )
                }
                // 守卫失效用例：申请状态超出登记枚举拒绝
                shouldThrow<SQLException> {
                    statement.executeUpdate(
                        "INSERT INTO relation_request (request_id, requester_account_id, recipient_account_id, " +
                            "status, idempotency_key, created_at, updated_at) " +
                            "VALUES ('$uuid7g', '$uuid7', '$uuid7b', 'withdrawn', 'k3', '$now', '$now')",
                    )
                }
                // 守卫失效用例：幂等键唯一
                shouldThrow<SQLException> {
                    statement.executeUpdate(
                        "INSERT INTO relation_request (request_id, requester_account_id, recipient_account_id, " +
                            "status, idempotency_key, created_at, updated_at) " +
                            "VALUES ('$uuid7h', '$uuid7', '$uuid7b', 'pending', 'k1', '$now', '$now')",
                    )
                }
            }
        }
    }

    @Test
    fun `conversation and message tables enforce canonical pair type enum and sequence uniqueness`() {
        openDb().use { db ->
            db.connection.createStatement().use { statement ->
                statement.executeUpdate(
                    "INSERT INTO account (account_id, actor_type, status, register_channel, created_at, updated_at) " +
                        "VALUES ('$uuid7', 'human', 'active', 'human', '$now', '$now')",
                )
                statement.executeUpdate(
                    "INSERT INTO account (account_id, actor_type, status, register_channel, created_at, updated_at) " +
                        "VALUES ('$uuid7b', 'ai', 'active', 'agent', '$now', '$now')",
                )
                fun insertConversation(id: String, a: String, b: String, type: String = "direct") {
                    statement.executeUpdate(
                        "INSERT INTO conversation (conversation_id, type, account_a_id, account_b_id, " +
                            "created_by, created_at, updated_at) " +
                            "VALUES ('$id', '$type', '$a', '$b', '$a', '$now', '$now')",
                    )
                }
                insertConversation(uuid7c, uuid7, uuid7b)
                // 守卫失效用例：同一双方第二条 direct 会话必须被唯一索引拒绝（FR-MSG-012 同一双方一个会话）
                shouldThrow<SQLException> { insertConversation(uuid7d, uuid7, uuid7b) }
                // 守卫失效用例：无序对规范化底线（account_a_id < account_b_id）
                shouldThrow<SQLException> { insertConversation(uuid7d, uuid7b, uuid7) }
                // 守卫失效用例：会话类型超出登记枚举拒绝（M028 已把 group 扩进登记枚举，
                // 因此非登记值改用 channel / broadcast 验证枚举守卫仍然生效）
                shouldThrow<SQLException> { insertConversation(uuid7d, uuid7, uuid7b, type = "channel") }
                shouldThrow<SQLException> { insertConversation(uuid7d, uuid7, uuid7b, type = "broadcast") }
                // 守卫失效用例：创建者必须是会话参与者
                shouldThrow<SQLException> {
                    statement.executeUpdate(
                        "INSERT INTO conversation (conversation_id, type, account_a_id, account_b_id, " +
                            "created_by, created_at, updated_at) " +
                            "VALUES ('$uuid7d', 'direct', '$uuid7', '$uuid7b', '$uuid7e', '$now', '$now')",
                    )
                }
                // 守卫失效用例：last_seq 与 last_message_at 必须成对（NULL 成对或同时非空）
                shouldThrow<SQLException> {
                    statement.executeUpdate(
                        "INSERT INTO conversation (conversation_id, type, account_a_id, account_b_id, " +
                            "created_by, last_seq, created_at, updated_at) " +
                            "VALUES ('$uuid7d', 'direct', '$uuid7', '$uuid7b', '$uuid7', 3, '$now', '$now')",
                    )
                }

                fun insertMessage(id: String, conversation: String, sender: String, seqValue: Long,
                                  type: String = "text", status: String = "sent", source: String = "app",
                                  content: String = "你好") {
                    statement.executeUpdate(
                        "INSERT INTO message (message_id, conversation_id, sender_account_id, type, " +
                            "content, server_seq, status, source, created_at, updated_at) " +
                            "VALUES ('$id', '$conversation', '$sender', '$type', '$content', $seqValue, " +
                            "'$status', '$source', '$now', '$now')",
                    )
                }
                insertMessage(uuid7e, uuid7c, uuid7, 1)
                // 守卫失效用例：全局序号唯一（服务端单调序号，计划书 4.1）
                shouldThrow<SQLException> { insertMessage(uuid7f, uuid7c, uuid7b, 1) }
                // 守卫失效用例：消息类型 / 状态 / 来源超出登记枚举拒绝
                //（M026 类型扩展 image / voice：媒体消息正文恒空串，带正文即拒绝）
                shouldThrow<SQLException> { insertMessage(uuid7f, uuid7c, uuid7, 2, type = "sticker") }
                shouldThrow<SQLException> { insertMessage(uuid7f, uuid7c, uuid7, 2, type = "image") }
                shouldThrow<SQLException> { insertMessage(uuid7f, uuid7c, uuid7, 2, status = "recalled") }
                shouldThrow<SQLException> { insertMessage(uuid7f, uuid7c, uuid7, 2, source = "widget") }
                // 守卫失效用例：类型与正文一致性——媒体消息正文必须为空串（附录 F 不写正文）
                shouldThrow<SQLException> { insertMessage(uuid7f, uuid7c, uuid7, 2, type = "text", content = "") }
                insertMessage(uuid7g, uuid7c, uuid7, 2, type = "image", content = "")
                shouldThrow<SQLException> {
                    insertMessage(uuid7h, uuid7c, uuid7, 3, type = "image", content = "不该有正文")
                }
                // 守卫失效用例：空白正文拒绝（text 口径不变）
                shouldThrow<SQLException> { insertMessage(uuid7h, uuid7c, uuid7, 3, content = "  ") }
                // 守卫失效用例：会话外键必须指向真实会话
                shouldThrow<SQLException> { insertMessage(uuid7f, uuid7g, uuid7, 2) }
                // 守卫失效用例：发送者外键必须指向真实账号
                shouldThrow<SQLException> { insertMessage(uuid7f, uuid7c, uuid7g, 2) }
                // 守卫失效用例：序号必须为正
                shouldThrow<SQLException> { insertMessage(uuid7f, uuid7c, uuid7, 0) }
            }
        }
    }

    @Test
    fun `registration invite and source ban tables reject invalid lifecycle values`() {
        openDb().use { db ->
            // 邀请方式超出登记枚举（CFG-26）必须被拒绝
            val validInvite = "INSERT INTO registration_invite (invite_id, method, code_digest, max_uses, " +
                "used_count, expires_at, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)"
            val ts = "2026-11-14T00:00:00.000Z"
            db.connection.prepareStatement(validInvite).use { statement ->
                statement.setString(1, uuid7)
                statement.setString(2, "invite_code")
                statement.setString(3, "digest")
                statement.setInt(4, 1)
                statement.setInt(5, 0)
                statement.setString(6, ts)
                statement.setString(7, ts)
                statement.setString(8, ts)
                statement.executeUpdate()
            }
            val failure = shouldThrow<SQLException> {
                db.connection.prepareStatement(validInvite).use { statement ->
                    statement.setString(1, uuid7b)
                    statement.setString(2, "sms_code")
                    statement.setString(3, "digest-2")
                    statement.setInt(4, 1)
                    statement.setInt(5, 0)
                    statement.setString(6, ts)
                    statement.setString(7, ts)
                    statement.setString(8, ts)
                    statement.executeUpdate()
                }
            }
            failure.message!! shouldContain "CHECK"
            // 守卫失效用例：used_count 越过 max_uses 必须被拒绝（不读后写判定的数据库底线）
            shouldThrow<SQLException> {
                db.connection.prepareStatement(validInvite).use { statement ->
                    statement.setString(1, uuid7b)
                    statement.setString(2, "invite_code")
                    statement.setString(3, "digest-3")
                    statement.setInt(4, 1)
                    statement.setInt(5, 2)
                    statement.setString(6, ts)
                    statement.setString(7, ts)
                    statement.setString(8, ts)
                    statement.executeUpdate()
                }
            }
            // 来源封禁：来源标识与原因非空约束
            val banSql = "INSERT INTO registration_source_ban " +
                "(source_identifier, reason, created_at, updated_at) VALUES (?, ?, ?, ?)"
            db.connection.prepareStatement(banSql).use { statement ->
                statement.setString(1, "10.0.0.1")
                statement.setString(2, "批量刷号")
                statement.setString(3, ts)
                statement.setString(4, ts)
                statement.executeUpdate()
            }
            shouldThrow<SQLException> {
                db.connection.prepareStatement(banSql).use { statement ->
                    statement.setString(1, "10.0.0.2")
                    statement.setString(2, "")
                    statement.setString(3, ts)
                    statement.setString(4, ts)
                    statement.executeUpdate()
                }
            }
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

    @Test
    fun `password_credential enforces unique username json params and fk`() {
        openDb().use { db ->
            db.connection.createStatement().use { statement ->
                statement.executeUpdate(
                    """
                    INSERT INTO account (account_id, actor_type, status, register_channel,
                                         created_at, updated_at)
                    VALUES ('$uuid7', 'human', 'active', 'human', '$now', '$now')
                    """.trimIndent(),
                )
                // 合法行可以写入并读回
                statement.executeUpdate(
                    """
                    INSERT INTO password_credential (account_id, username, password_hash,
                                                     password_salt, hash_params, created_at, updated_at)
                    VALUES ('$uuid7', 'alice', 'sha256:hash', 'c2FsdA',
                            '{"algorithm":"PBKDF2WithHmacSHA256","iterations":100000,"saltBytes":16,"keyBits":256}',
                            '$now', '$now')
                    """.trimIndent(),
                )
                statement.executeQuery(
                    "SELECT username FROM password_credential WHERE account_id = '$uuid7'",
                ).use { rs ->
                    rs.next()
                    rs.getString(1) shouldBeEqual "alice"
                }
                // 守卫失效用例：username 实例内唯一
                shouldThrow<SQLException> {
                    statement.executeUpdate(
                        """
                        INSERT INTO password_credential (account_id, username, password_hash,
                                                         password_salt, hash_params, created_at, updated_at)
                        VALUES ('$uuid7b', 'alice', 'h', 's', '{}', '$now', '$now')
                        """.trimIndent(),
                    )
                }
                // 守卫失效用例：hash_params 必须是 JSON 对象
                shouldThrow<SQLException> {
                    statement.executeUpdate(
                        """
                        INSERT INTO password_credential (account_id, username, password_hash,
                                                         password_salt, hash_params, created_at, updated_at)
                        VALUES ('$uuid7b', 'bob', 'h', 's', '[1,2]', '$now', '$now')
                        """.trimIndent(),
                    )
                }
                // 守卫失效用例：外键——引用不存在的账号必须被拒绝
                shouldThrow<SQLException> {
                    statement.executeUpdate(
                        """
                        INSERT INTO password_credential (account_id, username, password_hash,
                                                         password_salt, hash_params, created_at, updated_at)
                        VALUES ('$uuid7b', 'carol', 'h', 's', '{}', '$now', '$now')
                        """.trimIndent(),
                    )
                }
            }
        }
    }

    @Test
    fun `account tables reject invalid enums malformed uuid7 and dangling foreign keys`() {
        openDb().use { db ->
            db.connection.createStatement().use { statement ->
                // 合法账号行（后续 FK 用例的引用目标）
                statement.executeUpdate(
                    """
                    INSERT INTO account (account_id, actor_type, status, register_channel,
                                         created_at, updated_at)
                    VALUES ('$uuid7', 'human', 'active', 'human', '$now', '$now')
                    """.trimIndent(),
                )
                // 守卫失效用例：actor_type 枚举外的值必须被拒绝
                shouldThrow<SQLException> {
                    statement.executeUpdate(
                        """
                        INSERT INTO account (account_id, actor_type, status, register_channel,
                                             created_at, updated_at)
                        VALUES ('$uuid7b', 'admin', 'active', 'human', '$now', '$now')
                        """.trimIndent(),
                    )
                }
                // 守卫失效用例：presence_state 枚举外的值必须被拒绝
                shouldThrow<SQLException> {
                    statement.executeUpdate(
                        """
                        INSERT INTO account_presence (account_id, presence_state, source,
                                                      credential_id, created_at, updated_at)
                        VALUES ('$uuid7', 'busy', 'app', NULL, '$now', '$now')
                        """.trimIndent(),
                    )
                }
                // 守卫失效用例：account_profile.source 枚举外的值必须被拒绝
                shouldThrow<SQLException> {
                    statement.executeUpdate(
                        """
                        INSERT INTO account_profile (account_id, display_name, profile_version,
                                                     source, credential_id, created_at, updated_at)
                        VALUES ('$uuid7', '昵称', 1, 'system', NULL, '$now', '$now')
                        """.trimIndent(),
                    )
                }
                // 守卫失效用例：self_registration.result 枚举外的值必须被拒绝
                shouldThrow<SQLException> {
                    statement.executeUpdate(
                        """
                        INSERT INTO self_registration (registration_id, source_identifier,
                                                       invite_digest, account_id, result,
                                                       occurred_at, created_at, updated_at)
                        VALUES ('$uuid7', 'invite:abc', 'sha256:digest', NULL, 'pending',
                                '$now', '$now', '$now')
                        """.trimIndent(),
                    )
                }
                // 守卫失效用例：device_session 引用不存在的账号必须被外键拒绝
                shouldThrow<SQLException> {
                    statement.executeUpdate(
                        """
                        INSERT INTO device_session (session_id, account_id, device_id,
                                                    access_token_hash, refresh_token_hash,
                                                    expires_at, created_at, updated_at)
                        VALUES ('$uuid7', '$uuid7b', 'device-1',
                                'sha256:a', 'sha256:b', '$now', '$now', '$now')
                        """.trimIndent(),
                    )
                }
                // 守卫失效用例：revoked_at 非法时间戳必须被拒绝
                shouldThrow<SQLException> {
                    statement.executeUpdate(
                        """
                        INSERT INTO device_session (session_id, account_id, device_id,
                                                    access_token_hash, refresh_token_hash,
                                                    expires_at, revoked_at, created_at, updated_at)
                        VALUES ('$uuid7', '$uuid7', 'device-1', 'sha256:a', 'sha256:b',
                                '$now', '2026-11-14T08:30:00Z', '$now', '$now')
                        """.trimIndent(),
                    )
                }
                // 守卫失效用例：agent_credential.permission_set 必须是 JSON 数组
                shouldThrow<SQLException> {
                    statement.executeUpdate(
                        """
                        INSERT INTO agent_credential (credential_id, account_id, permission_set,
                                                      source, token_hash, expires_at,
                                                      created_at, updated_at)
                        VALUES ('$uuid7', '$uuid7', '{"chat":true}', 'admin', 'sha256:c',
                                NULL, '$now', '$now')
                        """.trimIndent(),
                    )
                }
                // 守卫失效用例：M012 last_used_at / disabled_at 非法时间戳必须被拒绝
                shouldThrow<SQLException> {
                    statement.executeUpdate(
                        """
                        INSERT INTO agent_credential (credential_id, account_id, permission_set,
                                                      source, token_hash, last_used_at,
                                                      created_at, updated_at)
                        VALUES ('$uuid7', '$uuid7', '["chat.send"]', 'admin', 'sha256:c',
                                '2026-11-14T08:30:00Z', '$now', '$now')
                        """.trimIndent(),
                    )
                }
                shouldThrow<SQLException> {
                    statement.executeUpdate(
                        """
                        INSERT INTO agent_credential (credential_id, account_id, permission_set,
                                                      source, token_hash, disabled_at,
                                                      created_at, updated_at)
                        VALUES ('$uuid7', '$uuid7', '["chat.send"]', 'admin', 'sha256:c',
                                'not-a-timestamp', '$now', '$now')
                        """.trimIndent(),
                    )
                }
                // 守卫失效用例：M012 previous_token_hash 空串必须被拒绝（length > 0）
                shouldThrow<SQLException> {
                    statement.executeUpdate(
                        """
                        INSERT INTO agent_credential (credential_id, account_id, permission_set,
                                                      source, token_hash, previous_token_hash,
                                                      created_at, updated_at)
                        VALUES ('$uuid7', '$uuid7', '["chat.send"]', 'admin', 'sha256:c',
                                '', '$now', '$now')
                        """.trimIndent(),
                    )
                }
                // 合法行可以写入并读回
                statement.executeUpdate(
                    """
                    INSERT INTO device_session (session_id, account_id, device_id,
                                                access_token_hash, refresh_token_hash,
                                                expires_at, created_at, updated_at)
                    VALUES ('$uuid7', '$uuid7', 'device-1', 'sha256:a', 'sha256:b',
                            '$now', '$now', '$now')
                    """.trimIndent(),
                )
                statement.executeUpdate(
                    """
                    INSERT INTO agent_credential (credential_id, account_id, permission_set,
                                                  source, token_hash, expires_at,
                                                  created_at, updated_at)
                    VALUES ('$uuid7', '$uuid7', '["chat.send"]', 'admin', 'sha256:c',
                            NULL, '$now', '$now')
                    """.trimIndent(),
                )
                statement.executeUpdate(
                    """
                    INSERT INTO self_registration (registration_id, source_identifier,
                                                   invite_digest, account_id, result,
                                                   occurred_at, created_at, updated_at)
                    VALUES ('$uuid7', 'invite:abc', 'sha256:digest', '$uuid7', 'accepted',
                            '$now', '$now', '$now')
                    """.trimIndent(),
                )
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

    @Test
    fun `event rows are immutable and delivery rows are unique per subscription`() {
        openDb().use { db ->
            db.connection.createStatement().use { statement ->
                statement.executeUpdate(
                    "INSERT INTO account (account_id, actor_type, status, register_channel, created_at, updated_at) " +
                        "VALUES ('$uuid7', 'human', 'active', 'human', '$now', '$now')",
                )
                statement.executeUpdate(
                    "INSERT INTO account (account_id, actor_type, status, register_channel, created_at, updated_at) " +
                        "VALUES ('$uuid7b', 'human', 'active', 'human', '$now', '$now')",
                )
                statement.executeUpdate(
                    "INSERT INTO event (event_id, event_type, event_version, server_id, occurred_at, " +
                        "server_seq, recipient_account_id, actor_account_id, source, resource_type, " +
                        "resource_id, signature, trace_id, payload) VALUES ('$uuid7c', 'message.created', 1, " +
                        "'srv-1', '$now', 1, '$uuid7', '$uuid7b', 'app', 'message', '$uuid7d', '', 'trace-1', " +
                        "'{\"seq\":1}')",
                )
                // 附录 F：事件不可变——UPDATE / DELETE 一律被触发器 ABORT（修正历史只能写新事件）
                val updateFailure = shouldThrow<SQLException> {
                    statement.executeUpdate("UPDATE event SET payload = '{\"seq\":2}' WHERE event_id = '$uuid7c'")
                }
                updateFailure.message.shouldContain("immutable")
                val deleteFailure = shouldThrow<SQLException> {
                    statement.executeUpdate("DELETE FROM event WHERE event_id = '$uuid7c'")
                }
                deleteFailure.message.shouldContain("immutable")
                // 按事件 × 订阅唯一：重复投递不产生新业务副作用（附录 D EventDelivery 判据）
                statement.executeUpdate(
                    "INSERT INTO agent_subscription (subscription_id, account_id, channel, target_config, " +
                        "event_types, version, status, created_at, updated_at, row_version) VALUES " +
                        "('$uuid7e', '$uuid7', 'webhook', '{\"url\":\"https://example.test/hook\"}', NULL, 1, " +
                        "'active', '$now', '$now', 0)",
                )
                statement.executeUpdate(
                    "INSERT INTO event_delivery (event_id, subscription_id, status, attempts, created_at, updated_at) " +
                        "VALUES ('$uuid7c', '$uuid7e', 'pending', 0, '$now', '$now')",
                )
                shouldThrow<SQLException> {
                    statement.executeUpdate(
                        "INSERT INTO event_delivery (event_id, subscription_id, status, attempts, created_at, updated_at) " +
                            "VALUES ('$uuid7c', '$uuid7e', 'pending', 0, '$now', '$now')",
                    )
                }
                // 事件类型未登记不可发射是领域守卫；这里守卫非法通道枚举
                shouldThrow<SQLException> {
                    statement.executeUpdate(
                        "INSERT INTO agent_subscription (subscription_id, account_id, channel, target_config, " +
                            "event_types, version, status, created_at, updated_at, row_version) VALUES " +
                            "('$uuid7f', '$uuid7', 'sms', '{}', NULL, 1, 'active', '$now', '$now', 0)",
                    )
                }
                // status 终态之外的非法值拒绝
                shouldThrow<SQLException> {
                    statement.executeUpdate(
                        "UPDATE agent_subscription SET status = 'archived' WHERE subscription_id = '$uuid7e'",
                    )
                }
            }
        }
    }

    @Test
    fun `media_asset enforces status checksum consistency type pairing and storage key safety`() {
        openDb().use { db ->
            db.connection.createStatement().use { statement ->
                statement.executeUpdate(
                    "INSERT INTO account (account_id, actor_type, status, register_channel, created_at, updated_at) " +
                        "VALUES ('$uuid7', 'human', 'active', 'human', '$now', '$now')",
                )
                fun insertMedia(
                    id: String,
                    type: String,
                    format: String,
                    storageKey: String,
                    size: Long = 100,
                    width: Long? = 320,
                    height: Long? = 240,
                    durationMs: Long? = null,
                    sha256: String? = "a".repeat(64),
                    status: String = "available",
                ) {
                    statement.executeUpdate(
                        "INSERT INTO media_asset (media_id, owner_account_id, media_type, format, storage_key, " +
                            "size_bytes, width, height, duration_ms, sha256, status, source, credential_id, " +
                            "created_at, updated_at, row_version) VALUES " +
                            "('$id', '$uuid7', '$type', '$format', '$storageKey', $size, " +
                            "${width ?: "NULL"}, ${height ?: "NULL"}, ${durationMs ?: "NULL"}, " +
                            "${sha256?.let { "'$it'" } ?: "NULL"}, '$status', 'app', NULL, '$now', '$now', 1)",
                    )
                }

                // 附录 F / M024：三态校验值一致性——pending 不得携带校验值
                shouldThrow<SQLException> {
                    insertMedia(uuid7b, "image", "png", "originals/$uuid7b", status = "pending")
                }
                // available 必须固化校验值
                shouldThrow<SQLException> {
                    insertMedia(uuid7c, "image", "png", "originals/$uuid7c", sha256 = null)
                }
                // 类型 / 封装配对封闭清单（契约 MediaFormat / MediaType）
                shouldThrow<SQLException> {
                    insertMedia(uuid7d, "image", "gif", "originals/$uuid7d")
                }
                shouldThrow<SQLException> {
                    insertMedia(uuid7d, "audio", "wav", "originals/$uuid7d")
                }
                // image / voice 维度互斥（image 带时长 / voice 带尺寸均拒绝）
                shouldThrow<SQLException> {
                    insertMedia(uuid7e, "image", "png", "originals/$uuid7e", durationMs = 500)
                }
                shouldThrow<SQLException> {
                    insertMedia(uuid7e, "voice", "wav", "originals/$uuid7e", width = 1, height = 1, durationMs = 500)
                }
                // 非法状态枚举
                shouldThrow<SQLException> {
                    insertMedia(uuid7f, "image", "png", "originals/$uuid7f", status = "archived")
                }
                // storage_key 禁路径穿越与绝对路径（FR-ACC-003 受控存储边界）
                shouldThrow<SQLException> {
                    insertMedia(uuid7g, "image", "png", "../escape/$uuid7g")
                }
                shouldThrow<SQLException> {
                    insertMedia(uuid7g, "image", "png", "/abs/$uuid7g")
                }
                // 受控存储键唯一（同一 storage_key 不得指向两份资产）
                insertMedia(uuid7g, "image", "png", "originals/$uuid7g")
                shouldThrow<SQLException> {
                    insertMedia(uuid7h, "image", "png", "originals/$uuid7g")
                }
                // 悬空外键：owner 必须是真实账号
                shouldThrow<SQLException> {
                    statement.executeUpdate(
                        "INSERT INTO media_asset (media_id, owner_account_id, media_type, format, storage_key, " +
                            "size_bytes, width, height, duration_ms, sha256, status, source, credential_id, " +
                            "created_at, updated_at, row_version) VALUES " +
                            "('$uuid7h', '$uuid7f', 'image', 'png', 'originals/$uuid7h', 100, 1, 1, NULL, " +
                            "'${"a".repeat(64)}', 'available', 'app', NULL, '$now', '$now', 1)",
                    )
                }
                // 非法媒体 ID（非 UUID v7）
                shouldThrow<SQLException> {
                    insertMedia("not-a-uuid", "image", "png", "originals/not-a-uuid")
                }
            }
        }
    }

    @Test
    fun `media_transcription enforces state machine field consistency and ownership foreign key`() {
        openDb().use { db ->
            db.connection.createStatement().use { statement ->
                statement.executeUpdate(
                    "INSERT INTO account (account_id, actor_type, status, register_channel, created_at, updated_at) " +
                        "VALUES ('$uuid7', 'human', 'active', 'human', '$now', '$now')",
                )
                statement.executeUpdate(
                    "INSERT INTO media_asset (media_id, owner_account_id, media_type, format, storage_key, " +
                        "size_bytes, width, height, duration_ms, sha256, status, source, credential_id, " +
                        "created_at, updated_at, row_version) VALUES " +
                        "('$uuid7b', '$uuid7', 'voice', 'wav', 'originals/$uuid7b', 100, NULL, NULL, 1000, " +
                        "'${"a".repeat(64)}', 'available', 'app', NULL, '$now', '$now', 1)",
                )
                fun insertTask(mediaId: String, state: String, text: String?, reason: String?) {
                    statement.executeUpdate(
                        "INSERT INTO media_transcription (media_id, state, text, reason, adapter, " +
                            "created_at, updated_at, row_version) VALUES " +
                            "('$mediaId', '$state', ${text?.let { "'$it'" } ?: "NULL"}, " +
                            "${reason?.let { "'$it'" } ?: "NULL"}, 'simulated', '$now', '$now', 1)",
                    )
                }

                // 附录 E / M025：状态与字段一致性——succeeded 必带文本不带原因
                shouldThrow<SQLException> {
                    insertTask(uuid7c, "succeeded", null, null)
                }
                shouldThrow<SQLException> {
                    insertTask(uuid7c, "succeeded", "文本", "不该有原因")
                }
                // failed / unsupported 必带原因不带文本
                shouldThrow<SQLException> {
                    insertTask(uuid7c, "failed", null, null)
                }
                shouldThrow<SQLException> {
                    insertTask(uuid7c, "failed", "不该有文本", "原因")
                }
                shouldThrow<SQLException> {
                    insertTask(uuid7c, "unsupported", null, null)
                }
                // pending / processing 两者皆无
                shouldThrow<SQLException> {
                    insertTask(uuid7c, "pending", "不该有文本", null)
                }
                shouldThrow<SQLException> {
                    insertTask(uuid7c, "processing", null, "不该有原因")
                }
                // 状态封闭清单（附录 E 五态）
                shouldThrow<SQLException> {
                    insertTask(uuid7c, "retrying", null, null)
                }
                // FK：media_id 必须是真实媒体资产行
                shouldThrow<SQLException> {
                    insertTask(uuid7d, "pending", null, null)
                }
                // 一媒体一任务（主键幂等）
                insertTask(uuid7b, "pending", null, null)
                shouldThrow<SQLException> {
                    insertTask(uuid7b, "pending", null, null)
                }
                // 非法媒体 ID（非 UUID v7）
                shouldThrow<SQLException> {
                    insertTask("not-a-uuid", "pending", null, null)
                }
            }
        }
    }

    @Test
    fun `message_media_ref enforces composite position key ownership foreign keys and uuid v7`() {
        openDb().use { db ->
            db.connection.createStatement().use { statement ->
                statement.executeUpdate(
                    "INSERT INTO account (account_id, actor_type, status, register_channel, created_at, updated_at) " +
                        "VALUES ('$uuid7', 'human', 'active', 'human', '$now', '$now')",
                )
                statement.executeUpdate(
                    "INSERT INTO account (account_id, actor_type, status, register_channel, created_at, updated_at) " +
                        "VALUES ('$uuid7c', 'human', 'active', 'human', '$now', '$now')",
                )
                statement.executeUpdate(
                    "INSERT INTO conversation (conversation_id, type, account_a_id, account_b_id, " +
                        "created_by, created_at, updated_at) " +
                        "VALUES ('$uuid7b', 'direct', '$uuid7c', '$uuid7', '$uuid7', '$now', '$now')",
                )
                fun insertMessage(id: String, seqValue: Long, type: String = "text", content: String = "你好") {
                    statement.executeUpdate(
                        "INSERT INTO message (message_id, conversation_id, sender_account_id, type, " +
                            "content, server_seq, status, source, created_at, updated_at) " +
                            "VALUES ('$id', '$uuid7b', '$uuid7', '$type', '$content', $seqValue, " +
                            "'sent', 'app', '$now', '$now')",
                    )
                }
                fun insertMedia(id: String) {
                    statement.executeUpdate(
                        "INSERT INTO media_asset (media_id, owner_account_id, media_type, format, storage_key, " +
                            "size_bytes, width, height, duration_ms, sha256, status, source, credential_id, " +
                            "created_at, updated_at, row_version) VALUES " +
                            "('$id', '$uuid7', 'image', 'png', 'originals/$id', 100, 1, 1, NULL, " +
                            "'${"a".repeat(64)}', 'available', 'app', NULL, '$now', '$now', 1)",
                    )
                }
                fun insertRef(messageId: String, mediaId: String, position: Long = 0) {
                    statement.executeUpdate(
                        "INSERT INTO message_media_ref (message_id, media_id, position, created_at) " +
                            "VALUES ('$messageId', '$mediaId', $position, '$now')",
                    )
                }

                insertMessage(uuid7d, 1)
                insertMessage(uuid7e, 2, type = "image", content = "")
                insertMedia(uuid7f)
                insertRef(uuid7e, uuid7f)

                // 悬空外键：message_id 必须是真实消息行
                shouldThrow<SQLException> {
                    insertRef(uuid7g, uuid7f)
                }
                // 悬空外键：media_id 必须是真实媒体资产行
                shouldThrow<SQLException> {
                    insertRef(uuid7d, uuid7g)
                }
                // 主键幂等：同一消息同一位置不得出现两条引用（一引用一行）
                shouldThrow<SQLException> {
                    insertRef(uuid7e, uuid7f)
                }
                // position 非负（附录 F 排序位置）
                shouldThrow<SQLException> {
                    insertRef(uuid7d, uuid7f, position = -1)
                }
                // 非法消息 / 媒体 ID（非 UUID v7）
                shouldThrow<SQLException> {
                    insertRef("not-a-uuid", uuid7f)
                }
                shouldThrow<SQLException> {
                    insertRef(uuid7d, "not-a-uuid")
                }
            }
        }
    }

    @Test
    fun `moment module tables enforce audience snapshots reference integrity and uniqueness`() {
        openDb().use { db ->
            val ts = now
            // 前置行：账号、动态（全部联系人 v1、作者哨兵行）
            fun insertAccount(id: String) {
                db.connection.prepareStatement(
                    "INSERT INTO account (account_id, actor_type, status, register_channel, created_at, updated_at) " +
                        "VALUES (?, 'human', 'active', 'human', ?, ?)",
                ).use { statement ->
                    statement.setString(1, id)
                    statement.setString(2, ts)
                    statement.setString(3, ts)
                    statement.executeUpdate()
                }
            }
            insertAccount(uuid7)
            insertAccount(uuid7b)
            insertAccount(uuid7c)
            db.connection.prepareStatement(
                "INSERT INTO moment (moment_id, author_account_id, content, audience_scope, " +
                    "current_audience_version, status, source, credential_id, created_at, updated_at) " +
                    "VALUES (?, ?, ?, ?, ?, 'active', 'app', NULL, ?, ?)",
            ).use { statement ->
                statement.setString(1, uuid7d)
                statement.setString(2, uuid7)
                statement.setString(3, "正文")
                statement.setString(4, "all_contacts")
                statement.setLong(5, 1)
                statement.setString(6, ts)
                statement.setString(7, ts)
                statement.executeUpdate()
            }
            fun insertAudience(moment: String, version: Long, scope: String, target: String) {
                db.connection.prepareStatement(
                    "INSERT INTO moment_audience (moment_id, snapshot_version, scope, target_account_id, created_at) " +
                        "VALUES (?, ?, ?, ?, ?)",
                ).use { statement ->
                    statement.setString(1, moment)
                    statement.setLong(2, version)
                    statement.setString(3, scope)
                    statement.setString(4, target)
                    statement.setString(5, ts)
                    statement.executeUpdate()
                }
            }
            fun insertMediaRef(moment: String, position: Int, media: String) {
                db.connection.prepareStatement(
                    "INSERT INTO moment_media (moment_id, position, media_id) VALUES (?, ?, ?)",
                ).use { statement ->
                    statement.setString(1, moment)
                    statement.setInt(2, position)
                    statement.setString(3, media)
                    statement.executeUpdate()
                }
            }
            fun insertMedia(id: String, owner: String) {
                db.connection.prepareStatement(
                    "INSERT INTO media_asset (media_id, owner_account_id, media_type, format, storage_key, " +
                        "size_bytes, width, height, duration_ms, sha256, status, source, credential_id, " +
                        "created_at, updated_at) VALUES (?, ?, 'image', 'png', ?, 100, 320, 240, NULL, " +
                        "'${"a".repeat(64)}', 'available', 'app', NULL, ?, ?)",
                ).use { statement ->
                    statement.setString(1, id)
                    statement.setString(2, owner)
                    statement.setString(3, "originals/$id")
                    statement.setString(4, ts)
                    statement.setString(5, ts)
                    statement.executeUpdate()
                }
            }

            // 受众快照：作者哨兵行合法（非 specified 范围，D-A-072）
            insertAudience(uuid7d, 1, "all_contacts", uuid7)
            // 悬空外键：快照 target 必须是真实账号（空串哨兵被 FK 拒绝——M027 表结构守卫）
            shouldThrow<SQLException> {
                insertAudience(uuid7d, 2, "specified", "")
            }
            // scope 超出封闭清单
            shouldThrow<SQLException> {
                insertAudience(uuid7d, 2, "public", uuid7)
            }
            // 主键幂等：同一版本同一目标不得重复
            shouldThrow<SQLException> {
                insertAudience(uuid7d, 1, "all_contacts", uuid7)
            }
            // 快照版本非正
            shouldThrow<SQLException> {
                insertAudience(uuid7d, 0, "all_contacts", uuid7)
            }
            // 动态外键必须真实
            shouldThrow<SQLException> {
                insertAudience(uuid7e, 1, "all_contacts", uuid7)
            }

            // moment_media：媒体引用复合主键与外键守卫（附录 F 引用模型）
            insertMedia(uuid7f, uuid7)
            insertMediaRef(uuid7d, 0, uuid7f)
            shouldThrow<SQLException> { insertMediaRef(uuid7e, 0, uuid7f) } // 悬空动态 FK
            shouldThrow<SQLException> { insertMediaRef(uuid7d, 1, uuid7g) } // 悬空媒体 FK
            shouldThrow<SQLException> { insertMediaRef(uuid7d, 0, uuid7f) } // 同位置幂等
            shouldThrow<SQLException> { insertMediaRef(uuid7d, -1, uuid7f) } // position 非负

            // moment_comment：空白正文 / 枚举 / 悬空 FK 守卫
            fun insertComment(id: String, moment: String, author: String, content: String, status: String = "active") {
                db.connection.prepareStatement(
                    "INSERT INTO moment_comment (comment_id, moment_id, author_account_id, content, " +
                        "status, source, credential_id, created_at, updated_at) " +
                        "VALUES (?, ?, ?, ?, ?, 'app', NULL, ?, ?)",
                ).use { statement ->
                    statement.setString(1, id)
                    statement.setString(2, moment)
                    statement.setString(3, author)
                    statement.setString(4, content)
                    statement.setString(5, status)
                    statement.setString(6, ts)
                    statement.setString(7, ts)
                    statement.executeUpdate()
                }
            }
            insertComment(uuid7e, uuid7d, uuid7b, "评论")
            shouldThrow<SQLException> { insertComment(uuid7h, uuid7d, uuid7b, "  ") } // 空白正文
            shouldThrow<SQLException> { insertComment(uuid7h, uuid7d, uuid7b, "x", status = "hidden") } // 枚举封闭
            shouldThrow<SQLException> { insertComment(uuid7h, uuid7e, uuid7b, "x") } // 悬空动态 FK
            shouldThrow<SQLException> { insertComment("not-a-uuid", uuid7d, uuid7b, "x") } // 非 UUID v7

            // moment_like：一人一赞唯一（附录 11）+ 枚举守卫
            fun insertLike(moment: String, account: String, source: String = "app") {
                db.connection.prepareStatement(
                    "INSERT INTO moment_like (moment_id, account_id, source, credential_id, created_at) " +
                        "VALUES (?, ?, ?, NULL, ?)",
                ).use { statement ->
                    statement.setString(1, moment)
                    statement.setString(2, account)
                    statement.setString(3, source)
                    statement.setString(4, ts)
                    statement.executeUpdate()
                }
            }
            insertLike(uuid7d, uuid7b)
            shouldThrow<SQLException> { insertLike(uuid7d, uuid7b) } // 重复点赞
            shouldThrow<SQLException> { insertLike(uuid7d, uuid7b, source = "widget") } // source 封闭清单
            shouldThrow<SQLException> { insertLike(uuid7e, uuid7b) } // 悬空动态 FK

            // moment_draft：json_valid 守卫 + 类型封闭清单 + 按所有者单行 upsert
            fun insertDraft(owner: String, type: String = "moment", media: String = "[]") {
                db.connection.prepareStatement(
                    "INSERT INTO moment_draft (owner_account_id, draft_type, content, media_ids, updated_at) " +
                        "VALUES (?, ?, '', ?, ?)",
                ).use { statement ->
                    statement.setString(1, owner)
                    statement.setString(2, type)
                    statement.setString(3, media)
                    statement.setString(4, ts)
                    statement.executeUpdate()
                }
            }
            insertDraft(uuid7)
            insertDraft(uuid7b, media = "[\"$uuid7f\"]")
            shouldThrow<SQLException> { insertDraft(uuid7c, media = "not-json") } // json_valid
            shouldThrow<SQLException> { insertDraft(uuid7c, type = "post") } // 类型封闭清单
            // json_valid 只守 JSON 形态（[1,2] 为合法 JSON 不拒）；media_ids 必须为字符串
            // 数组的一致性由领域层守卫承接（D-A-072，M027 迁移注释口径）
        }
    }
}
