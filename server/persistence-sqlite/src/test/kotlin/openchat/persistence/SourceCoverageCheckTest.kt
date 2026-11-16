package openchat.persistence

import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * `source` 标注与凭证 ID 全量覆盖检查（T-P5-01 / H06 / FR-ACC-013 / FR-MSG-025 /
 * 规格 175 / 176 / 10.16.6）。
 *
 * 判据锚点（计划书 T-P5-01：「所有写表均有来源」）：
 * - **写表清单封闭**：写操作表（承载账号 / Agent 写入业务行的表）必须每张都含
 *   `source` 与 `credential_id` 两列，逐表枚举不得遗漏；新写表未登记即失败；
 * - **来源枚举层强制**：`source` 列 CHECK 约束真的拒绝白名单外取值（守卫失效用例，
 *   防止「列在场但无约束」的空壳覆盖）；
 * - **基础设施表例外清单封闭**：迁移版本 / 幂等 / 序号 / 计数等无主体写入的纯机制表
 *   不要求来源列，但必须是显式登记清单——未登记的豁免即失败（防止新写表静默漏检）；
 * - **CFG-34 不影响列覆盖**（规格 175 / 176）：来源列恒存在且恒非空，开关只门控对外
 *   展示；覆盖检查在库层结构上成立，与运行时开关无关。
 *
 * 本测试是 T-P5-01「覆盖检查报告」的机读部分：报告结论 = 本测试全绿 + 逐条 ACK 见
 * `docs/coverage/source-coverage.md`。
 */
class SourceCoverageCheckTest {

    private val roots = mutableListOf<Path>()

