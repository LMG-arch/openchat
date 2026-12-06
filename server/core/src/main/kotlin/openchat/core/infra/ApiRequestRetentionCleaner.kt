package openchat.core.infra

import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * 脱密审计日志保留期清理器（CFG-57 `OCH_LOG_PRIVACY_RETENTION_DAYS` / KI-018 / D-A-550）：
 *
 * 按最小留存原则定期清理超过 [retentionDays] 天的 `api_request` 脱密审计记录，
 * 使运维按附录 I CFG-57 设置的隐私数据保留天数在服务端真实生效。
 */
class ApiRequestRetentionCleaner(
    private val db: SqliteDatabase,
    val retentionDays: Int,
) {
    init {
        require(retentionDays > 0) {
            "隐私审计保留天数（CFG-57 OCH_LOG_PRIVACY_RETENTION_DAYS）必须为正整数: $retentionDays"
        }
    }

    /** 计算给定 UTC 基准时间对应的清理截止时间戳（RFC 3339 毫秒 UTC）。 */
    fun cutoffIso(now: String = UtcClock.now()): String {
        val instant = Instant.parse(now).minus(Duration.ofDays(retentionDays.toLong()))
        return UTC_MILLIS_FMT.format(instant)
    }

    /** 删除 `occurred_at < cutoffIso(now)` 的过期 `api_request` 行，返回实际清理行数。 */
    fun purgeExpired(now: String = UtcClock.now()): Int {
        val cutoff = cutoffIso(now)
        return db.transaction { connection ->
            connection.prepareStatement(
                "DELETE FROM api_request WHERE occurred_at < ?",
            ).use { st ->
                st.setString(1, cutoff)
                st.executeUpdate()
            }
        }
    }

    companion object {
        private val UTC_MILLIS_FMT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)
    }
}
