package openchat.core.auth

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.equals.shouldBeEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.account.RegisterChannel
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Agent 凭证领域服务测试（T-P1-03 / FR-ACC-012—014 / FR-ACC-017 / H05—H07 / SEC-019）。
 *
 * 判据：一份凭证只绑一个账号、一账号多凭证（H05）；只存哈希（H23）；
 * 轮换后旧值立即失效；停用 / 吊销立即广播失效事件（断 WebSocket、停 Webhook、拒绝新写）；
 * 已完成的业务结果不回滚；一键停用只影响本账号；最近使用时间可查（SEC-019）。
 * 数据目录在 `build/test-data`（D-A-008 口径）。
 */
class AgentCredentialDomainServiceTest {

    private val roots = mutableListOf<Path>()

    private val maxPerAccount = 3

    /**
     * 测试用凭证有效期（秒）。生产侧由调用方（API 层）显式传入，服务不设默认值也不兜底；
     * 附录 I 未登记凭证有效期变量，这里只是测试夹具的取值，不是运行期默认配置。
     */
    private val DEFAULT_TTL_SECONDS = 86_400L

    private fun openDb(): SqliteDatabase {
        val dir = Path.of("build", "test-data", "credential-${System.nanoTime()}").toAbsolutePath()
        Files.createDirectories(dir)
        roots.add(dir)
        return SqliteDatabase.open(DataRoot.of(dir, resolvedFrom = "test"))
    }

    private fun newAccount(db: SqliteDatabase, displayName: String): String =
        AccountService(db).create(ActorType.HUMAN, RegisterChannel.HUMAN, displayName).accountId

    private fun service(db: SqliteDatabase) = AgentCredentialService(db)

    @AfterEach
    fun cleanup() {
        roots.forEach { CredentialTestDirs.delete(it) }
    }

    // ---------- H05：绑定关系与一账号多凭证 ----------

    @Test
    fun `credential is bound to exactly one account and credential id differs from account id`() {
        openDb().use { db ->
            val credentialService = service(db)
            val first = newAccount(db, "甲")
            val second = newAccount(db, "乙")

            val issued = credentialService.issue(first, maxPerAccount = maxPerAccount, ttlSeconds = DEFAULT_TTL_SECONDS)
            issued.credential.accountId shouldBe first
            issued.credential.credentialId shouldNotBe first
            issued.credential.isActive shouldBe true

            // 凭证只被其绑定账号看到：另一账号清单里没有它（H05 / SEC-012 不越权枚举）
            credentialService.listForAccount(second) shouldHaveSize 0
            credentialService.listForAccount(first) shouldHaveSize 1
        }
    }

    @Test
    fun `one account may hold multiple credentials and each is independent`() {
        openDb().use { db ->
            val credentialService = service(db)
            val accountId = newAccount(db, "多凭证用户")
            val a = credentialService.issue(accountId, source = "app", maxPerAccount = maxPerAccount, ttlSeconds = DEFAULT_TTL_SECONDS)
            val b = credentialService.issue(accountId, source = "agent", maxPerAccount = maxPerAccount, ttlSeconds = DEFAULT_TTL_SECONDS)

            credentialService.listForAccount(accountId) shouldHaveSize 2
            a.credential.credentialId shouldNotBe b.credential.credentialId
            a.token shouldNotBe b.token

            // 吊销其中一份不影响另一份（H07 单份处置能力）
            credentialService.revoke(a.credential.credentialId)
            shouldThrow<CredentialRevokedException> { credentialService.verify(a.token) }
            credentialService.verify(b.token).credentialId shouldBe b.credential.credentialId
        }
    }

