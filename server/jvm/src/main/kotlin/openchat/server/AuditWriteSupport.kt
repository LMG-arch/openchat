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
) = recordAuditQuietly(db, audit, record, "failure")

/**
 * 成功路径审计写入（D-A-447，承接审查交接 SUGGESTION-1，D-A-441 同族对称补齐）。
 *
 * 匿名 / 管理面路由的成功审计此前是分事务裸 `db.transaction { audit.record(...) }`，且位于
 * 业务提交之后。调用方复用 `X-Openchat-Request-Id`（契约允许的追踪 ID）时，第二次成功认证
 * 的审计 INSERT 触发 `api_request.request_id` 主键 UNIQUE 冲突 → SQLException 冒泡 →
 * OCH-7002；而此时设备会话 / 凭证已落库、明文令牌只存在于未发出的成功响应里，用户看到
 * 「平台内部错误」并丢失令牌，留下孤儿会话。与 D-A-440 / D-A-441 已确立的「审计写失败不得
 * 覆盖主结果」口径对称：审计写失败只记 stderr，随后照常返回成功响应。分事务结构不变
 * （不触碰 D-A-125 取舍）；治理面处置 / 封禁 / 解封与业务同事务的审计不在此列。
 */
internal fun recordSuccessAuditQuietly(
    db: SqliteDatabase,
    audit: ApiRequestAuditWriter,
    record: ApiRequestAuditWriter.Record,
) = recordAuditQuietly(db, audit, record, "success")

private fun recordAuditQuietly(
    db: SqliteDatabase,
    audit: ApiRequestAuditWriter,
    record: ApiRequestAuditWriter.Record,
    phase: String,
) {
    try {
        db.transaction { connection -> audit.record(connection, record) }
    } catch (auditExc: Throwable) {
        System.err.println(
            "$phase audit write skipped for ${record.endpoint} request ${record.requestId}: ${auditExc.message}",
        )
    }
}
