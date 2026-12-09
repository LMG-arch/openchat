package openchat.registration

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.equals.shouldBeEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import openchat.core.account.AccountStatus
import openchat.core.account.ActorType
import openchat.core.auth.AgentCredentialService
import openchat.core.auth.CredentialRevokedException
import openchat.core.auth.PasswordHashParams
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import java.nio.file.Files
import java.nio.file.Path

/**
 * 注册双通道领域服务测试（T-P1-04 / FR-ACC-005 / FR-ACC-011 / H04 / H08 / SEC-016）。
 *
 * 判据：两通道生成账号能力等价（H04，同一创建路径）；自助注册需邀请 / 配额 / 速率 /
 * 封禁 / 审计并可整体关闭（H08 / SEC-016）；关闭开关后已有账号不受影响（CFG-25）；
 * 自助注册不得获得管理员权限（H08）；邀请码明文不入库（H23 同口径）。
 * 数据目录在 `build/test-data`（D-A-008 口径）。
 */
class RegistrationDomainServiceTest {

    private val roots = mutableListOf<Path>()

    /** 默认策略：开启自助注册、邀请码方式、19.2 冻结默认每来源每天 5 个、宽松速率。 */
    private fun policy(
        enabled: Boolean = true,
        dailyQuota: Int = 5,
        rateRequests: Int = 100,
        rateWindowSeconds: Long = 60,
        retryAfterSeconds: Long = 30,
    ) = RegistrationPolicy(
        selfRegistrationEnabled = enabled,
        verificationMethod = if (enabled) VerificationMethod.INVITE_CODE else null,
        dailyQuotaPerSource = dailyQuota,
        rateLimitRequests = rateRequests,
        rateLimitWindowSeconds = rateWindowSeconds,
        retryAfterSeconds = retryAfterSeconds,
    )

    /** 测试夹具密码哈希参数（满足 CFG-06 最低门槛的合法取值，非运行期默认配置）。 */
    private val hashParams = PasswordHashParams(iterations = 100_000, saltBytes = 16, keyBits = 256)

    private fun openDb(): SqliteDatabase {
        val dir = Path.of("build", "test-data", "registration-${System.nanoTime()}").toAbsolutePath()
        Files.createDirectories(dir)
        roots.add(dir)
        return SqliteDatabase.open(DataRoot.of(dir, resolvedFrom = "test"))
    }

    private fun service(db: SqliteDatabase, policy: RegistrationPolicy = policy()) =
        RegistrationService(db, policy)

    private fun invite(
        db: SqliteDatabase,
        maxUses: Int = 1,
        now: String = "2026-11-14T00:00:00.000Z",
        ttlSeconds: Long = 86_400,
    ): String = RegistrationInviteService(db).issue(VerificationMethod.INVITE_CODE, maxUses, ttlSeconds, now).code

    private fun selfRegister(
        db: SqliteDatabase,
        service: RegistrationService,
        source: String = "10.0.0.1",
        code: String,
        displayName: String = "自助注册账号",
        actorType: ActorType = ActorType.AI,
        now: String = "2026-11-14T08:00:00.000Z",
    ) = service.registerAgentSelf(
        sourceIdentifier = source,
        inviteCode = code,
        displayName = displayName,
        actorType = actorType,
        credentialTtlSeconds = 86_400,
        credentialMaxPerAccount = 3,
        now = now,
    )

    private fun auditRows(db: SqliteDatabase, source: String): List<Pair<String, String?>> {
        val out = mutableListOf<Pair<String, String?>>()
        db.connection.prepareStatement(
            "SELECT result, account_id FROM self_registration WHERE source_identifier = ? ORDER BY occurred_at, registration_id",
        ).use { statement ->
            statement.setString(1, source)
            statement.executeQuery().use { rs ->
                while (rs.next()) out.add(rs.getString(1) to rs.getString(2))
            }
        }
        return out
    }

    @AfterEach
    fun cleanup() {
        roots.forEach { RegistrationTestDirs.delete(it) }
    }

    // ---------- H04 / FR-ACC-005：双通道共用创建路径、能力等价 ----------