    @Test
    fun `only the token hash is persisted never the plaintext`() {
        openDb().use { db ->
            val credentialService = service(db)
            val accountId = newAccount(db, "哈希用户")
            val issued = credentialService.issue(accountId, maxPerAccount = maxPerAccount, ttlSeconds = DEFAULT_TTL_SECONDS)

            val stored = db.connection.prepareStatement(
                "SELECT token_hash FROM agent_credential WHERE credential_id = ?",
            ).use { statement ->
                statement.setString(1, issued.credential.credentialId)
                statement.executeQuery().use { rs ->
                    rs.next()
                    rs.getString(1)
                }
            }
            stored shouldBe AgentCredentialService.sha256Hex(issued.token)
            (stored == issued.token) shouldBe false
            // 全表扫描也不得出现明文令牌（H23）
            db.connection.createStatement().use { statement ->
                statement.executeQuery("SELECT * FROM agent_credential").use { rs ->
                    while (rs.next()) {
                        for (column in 1..rs.metaData.columnCount) {
                            val value = rs.getString(column) ?: continue
                            (value.contains(issued.token)) shouldBe false
                        }
                    }
                }
            }
        }
    }

    // ---------- FR-ACC-012：轮换 / 过期 ----------

    @Test
    fun `rotation invalidates the previous value immediately and keeps the same credential id`() {
        openDb().use { db ->
            val credentialService = service(db)
            val accountId = newAccount(db, "轮换用户")
            val issued = credentialService.issue(accountId, maxPerAccount = maxPerAccount, ttlSeconds = DEFAULT_TTL_SECONDS)

            val rotated = credentialService.rotate(issued.credential.credentialId)
            rotated.credential.credentialId shouldBe issued.credential.credentialId
            rotated.credential.accountId shouldBe accountId
            rotated.token shouldNotBe issued.token

            // 新值可用，旧值判定 OCH-2004「轮换后旧值失效」
            credentialService.verify(rotated.token)
            shouldThrow<CredentialDeactivatedException> { credentialService.verify(issued.token) }
        }
    }

    @Test
    fun `rotation clears last used time and keeps binding permission and expiry`() {
        openDb().use { db ->
            val credentialService = service(db)
            val accountId = newAccount(db, "轮换清零")
            val issuedAt = "2026-11-14T07:00:00.000Z"
            val issued = credentialService.issue(
                accountId, permissionSet = listOf("message.send"), maxPerAccount = maxPerAccount,
                ttlSeconds = DEFAULT_TTL_SECONDS, now = issuedAt,
            )
            credentialService.verify(issued.token, "2026-11-14T08:00:00.000Z")
            credentialService.byId(issued.credential.credentialId).lastUsedAt.shouldNotBeNull()

            val rotated = credentialService.rotate(issued.credential.credentialId, now = "2026-11-14T09:00:00.000Z")
            // 轮换后新值尚未被使用：最近使用时间清零；绑定关系、权限集合与过期时间不变（FR-ACC-012 只换凭证值）
            rotated.credential.lastUsedAt.shouldBeNull()
            rotated.credential.accountId shouldBe accountId
            rotated.credential.permissionSet shouldBe listOf("message.send")
            rotated.credential.expiresAt shouldBe issued.credential.expiresAt
            rotated.credential.createdAt shouldBe issued.credential.createdAt
        }
    }

    @Test
    fun `rotation of a revoked credential is refused`() {
        openDb().use { db ->
            val credentialService = service(db)
            val accountId = newAccount(db, "轮换守卫")
            val issued = credentialService.issue(accountId, maxPerAccount = maxPerAccount, ttlSeconds = DEFAULT_TTL_SECONDS)
            credentialService.revoke(issued.credential.credentialId)

            shouldThrow<CredentialRevokedException> {
                credentialService.rotate(issued.credential.credentialId)
            }
        }
    }

    @Test
    fun `expired credential is refused with OCH-2002 semantics`() {
        openDb().use { db ->
            val credentialService = service(db)
            val accountId = newAccount(db, "过期凭证用户")
            val issued = credentialService.issue(accountId, maxPerAccount = maxPerAccount, ttlSeconds = 60)
            val afterExpiry = DeviceSessionService.plusSeconds(issued.credential.expiresAt!!, 1)

            shouldThrow<CredentialExpiredException> { credentialService.verify(issued.token, afterExpiry) }
            // 过期前一刻仍然可用（边界用例，防止判定提前）
            credentialService.verify(issued.token, issued.credential.expiresAt!!)
        }
    }