    @AfterEach
    fun cleanup() {
        roots.forEach { dir ->
            Files.walk(dir).use { stream ->
                stream.sorted(java.util.Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
        roots.clear()
    }

    private fun openDb(): SqliteDatabase {
        val dir = Path.of("build", "test-data", "sourcecoverage-${System.nanoTime()}").toAbsolutePath()
        Files.createDirectories(dir)
        roots.add(dir)
        return SqliteDatabase.open(DataRoot.of(dir, resolvedFrom = "test"))
    }

    private fun columnsOf(db: SqliteDatabase, table: String): List<String> =
        db.connection.prepareStatement("PRAGMA table_info($table)").use { statement ->
            statement.executeQuery().use { rs ->
                val out = mutableListOf<String>()
                while (rs.next()) out.add(rs.getString("name"))
                out
            }
        }

    private fun tablesOf(db: SqliteDatabase): List<String> =
        db.connection.prepareStatement(
            "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' " +
                "ORDER BY name",
        ).use { statement ->
            statement.executeQuery().use { rs ->
                val out = mutableListOf<String>()
                while (rs.next()) out.add(rs.getString(1))
                out
            }
        }

    /**
     * 写操作表清单（全部承载账号 / Agent 业务写入的表，H06「所有写表均有来源」）。
     * 新写表必须在此登记，否则 [write tables are all registered with source and credential id] 失败。
     */
    private val writeTables = listOf(
        // 账号与资料域（FR-ACC-013：每次变更记录 source）
        "account_profile", "account_presence", "agent_credential",
        // 推送令牌登记（KI-011 / 规格 637 行：通知目标不是业务主数据，但写入同样留痕）
        "push_token",
        // 消息域（FR-MSG-025：每条消息携带 source 与凭证 ID）
        "message", "message_recall", "message_tombstone", "message_read_position",
        // 媒体域（FR-MED-001 / 004）
        "media_asset",
        // 动态域（FR-MOM-001 / 010 / 011）
        "moment", "moment_comment", "moment_like",
        // 群与治理域（T-P6-01 / FR-GRP-003 / FR-GOV / H06）
        "group_conversation", "group_member", "report", "moderation_action",
        "governance_account_ban",
        // 注销流程（T-P6-07 / FR-STS-004：申请与确认凭证均记录 source 与凭证 ID）
        "account_deletion", "account_deletion_confirmation",
        // 管理面写表（source=admin）
        "backup_manifest", "theme_definition",
        // 审计表本体（H06 追溯载体）
        "api_request",
    )

    /**
     * 仅有 `source`、无 `credential_id` 的写表（契约设计使然，非漏检）：
     *
     * `event` 行是**对外投递的信封副本**，其字段集由冻结契约
     * `contracts/schemas/event-envelope.schema.json` 的 `EventEnvelope` 闭集定义
     * （`additionalProperties: false`，字段集不含 `credential_id`，CK-02 生成物据此产出）。
     * 同一写的凭证标识由同事务的 `api_request` 审计行承载（H06 追溯链：审计行 →
     * 端点 / 结果 / 凭证 ID；事件行 → 接收面 / 序号 / 来源），因此事件行**恒有 source**
     * 但按契约不含凭证列。给事件表加列会同时破坏信封闭集与已有双通道序列化（H20），
     * 属保守口径下不应做的事（D-A-078）。
     */
    private val sourceOnlyWriteTables = listOf("event")

    /**
     * 基础设施 / 纯机制表豁免清单：不承载主体业务写入，故不要求 source / credential_id。
     * 显式登记而非通配豁免——新表落在两侧之外即失败。
     */
    private val infraTables = listOf(
        "schema_migrations", "server_identity", "server_sequence", "write_idempotency",
        "account", "device_session", "self_registration", "password_credential",
        "registration_invite", "registration_source_ban",
        "relation", "relation_request", "account_remark", "relation_block",
        "conversation", "agent_subscription", "event_delivery",
        "media_transcription", "message_media_ref",
        "moment_audience", "moment_media", "moment_draft",
    )

    @Test
    fun `every table is registered as either write table or infra table`() {
        openDb().use { db ->
            val actual = tablesOf(db)
            // 封闭性守卫：实际表集合 = 写表清单 ∪ 豁免清单，两侧不得有重叠、不得有第三类
            actual shouldContainExactly (writeTables + sourceOnlyWriteTables + infraTables).sorted()
            writeTables.intersect(infraTables.toSet()) shouldBe emptySet<String>()
            writeTables.intersect(sourceOnlyWriteTables.toSet()) shouldBe emptySet<String>()
            sourceOnlyWriteTables.intersect(infraTables.toSet()) shouldBe emptySet<String>()
        }
    }

    @Test
    fun `write tables are all registered with source and credential id`() {
        openDb().use { db ->
            val missing = mutableListOf<String>()
            // 全量写表：source 与 credential_id 两列都必须在场（H06「所有写表均有来源」）
            writeTables.forEach { table ->
                val columns = columnsOf(db, table)
                if (!columns.contains("source")) missing.add("$table.source")
                if (!columns.contains("credential_id")) missing.add("$table.credential_id")
            }
            // 信封副本写表：source 必须在场；credential_id 按冻结信封契约不设列（D-A-078）
            sourceOnlyWriteTables.forEach { table ->
                val columns = columnsOf(db, table)
                if (!columns.contains("source")) missing.add("$table.source")
                if (columns.contains("credential_id")) missing.add("$table.unexpected-credential_id")
            }
            // 覆盖检查报告核心结论：所有写表均有来源标注；凭证 ID 覆盖除按契约豁免者外齐备
            missing shouldBe emptyList()
        }
    }

    @Test
    fun `source column rejects values outside the registered enum`() {
        openDb().use { db ->
            // 持久化模块不依赖 core（依赖方向矩阵）：用最小合法行直接造账号
            val accountId = UuidV7.generate()
            val now = UtcClock.now()
            db.connection.prepareStatement(
                "INSERT INTO account (account_id, actor_type, status, register_channel, " +
                    "created_at, updated_at) VALUES (?, 'human', 'active', 'human', ?, ?)",
            ).use { statement ->
                statement.setString(1, accountId)
                statement.setString(2, now)
                statement.setString(3, now)
                statement.executeUpdate()
            }
            db.connection.autoCommit = false
            try {
                // 合法枚举值可写（app / agent / web / admin 四值，契约登记封闭清单）
                listOf("app", "agent", "web", "admin").forEach { source ->
                    db.connection.prepareStatement(
                        "INSERT INTO account_profile (account_id, display_name, profile_version, source, " +
                            "created_at, updated_at) VALUES (?, ?, 1, ?, ?, ?) " +
                            "ON CONFLICT(account_id) DO UPDATE SET source = excluded.source",
                    ).use { statement ->
                        statement.setString(1, accountId)
                        statement.setString(2, "资料-$source")
                        statement.setString(3, source)
                        statement.setString(4, now)
                        statement.setString(5, now)
                        statement.executeUpdate()
                    }
                }

                // 白名单外取值必须被 CHECK 拒绝（守卫失效用例：列在场但无约束即为空壳覆盖）
                listOf("unknown", "APP", "", "internal").forEach { bad ->
                    val rejected = runCatching {
                        db.connection.prepareStatement(
                            "INSERT INTO account_profile (account_id, display_name, profile_version, source, " +
                                "created_at, updated_at) VALUES (?, '坏来源', 2, ?, ?, ?) " +
                                "ON CONFLICT(account_id) DO UPDATE SET source = excluded.source",
                        ).use { statement ->
                            statement.setString(1, accountId)
                            statement.setString(2, bad)
                            statement.setString(3, now)
                            statement.setString(4, now)
                            statement.executeUpdate()
                        }
                    }.isFailure
                    rejected shouldBe true
                }
            } finally {
                db.connection.rollback()
                db.connection.autoCommit = true
            }
        }
    }

    @Test
    fun `source column is not null on every write table so cfg34 toggle cannot blank it`() {
        openDb().use { db ->
            // 规格 175 / 176：CFG-34 关闭只让字段可空（对外展示），库层仍恒有来源
            (writeTables + sourceOnlyWriteTables).forEach { table ->
                val notNull = db.connection.prepareStatement("PRAGMA table_info($table)").use { statement ->
                    statement.executeQuery().use { rs ->
                        var found: Boolean? = null
                        while (rs.next()) {
                            if (rs.getString("name") == "source") {
                                found = rs.getInt("notnull") == 1
                            }
                        }
                        found
                    }
                }
                (notNull ?: error("$table 缺少 source 列")).shouldBe(true)
            }
        }
    }
}
