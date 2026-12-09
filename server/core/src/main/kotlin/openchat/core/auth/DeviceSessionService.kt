package openchat.core.auth

import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import openchat.persistence.UuidV7
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * 设备会话领域服务（规格 11 DeviceSession / FR-ACC-001 / FR-ACC-017 / T-P1-02）。
 *
 * - 多设备可并存：一个账号可同时持有多个未撤销会话（M008 无唯一约束）；
 * - 单设备撤销不影响其他会话（FR-ACC-017 / T-P1-02 判据）；
 * - 令牌只存 SHA-256 哈希（附录 F / H23），明文仅在签发与刷新响应中出现一次；
 * - 刷新令牌一次一换（轮换后旧值失效，OCH-2004 语义），会话有效期绝对到期
 *   （CFG-07：到期必须重新认证；刷新只更换令牌、不延长会话寿命——禁止无限续期）；
 * - 撤销后任何令牌立即失效（verifyAccessToken 报 OCH-2003）。
 */
class DeviceSessionService(private val db: SqliteDatabase) {

    private val random = SecureRandom()

    /** 签发新设备会话：返回明文令牌（只在本次响应出现）。 */
    fun issue(
        accountId: String,
        deviceId: String,
        sessionTtlSeconds: Long,
        now: String = UtcClock.now(),
    ): IssuedDeviceSession {
        require(deviceId.isNotBlank()) { "device_id 不能为空（OCH-1007）" }
        require(sessionTtlSeconds > 0) { "session TTL 必须为正整数（CFG-07：禁止永不过期兜底）" }
        requireAccountNotBanned(db, accountId)
        val sessionId = UuidV7.generate()
        val accessToken = newToken()
        val refreshToken = newToken()
        val expiresAt = plusSeconds(now, sessionTtlSeconds)
        db.connection.prepareStatement(
            "INSERT INTO device_session (session_id, account_id, device_id, access_token_hash, " +
                "refresh_token_hash, expires_at, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
        ).use { statement ->
            statement.setString(1, sessionId)
            statement.setString(2, accountId)
            statement.setString(3, deviceId)
            statement.setString(4, sha256Hex(accessToken))
            statement.setString(5, sha256Hex(refreshToken))
            statement.setString(6, expiresAt)
            statement.setString(7, now)
            statement.setString(8, now)
            statement.executeUpdate()
        }
        return IssuedDeviceSession(session = byId(sessionId), accessToken = accessToken, refreshToken = refreshToken)
    }

    /**
     * 用刷新令牌恢复会话（FR-ACC-001 恢复会话）：令牌一次一换，旧刷新令牌立即失效。
     * 会话有效期不延长（到期必须重新认证，CFG-07）。
     */
    fun refresh(refreshToken: String, now: String = UtcClock.now()): IssuedDeviceSession {
        val refreshHash = sha256Hex(refreshToken)
        return db.transaction { connection ->
            val current = byHash("refresh_token_hash", refreshHash)
                ?: throw InvalidCredentialsException("刷新令牌无效")
            if (current.revokedAt != null) throw SessionRevokedException(current.sessionId)
            if (now > current.expiresAt) throw SessionExpiredException(current.sessionId)
            requireAccountNotBanned(db, current.accountId)
            val accessToken = newToken()
            val newRefreshToken = newToken()
            val updated = connection.prepareStatement(
                "UPDATE device_session SET access_token_hash = ?, refresh_token_hash = ?, " +
                    "updated_at = ?, row_version = row_version + 1 " +
                    "WHERE session_id = ? AND refresh_token_hash = ? AND revoked_at IS NULL",
            ).use { statement ->
                statement.setString(1, sha256Hex(accessToken))
                statement.setString(2, sha256Hex(newRefreshToken))
                statement.setString(3, now)
                statement.setString(4, current.sessionId)
                statement.setString(5, refreshHash)
                statement.executeUpdate()
            }
            if (updated == 0) {
                val latest = byId(current.sessionId)
                if (latest.revokedAt != null) throw SessionRevokedException(current.sessionId)
                throw InvalidCredentialsException("刷新令牌已轮换失效")
            }
            IssuedDeviceSession(
                session = byId(current.sessionId),
                accessToken = accessToken,
                refreshToken = newRefreshToken,
            )
        }
    }