    @Test
    fun `credential row without expiry is refused fail closed`() {
        openDb().use { db ->
            val credentialService = service(db)
            val accountId = newAccount(db, "空过期守卫")
            val issued = credentialService.issue(accountId, maxPerAccount = maxPerAccount, ttlSeconds = DEFAULT_TTL_SECONDS)

            // 守卫失效用例：绕过签发入口把手改行（expires_at 置空）试图得到永不过期凭证，必须被拒绝
            db.connection.prepareStatement(
                "UPDATE agent_credential SET expires_at = NULL WHERE credential_id = ?",
            ).use { statement ->
                statement.setString(1, issued.credential.credentialId)
                statement.executeUpdate()
            }
            shouldThrow<CredentialExpiredException> { credentialService.verify(issued.token) }
        }
    }

    @Test
    fun `issue rejects unknown source non positive ttl and unknown account`() {
        openDb().use { db ->
            val credentialService = service(db)
            val accountId = newAccount(db, "参数守卫")
            shouldThrow<IllegalArgumentException> {
                credentialService.issue(accountId, source = "unknown", maxPerAccount = maxPerAccount, ttlSeconds = DEFAULT_TTL_SECONDS)
            }
            shouldThrow<IllegalArgumentException> {
                credentialService.issue(accountId, maxPerAccount = maxPerAccount, ttlSeconds = 0)
            }
            shouldThrow<IllegalArgumentException> {
                credentialService.issue(accountId, maxPerAccount = 0, ttlSeconds = DEFAULT_TTL_SECONDS)
            }
            shouldThrow<openchat.core.account.AccountNotFoundException> {
                credentialService.issue("01948a2b-7c3d-7f21-9d4e-8f0a1b2c3d4e", maxPerAccount = maxPerAccount, ttlSeconds = DEFAULT_TTL_SECONDS)
            }
        }
    }

    // ---------- CFG-30 / H08：数量上限与管理员能力隔离 ----------

    @Test
    fun `per account credential cap is enforced and never silently reuses an old credential`() {
        openDb().use { db ->
            val credentialService = service(db)
            val accountId = newAccount(db, "上限用户")
            val issued = (1..maxPerAccount).map {
                credentialService.issue(accountId, maxPerAccount = maxPerAccount, ttlSeconds = DEFAULT_TTL_SECONDS)
            }
            val overLimit = shouldThrow<CredentialLimitExceededException> {
                credentialService.issue(accountId, maxPerAccount = maxPerAccount, ttlSeconds = DEFAULT_TTL_SECONDS)
            }
            overLimit.errorCode.code shouldBe "OCH-1007"
            credentialService.listForAccount(accountId) shouldHaveSize maxPerAccount

            // 停用一份释放名额后可再签发（上限统计只算仍可用的凭证）
            credentialService.disable(issued.first().credential.credentialId)
            credentialService.issue(accountId, maxPerAccount = maxPerAccount, ttlSeconds = DEFAULT_TTL_SECONDS)
            credentialService.listForAccount(accountId) shouldHaveSize maxPerAccount + 1
        }
    }