    @Test
    fun `human and agent self registration share one creation path and produce equivalent accounts`() {
        openDb().use { db ->
            val registration = service(db)
            val human = registration.registerHuman("真人账号", "alice", "correct-horse-battery", hashParams)
            val agent = selfRegister(db, registration, code = invite(db))

            // 同一创建路径产出：状态、类型无关的能力字段完全一致（FR-ACC-005 等价判据）
            val humanAccount = openchat.core.account.AccountService(db).byId(human.accountId)
            val agentAccount = openchat.core.account.AccountService(db).byId(agent.accountId)
            humanAccount.status shouldBe AccountStatus.ACTIVE
            agentAccount.status shouldBe AccountStatus.ACTIVE
            humanAccount.registerChannel.wire shouldBe "human"
            agentAccount.registerChannel.wire shouldBe "agent"
            // 注册渠道是唯一按通道区分的字段（审计口径），不产生任何权限差异

            // 两通道账号持有完全相同的凭证默认权限集合（接口与权限等价）
            val humanCred = AgentCredentialService(db).issue(
                human.accountId, maxPerAccount = 3, ttlSeconds = 86_400)
            AgentCredentialService(db).requirePermission(
                humanCred.credential, human.accountId, "message.send")
            AgentCredentialService(db).requirePermission(
                agent.credentialId.let { AgentCredentialService(db).byId(it) }, agent.accountId, "message.send")
            AgentCredentialService(db).byId(agent.credentialId).permissionSet shouldBe
                AgentCredentialService.DEFAULT_PERMISSION_SET
        }
    }

    @Test
    fun `failed human registration on duplicate username rolls back and leaves zero orphan accounts`() {
        openDb().use { db ->
            val registration = service(db)
            registration.registerHuman("原账号", "alice_unique", "correct-horse-battery", hashParams)
            fun countAccounts(): Int = db.connection.createStatement().use { st ->
                st.executeQuery("SELECT COUNT(*) FROM account").use { rs ->
                    rs.next()
                    rs.getInt(1)
                }
            }
            countAccounts() shouldBe 1

            shouldThrow<openchat.core.auth.UsernameTakenException> {
                registration.registerHuman("重复账号", "alice_unique", "other-password-123", hashParams)
            }
            countAccounts() shouldBe 1

            shouldThrow<IllegalArgumentException> {
                registration.registerHuman("空口令账号", "bob_empty_pass", "", hashParams)
            }
            countAccounts() shouldBe 1
        }
    }

    @Test
    fun `self registered account never gains admin capability`() {
        openDb().use { db ->
            val registration = service(db)
            val outcome = selfRegister(db, registration, code = invite(db))
            val credential = AgentCredentialService(db).byId(outcome.credentialId)

            // H08：首份凭证权限集合 = 默认社交能力集合，不含任何管理员能力前缀
            credential.permissionSet shouldBe AgentCredentialService.DEFAULT_PERMISSION_SET
            credential.permissionSet.forEach { permission ->
                AgentCredentialService.isAdminCapability(permission) shouldBe false
            }
            // 请求管理员能力必须被拒（守卫失效用例：自助注册提权路径不存在）
            shouldThrow<openchat.core.auth.CredentialScopeException> {
                AgentCredentialService(db).requirePermission(credential, outcome.accountId, "admin.ban")
            }
        }
    }

    // ---------- CFG-25：整体开关，关闭后已有账号不受影响 ----------

    @Test
    fun `closing self registration rejects new signups but leaves existing accounts untouched`() {
        openDb().use { db ->
            val open = service(db)
            val agent = selfRegister(db, open, code = invite(db))
            val human = open.registerHuman("真人账号", "bob", "correct-horse-battery", hashParams)

            // 管理员整体关闭（CFG-25）：换用关闭策略，同一数据库
            val closed = service(db, policy(enabled = false))
            val probeCode = invite(db)
            shouldThrow<SelfRegistrationDisabledException> {
                closed.registerAgentSelf(
                    "10.0.0.9", probeCode, "关闭后注册", ActorType.AI, 86_400, 3)
            }
            // 尝试也留审计痕
            auditRows(db, "10.0.0.9") shouldHaveSize 1

            // 已有 Agent 账号与凭证完全不受影响：凭证仍可用、仍可轮换
            // 固定时钟：凭证在 2026-11-14T08:00Z 签发（TTL 24h），用同一时刻校验，
            // 避免真实时钟越过有效期后击穿（KI-006 同类纪律：不把时间依赖留在断言里）
            AgentCredentialService(db).verify(agent.credentialToken, now = "2026-11-14T08:00:00.000Z")
            AgentCredentialService(db).rotate(agent.credentialId, now = "2026-11-14T08:00:00.000Z")
            // 已有真人账号不受影响
            openchat.core.auth.PasswordCredentialService(db).verify(human.username, "correct-horse-battery")
            // 真人注册通道不受关闭影响
            closed.registerHuman("真人账号二", "carol", "correct-horse-battery", hashParams)
        }
    }

