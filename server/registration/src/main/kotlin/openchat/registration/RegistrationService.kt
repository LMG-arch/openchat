package openchat.registration

import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.auth.AgentCredentialService
import openchat.core.auth.IssuedAgentCredential
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import openchat.persistence.UuidV7

/**
 * 注册双通道共用创建服务（规格 10.12 / FR-ACC-005 / FR-ACC-011 / H04 / H08 / SEC-016 / T-P1-04）。
 *
 * 账号创建只有一条领域路径：真人注册与 Agent 自助注册都调用 [AccountService.create]
 * （规格 10.12：差异只在认证方式与风控策略，生成账号在接口、数据与权限上完全等价）。
 *
 * 真人通道：创建账号 + 用户名密码凭据（FR-ACC-001，哈希与盐由 PasswordCredentialService 处理）。
 * Agent 自助通道：风控闸（开关 → 封禁 → 速率 → 配额 → 邀请）逐道通过后创建账号并立即签发
 * 首份凭证（规格 10.12：创建账号 → 立即获得凭证并驱动账号）；每次尝试（成功与拒绝）都写入
 * self_registration 审计留痕（M010），邀请材料只存摘要（附录 F / H23 同口径）。
 *
 * 配额与速率的计数直接取自 self_registration 审计行：配额按 UTC 日统计该来源的 accepted 行，
 * 速率按时间窗统计该来源的全部尝试行——审计表即计数器，重启不失忆，且计数可逐行对账。
 */