    @Test
    fun `admin capability can never be granted to an account credential`() {
        openDb().use { db ->
            val credentialService = service(db)
            val accountId = newAccount(db, "提权尝试")
            // 守卫失效用例：权限集合里写管理员能力必须被拒绝（H08 / OCH-3005）
            shouldThrow<CredentialScopeException> {
                credentialService.issue(accountId, permissionSet = listOf("admin.ban"), maxPerAccount = maxPerAccount, ttlSeconds = DEFAULT_TTL_SECONDS)
            }
            shouldThrow<CredentialScopeException> {
                credentialService.issue(
                    accountId, permissionSet = listOf("message.send", "server.backup"), maxPerAccount = maxPerAccount,
                    ttlSeconds = DEFAULT_TTL_SECONDS,
                )
            }
            // 权限集合不能为空、不能重复
            shouldThrow<IllegalArgumentException> {
                credentialService.issue(accountId, permissionSet = emptyList(), maxPerAccount = maxPerAccount, ttlSeconds = DEFAULT_TTL_SECONDS)
            }
            shouldThrow<IllegalArgumentException> {
                credentialService.issue(
                    accountId, permissionSet = listOf("message.send", "message.send"), maxPerAccount = maxPerAccount,
                    ttlSeconds = DEFAULT_TTL_SECONDS,
                )
            }
        }
    }

    @Test
    fun `permission check rejects cross account access and missing permission`() {
        openDb().use { db ->
            val credentialService = service(db)
            val owner = newAccount(db, "属主")
            val other = newAccount(db, "他账号")
            val issued = credentialService.issue(
                owner, permissionSet = listOf("message.send"), maxPerAccount = maxPerAccount,
                ttlSeconds = DEFAULT_TTL_SECONDS,
            )
            val credential = issued.credential

            credentialService.requirePermission(credential, owner, "message.send")
            // 守卫失效用例：凭证访问其他账号资源必须被拒绝（水平越权，SEC-015）
            shouldThrow<CredentialScopeException> { credentialService.requirePermission(credential, other, "message.send") }
            //  Guards: 权限集合外 / 管理员能力
            shouldThrow<CredentialScopeException> { credentialService.requirePermission(credential, owner, "interaction.write") }
            shouldThrow<CredentialScopeException> { credentialService.requirePermission(credential, owner, "admin.ban") }
        }
    }

    // ---------- H07：停用 / 吊销的即时失效传播 ----------

    @Test
    fun `revoke and disable publish invalidation so websocket and webhook can drop the credential`() {
        openDb().use { db ->
            val bus = CredentialInvalidationBus()
            val seen = CopyOnWriteArrayList<CredentialInvalidation>()
            val subscription = bus.subscribe { seen.add(it) }
            val credentialService = AgentCredentialService(db, bus)
            val accountId = newAccount(db, "传播用户")

            val revoked = credentialService.issue(accountId, maxPerAccount = maxPerAccount, ttlSeconds = DEFAULT_TTL_SECONDS)
            credentialService.revoke(revoked.credential.credentialId)
            val disabled = credentialService.issue(accountId, maxPerAccount = maxPerAccount, ttlSeconds = DEFAULT_TTL_SECONDS)
            credentialService.disable(disabled.credential.credentialId)

            seen shouldHaveSize 2
            seen[0].credentialId shouldBe revoked.credential.credentialId
            seen[0].reason shouldBe CredentialInvalidationReason.REVOKED
            seen[0].reason.eventType.id shouldBe "account.credential_revoked"
            seen[1].reason shouldBe CredentialInvalidationReason.DEACTIVATED
            seen[1].reason.eventType.id shouldBe "account.credential_deactivated"
            seen.forEach { it.accountId shouldBe accountId }

            // 停用 / 吊销后拒绝新写（H07）：verify 即为认证中间件的唯一入口
            shouldThrow<CredentialRevokedException> { credentialService.verify(revoked.token) }
            shouldThrow<CredentialDeactivatedException> { credentialService.verify(disabled.token) }
            subscription.close()
            bus.subscriberCount() shouldBeEqual 0
        }
    }

    @Test
    fun `rotation publishes a rotated event so old connections cannot keep writing`() {
        openDb().use { db ->
            val bus = CredentialInvalidationBus()
            val seen = CopyOnWriteArrayList<CredentialInvalidation>()
            bus.subscribe { seen.add(it) }
            val credentialService = AgentCredentialService(db, bus)
            val accountId = newAccount(db, "轮换传播")

            val issued = credentialService.issue(accountId, maxPerAccount = maxPerAccount, ttlSeconds = DEFAULT_TTL_SECONDS)
            credentialService.rotate(issued.credential.credentialId)

            seen shouldHaveSize 1
            seen[0].reason shouldBe CredentialInvalidationReason.ROTATED
            seen[0].reason.eventType.id shouldBe "account.credential_rotated"
        }
    }

