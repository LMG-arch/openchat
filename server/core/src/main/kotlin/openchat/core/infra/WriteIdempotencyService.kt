package openchat.core.infra

import openchat.contracts.error.OchErrorCode
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import java.sql.Connection

/**
 * 幂等框架（手册 2.7 / CFG-41 / 计划书 4.2 第 3 步 / T-P1-08）。
 *
 * - 幂等键按「凭证 ID + 幂等键」隔离：同一凭证重放返回首次业务结果与首次 meta；
 * - 参数指纹（规范化请求参数的 sha256）不同 → OCH-4001 冲突，不执行第二次写入；
 * - 保留期由部署配置 OCH_IDEMPOTENCY_RESULT_TTL_SECONDS（CFG-41）提供，禁止永久保留兜底；
 *   过期行在查找路径上惰性清除（到期即视为未命中，重放不可识别是 CFG-41 的设计语义）。
 */
class WriteIdempotencyService(private val db: SqliteDatabase) {

    /** 查找结果：MISS 未命中 / HIT 命中（返回首次结果）/ CONFLICT 同键不同参数。 */
    sealed interface Lookup {
        object Miss : Lookup
        data class Hit(val resultJson: String, val metaJson: String) : Lookup
        object Conflict : Lookup
    }

    /**
     * 查询幂等记录：过期即未命中并就地清除；指纹不一致判冲突（OCH-4001）。
     */
    fun lookup(callerScope: String, idempotencyKey: String, fingerprint: String, now: String): Lookup {
        val row = findByKey(callerScope, idempotencyKey) ?: return Lookup.Miss
        if (row.expiresAt < now) {
            deleteByKey(callerScope, idempotencyKey)
            return Lookup.Miss
        }
        if (row.fingerprint != fingerprint) return Lookup.Conflict
        return Lookup.Hit(row.resultJson, row.metaJson)
    }

    /**
     * 保存首次结果。必须在业务写事务连接上调用（幂等记录与业务表同事务原子生效，
     * 计划书 4.2 第 6 步）；主键冲突在此路径视为平台异常——查找先行，正常流不会重放写入。
     */
    fun store(
        connection: Connection,
        callerScope: String,
        accountId: String,
        endpoint: String,
        idempotencyKey: String,
        fingerprint: String,
        resultJson: String,
        metaJson: String,
        ttlSeconds: Long,
        now: String,
    ) {
        require(ttlSeconds > 0) { "幂等结果保留期必须为正整数（CFG-41 禁止永久保留兜底）" }
        val expiresAt = UtcClock.plusSeconds(now, ttlSeconds)
        connection.prepareStatement(
            "INSERT INTO write_idempotency (caller_scope, idempotency_key, account_id, endpoint, " +
                "request_fingerprint, result_json, meta_json, created_at, expires_at, updated_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        ).use { statement ->
            statement.setString(1, callerScope)
            statement.setString(2, idempotencyKey)
            statement.setString(3, accountId)
            statement.setString(4, endpoint)
            statement.setString(5, fingerprint)
            statement.setString(6, resultJson)
            statement.setString(7, metaJson)
            statement.setString(8, now)
            statement.setString(9, expiresAt)
            statement.setString(10, now)
            statement.executeUpdate()
        }
    }

    private data class Row(
        val fingerprint: String,
        val resultJson: String,
        val metaJson: String,
        val expiresAt: String,
    )

    private fun findByKey(callerScope: String, idempotencyKey: String): Row? =
        db.connection.prepareStatement(
            "SELECT request_fingerprint, result_json, meta_json, expires_at FROM write_idempotency " +
                "WHERE caller_scope = ? AND idempotency_key = ?",
        ).use { statement ->
            statement.setString(1, callerScope)
            statement.setString(2, idempotencyKey)
            statement.executeQuery().use { rs ->
                if (!rs.next()) return null
                Row(
                    fingerprint = rs.getString(1),
                    resultJson = rs.getString(2),
                    metaJson = rs.getString(3),
                    expiresAt = rs.getString(4),
                )
            }
        }

    private fun deleteByKey(callerScope: String, idempotencyKey: String) {
        db.connection.prepareStatement(
            "DELETE FROM write_idempotency WHERE caller_scope = ? AND idempotency_key = ?",
        ).use { statement ->
            statement.setString(1, callerScope)
            statement.setString(2, idempotencyKey)
            statement.executeUpdate()
        }
    }

    companion object {
        /** 幂等键参数冲突（OCH-4001）：同一凭证下幂等键重用但请求参数不同。 */
        class IdempotencyConflictException(idempotencyKey: String) :
            RuntimeException("幂等键重用但请求参数不同（OCH-4001）: $idempotencyKey") {
            val errorCode: OchErrorCode = OchErrorCode.OCH_4001
        }
    }
}