    @Test
    fun `policy is validated at construction and unregistered method is refused`() {
        // CFG-26：开启但未登记验证方式 → 启动失败并列出可用值
        val failure = shouldThrow<RegistrationPolicyException> {
            RegistrationPolicy(true, null, 5, 100, 60, 30).requireValid()
        }
        failure.message!!.contains("invite_code") shouldBe true
        // 非正整数配置全部拒绝（I.3：缺失或非正整数时启动失败）
        shouldThrow<RegistrationPolicyException> { RegistrationPolicy(true, VerificationMethod.INVITE_CODE, 0, 100, 60, 30).requireValid() }
        shouldThrow<RegistrationPolicyException> { RegistrationPolicy(true, VerificationMethod.INVITE_CODE, 5, 0, 60, 30).requireValid() }
        shouldThrow<RegistrationPolicyException> { RegistrationPolicy(true, VerificationMethod.INVITE_CODE, 5, 100, 0, 30).requireValid() }
        shouldThrow<RegistrationPolicyException> { RegistrationPolicy(true, VerificationMethod.INVITE_CODE, 5, 100, 60, 0).requireValid() }
        // 未登记方式标识：报错并列出可用值（CFG-26）
        VerificationMethod.fromWire("sms_code").shouldBeNull()
        VerificationMethod.registeredValues() shouldBe listOf("invite_code")
    }

    // ---------- OCH-2005：邀请或验证信息无效 ----------

    @Test
    fun `unknown expired exhausted and revoked invites are all refused as invalid`() {
        openDb().use { db ->
            val registration = service(db)
            // 不存在
            shouldThrow<InviteInvalidException> {
                selfRegister(db, registration, code = "never-issued-invite-code")
            }
            // 已过期
            val expired = RegistrationInviteService(db).issue(
                VerificationMethod.INVITE_CODE, 1, ttlSeconds = 60, now = "2026-11-14T00:00:00.000Z")
            shouldThrow<InviteInvalidException> {
                selfRegister(db, registration, code = expired.code, now = "2026-11-14T00:02:00.000Z")
            }
            // 过期边界内仍可用（防止判定提前）
            val boundary = RegistrationInviteService(db).issue(
                VerificationMethod.INVITE_CODE, 1, ttlSeconds = 60, now = "2026-11-14T01:00:00.000Z")
            selfRegister(db, registration, code = boundary.code, now = "2026-11-14T01:01:00.000Z")
            // 已用尽
            val single = invite(db)
            selfRegister(db, registration, code = single)
            shouldThrow<InviteInvalidException> { selfRegister(db, registration, code = single) }
            // 已吊销
            val revocable = RegistrationInviteService(db).issue(
                VerificationMethod.INVITE_CODE, 1, ttlSeconds = 86_400, now = "2026-11-14T01:00:00.000Z")
            RegistrationInviteService(db).revoke(revocable.invite.inviteId)
            shouldThrow<InviteInvalidException> { selfRegister(db, registration, code = revocable.code) }
        }
    }

    @Test
    fun `multi use invite allows exactly max uses registrations`() {
        openDb().use { db ->
            val registration = service(db, policy(dailyQuota = 10))
            val shared = invite(db, maxUses = 3)
            val first = selfRegister(db, registration, source = "10.0.0.1", code = shared)
            val second = selfRegister(db, registration, source = "10.0.0.2", code = shared)
            val third = selfRegister(db, registration, source = "10.0.0.3", code = shared)
            first.accountId shouldNotBe second.accountId
            second.accountId shouldNotBe third.accountId
            shouldThrow<InviteInvalidException> { selfRegister(db, registration, code = shared) }
        }
    }

