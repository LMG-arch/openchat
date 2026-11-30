package openchat.server

import openchat.core.infra.ApiRequestAuditWriter
import openchat.persistence.SqliteDatabase

/**
 * 失败路径审计写入（D-A-441，D-A-440 ① 同族）。
 *
 * 匿名 / 管理面路由不经 `WritePipeline`，失败审计此前写成
 * `db.transaction { audit.record(...) }; throw exc`。`X-Openchat-Request-Id` 由调用方提供而
 * `api_request.request_id` 是主键：同一 request_id 被复用时审计 INSERT 的 UNIQUE 冲突会顶替
 * 原始领域错误码（如 OCH-2001 / OCH-4001），返回 OCH-7002，违反手册 2.5「已登记码回显领域
 * 语义」。本助手按 D-A-440 口径兜底：审计写失败只记 stderr，调用方随后始终抛原异常。
 */
internal fun recordFailureAuditQuietly(
    db: SqliteDatabase,
    audit: ApiRequestAuditWriter,
    record: ApiRequestAuditWriter.Record,
) {
    try {
        db.transaction { connection -> audit.record(connection, record) }
    } catch (auditExc: Throwable) {
        System.err.println(
            "failure audit write skipped for ${record.endpoint} request ${record.requestId}: ${auditExc.message}",
        )
    }
}