    @Test
    fun `a failing listener does not stop the other channels but is surfaced`() {
        openDb().use { db ->
            val bus = CredentialInvalidationBus()
            val seen = CopyOnWriteArrayList<String>()
            bus.subscribe { throw IllegalStateException("websocket 层故障注入") }
            bus.subscribe { seen.add(it.credentialId) }
            val credentialService = AgentCredentialService(db, bus)
            val accountId = newAccount(db, "故障隔离")
            val issued = credentialService.issue(accountId, maxPerAccount = maxPerAccount, ttlSeconds = DEFAULT_TTL_SECONDS)

            val failure = shouldThrow<CredentialInvalidationPropagationException> {
                credentialService.revoke(issued.credential.credentialId)
            }
            // 双通道隔离：一个监听器失败不影响另一个收到事件（H20）
            seen shouldHaveSize 1
            failure.invalidation.credentialId shouldBe issued.credential.credentialId
            // 已完成的结果不回滚：凭证确实已被吊销，未因传播失败而回退
            shouldThrow<CredentialRevokedException> { credentialService.verify(issued.token) }
        }
    }

    @Test
    fun `revoke and disable are idempotent and do not republish`() {
        openDb().use { db ->
            val bus = CredentialInvalidationBus()
            val seen = CopyOnWriteArrayList<CredentialInvalidation>()
            bus.subscribe { seen.add(it) }
            val credentialService = AgentCredentialService(db, bus)
            val accountId = newAccount(db, "幂等用户")
            val issued = credentialService.issue(accountId, maxPerAccount = maxPerAccount, ttlSeconds = DEFAULT_TTL_SECONDS)

            val first = credentialService.revoke(issued.credential.credentialId, now = "2026-11-14T00:00:00.000Z")
            val second = credentialService.revoke(issued.credential.credentialId, now = "2026-11-14T00:00:01.000Z")
            second.revokedAt shouldBe first.revokedAt
            seen shouldHaveSize 1

            // 已吊销的凭证不再被改为停用（吊销优先，OCH-2003 判定顺序不被改写）
            credentialService.disable(issued.credential.credentialId).disabledAt.shouldBeNull()
            seen shouldHaveSize 1
        }
    }

    @Test
    fun `disable all only touches the target account and reports the count`() {
        openDb().use { db ->
            val bus = CredentialInvalidationBus()
            val eventCount = CopyOnWriteArrayList<String>()
            bus.subscribe { eventCount.add(it.credentialId) }
            val credentialService = AgentCredentialService(db, bus)
            val accountId = newAccount(db, "一键停用")
            val other = newAccount(db, "其他账号")
            val a = credentialService.issue(accountId, maxPerAccount = maxPerAccount, ttlSeconds = DEFAULT_TTL_SECONDS)
            val b = credentialService.issue(accountId, maxPerAccount = maxPerAccount, ttlSeconds = DEFAULT_TTL_SECONDS)
            val untouched = credentialService.issue(other, maxPerAccount = maxPerAccount, ttlSeconds = DEFAULT_TTL_SECONDS)

            credentialService.disableAllForAccount(accountId) shouldBeEqual 2
            eventCount shouldHaveSize 2
            credentialService.listForAccount(accountId).all { it.isDisabled } shouldBe true
            shouldThrow<CredentialDeactivatedException> { credentialService.verify(a.token) }
            shouldThrow<CredentialDeactivatedException> { credentialService.verify(b.token) }
            // 其他账号凭证不受影响（SEC-012 数据隔离）
            credentialService.verify(untouched.token).isActive shouldBe true

            // 重复一键停用为幂等：无可停用凭证时返回 0 且不再广播
            credentialService.disableAllForAccount(accountId) shouldBeEqual 0
            eventCount shouldHaveSize 2
        }
    }

