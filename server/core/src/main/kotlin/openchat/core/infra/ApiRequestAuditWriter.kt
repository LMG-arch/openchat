package openchat.core.infra

import openchat.contracts.model.Source
import java.sql.Connection

/**
 * 请求审计写入（M003 api_request / 手册 2.13 / 计划书 4.2 第 6 步）。
 *
 * - 每个请求恰好一行：成功记 `ok`，失败记 OCH- 错误码；
 * - 敏感参数只记字段名清单与 sha256 摘要（附录 F：脱敏后摘要存储，不保存明文正文或凭证）；
 * - 审计行只追加不修改（手册 2.13），本类不提供任何 UPDATE 入口。
 */
class ApiRequestAuditWriter {

    /** 一次请求的审计事实。成功与失败共用同一模型（管理命令与接口写操作共用同一审计模型）。 */
    data class Record(
        val requestId: String,
        val accountId: String?,
        val credentialId: String?,
        val source: Source,
        val endpoint: String,
        val result: String, // 'ok' 或 OCH- 错误码
        val idempotencyKey: String?,
        val serverSeq: Long?,
        val client: String?,
        val paramFields: List<String>,
        val paramsDigest: String,
        val occurredAt: String,
    )

    /**
     * 重放路径审计（幂等命中，D-A-440）：未执行业务写入的重试仍须留行，但调用方可以复用
     * 同一 `X-Openchat-Request-Id` 重试——该值就是 `api_request` 主键，直接 INSERT 会 UNIQUE
     * 冲突。处理口径：
     * - 无既有行 → 正常追加一行；
     * - 既有行与本次逻辑请求完全同源（同账号 / 凭证 / endpoint / 幂等键且 result = ok）→
     *   视为同一逻辑请求已记账，**不重复写、不改动既有行**（审计行只追加不修改）；
     * - 既有行属于其它逻辑请求 → 抛 [IllegalStateException]，由管线转为稳定 OCH-7002，
     *   不静默覆盖他人审计行、不返回未记账的成功结果。
     */
    fun recordReplay(connection: Connection, record: Record) {
        val existing = existingFor(connection, record.requestId)
        if (existing != null) {
            if (existing.isSameLogicalRequestAs(record)) return
            throw IllegalStateException(
                "request_id 已被其它请求占用，审计行不可覆盖（拒绝重复写入失败审计行）",
            )
        }
        record(connection, record)
    }

    private data class ExistingRow(
        val accountId: String?,
        val credentialId: String?,
        val endpoint: String,
        val result: String,
        val idempotencyKey: String?,
    ) {
        fun isSameLogicalRequestAs(record: Record): Boolean =
            accountId == record.accountId &&
                credentialId == record.credentialId &&
                endpoint == record.endpoint &&
                result == record.result &&
                idempotencyKey == record.idempotencyKey
    }

    private fun existingFor(connection: Connection, requestId: String): ExistingRow? =
        connection.prepareStatement(
            "SELECT account_id, credential_id, endpoint, result, idempotency_key " +
                "FROM api_request WHERE request_id = ?",
        ).use { statement ->
            statement.setString(1, requestId)
            statement.executeQuery().use { rs ->
                if (!rs.next()) {
                    null
                } else {
                    ExistingRow(
                        accountId = rs.getString(1),
                        credentialId = rs.getString(2),
                        endpoint = rs.getString(3),
                        result = rs.getString(4),
                        idempotencyKey = rs.getString(5),
                    )
                }
            }
        }

    /** 在调用方提供的事务连接上追加审计行（写操作与业务表同事务，计划书 4.2 第 6 步）。 */
    fun record(connection: Connection, record: Record) {
        require(record.result.isNotEmpty()) { "审计 result 不能为空" }
        val redacted = buildString {
            append("{\"fields\":[")
            record.paramFields.joinTo(this, ",") { "\"$it\"" }
            append("],\"digest\":\"").append(record.paramsDigest).append("\"}")
        }
        connection.prepareStatement(
            "INSERT INTO api_request (request_id, account_id, credential_id, source, endpoint, result, " +
                "idempotency_key, request_params_redacted, occurred_at, created_at, updated_at, " +
                "row_version, server_seq, client) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?)",
        ).use { statement ->
            statement.setString(1, record.requestId)
            statement.setString(2, record.accountId)
            statement.setString(3, record.credentialId)
            statement.setString(4, record.source.wire())
            statement.setString(5, record.endpoint)
            statement.setString(6, record.result)
            statement.setString(7, record.idempotencyKey)
            statement.setString(8, redacted)
            statement.setString(9, record.occurredAt)
            statement.setString(10, record.occurredAt)
            statement.setString(11, record.occurredAt)
            record.serverSeq?.let { statement.setLong(12, it) } ?: statement.setNull(12, java.sql.Types.INTEGER)
            statement.setString(13, record.client)
            statement.executeUpdate()
        }
    }
}

/** Source 枚举的线格式（contracts Source 与 api_request CHECK 约束同一值清单）。 */
fun Source.wire(): String = when (this) {
    Source.APP -> "app"
    Source.AGENT -> "agent"
    Source.WEB -> "web"
    Source.ADMIN -> "admin"
}

/**
 * 请求审计只读查询（T-P2-09 用量面 / 规格 12.2 第 12 项 / 手册 2.13「审计查询只返回
 * 调用方有权查看的范围」）：只返回本人账号的审计行（服务端过滤，无跨账号查询面）。
 *
 * - 按 request_id（UUID v7，字典序 = 时间单调序）升序 keyset 游标分页（afterRequestId
 *   位点之后取 limit 行，T-P2-09 路由面）；
 * - 审计行只追加不修改，本类无任何写入入口；
 * - 参数与凭证明细不在本面回显（审计行参数只记字段名清单与摘要，附录 F）。
 */
class ApiRequestAuditReader(private val db: openchat.persistence.SqliteDatabase) {

    data class UsageRow(
        val requestId: String,
        val endpoint: String,
        val result: String,
        val idempotencyKey: String?,
        val serverSeq: Long?,
        val occurredAt: String,
    )

    fun forAccount(accountId: String, afterRequestId: String, limit: Int): List<UsageRow> {
        require(limit > 0) { "审计查询 limit 必须为正" }
        return db.connection.prepareStatement(
            "SELECT request_id, endpoint, result, idempotency_key, server_seq, occurred_at " +
                "FROM api_request WHERE account_id = ? AND request_id > ? " +
                "ORDER BY request_id ASC LIMIT ?",
        ).use { statement ->
            statement.setString(1, accountId)
            statement.setString(2, afterRequestId)
            statement.setInt(3, limit)
            statement.executeQuery().use { rs ->
                val out = mutableListOf<UsageRow>()
                while (rs.next()) {
                    val serverSeq = rs.getLong("server_seq")
                    out.add(
                        UsageRow(
                            requestId = rs.getString("request_id"),
                            endpoint = rs.getString("endpoint"),
                            result = rs.getString("result"),
                            idempotencyKey = rs.getString("idempotency_key"),
                            serverSeq = if (rs.wasNull()) null else serverSeq,
                            occurredAt = rs.getString("occurred_at"),
                        ),
                    )
                }
                out
            }
        }
    }
}
