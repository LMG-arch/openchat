package openchat.registration

import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import openchat.persistence.UuidV7
import java.security.SecureRandom

/**
 * 邀请码生命周期领域服务（CFG-26 / FR-ACC-011 / OCH-2005 / T-P1-04）。
 *
 * - 邀请码明文只在签发响应出现一次，服务端只保留 SHA-256 摘要（H23 同口径）；
 * - OCH-2005 三种无效形态：不存在（无匹配摘要）、已过期（expires_at 越界）、
 *   已用尽（used_count 达到 max_uses）；管理员吊销（revoked_at）同样判无效；
 * - 消费为原子操作：UPDATE ... WHERE used_count < max_uses 按受影响行数判定，
 *   并发消费不读后写，不会超发。
 */
class RegistrationInviteService(private val db: SqliteDatabase) {

    private val random = SecureRandom()

    /** 当前时间是否处于邀请可用期内（未吊销且未过期）。 */
    fun isUsable(invite: RegistrationInvite, now: String): Boolean =
        invite.revokedAt == null && now <= invite.expiresAt

    /** 剩余可用次数（已吊销为 0）。 */
    fun remainingUses(invite: RegistrationInvite): Int =
        if (invite.revokedAt == null) invite.maxUses - invite.usedCount else 0

    /**
     * 签发新邀请码：返回明文邀请码（只在本次响应出现）。
     *
     * [method] 必须是已登记的验证方式；[maxUses] ≥ 1（一份邀请码可签给多个 Agent 使用，
     * 由部署者决定）；[ttlSeconds] > 0（邀请码必须有过期时间，不允许永不过期）。
     */
    fun issue(
        method: VerificationMethod,
        maxUses: Int,
        ttlSeconds: Long,
        now: String = UtcClock.now(),
    ): IssuedRegistrationInvite {
        require(maxUses >= 1) { "邀请码可用次数必须 ≥ 1: $maxUses" }
        require(ttlSeconds > 0) { "邀请码有效期必须为正整数（禁止 0 或负数）: $ttlSeconds" }
        val inviteId = UuidV7.generate()
        val code = newInviteCode()
        db.connection.prepareStatement(
            "INSERT INTO registration_invite (invite_id, method, code_digest, max_uses, " +
                "used_count, expires_at, created_at, updated_at) VALUES (?, ?, ?, ?, 0, ?, ?, ?)",
        ).use { statement ->
            statement.setString(1, inviteId)
            statement.setString(2, method.wire)
            statement.setString(3, sha256Hex(code))
            statement.setInt(4, maxUses)
            statement.setString(5, UtcClock.plusSeconds(now, ttlSeconds))
            statement.setString(6, now)
            statement.setString(7, now)
            statement.executeUpdate()
        }
        return IssuedRegistrationInvite(invite = byId(inviteId), code = code)
    }

    /** 吊销邀请码（管理员处置）：幂等；已吊销返回现状。吊销后立即判 OCH-2005 无效。 */
    fun revoke(inviteId: String, now: String = UtcClock.now()): RegistrationInvite {
        val current = byId(inviteId)
        if (current.revokedAt != null) return current
        db.connection.prepareStatement(
            "UPDATE registration_invite SET revoked_at = ?, updated_at = ?, " +
                "row_version = row_version + 1 WHERE invite_id = ?",
        ).use { statement ->
            statement.setString(1, now)
            statement.setString(2, now)
            statement.setString(3, inviteId)
            statement.executeUpdate()
        }
        return byId(inviteId)
    }

    fun byId(inviteId: String): RegistrationInvite =
        findByColumn("invite_id", inviteId) ?: throw InviteNotFoundException(inviteId)

    fun findByCode(code: String): RegistrationInvite? = findByColumn("code_digest", sha256Hex(code))

    /**
     * 原子消费一次邀请额度：受影响行数为 0 表示邀请不存在 / 已吊销 / 已过期 / 已用尽，
     * 统一判 [InviteInvalidException]（OCH-2005），不区分具体形态（不泄露邀请状态细节）。
     */
    fun consume(code: String, method: VerificationMethod, now: String): RegistrationInvite {
        if (code.isBlank()) throw InviteInvalidException()
        db.connection.prepareStatement(
            "UPDATE registration_invite SET used_count = used_count + 1, updated_at = ?, " +
                "row_version = row_version + 1 WHERE code_digest = ? AND method = ? " +
                "AND revoked_at IS NULL AND ? <= expires_at AND used_count < max_uses",
        ).use { statement ->
            statement.setString(1, now)
            statement.setString(2, sha256Hex(code))
            statement.setString(3, method.wire)
            statement.setString(4, now)
            if (statement.executeUpdate() == 0) throw InviteInvalidException()
        }
        return findByCode(code)!!
    }

    private fun findByColumn(column: String, value: String): RegistrationInvite? {
        require(column in LOOKUP_COLUMNS) { "未登记的邀请查询列: $column" }
        return db.connection.prepareStatement(
            "$SELECT_COLUMNS FROM registration_invite WHERE $column = ?",
        ).use { statement ->
            statement.setString(1, value)
            statement.executeQuery().use { rs ->
                if (!rs.next()) return null
                RegistrationInvite(
                    inviteId = rs.getString("invite_id"),
                    method = VerificationMethod.fromWire(rs.getString("method"))
                        ?: throw IllegalStateException("邀请方式超出登记枚举: ${rs.getString("method")}"),
                    codeDigest = rs.getString("code_digest"),
                    maxUses = rs.getInt("max_uses"),
                    usedCount = rs.getInt("used_count"),
                    expiresAt = rs.getString("expires_at"),
                    revokedAt = rs.getString("revoked_at"),
                    createdAt = rs.getString("created_at"),
                    updatedAt = rs.getString("updated_at"),
                    rowVersion = rs.getLong("row_version"),
                )
            }
        }
    }

    /** 256 位不透明邀请码（Base64URL 无填充）；明文只在签发响应出现一次。 */
    private fun newInviteCode(): String {
        val bytes = ByteArray(INVITE_CODE_BYTES)
        random.nextBytes(bytes)
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    fun sha256Hex(value: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray())
            .joinToString("") { "%02x".format(it) }

    companion object {
        private const val INVITE_CODE_BYTES = 32

        private const val SELECT_COLUMNS =
            "SELECT invite_id, method, code_digest, max_uses, used_count, expires_at, " +
                "revoked_at, created_at, updated_at, row_version"

        private val LOOKUP_COLUMNS = setOf("invite_id", "code_digest")
    }
}

/** 邀请不存在（管理侧按 ID 查询时）；校验路径对调用方统一判 OCH-2005 不泄露细节。 */
class InviteNotFoundException(inviteId: String) : RuntimeException("邀请不存在: $inviteId")

/** registration_invite 行的可查询视图：不含邀请码摘要以外的任何明文。 */
data class RegistrationInvite(
    val inviteId: String,
    val method: VerificationMethod,
    val codeDigest: String,
    val maxUses: Int,
    val usedCount: Int,
    val expiresAt: String,
    val revokedAt: String?,
    val createdAt: String,
    val updatedAt: String,
    val rowVersion: Long,
)

/** 签发结果：明文邀请码只在本次响应出现一次。 */
data class IssuedRegistrationInvite(
    val invite: RegistrationInvite,
    val code: String,
)
