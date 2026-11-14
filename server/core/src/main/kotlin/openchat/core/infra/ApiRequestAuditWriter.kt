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