    @Test
    fun `revoke all for account clears every credential`() {
        openDb().use { db ->
            val credentialService = service(db)
            val accountId = newAccount(db, "全吊销")
            val other = newAccount(db, "保留账号")
            val a = credentialService.issue(accountId, maxPerAccount = maxPerAccount, ttlSeconds = DEFAULT_TTL_SECONDS)
            val b = credentialService.issue(accountId, maxPerAccount = maxPerAccount, ttlSeconds = DEFAULT_TTL_SECONDS)
            val untouched = credentialService.issue(other, maxPerAccount = maxPerAccount, ttlSeconds = DEFAULT_TTL_SECONDS)

            credentialService.revokeAllForAccount(accountId) shouldBeEqual 2
            shouldThrow<CredentialRevokedException> { credentialService.verify(a.token) }
            shouldThrow<CredentialRevokedException> { credentialService.verify(b.token) }
            credentialService.verify(untouched.token)
            credentialService.revokeAllForAccount(accountId) shouldBeEqual 0
        }
    }

    @Test
    fun `revoking a credential of a deactivated account is still recorded without touching business data`() {
        openDb().use { db ->
            val credentialService = service(db)
            val accountId = newAccount(db, "注销中账号")
            val issued = credentialService.issue(accountId, maxPerAccount = maxPerAccount, ttlSeconds = DEFAULT_TTL_SECONDS)
            AccountService(db).setStatus(
                accountId, openchat.core.account.AccountStatus.DEACTIVATING, "2026-11-14T00:00:00.000Z")

            credentialService.revoke(issued.credential.credentialId)
            // 已完成结果不回滚：账号状态与资料不因凭证吊销而改变
            AccountService(db).byId(accountId).status shouldBe openchat.core.account.AccountStatus.DEACTIVATING
            shouldThrow<CredentialRevokedException> { credentialService.verify(issued.token) }
        }
    }

    @Test
    fun `issue is refused while the account is deactivating or deactivated`() {
        openDb().use { db ->
            val credentialService = service(db)
            val accountId = newAccount(db, "注销期签发守卫")
            AccountService(db).setStatus(
                accountId, openchat.core.account.AccountStatus.DEACTIVATING, "2026-11-14T00:00:00.000Z")

            // 守卫失效用例：冷却期 / 已注销账号签发新凭证会绕过「凭证全部吊销」的注销判据（FR-STS-004）
            val failure = shouldThrow<CredentialDeactivatedException> {
                credentialService.issue(accountId, maxPerAccount = maxPerAccount, ttlSeconds = DEFAULT_TTL_SECONDS)
            }
            failure.errorCode.code shouldBe "OCH-2004"
            // 已注销（终态）同样拒绝
            AccountService(db).setStatus(
                accountId, openchat.core.account.AccountStatus.DEACTIVATED, "2026-11-14T00:30:00.000Z")
            shouldThrow<CredentialDeactivatedException> {
                credentialService.issue(accountId, maxPerAccount = maxPerAccount, ttlSeconds = DEFAULT_TTL_SECONDS)
            }
        }
    }

    // ---------- SEC-019：最近使用与来源可查 ----------

    @Test
    fun `last used time and source are visible to the account owner`() {
        openDb().use { db ->
            val credentialService = service(db)
            val accountId = newAccount(db, "最近使用")
            // 签发时间与使用时间都用同一虚拟时钟，避免真实时钟与固定断言时间戳错位导致误判过期
            val issuedAt = "2026-11-14T07:00:00.000Z"
            val issued = credentialService.issue(
                accountId, source = "agent", maxPerAccount = maxPerAccount,
                ttlSeconds = DEFAULT_TTL_SECONDS, now = issuedAt,
            )
            issued.credential.lastUsedAt.shouldBeNull()

            val firstUse = "2026-11-14T08:00:00.000Z"
            credentialService.verify(issued.token, firstUse)
            credentialService.listForAccount(accountId).single().lastUsedAt shouldBe firstUse

            val secondUse = "2026-11-14T09:30:00.000Z"
            credentialService.verify(issued.token, secondUse)
            val row = credentialService.listForAccount(accountId).single()
            row.lastUsedAt shouldBe secondUse
            row.source shouldBe "agent"
            row.permissionSet shouldBe AgentCredentialService.DEFAULT_PERMISSION_SET
        }
    }