    /** 访问令牌校验：撤销（OCH-2003）、过期（OCH-2002）分别显式拒绝。 */
    fun verifyAccessToken(accessToken: String, now: String = UtcClock.now()): DeviceSession {
        val session = findByAccessToken(accessToken)
            ?: throw InvalidCredentialsException("访问令牌无效")
        if (session.revokedAt != null) throw SessionRevokedException(session.sessionId)
        if (now > session.expiresAt) throw SessionExpiredException(session.sessionId)
        requireAccountNotBanned(db, session.accountId)
        return session
    }

    /** 撤销单台设备会话（FR-ACC-017）：其他会话不受影响；幂等（已撤销返回现状）。 */
    fun revoke(sessionId: String, now: String = UtcClock.now()): DeviceSession {
        val session = byId(sessionId)
        if (session.revokedAt == null) {
            db.connection.prepareStatement(
                "UPDATE device_session SET revoked_at = ?, updated_at = ?, " +
                    "row_version = row_version + 1 WHERE session_id = ?",
            ).use { statement ->
                statement.setString(1, now)
                statement.setString(2, now)
                statement.setString(3, sessionId)
                statement.executeUpdate()
            }
        }
        return byId(sessionId)
    }

    /** 一键撤销账号全部未撤销会话（注销流程 / 平台封禁使用），返回撤销数量。 */
    fun revokeAllForAccount(accountId: String, now: String = UtcClock.now()): Int =
        db.connection.prepareStatement(
            "UPDATE device_session SET revoked_at = ?, updated_at = ?, " +
                "row_version = row_version + 1 WHERE account_id = ? AND revoked_at IS NULL",
        ).use { statement ->
            statement.setString(1, now)
            statement.setString(2, now)
            statement.setString(3, accountId)
            statement.executeUpdate()
        }

    /** 会话列表（多设备管理页）：返回账号全部未撤销会话。 */
    fun listActiveForAccount(accountId: String): List<DeviceSession> {
        val out = mutableListOf<DeviceSession>()
        db.connection.prepareStatement(
            "SELECT session_id, account_id, device_id, expires_at, revoked_at, " +
                "created_at, updated_at, row_version FROM device_session " +
                "WHERE account_id = ? AND revoked_at IS NULL ORDER BY created_at",
        ).use { statement ->
            statement.setString(1, accountId)
            statement.executeQuery().use { rs ->
                while (rs.next()) out.add(mapRow(rs))
            }
        }
        return out
    }

    fun byId(sessionId: String): DeviceSession =
        db.connection.prepareStatement(
            "SELECT session_id, account_id, device_id, expires_at, revoked_at, " +
                "created_at, updated_at, row_version FROM device_session WHERE session_id = ?",
        ).use { statement ->
            statement.setString(1, sessionId)
            statement.executeQuery().use { rs ->
                if (!rs.next()) throw InvalidCredentialsException("设备会话不存在: $sessionId")
                mapRow(rs)
            }
        }

    private fun findByAccessToken(accessToken: String): DeviceSession? =
        byHash("access_token_hash", sha256Hex(accessToken))

    private fun findByRefreshToken(refreshToken: String): DeviceSession? =
        byHash("refresh_token_hash", sha256Hex(refreshToken))

    private fun byHash(column: String, hash: String): DeviceSession? =
        db.connection.prepareStatement(
            "SELECT session_id, account_id, device_id, expires_at, revoked_at, " +
                "created_at, updated_at, row_version FROM device_session WHERE $column = ?",
        ).use { statement ->
            statement.setString(1, hash)
            statement.executeQuery().use { rs ->
                if (!rs.next()) return null
                mapRow(rs)
            }
        }

    private fun mapRow(rs: java.sql.ResultSet): DeviceSession = DeviceSession(
        sessionId = rs.getString("session_id"),
        accountId = rs.getString("account_id"),
        deviceId = rs.getString("device_id"),
        expiresAt = rs.getString("expires_at"),
        revokedAt = rs.getString("revoked_at"),
        createdAt = rs.getString("created_at"),
        updatedAt = rs.getString("updated_at"),
        rowVersion = rs.getLong("row_version"),
    )

    /** 不透明随机令牌（256 位熵，Base64URL 无填充）。 */
    private fun newToken(): String {
        val bytes = ByteArray(TOKEN_BYTES)
        random.nextBytes(bytes)
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    companion object {
        private const val TOKEN_BYTES = 32

        fun plusSeconds(rfc3339Millis: String, seconds: Long): String =
            UtcClock.plusSeconds(rfc3339Millis, seconds)

        fun sha256Hex(value: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(value.toByteArray())
                .joinToString("") { "%02x".format(it) }
    }
}