class RegistrationService(
    private val db: SqliteDatabase,
    /**
     * 自助注册策略（FG-03 `GET /self-registration/policy` 的唯一事实源）。
     * 只暴露策略事实，不含任何账号信息——查询政策不得成为账号枚举入口。
     */
    val policy: RegistrationPolicy,
    private val inviteService: RegistrationInviteService = RegistrationInviteService(db),
) {

    private val accounts = AccountService(db)
    private val credentials = AgentCredentialService(db)

    /** 本策略下自助注册是否开放（CFG-25）；服务器元信息（T-P1-07）直接复读本字段。 */
    val selfRegistrationEnabled: Boolean get() = policy.selfRegistrationEnabled

    /** 已登记的验证方式（CFG-26）；关闭状态下为 null。 */
    val verificationMethod: VerificationMethod? get() = policy.verificationMethod

    /**
     * 真人注册通道：创建账号并建立用户名密码凭据。
     *
     * 与自助通道共用同一创建路径（FR-ACC-005）；真人通道不经过自助注册风控闸
     * （CFG-25 关闭只影响自助通道，真人注册不受影响），但用户名唯一性与密码强哈希
     * 判据完全一致。
     */
    fun registerHuman(
        displayName: String,
        username: String,
        password: String,
        hashParams: openchat.core.auth.PasswordHashParams,
        actorType: ActorType = ActorType.HUMAN,
        now: String = UtcClock.now(),
    ): HumanRegistrationOutcome {
        // 输入校验前置：账号创建与密码凭据在同事务内原子生效，失败整体回滚不留孤儿账号
        require(displayName.isNotBlank()) { "displayName 不能为空（OCH-1007）" }
        return db.transaction {
            val account = accounts.create(actorType, openchat.core.account.RegisterChannel.HUMAN, displayName, now = now)
            val passwordCredential = openchat.core.auth.PasswordCredentialService(db)
                .create(account.accountId, username, password, hashParams, now = now)
            HumanRegistrationOutcome(
                accountId = account.accountId,
                username = passwordCredential.username,
            )
        }
    }

    /**
     * Agent 自助注册通道（FR-ACC-011 / SEC-016）。
     *
     * 风控闸顺序（fail closed，先便宜后昂贵）：
     * 1. CFG-25 开关（关闭即拒绝，已有账号不受影响）；
     * 2. 输入校验（来源标识 / 展示名 / 凭证有效期）；
     * 3. 来源封禁（FR-ACC-011 异常封禁）；
     * 4. 速率窗口（CFG-28，含被拒绝的尝试）；
     * 5. 每来源每日配额（CFG-27，只计成功注册）；
     * 6. 邀请 / 验证（CFG-26，原子消费，OCH-2005）；
     * 7. 创建账号 + 立即签发首份凭证（H08：权限集合不含管理员能力）；
     * 8. 审计留痕（self_registration，accepted / rejected 全量留痕）。
     *
     * [credentialTtlSeconds] 为首份凭证有效期（必填，D-A-016 同口径：不接受永不过期凭证）；
     * [credentialMaxPerAccount] 来自 CFG-30（部署配置显式传入）。
     */
    fun registerAgentSelf(
        sourceIdentifier: String,
        inviteCode: String,
        displayName: String,
        actorType: ActorType,
        credentialTtlSeconds: Long,
        credentialMaxPerAccount: Int,
        now: String = UtcClock.now(),
    ): RegistrationOutcome {
        // 1. 开关：关闭后仅拒绝新自助注册，已有账号与凭证完全不受影响（CFG-25）
        if (!policy.selfRegistrationEnabled) {
            audit(sourceIdentifier, inviteCode, accountId = null, result = RESULT_REJECTED, now = now)
            throw SelfRegistrationDisabledException()
        }
        // 2. 输入校验（OCH-1007 语义）：来源标识是风控与审计的主体，必须非空
        require(sourceIdentifier.isNotBlank()) { "source_identifier 不能为空（OCH-1007）" }
        require(displayName.isNotBlank()) { "displayName 不能为空（OCH-1007）" }
        require(credentialTtlSeconds > 0) {
            "凭证有效期必须为正整数（规格 11 要求凭证必须带过期时间）: $credentialTtlSeconds"
        }
        // 3. 来源封禁：封禁只拒绝新注册，不触碰已注册账号（FR-ACC-011 异常封禁）
        findActiveBan(sourceIdentifier, now)?.let { ban ->
            audit(sourceIdentifier, inviteCode, accountId = null, result = RESULT_REJECTED, now = now)
            throw RegistrationSourceBannedException(sourceIdentifier, ban.reason)
        }
        // 4. 速率窗口（CFG-28）：窗口内全部尝试计数，超限返回建议退避（CFG-35）
        val windowStart = UtcClock.plusSeconds(now, -policy.rateLimitWindowSeconds)
        val windowAttempts = countAttemptsSince(sourceIdentifier, windowStart, now)
        if (windowAttempts >= policy.rateLimitRequests) {
            audit(sourceIdentifier, inviteCode, accountId = null, result = RESULT_REJECTED, now = now)
            throw RegistrationRateLimitedException(
                sourceIdentifier, policy.rateLimitRequests, policy.rateLimitWindowSeconds,
                policy.retryAfterSeconds,
            )
        }
        // 5. 每来源每日配额（CFG-27）：按 UTC 日统计成功注册数，超限明确报错不静默丢弃
        val dayPrefix = now.substring(0, 10)
        if (countAcceptedOnDay(sourceIdentifier, dayPrefix) >= policy.dailyQuotaPerSource) {
            audit(sourceIdentifier, inviteCode, accountId = null, result = RESULT_REJECTED, now = now)
            throw RegistrationQuotaExceededException(sourceIdentifier, policy.dailyQuotaPerSource)
        }
        // 7. 邀请原子消费（OCH-2005）；随后创建账号 + 立即签发首份凭证（规格 10.12）。
        // 无效邀请的尝试同样留审计痕（result=rejected），保证速率计数与审计完整。
        val method = policy.verificationMethod
            ?: throw RegistrationPolicyException("CFG-26 验证方式缺失，自助注册不可用")
        try {
            inviteService.consume(inviteCode, method, now)
        } catch (exc: InviteInvalidException) {
            audit(sourceIdentifier, inviteCode, accountId = null, result = RESULT_REJECTED, now = now)
            throw exc
        }
        val account = accounts.create(actorType, openchat.core.account.RegisterChannel.AGENT, displayName, now = now)
        val issued: IssuedAgentCredential = credentials.issue(
            accountId = account.accountId,
            permissionSet = AgentCredentialService.DEFAULT_PERMISSION_SET,
            source = "agent",
            maxPerAccount = credentialMaxPerAccount,
            ttlSeconds = credentialTtlSeconds,
            now = now,
        )
        audit(sourceIdentifier, inviteCode, accountId = account.accountId, result = RESULT_ACCEPTED, now = now)
        return RegistrationOutcome(
            accountId = account.accountId,
            actorTypeWire = actorType.wire,
            registerChannelWire = openchat.core.account.RegisterChannel.AGENT.wire,
            credentialId = issued.credential.credentialId,
            credentialToken = issued.token,
        )
    }

    // ---------- 来源封禁管理（FR-ACC-011 异常封禁；管理员处置入口，API 层随治理任务接线） ----------

    /** 封禁来源：[reason] 必填；[expiresAt] 为空表示永久。重复封禁更新原因与期限。 */
    fun banSource(sourceIdentifier: String, reason: String, expiresAt: String? = null, now: String = UtcClock.now()) {
        require(sourceIdentifier.isNotBlank()) { "source_identifier 不能为空（OCH-1007）" }
        require(reason.isNotBlank()) { "封禁原因不能为空（审计可追溯）" }
        if (expiresAt != null) {
            require(expiresAt > now) { "封禁到期时间必须晚于当前时间: $expiresAt" }
        }
        db.connection.prepareStatement(
            "INSERT INTO registration_source_ban (source_identifier, reason, expires_at, created_at, updated_at) " +
                "VALUES (?, ?, ?, ?, ?) " +
                "ON CONFLICT(source_identifier) DO UPDATE SET reason = excluded.reason, " +
                "expires_at = excluded.expires_at, updated_at = excluded.updated_at, " +
                "row_version = row_version + 1",
        ).use { statement ->
            statement.setString(1, sourceIdentifier)
            statement.setString(2, reason)
            statement.setString(3, expiresAt)
            statement.setString(4, now)
            statement.setString(5, now)
            statement.executeUpdate()
        }
    }

    /** 解除封禁（删除封禁行；封禁处置留痕属治理域审计，不在本表承担）。 */
    fun unbanSource(sourceIdentifier: String) {
        require(sourceIdentifier.isNotBlank()) { "source_identifier 不能为空（OCH-1007）" }
        db.connection.prepareStatement(
            "DELETE FROM registration_source_ban WHERE source_identifier = ?",
        ).use { statement ->
            statement.setString(1, sourceIdentifier)
            statement.executeUpdate()
        }
    }

    /** 生效中的封禁（永久或未到期）；到期封禁不拒绝注册。 */
    fun findActiveBan(sourceIdentifier: String, now: String = UtcClock.now()): SourceBan? {
        return db.connection.prepareStatement(
            "SELECT source_identifier, reason, expires_at, created_at, updated_at, row_version " +
                "FROM registration_source_ban WHERE source_identifier = ?",
        ).use { statement ->
            statement.setString(1, sourceIdentifier)
            statement.executeQuery().use { rs ->
                if (!rs.next()) return null
                val expiresAt = rs.getString("expires_at")
                if (expiresAt != null && now > expiresAt) return null
                SourceBan(
                    sourceIdentifier = rs.getString("source_identifier"),
                    reason = rs.getString("reason"),
                    expiresAt = expiresAt,
                    createdAt = rs.getString("created_at"),
                    updatedAt = rs.getString("updated_at"),
                    rowVersion = rs.getLong("row_version"),
                )
            }
        }
    }

    // ---------- 审计留痕（self_registration，M010） ----------

    /** 该来源在 [sinceExclusive] 之后、[untilInclusive] 之前的全部尝试行数（速率计数）。 */
    private fun countAttemptsSince(sourceIdentifier: String, sinceExclusive: String, untilInclusive: String): Int {
        db.connection.prepareStatement(
            "SELECT COUNT(*) FROM self_registration WHERE source_identifier = ? " +
                "AND occurred_at > ? AND occurred_at <= ?",
        ).use { statement ->
            statement.setString(1, sourceIdentifier)
            statement.setString(2, sinceExclusive)
            statement.setString(3, untilInclusive)
            statement.executeQuery().use { rs ->
                rs.next()
                return rs.getInt(1)
            }
        }
    }

    /** 该来源在指定 UTC 日的成功注册行数（CFG-27 配额计数）。 */
    private fun countAcceptedOnDay(sourceIdentifier: String, dayPrefix: String): Int {
        db.connection.prepareStatement(
            "SELECT COUNT(*) FROM self_registration WHERE source_identifier = ? " +
                "AND result = 'accepted' AND occurred_at LIKE ? || 'T%'",
        ).use { statement ->
            statement.setString(1, sourceIdentifier)
            statement.setString(2, dayPrefix)
            statement.executeQuery().use { rs ->
                rs.next()
                return rs.getInt(1)
            }
        }
    }

    /**
     * 每次自助注册尝试（成功与拒绝）都写入审计行（M010 / FR-ACC-011 审计留痕）。
     * 邀请材料只存摘要（附录 F / H23 同口径），失败尝试 account_id 为空。
     * 审计写入失败不得吞掉：留痕缺失会让风控计数失真，必须让注册失败暴露（R13）。
     */
    private fun audit(sourceIdentifier: String, inviteCode: String, accountId: String?, result: String, now: String) {
        db.connection.prepareStatement(
            "INSERT INTO self_registration (registration_id, source_identifier, invite_digest, " +
                "account_id, result, occurred_at, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
        ).use { statement ->
            statement.setString(1, UuidV7.generate())
            statement.setString(2, sourceIdentifier)
            statement.setString(3, inviteService.sha256Hex(inviteCode))
            if (accountId == null) statement.setNull(4, java.sql.Types.VARCHAR) else statement.setString(4, accountId)
            statement.setString(5, result)
            statement.setString(6, now)
            statement.setString(7, now)
            statement.setString(8, now)
            statement.executeUpdate()
        }
    }

    companion object {
        const val RESULT_ACCEPTED = "accepted"
        const val RESULT_REJECTED = "rejected"
    }
}

/** 真人注册结果：账号与用户名密码凭据已建立。 */
data class HumanRegistrationOutcome(
    val accountId: String,
    val username: String,
)

/** registration_source_ban 行的可查询视图。 */
data class SourceBan(
    val sourceIdentifier: String,
    val reason: String,
    val expiresAt: String?,
    val createdAt: String,
    val updatedAt: String,
    val rowVersion: Long,
)