    @Test
    fun `failed verification does not refresh last used time`() {
        openDb().use { db ->
            val credentialService = service(db)
            val accountId = newAccount(db, "失败不刷新")
            val issued = credentialService.issue(
                accountId, maxPerAccount = maxPerAccount,
                ttlSeconds = DEFAULT_TTL_SECONDS, now = "2026-11-14T07:00:00.000Z",
            )
            credentialService.verify(issued.token, "2026-11-14T08:00:00.000Z")

            shouldThrow<InvalidCredentialsException> { credentialService.verify("不是一个有效凭证") }
            credentialService.byId(issued.credential.credentialId).lastUsedAt shouldBe "2026-11-14T08:00:00.000Z"
        }
    }

    @Test
    fun `unknown credential value is rejected without revealing whether it ever existed`() {
        openDb().use { db ->
            val credentialService = service(db)
            newAccount(db, "枚举守卫")
            shouldThrow<InvalidCredentialsException> { credentialService.verify("") }
            shouldThrow<InvalidCredentialsException> { credentialService.verify("never-issued-token") }
            shouldThrow<CredentialNotFoundException> {
                credentialService.byId("01948a2b-7c3d-7f21-9d4e-8f0a1b2c3d4e")
            }
        }
    }

    // ---------- 序列化守卫 ----------

    @Test
    fun `default permission set maps one to one onto the spec permission matrix`() {
        // 白名单硬门禁：默认权限集合不得出现规格第 8 节权限矩阵之外的动作。
        val matrix = AgentCredentialService.PERMISSION_MATRIX_MAP
        AgentCredentialService.DEFAULT_PERMISSION_SET shouldBe matrix.keys.toList()
        // 矩阵中「管理员专属」动作一律不在默认集合内（H08）
        AgentCredentialService.DEFAULT_PERMISSION_SET.forEach { permission ->
            AgentCredentialService.isAdminCapability(permission) shouldBe false
        }
        // 规格第 8 节矩阵共 14 行：注册账号（凭证签发之前）+ 12 行账号可用 + 管理员专属 1 行
        (matrix.size + 2) shouldBeEqual AgentCredentialService.PERMISSION_MATRIX_ROW_COUNT
        AgentCredentialService.PERMISSION_MATRIX_ROW_COUNT shouldBeEqual 14
        AgentCredentialService.PRE_CREDENTIAL_MATRIX_ROW shouldBe "注册账号"
        AgentCredentialService.ADMIN_ONLY_MATRIX_ROW shouldBe "封禁账号 / 处置举报 / 备份恢复"
    }

    @Test
    fun `permission set roundtrips through canonical json and rejects hand edits`() {
        val json = AgentCredentialService.permissionsToJson(listOf("message.send", "interaction.write"))
        json shouldBe """["message.send","interaction.write"]"""
        AgentCredentialService.permissionsFromJson(json) shouldBe listOf("message.send", "interaction.write")
        AgentCredentialService.permissionsFromJson("[]") shouldBe emptyList()

        // 守卫失效用例：非 JSON 数组 / 非字符串元素必须拒绝读取
        shouldThrow<IllegalArgumentException> { AgentCredentialService.permissionsFromJson("{\"chat\":true}") }
        shouldThrow<IllegalArgumentException> { AgentCredentialService.permissionsFromJson("[\"ok\",1]") }
    }
}

/** 与 persistence 模块 TestDirs 相同口径：只允许清理 build/test-data 之下的目录。 */
private object CredentialTestDirs {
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