    @Test
    fun `invite plaintext is never persisted only its digest`() {
        openDb().use { db ->
            val issued = RegistrationInviteService(db).issue(
                VerificationMethod.INVITE_CODE, 1, ttlSeconds = 86_400, now = "2026-11-14T00:00:00.000Z")
            // 全库扫描不得出现邀请码明文（H23 同口径）
            db.connection.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT * FROM registration_invite",
                ).use { rs ->
                    while (rs.next()) {
                        for (column in 1..rs.metaData.columnCount) {
                            val value = rs.getString(column) ?: continue
                            (value.contains(issued.code)) shouldBe true.not()
                        }
                    }
                }
                statement.executeQuery(
                    "SELECT * FROM self_registration",
                ).use { rs ->
                    while (rs.next()) {
                        for (column in 1..rs.metaData.columnCount) {
                            val value = rs.getString(column) ?: continue
                            (value.contains(issued.code)) shouldBe true.not()
                        }
                    }
                }
            }
            RegistrationInviteService(db).findByCode(issued.code).shouldNotBeNull()
        }
    }

    // ---------- CFG-27：每来源每天配额 ----------

    @Test
    fun `daily quota per source is enforced resets next day and names CFG-27`() {
        openDb().use { db ->
            val registration = service(db, policy(dailyQuota = 2))
            val codes = (1..3).map { invite(db) }

            selfRegister(db, registration, source = "10.0.0.7", code = codes[0], now = "2026-11-14T08:00:00.000Z")
            selfRegister(db, registration, source = "10.0.0.7", code = codes[1], now = "2026-11-14T09:00:00.000Z")
            // 第三个被拒并点名 CFG-27（守卫失效用例：配额不是摆设）
            val failure = shouldThrow<RegistrationQuotaExceededException> {
                selfRegister(db, registration, source = "10.0.0.7", code = codes[2], now = "2026-11-14T10:00:00.000Z")
            }
            failure.errorCode.code shouldBe "OCH-5001"
            failure.message!!.contains("CFG-27") shouldBe true
            // 配额只计成功注册：被拒尝试不消耗次日额度
            auditRows(db, "10.0.0.7") shouldHaveSize 3
            // 其他来源不受该来源配额影响（SEC-022：阈值对所有来源一致，但计数按来源隔离）
            selfRegister(db, registration, source = "10.0.0.8", code = codes[2], now = "2026-11-14T10:00:00.000Z")
            // 次日自动恢复（UTC 日滚动）；邀请码按次日签发，避免夹具过期干扰配额判据
            selfRegister(db, registration, source = "10.0.0.7", code = invite(db, now = "2026-11-15T00:00:00.000Z"), now = "2026-11-15T08:00:00.000Z")
        }
    }

    // ---------- CFG-28：速率限制 ----------

    @Test
    fun `rate window counts every attempt and returns suggested backoff naming CFG-28`() {
        openDb().use { db ->
            val registration = service(db, policy(rateRequests = 2, rateWindowSeconds = 60, retryAfterSeconds = 30))
            val t0 = "2026-11-14T08:00:00.000Z"
            selfRegister(db, registration, source = "10.0.0.9", code = invite(db), now = t0)
            // 第二次尝试（用无效邀请触发拒绝路径）也计入窗口计数
            shouldThrow<InviteInvalidException> {
                selfRegister(db, registration, source = "10.0.0.9", code = "bad", now = "2026-11-14T08:00:10.000Z")
            }
            // 第三次尝试超限（窗口 60 秒内已 2 次）
            val failure = shouldThrow<RegistrationRateLimitedException> {
                selfRegister(db, registration, source = "10.0.0.9", code = invite(db), now = "2026-11-14T08:00:30.000Z")
            }
            failure.errorCode.code shouldBe "OCH-5001"
            failure.retryAfterSeconds shouldBeEqual 30L
            failure.message!!.contains("CFG-28") shouldBe true
            // 窗口过后恢复
            selfRegister(db, registration, source = "10.0.0.9", code = invite(db), now = "2026-11-14T08:01:11.000Z")
        }
    }

    // ---------- 异常封禁（FR-ACC-011 / SEC-016） ----------

    @Test
    fun `banned source is refused until expiry while other sources and existing accounts continue`() {
        openDb().use { db ->
            val registration = service(db)
            val t0 = "2026-11-14T08:00:00.000Z"
            val bannedAgent = selfRegister(db, registration, source = "10.0.0.10", code = invite(db))

            // 显式传 now（banSource 缺省取真实时钟，固定到期时间在真实时钟越过 12:00Z 后会击穿——KI-006 同类纪律）
            registration.banSource("10.0.0.10", "批量刷号", expiresAt = "2026-11-14T12:00:00.000Z", now = t0)
            shouldThrow<RegistrationSourceBannedException> {
                selfRegister(db, registration, source = "10.0.0.10", code = invite(db))
            }
            // 已注册账号与凭证完全不受封禁影响（封禁只作用于新注册入口）
            AgentCredentialService(db).verify(bannedAgent.credentialToken, now = t0)

            // 其他来源不受影响；封禁到期自动解除
            selfRegister(db, registration, source = "10.0.0.11", code = invite(db))
            selfRegister(db, registration, source = "10.0.0.10", code = invite(db), now = "2026-11-14T12:00:01.000Z")

            // 永久封禁 + 解除
            registration.banSource("10.0.0.12", "滥用邀请")
            shouldThrow<RegistrationSourceBannedException> {
                selfRegister(db, registration, source = "10.0.0.12", code = invite(db))
            }
            registration.unbanSource("10.0.0.12")
            selfRegister(db, registration, source = "10.0.0.12", code = invite(db))
            // 封禁原因必填、到期时间必须晚于当前
            shouldThrow<IllegalArgumentException> { registration.banSource("10.0.0.13", " ") }
            shouldThrow<IllegalArgumentException> {
                registration.banSource("10.0.0.13", "x", expiresAt = "2026-11-13T00:00:00.000Z")
            }
        }
    }

    // ---------- 审计留痕（FR-ACC-011 / M010） ----------

    @Test
    fun `every self registration attempt is audited with accepted and rejected outcomes`() {
        openDb().use { db ->
            val registration = service(db)
            val code = invite(db)
            val outcome = selfRegister(db, registration, source = "10.0.0.20", code = code)
            shouldThrow<InviteInvalidException> {
                selfRegister(db, registration, source = "10.0.0.20", code = "bad", now = "2026-11-14T08:00:10.000Z")
            }

            val rows = auditRows(db, "10.0.0.20")
            rows shouldHaveSize 2
            rows[0] shouldBe ("accepted" to outcome.accountId)
            rows[1].first shouldBe "rejected"
            rows[1].second.shouldBeNull()
            // 审计行存邀请摘要而非明文
            db.connection.prepareStatement(
                "SELECT invite_digest FROM self_registration WHERE source_identifier = ? ORDER BY occurred_at",
            ).use { statement ->
                statement.setString(1, "10.0.0.20")
                statement.executeQuery().use { rs ->
                    rs.next()
                    rs.getString(1) shouldBe RegistrationInviteService(db).sha256Hex(code)
                }
            }
        }
    }

    @Test
    fun `human channel writes no self registration audit rows`() {
        openDb().use { db ->
            val registration = service(db)
            registration.registerHuman("真人账号", "dave", "correct-horse-battery", hashParams)
            auditRows(db, "admin") shouldHaveSize 0
        }
    }
}

/** 与 core / persistence 模块相同口径：只允许清理 build/test-data 之下的目录。 */
private object RegistrationTestDirs {
    fun delete(dir: Path) {
        val base = Path.of("build", "test-data").toAbsolutePath().normalize()
        val normalized = dir.toAbsolutePath().normalize()
        require(normalized.startsWith(base)) { "refusing to delete outside build/test-data: $normalized" }
        if (!Files.exists(normalized)) return
        for (attempt in 1..5) {
            try {
                Files.walk(normalized).use { stream ->
                    stream.sorted(java.util.Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
                }
                return
            } catch (exc: java.nio.file.FileSystemException) {
                if (attempt == 5) throw exc
                Thread.sleep(100)
            }
        }
    }
}
